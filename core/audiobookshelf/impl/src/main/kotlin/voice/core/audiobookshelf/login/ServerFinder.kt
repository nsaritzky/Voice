package voice.core.audiobookshelf.login

import dev.zacsweers.metro.Inject
import java.io.IOException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import retrofit2.HttpException
import retrofit2.Response
import voice.core.audiobookshelf.AudiobookshelfServer
import voice.core.audiobookshelf.FindServerResult
import voice.core.audiobookshelf.OidcProvider
import voice.core.audiobookshelf.ProxyAuthChallenge
import voice.core.audiobookshelf.ProxyChallengeToken
import voice.core.audiobookshelf.ProxyLoginResult
import voice.core.audiobookshelf.ServerKind
import voice.core.audiobookshelf.account.ProxyAuth
import voice.core.audiobookshelf.api.BookOrbitLoginOptions
import voice.core.audiobookshelf.http.AUTHENTIK_TOKEN_USERNAME
import voice.core.audiobookshelf.http.AudiobookshelfHttp
import voice.core.audiobookshelf.http.HEADER_AUTHENTIK_AUTHORIZE
import voice.core.logging.api.Logger

/** format: The oldest Audiobookshelf server with the login that hands out refresh tokens. */
private val MINIMUM_SERVER_VERSION = listOf(2, 26, 0)

private const val BOOKORBIT_IDENTITY_PATH = "api/v1/server-identity"

internal data class AuthentikProxyDetails(
  val authorizeEndpoint: String,
  val tokenEndpoint: String,
  val proxyClientId: String?,
) : ProxyChallengeToken

@Inject
internal class ServerFinder(private val http: AudiobookshelfHttp) {

  suspend fun find(
    address: String,
    storedProxyAuth: ProxyAuth? = null,
  ): FindServerResult =
    withContext(Dispatchers.IO) {
      var certificateNotTrusted = false
      // perf: a host that can't be reached won't answer on another path either, which saves waiting
      // for every timeout
      val unreachableOrigins = mutableSetOf<String>()
      for (url in serverUrlCandidates(address)) {
        val httpUrl = url.toHttpUrlOrNull() ?: continue
        val origin = "${httpUrl.scheme}://${httpUrl.host}:${httpUrl.port}"
        if (origin in unreachableOrigins) continue
        // guard: a server out on the internet with a certificate problem doesn't get the password
        // without encryption
        if (certificateNotTrusted && !httpUrl.isHttps && !isLocalHost(httpUrl.host)) continue
        val statusResponse =
          try {
            http.discoveryApi(url).status()
          } catch (e: SSLException) {
            // platform: https against a port that only speaks http fails too, that is no
            // certificate problem
            if (e.isCertificateProblem()) certificateNotTrusted = true
            unreachableOrigins += origin
            continue
          } catch (_: IOException) {
            unreachableOrigins += origin
            continue
          } catch (_: HttpException) {
            null
          } catch (_: SerializationException) {
            null
          }
        if (statusResponse != null) {
          proxyChallenge(statusResponse, httpUrl, url, "status", storedProxyAuth)?.let {
            return@withContext it
          }
        }
        val successfulStatus = statusResponse?.takeIf { it.isSuccessful }
        val status = successfulStatus?.body()
        if (status?.app == "audiobookshelf") {
          if (!status.isInit) return@withContext FindServerResult.NotSetUp
          val version = status.serverVersion.orEmpty()
          if (!version.isAtLeast(MINIMUM_SERVER_VERSION))
            return@withContext FindServerResult.TooOld(version)
          // format: a server that redirects, like from http to https, lives where the redirect ends
          val finalUrl = successfulStatus.raw().request.url
          if (httpUrl.isHttps && !finalUrl.isHttps && !isLocalHost(finalUrl.host)) {
            Logger.d("A server candidate redirects from https to http, skipping it")
            continue
          }
          val serverUrl =
            finalUrl.toString().let {
              if (it.endsWith("/status")) it.removeSuffix("status") else url
            }
          return@withContext FindServerResult.Found(
            AudiobookshelfServer(
              url = serverUrl,
              version = version,
              passwordLogin = "local" in status.authMethods,
              kind = ServerKind.Audiobookshelf,
            ),
          )
        }

        val identityResponse =
          try {
            http.discoveryBookOrbitApi(url).serverIdentity()
          } catch (e: SSLException) {
            if (e.isCertificateProblem()) certificateNotTrusted = true
            unreachableOrigins += origin
            continue
          } catch (_: IOException) {
            unreachableOrigins += origin
            continue
          } catch (_: HttpException) {
            continue
          } catch (_: SerializationException) {
            continue
          }
        proxyChallenge(
            identityResponse,
            httpUrl,
            url,
            BOOKORBIT_IDENTITY_PATH,
            storedProxyAuth,
          )
          ?.let {
            return@withContext it
          }
        val successfulIdentity = identityResponse.takeIf { it.isSuccessful }
        val identity = successfulIdentity?.body() ?: continue
        if (identity.product != "bookorbit" || identity.protocolVersion < 1) continue
        val finalUrl = successfulIdentity.raw().request.url
        if (httpUrl.isHttps && !finalUrl.isHttps && !isLocalHost(finalUrl.host)) {
          Logger.d("A server candidate redirects from https to http, skipping it")
          continue
        }
        val serverUrl =
          finalUrl.toString().let {
            if (it.endsWith(BOOKORBIT_IDENTITY_PATH)) it.removeSuffix(BOOKORBIT_IDENTITY_PATH)
            else url
          }
        val setupStatus =
          try {
            http.discoveryBookOrbitApi(serverUrl).setupStatus()
          } catch (_: IOException) {
            continue
          } catch (_: HttpException) {
            continue
          } catch (_: SerializationException) {
            continue
          }
        if (setupStatus.needsSetup) return@withContext FindServerResult.NotSetUp
        val loginOptions =
          try {
            http.discoveryBookOrbitApi(serverUrl).loginOptions()
          } catch (_: IOException) {
            continue
          } catch (_: HttpException) {
            continue
          } catch (_: SerializationException) {
            continue
          }
        return@withContext FindServerResult.Found(
          AudiobookshelfServer(
            url = serverUrl,
            version = identity.protocolVersion.toString(),
            passwordLogin = loginOptions.passwordLoginEnabled,
            kind = ServerKind.BookOrbit,
            instanceId = identity.instanceId,
            oidcProviders = loginOptions.enabledOidcProviders(),
          ),
        )
      }
      if (certificateNotTrusted) FindServerResult.CertificateNotTrusted
      else FindServerResult.NotFound
    }

