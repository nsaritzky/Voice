package voice.core.audiobookshelf.http

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import okhttp3.Authenticator
import okhttp3.Cookie
import okhttp3.Credentials
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.Route
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import retrofit2.create
import voice.core.audiobookshelf.ServerKind
import voice.core.audiobookshelf.account.Account
import voice.core.audiobookshelf.account.AccountStore
import voice.core.audiobookshelf.account.ProxyAuth
import voice.core.audiobookshelf.api.AudiobookshelfApi
import voice.core.audiobookshelf.api.BookOrbitApi
import voice.core.audiobookshelf.api.BookOrbitRefreshRequest
import voice.core.audiobookshelf.api.OAuthTokenResponse
import voice.core.audiobookshelf.audiobookshelfJson
import voice.core.audiobookshelf.login.jwtExpiryEpochMs
import voice.core.logging.api.Logger

internal const val HEADER_AUTHENTIK_AUTHORIZE = "X-Voice-Authentik-Authorize"
internal const val AUTHENTIK_TOKEN_USERNAME = "goauthentik.io/token"
private const val EXPIRY_SKEW_MS = 30_000L
private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

internal sealed interface OAuthExchangeResult {
  data class Success(val proxyAuth: ProxyAuth) : OAuthExchangeResult

  data object Rejected : OAuthExchangeResult

  data object Unreachable : OAuthExchangeResult

  data object Failed : OAuthExchangeResult
}

/**
 * Talks to the server of the signed in account. Requests to it carry the access token, and an
 * expired token is swapped for a fresh one on the fly, so neither the api calls nor the player have
 * to care.
 */