  suspend fun findWithProxy(
    serverUrl: String,
    proxyAuth: ProxyAuth,
  ): ProxyLoginResult =
    withContext(Dispatchers.IO) {
      val statusResponse =
        try {
          http.discoveryApi(serverUrl, proxyAuth).status()
        } catch (_: IOException) {
          return@withContext ProxyLoginResult.Unreachable
        } catch (e: HttpException) {
          if (e.code() == 401 || e.code() == 403) {
            return@withContext ProxyLoginResult.WrongCredentials
          }
          null
        } catch (_: SerializationException) {
          null
        }
      if (
        statusResponse != null && (statusResponse.code() == 401 || statusResponse.code() == 403)
      ) {
        return@withContext ProxyLoginResult.WrongCredentials
      }
      val status = statusResponse?.takeIf { it.isSuccessful }?.body()
      if (status?.app == "audiobookshelf") {
        if (!status.isInit) return@withContext ProxyLoginResult.NotSetUp
        val version = status.serverVersion.orEmpty()
        if (!version.isAtLeast(MINIMUM_SERVER_VERSION)) {
          return@withContext ProxyLoginResult.TooOld(version)
        }
        return@withContext ProxyLoginResult.Found(
          AudiobookshelfServer(
            url = serverUrl,
            version = version,
            passwordLogin = "local" in status.authMethods,
            kind = ServerKind.Audiobookshelf,
            proxyAuth = proxyAuth,
          ),
        )
      }

      val identityResponse =
        try {
          http.discoveryBookOrbitApi(serverUrl, proxyAuth).serverIdentity()
        } catch (_: IOException) {
          return@withContext ProxyLoginResult.Unreachable
        } catch (e: HttpException) {
          return@withContext if (e.code() == 401 || e.code() == 403) {
            ProxyLoginResult.WrongCredentials
          } else {
            ProxyLoginResult.Failed
          }
        } catch (_: SerializationException) {
          return@withContext ProxyLoginResult.NotFound
        }
      if (identityResponse.code() == 401 || identityResponse.code() == 403) {
        return@withContext ProxyLoginResult.WrongCredentials
      }
      val identity =
        identityResponse.takeIf { it.isSuccessful }?.body()
          ?: return@withContext ProxyLoginResult.NotFound
      if (identity.product != "bookorbit" || identity.protocolVersion < 1) {
        return@withContext ProxyLoginResult.NotFound
      }
      val setupStatus =
        try {
          http.discoveryBookOrbitApi(serverUrl, proxyAuth).setupStatus()
        } catch (_: IOException) {
          return@withContext ProxyLoginResult.Unreachable
        } catch (e: HttpException) {
          return@withContext if (e.code() == 401 || e.code() == 403) {
            ProxyLoginResult.WrongCredentials
          } else {
            ProxyLoginResult.Failed
          }
        } catch (_: SerializationException) {
          return@withContext ProxyLoginResult.Failed
        }
      if (setupStatus.needsSetup) return@withContext ProxyLoginResult.NotSetUp
      val loginOptions =
        try {
          http.discoveryBookOrbitApi(serverUrl, proxyAuth).loginOptions()
        } catch (_: IOException) {
          return@withContext ProxyLoginResult.Unreachable
        } catch (e: HttpException) {
          return@withContext if (e.code() == 401 || e.code() == 403) {
            ProxyLoginResult.WrongCredentials
          } else {
            ProxyLoginResult.Failed
          }
        } catch (_: SerializationException) {
          return@withContext ProxyLoginResult.Failed
        }
      ProxyLoginResult.Found(
        AudiobookshelfServer(
          url = serverUrl,
          version = identity.protocolVersion.toString(),
          passwordLogin = loginOptions.passwordLoginEnabled,
          kind = ServerKind.BookOrbit,
          instanceId = identity.instanceId,
          oidcProviders = loginOptions.enabledOidcProviders(),
          proxyAuth = proxyAuth,
        ),
      )
    }

  private suspend fun proxyChallenge(
    response: Response<*>,
    candidateUrl: HttpUrl,
    fallbackUrl: String,
    probePath: String,
    storedProxyAuth: ProxyAuth?,
  ): FindServerResult? {
    val authentikAuthorize = response.headers()[HEADER_AUTHENTIK_AUTHORIZE]?.toHttpUrlOrNull()
    val isBasicChallenge =
      response.code() == 401 &&
        response.headers().values("WWW-Authenticate").any {
          it.trimStart().startsWith("Basic", ignoreCase = true)
        }
    if (authentikAuthorize == null && !isBasicChallenge) return null

    val preOutpostUrl =
      generateSequence(response.raw()) { it.priorResponse }
        .map { it.request.url }
        .firstOrNull { "/outpost.goauthentik.io/" !in it.encodedPath } ?: response.raw().request.url
    if (candidateUrl.isHttps && !preOutpostUrl.isHttps && !isLocalHost(preOutpostUrl.host)) {
      return null
    }
    val serverUrl =
      preOutpostUrl.toString().let {
        if (it.endsWith("/$probePath")) it.removeSuffix(probePath) else fallbackUrl
      }

    if (storedProxyAuth != null) {
      when (val reused = findWithProxy(serverUrl, storedProxyAuth)) {
        is ProxyLoginResult.Found -> return FindServerResult.Found(reused.server)
        ProxyLoginResult.NotSetUp -> return FindServerResult.NotSetUp
        is ProxyLoginResult.TooOld -> return FindServerResult.TooOld(reused.version)
        ProxyLoginResult.WrongCredentials,
        ProxyLoginResult.Unreachable,
        ProxyLoginResult.NotFound,
        ProxyLoginResult.Failed -> Unit
      }
    }

    val knownUsername =
      storedProxyAuth?.username?.takeUnless { it == AUTHENTIK_TOKEN_USERNAME }.orEmpty()
    if (authentikAuthorize != null) {
      val basePrefix =
        authentikAuthorize.encodedPath.removeSuffix("/").removeSuffix("/application/o/authorize")
      val cleanAuthorize =
        authentikAuthorize
          .newBuilder()
          .encodedPath("$basePrefix/application/o/authorize/")
          .query(null)
          .fragment(null)
          .build()
          .toString()
      val tokenEndpoint =
        authentikAuthorize
          .newBuilder()
          .encodedPath("$basePrefix/application/o/token/")
          .query(null)
          .fragment(null)
          .build()
          .toString()
      val userSettingsUrl =
        authentikAuthorize
          .newBuilder()
          .encodedPath("$basePrefix/if/user/")
          .query(null)
          .encodedFragment("/settings")
          .build()
          .toString()
      return FindServerResult.ProxyAuthRequired(
        ProxyAuthChallenge(
          serverUrl = serverUrl,
          serverName = serverName(serverUrl),
          browserAuthAvailable = true,
          userSettingsUrl = userSettingsUrl,
          knownClientId = storedProxyAuth?.clientId.orEmpty(),
          knownUsername = knownUsername,
          token =
            AuthentikProxyDetails(
              authorizeEndpoint = cleanAuthorize,
              tokenEndpoint = tokenEndpoint,
              proxyClientId = authentikAuthorize.queryParameter("client_id"),
            ),
        ),
      )
    }

    return FindServerResult.ProxyAuthRequired(
      ProxyAuthChallenge(
        serverUrl = serverUrl,
        serverName = serverName(serverUrl),
        browserAuthAvailable = false,
        knownUsername = knownUsername,
      ),
    )
  }
}

private fun BookOrbitLoginOptions.enabledOidcProviders(): List<OidcProvider> =
  oidcProviders
    .filter { it.enabled }
    .map { provider ->
      OidcProvider(
        slug = provider.slug,
        name = provider.displayName.ifBlank { provider.slug },
        clientId = provider.clientId,
        scopes = provider.scopes.ifBlank { "openid profile email" },
      )
    }

private fun SSLException.isCertificateProblem(): Boolean {
  return this is SSLPeerUnverifiedException ||
    generateSequence<Throwable>(cause) { it.cause }.any { it is CertificateException }
}

internal fun String.isAtLeast(minimum: List<Int>): Boolean {
  val parts = removePrefix("v").split('.', '-').mapNotNull { it.toIntOrNull() }
  minimum.forEachIndexed { index, required ->
    val part = parts.getOrNull(index) ?: 0
    if (part != required) return part > required
  }
  return true
}