@SingleIn(AppScope::class)
@Inject
internal class AudiobookshelfHttp(
  private val accountStore: AccountStore,
  okHttpClient: OkHttpClient,
) {

  private val refreshLock = Any()
  private val proxyCookies = ConcurrentHashMap<String, List<Cookie>>()

  val client: OkHttpClient =
    okHttpClient
      .newBuilder()
      .connectTimeout(10, TimeUnit.SECONDS)
      .readTimeout(30, TimeUnit.SECONDS)
      .build()

  private val discoveryClient: OkHttpClient =
    client
      .newBuilder()
      .addNetworkInterceptor(StopAtAuthProxyRedirectInterceptor(stopAtOutpostStart = false))
      .build()

  val authenticatedClient: OkHttpClient =
    client
      .newBuilder()
      .addInterceptor(AccessTokenInterceptor())
      .addNetworkInterceptor(StopAtAuthProxyRedirectInterceptor(stopAtOutpostStart = true))
      .authenticator(TokenRefresher())
      .build()

  private val apis = ConcurrentHashMap<String, AudiobookshelfApi>()
  private val discoveryApis = ConcurrentHashMap<String, AudiobookshelfApi>()
  private val authenticatedApis = ConcurrentHashMap<String, AudiobookshelfApi>()
  private val bookOrbitApis = ConcurrentHashMap<String, BookOrbitApi>()
  private val discoveryBookOrbitApis = ConcurrentHashMap<String, BookOrbitApi>()
  private val authenticatedBookOrbitApis = ConcurrentHashMap<String, BookOrbitApi>()

  fun api(
    serverUrl: String,
    proxyAuth: ProxyAuth? = null,
  ): AudiobookshelfApi {
    if (proxyAuth != null) return retrofit(serverUrl, proxyClient(proxyAuth))
    return apis.getOrPut(serverUrl) { retrofit(serverUrl, client) }
  }

  fun discoveryApi(
    serverUrl: String,
    proxyAuth: ProxyAuth? = null,
  ): AudiobookshelfApi {
    if (proxyAuth != null) return retrofit(serverUrl, proxyClient(proxyAuth))
    return discoveryApis.getOrPut(serverUrl) { retrofit(serverUrl, discoveryClient) }
  }

  fun authenticatedApi(serverUrl: String): AudiobookshelfApi {
    return authenticatedApis.getOrPut(serverUrl) { retrofit(serverUrl, authenticatedClient) }
  }

  fun bookOrbitApi(
    serverUrl: String,
    proxyAuth: ProxyAuth? = null,
  ): BookOrbitApi {
    if (proxyAuth != null) return bookOrbitRetrofit(serverUrl, proxyClient(proxyAuth))
    return bookOrbitApis.getOrPut(serverUrl) { bookOrbitRetrofit(serverUrl, client) }
  }

  fun discoveryBookOrbitApi(
    serverUrl: String,
    proxyAuth: ProxyAuth? = null,
  ): BookOrbitApi {
    if (proxyAuth != null) return bookOrbitRetrofit(serverUrl, proxyClient(proxyAuth))
    return discoveryBookOrbitApis.getOrPut(serverUrl) {
      bookOrbitRetrofit(serverUrl, discoveryClient)
    }
  }

  fun authenticatedBookOrbitApi(serverUrl: String): BookOrbitApi {
    return authenticatedBookOrbitApis.getOrPut(serverUrl) {
      bookOrbitRetrofit(serverUrl, authenticatedClient)
    }
  }

  fun forAccount(account: Account): AudiobookshelfApi =
    retrofit(account.serverUrl, accountClient(account))

  fun bookOrbitForAccount(account: Account): BookOrbitApi =
    bookOrbitRetrofit(account.serverUrl, accountClient(account))

  fun clientForAccount(account: Account): OkHttpClient = accountClient(account)

  fun clearSessionCookies() {
    proxyCookies.clear()
  }

  suspend fun exchangeAuthentikCode(
    tokenEndpoint: String,
    clientId: String,
    code: String,
    redirectUri: String,
    codeVerifier: String,
    proxyClientId: String?,
  ): OAuthExchangeResult =
    withContext(Dispatchers.IO) {
      try {
        val codeBody =
          FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("client_id", clientId)
            .add("code", code)
            .add("redirect_uri", redirectUri)
            .add("code_verifier", codeVerifier)
            .build()
        val subjectOutcome = postOAuthForm(tokenEndpoint, codeBody)
        val subjectTokens =
          when (subjectOutcome) {
            is OAuthCallOutcome.Success -> subjectOutcome.tokens
            is OAuthCallOutcome.Rejected -> {
              Logger.w(
                "The token endpoint rejected the authorization code: HTTP ${subjectOutcome.status}",
              )
              return@withContext OAuthExchangeResult.Rejected
            }
            OAuthCallOutcome.Failed -> return@withContext OAuthExchangeResult.Failed
          }
        val subjectAccessToken =
          subjectTokens.accessToken?.takeIf { it.isNotBlank() }
            ?: return@withContext OAuthExchangeResult.Failed
        val resolvedToken =
          resolveProxyToken(
            tokenEndpoint = tokenEndpoint,
            clientId = clientId,
            proxyClientId = proxyClientId,
            subjectAccessToken = subjectAccessToken,
            subjectExpiresIn = subjectTokens.expiresIn,
          )
        val (proxyPassword, expiresAtMs) =
          when (resolvedToken) {
            is ProxyTokenResolution.Success -> resolvedToken.token to resolvedToken.expiresAtEpochMs
            is ProxyTokenResolution.Rejected -> {
              Logger.w(
                "The token endpoint rejected the proxy federation: HTTP ${resolvedToken.status}",
              )
              return@withContext OAuthExchangeResult.Rejected
            }
            ProxyTokenResolution.Failed -> return@withContext OAuthExchangeResult.Failed
          }
        OAuthExchangeResult.Success(
          ProxyAuth(
            username = AUTHENTIK_TOKEN_USERNAME,
            password = proxyPassword,
            expiresAtEpochMs = expiresAtMs,
            tokenEndpoint = tokenEndpoint,
            clientId = clientId,
            proxyClientId = proxyClientId,
            refreshToken = subjectTokens.refreshToken,
          ),
        )
      } catch (_: IOException) {
        OAuthExchangeResult.Unreachable
      }
    }

  private fun resolveProxyToken(
    tokenEndpoint: String,
    clientId: String,
    proxyClientId: String?,
    subjectAccessToken: String,
    subjectExpiresIn: Long?,
  ): ProxyTokenResolution {
    if (proxyClientId.isNullOrBlank() || proxyClientId == clientId) {
      val expiresAt =
        subjectExpiresIn?.let { System.currentTimeMillis() + it * 1000L }
          ?: jwtExpiryEpochMs(subjectAccessToken)
      return ProxyTokenResolution.Success(subjectAccessToken, expiresAt)
    }
    val federateBody =
      FormBody.Builder()
        .add("grant_type", "client_credentials")
        .add("client_id", proxyClientId)
        .add("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer")
        .add("client_assertion", subjectAccessToken)
        .add("scope", "openid profile email ak_proxy")
        .build()
    return when (val federated = postOAuthForm(tokenEndpoint, federateBody)) {
      is OAuthCallOutcome.Success -> {
        val token =
          federated.tokens.accessToken?.takeIf { it.isNotBlank() }
            ?: return ProxyTokenResolution.Failed
        val expiresAt =
          federated.tokens.expiresIn?.let { System.currentTimeMillis() + it * 1000L }
            ?: jwtExpiryEpochMs(token)
        ProxyTokenResolution.Success(token, expiresAt)
      }
      is OAuthCallOutcome.Rejected -> ProxyTokenResolution.Rejected(federated.status)
      OAuthCallOutcome.Failed -> ProxyTokenResolution.Failed
    }
  }

  private fun postOAuthForm(
    tokenEndpoint: String,
    body: FormBody,
  ): OAuthCallOutcome {
    val request = Request.Builder().url(tokenEndpoint).post(body).build()
    client.newCall(request).execute().use { response ->
      if (!response.isSuccessful) {
        return if (response.code in setOf(400, 401, 403)) {
          OAuthCallOutcome.Rejected(response.code)
        } else {
          OAuthCallOutcome.Failed
        }
      }
      val payload = response.body.string()
      val tokens =
        try {
          audiobookshelfJson.decodeFromString<OAuthTokenResponse>(payload)
        } catch (_: SerializationException) {
          return OAuthCallOutcome.Failed
        }
      return OAuthCallOutcome.Success(tokens)
    }
  }

  private fun proxyClient(proxyAuth: ProxyAuth): OkHttpClient =
    client
      .newBuilder()
      .addInterceptor { chain ->
        val response = chain.proceed(chain.request().withProxyBasicAuth(proxyAuth))
        captureOutpostCookies(response)
        response
      }
      .addNetworkInterceptor(StopAtAuthProxyRedirectInterceptor(stopAtOutpostStart = true))
      .build()

  private fun accountClient(account: Account): OkHttpClient =
    client
      .newBuilder()
      .addInterceptor { chain ->
        val response = chain.proceed(chain.request().withAccountAuth(account, proxyCookies))
        captureOutpostCookies(response)
        response
      }
      .addNetworkInterceptor(StopAtAuthProxyRedirectInterceptor(stopAtOutpostStart = true))
      .build()

  private fun captureOutpostCookies(response: Response) {
    val cookies =
      Cookie.parseAll(response.request.url, response.headers).filter {
        it.name.startsWith("authentik_proxy_") && it.expiresAt > System.currentTimeMillis()
      }
    if (cookies.isNotEmpty()) {
      proxyCookies[response.request.url.host] = cookies
    }
  }

  private fun retrofit(
    serverUrl: String,
    client: OkHttpClient,
  ): AudiobookshelfApi = retrofitBuilder(serverUrl, client).build().create()

  private fun bookOrbitRetrofit(
    serverUrl: String,
    client: OkHttpClient,
  ): BookOrbitApi = retrofitBuilder(serverUrl, client).build().create()

  private fun retrofitBuilder(
    serverUrl: String,
    client: OkHttpClient,
  ): Retrofit.Builder {
    return Retrofit.Builder()
      .baseUrl(serverUrl)
      .client(client)
      .addConverterFactory(audiobookshelfJson.asConverterFactory("application/json".toMediaType()))
  }

  private fun currentAccount(): Account? = runBlocking { accountStore.data.first() }

  private fun ensureFreshProxyAuth(account: Account): Account {
    val proxyAuth = account.proxyAuth ?: return account
    if (!proxyAuth.canRefresh() || !proxyAuth.isExpiringSoon()) return account
    synchronized(refreshLock) {
      val latest = currentAccount() ?: return account
      val latestProxy = latest.proxyAuth ?: return latest
      if (!latestProxy.canRefresh() || !latestProxy.isExpiringSoon()) return latest
      return when (val outcome = refreshProxyAuthSync(latest)) {
        is ProxyRefreshOutcome.Refreshed -> outcome.account
        ProxyRefreshOutcome.Rejected,
        ProxyRefreshOutcome.Failed -> latest
      }
    }
  }

  private fun refreshProxyAuthSync(account: Account): ProxyRefreshOutcome {
    val proxyAuth = account.proxyAuth ?: return ProxyRefreshOutcome.Failed
    val tokenEndpoint = proxyAuth.tokenEndpoint ?: return ProxyRefreshOutcome.Failed
    val clientId = proxyAuth.clientId ?: return ProxyRefreshOutcome.Failed
    val refreshToken = proxyAuth.refreshToken ?: return ProxyRefreshOutcome.Failed
    val refreshBody =
      FormBody.Builder()
        .add("grant_type", "refresh_token")
        .add("client_id", clientId)
        .add("refresh_token", refreshToken)
        .build()
    val subjectTokens =
      try {
        when (val outcome = postOAuthForm(tokenEndpoint, refreshBody)) {
          is OAuthCallOutcome.Success -> outcome.tokens
          is OAuthCallOutcome.Rejected -> return ProxyRefreshOutcome.Rejected
          OAuthCallOutcome.Failed -> return ProxyRefreshOutcome.Failed
        }
      } catch (e: IOException) {
        Logger.w(e, "Could not refresh the proxy token")
        return ProxyRefreshOutcome.Failed
      }
    val subjectAccessToken =
      subjectTokens.accessToken?.takeIf { it.isNotBlank() } ?: return ProxyRefreshOutcome.Failed
    val resolved =
      try {
        resolveProxyToken(
          tokenEndpoint = tokenEndpoint,
          clientId = clientId,
          proxyClientId = proxyAuth.proxyClientId,
          subjectAccessToken = subjectAccessToken,
          subjectExpiresIn = subjectTokens.expiresIn,
        )
      } catch (e: IOException) {
        Logger.w(e, "Could not federate the refreshed proxy token")
        return ProxyRefreshOutcome.Failed
      }
    val (newPassword, expiresAt) =
      when (resolved) {
        is ProxyTokenResolution.Success -> resolved.token to resolved.expiresAtEpochMs
        is ProxyTokenResolution.Rejected -> return ProxyRefreshOutcome.Rejected
        ProxyTokenResolution.Failed -> return ProxyRefreshOutcome.Failed
      }
    val updatedProxy =
      proxyAuth.copy(
        password = newPassword,
        expiresAtEpochMs = expiresAt,
        refreshToken = subjectTokens.refreshToken ?: refreshToken,
      )
    val updatedAccount = runBlocking {
      accountStore.updateData { current ->
        if (
          current?.kind == account.kind &&
            current.userId == account.userId &&
            current.proxyAuth?.refreshToken == refreshToken
        ) {
          current.copy(proxyAuth = updatedProxy, needsLogin = false)
        } else {
          current
        }
      }
    }
    return if (updatedAccount != null) {
      ProxyRefreshOutcome.Refreshed(updatedAccount)
    } else {
      ProxyRefreshOutcome.Failed
    }
  }

  private fun markNeedsLogin(account: Account) {
    Logger.w("The server declined the refresh token, signing in again is needed")
    runBlocking {
      accountStore.updateData { current ->
        if (
          current?.kind == account.kind &&
            current.userId == account.userId &&
            current.refreshToken == account.refreshToken
        ) {
          current.copy(needsLogin = true)
        } else {
          current
        }
      }
    }
  }

  private inner class AccessTokenInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
      val request = chain.request()
      val initial = currentAccount()
      if (initial == null || !request.url.toString().startsWith(initial.serverUrl)) {
        return chain.proceed(request)
      }
      val account = ensureFreshProxyAuth(initial)
      val response = chain.proceed(request.withAccountAuth(account, proxyCookies))
      captureOutpostCookies(response)
      return response
    }
  }

  private inner class TokenRefresher : Authenticator {

    override fun authenticate(
      route: Route?,
      response: Response,
    ): Request? {
      val request = response.request
      synchronized(refreshLock) {
        var account = currentAccount() ?: return null
        if (!request.url.toString().startsWith(account.serverUrl) || account.needsLogin) return null
        if (responseCount(response) >= 3) return null

        val used = request.tag(UsedAuthTokens::class.java)
        if (
          used != null &&
            (used.accessToken != account.accessToken ||
              used.proxyPassword != account.proxyAuth?.password)
        ) {
          return request.withAccountAuth(account, proxyCookies)
        }

        val proxyAuth = account.proxyAuth
        val proxyAlreadyRetried = request.tag(ProxyRefreshAttempted::class.java) != null
        if (proxyAuth != null && proxyAuth.canRefresh() && !proxyAlreadyRetried) {
          val shouldRefreshProxy =
            proxyAuth.isExpiringSoon() || !isTokenExpiringSoon(account.accessToken)
          if (shouldRefreshProxy) {
            when (val proxyOutcome = refreshProxyAuthSync(account)) {
              is ProxyRefreshOutcome.Refreshed -> {
                account = proxyOutcome.account
                if (!isTokenExpiringSoon(account.accessToken)) {
                  return request
                    .newBuilder()
                    .tag(ProxyRefreshAttempted::class.java, ProxyRefreshAttempted)
                    .build()
                    .withAccountAuth(account, proxyCookies)
                }
              }
              ProxyRefreshOutcome.Rejected -> {
                markNeedsLogin(account)
                return null
              }
              ProxyRefreshOutcome.Failed -> return null
            }
          }
        }

        val refreshed =
          try {
            when (account.kind) {
              ServerKind.Audiobookshelf -> {
                val refreshResponse =
                  api(account.serverUrl, account.proxyAuth).refresh(account.refreshToken).execute()
                val user = refreshResponse.body()?.user
                RefreshResult(
                  code = refreshResponse.code(),
                  successful = refreshResponse.isSuccessful,
                  accessToken = user?.accessToken,
                  refreshToken = user?.refreshToken,
                )
              }
              ServerKind.BookOrbit -> {
                val refreshResponse =
                  bookOrbitApi(account.serverUrl, account.proxyAuth)
                    .refresh(BookOrbitRefreshRequest(account.refreshToken))
                    .execute()
                val body = refreshResponse.body()
                RefreshResult(
                  code = refreshResponse.code(),
                  successful = refreshResponse.isSuccessful,
                  accessToken = body?.accessToken,
                  refreshToken = body?.refreshToken,
                )
              }
            }
          } catch (e: IOException) {
            Logger.w(e, "Could not refresh the access token")
            return null
          }
        val accessToken = refreshed.accessToken
        val refreshToken = refreshed.refreshToken
        if (!refreshed.successful || accessToken == null || refreshToken == null) {
          if (refreshed.code == 401 || refreshed.code == 403) {
            markNeedsLogin(account)
          }
          return null
        }
        val updated =
          runBlocking {
            accountStore.updateData { current ->
              if (
                current?.kind == account.kind &&
                  current.userId == account.userId &&
                  current.refreshToken == account.refreshToken
              ) {
                current.copy(
                  accessToken = accessToken,
                  refreshToken = refreshToken,
                  needsLogin = false,
                )
              } else {
                current
              }
            }
          } ?: return null
        return request.withAccountAuth(updated, proxyCookies)
      }
    }
  }
}

private class StopAtAuthProxyRedirectInterceptor(
  private val stopAtOutpostStart: Boolean,
) : Interceptor {

  override fun intercept(chain: Interceptor.Chain): Response {
    val response = chain.proceed(chain.request())
    if (response.code !in REDIRECT_CODES) return response
    val location = response.header("Location") ?: return response
    val target = response.request.url.resolve(location) ?: return response
    val isAuthentikAuthorize = target.isAuthentikAuthorizeUrl()
    val isOutpostStart = "/outpost.goauthentik.io/start" in target.encodedPath
    if (!isAuthentikAuthorize && !(stopAtOutpostStart && isOutpostStart)) {
      return response
    }
    response.body.close()
    val builder =
      response
        .newBuilder()
        .code(401)
        .message("Proxy authentication required")
        .removeHeader("Location")
        .body(ByteArray(0).toResponseBody(null))
    return if (isAuthentikAuthorize) {
      builder.header(HEADER_AUTHENTIK_AUTHORIZE, target.toString()).build()
    } else {
      builder.build()
    }
  }
}

internal fun HttpUrl.isAuthentikAuthorizeUrl(): Boolean {
  return (encodedPath.endsWith("/application/o/authorize/") ||
    encodedPath.endsWith("/application/o/authorize")) && queryParameter("client_id") != null
}

private sealed interface OAuthCallOutcome {
  data class Success(val tokens: OAuthTokenResponse) : OAuthCallOutcome

  data class Rejected(val status: Int) : OAuthCallOutcome

  data object Failed : OAuthCallOutcome
}

private sealed interface ProxyTokenResolution {
  data class Success(
    val token: String,
    val expiresAtEpochMs: Long?,
  ) : ProxyTokenResolution

  data class Rejected(val status: Int) : ProxyTokenResolution

  data object Failed : ProxyTokenResolution
}

private sealed interface ProxyRefreshOutcome {
  data class Refreshed(val account: Account) : ProxyRefreshOutcome

  data object Rejected : ProxyRefreshOutcome

  data object Failed : ProxyRefreshOutcome
}

private data class RefreshResult(
  val code: Int,
  val successful: Boolean,
  val accessToken: String?,
  val refreshToken: String?,
)

private data class UsedAuthTokens(
  val accessToken: String,
  val proxyPassword: String?,
)

private data object ProxyRefreshAttempted

private fun ProxyAuth.canRefresh(): Boolean =
  !tokenEndpoint.isNullOrBlank() &&
    !clientId.isNullOrBlank() &&
    !refreshToken.isNullOrBlank() &&
    tokenEndpoint.toHttpUrlOrNull() != null

private fun ProxyAuth.isExpiringSoon(): Boolean {
  val expiresAt = expiresAtEpochMs ?: jwtExpiryEpochMs(password) ?: return false
  return System.currentTimeMillis() >= expiresAt - EXPIRY_SKEW_MS
}

private fun isTokenExpiringSoon(token: String): Boolean {
  val expiresAt = jwtExpiryEpochMs(token) ?: return true
  return System.currentTimeMillis() >= expiresAt - EXPIRY_SKEW_MS
}

private fun responseCount(response: Response): Int =
  generateSequence(response) { it.priorResponse }.count()

private fun Request.withProxyBasicAuth(proxyAuth: ProxyAuth): Request {
  return newBuilder()
    .header(
      "Authorization",
      Credentials.basic(proxyAuth.username, proxyAuth.password, Charsets.UTF_8),
    )
    .build()
}

private fun Request.withAccountAuth(
  account: Account,
  proxyCookies: Map<String, List<Cookie>>,
): Request {
  val builder =
    newBuilder()
      .tag(
        UsedAuthTokens::class.java,
        UsedAuthTokens(account.accessToken, account.proxyAuth?.password),
      )
  val proxyAuth = account.proxyAuth
  if (proxyAuth == null) {
    return builder.header("Authorization", "Bearer ${account.accessToken}").build()
  }
  val outpostCookies =
    proxyCookies[url.host]
      .orEmpty()
      .filter { it.expiresAt > System.currentTimeMillis() && it.matches(url) }
      .map { "${it.name}=${it.value}" }
  return when (account.kind) {
    ServerKind.BookOrbit -> {
      val existingCookies =
        header("Cookie")
          ?.split(';')
          ?.map { it.trim() }
          ?.filter {
            it.isNotEmpty() &&
              !it.startsWith("access_token=") &&
              !it.startsWith("refresh_token=") &&
              !it.startsWith("authentik_proxy_")
          }
          .orEmpty()
      val mergedCookies =
        (existingCookies + outpostCookies + "access_token=${account.accessToken}").joinToString(
          "; ",
        )
      builder
        .header(
          "Authorization",
          Credentials.basic(proxyAuth.username, proxyAuth.password, Charsets.UTF_8),
        )
        .header("Cookie", mergedCookies)
        .build()
    }
    ServerKind.Audiobookshelf -> {
      if (outpostCookies.isNotEmpty()) {
        builder
          .header("Authorization", "Bearer ${account.accessToken}")
          .header("Cookie", outpostCookies.joinToString("; "))
          .build()
      } else {
        builder.header("Authorization", "Bearer ${account.accessToken}").build()
      }
    }
  }
}
