package voice.core.audiobookshelf.login

import android.os.Build
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.SerializationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import retrofit2.HttpException
import voice.core.analytics.api.Analytics
import voice.core.audiobookshelf.AudiobookshelfServer
import voice.core.audiobookshelf.BrowserLoginStartResult
import voice.core.audiobookshelf.FindServerResult
import voice.core.audiobookshelf.LibrariesPreview
import voice.core.audiobookshelf.LoginResult
import voice.core.audiobookshelf.OidcProvider
import voice.core.audiobookshelf.PendingLogin
import voice.core.audiobookshelf.ProxyAuthChallenge
import voice.core.audiobookshelf.ProxyLoginResult
import voice.core.audiobookshelf.ServerAccount
import voice.core.audiobookshelf.ServerKind
import voice.core.audiobookshelf.ServerLogin
import voice.core.audiobookshelf.account.Account
import voice.core.audiobookshelf.account.AccountStore
import voice.core.audiobookshelf.account.ProxyAuth
import voice.core.audiobookshelf.api.BookOrbitLoginRequest
import voice.core.audiobookshelf.api.BookOrbitOidcCallbackRequest
import voice.core.audiobookshelf.api.LoginRequest
import voice.core.audiobookshelf.http.AUTHENTIK_TOKEN_USERNAME
import voice.core.audiobookshelf.http.AudiobookshelfHttp
import voice.core.audiobookshelf.http.OAuthExchangeResult
import voice.core.audiobookshelf.sync.AudiobookshelfSync
import voice.core.logging.api.Logger

@ContributesBinding(AppScope::class)
@Inject
class AudiobookshelfLogin
internal constructor(
  private val serverFinder: ServerFinder,
  private val previews: LibrariesPreviews,
  private val serverAccount: ServerAccount,
  private val accountStore: AccountStore,
  private val http: AudiobookshelfHttp,
  private val sync: AudiobookshelfSync,
  private val analytics: Analytics,
  private val browserAuthCallbacks: BrowserAuthCallbacks,
) : ServerLogin {

  private var lastProxyChallenge: ProxyAuthChallenge? = null
  private var pendingProxyBrowserAuth: PendingProxyBrowserAuth? = null
  private var pendingOidcAuth: PendingOidcAuth? = null

  override val browserAuthRedirects: Flow<String>
    get() = browserAuthCallbacks.redirects

  override suspend fun findServer(address: String): FindServerResult {
    val storedProxyAuth = accountStore.data.first()?.proxyAuth
    return serverFinder.find(address, storedProxyAuth).also { result ->
      lastProxyChallenge = (result as? FindServerResult.ProxyAuthRequired)?.challenge
      analytics.event(
        "audiobookshelf_find_server",
        mapOf(
          "result" to
            when (result) {
              is FindServerResult.Found -> "found"
              is FindServerResult.ProxyAuthRequired -> "proxy_auth"
              FindServerResult.NotFound -> "not_found"
              FindServerResult.CertificateNotTrusted -> "certificate"
              FindServerResult.NotSetUp -> "not_set_up"
              is FindServerResult.TooOld -> "too_old"
            },
        ),
      )
    }
  }

  override suspend fun startProxyBrowserLogin(
    challenge: ProxyAuthChallenge,
    clientId: String,
  ): BrowserLoginStartResult {
    val trimmedClientId = clientId.trim()
    if (trimmedClientId.isBlank()) return BrowserLoginStartResult.Failed
    val details = challenge.token as? AuthentikProxyDetails ?: return BrowserLoginStartResult.Failed
    val authorizeEndpoint =
      details.authorizeEndpoint.toHttpUrlOrNull() ?: return BrowserLoginStartResult.Failed
    browserAuthCallbacks.clear()
    val pkce = generatePkce()
    val state = generateRandomToken(16)
    lastProxyChallenge = challenge
    pendingProxyBrowserAuth =
      PendingProxyBrowserAuth(
        challenge = challenge,
        details = details,
        clientId = trimmedClientId,
        state = state,
        codeVerifier = pkce.codeVerifier,
      )
    val url =
      authorizeEndpoint
        .newBuilder()
        .addQueryParameter("response_type", "code")
        .addQueryParameter("client_id", trimmedClientId)
        .addQueryParameter("redirect_uri", OAUTH_REDIRECT_URI)
        .addQueryParameter("scope", "openid profile email offline_access")
        .addQueryParameter("code_challenge", pkce.codeChallenge)
        .addQueryParameter("code_challenge_method", "S256")
        .addQueryParameter("state", state)
        .build()
        .toString()
    return BrowserLoginStartResult.OpenBrowser(url)
  }

  override suspend fun completeProxyBrowserLogin(callbackUri: String): ProxyLoginResult {
    browserAuthCallbacks.clear()
    val params = parseRedirectCallback(callbackUri) ?: return ProxyLoginResult.Failed
    if (params["error"] != null) {
      pendingProxyBrowserAuth = null
      Logger.w("The browser sign in returned an error")
      return ProxyLoginResult.Failed
    }
    val activeChallenge = pendingProxyBrowserAuth?.challenge ?: lastProxyChallenge
    val rawToken = params["token"]
    if (!rawToken.isNullOrBlank() && activeChallenge != null) {
      pendingProxyBrowserAuth = null
      return findWithProxyAfterBrowserLogin(
        activeChallenge.serverUrl,
        ProxyAuth(
          username = AUTHENTIK_TOKEN_USERNAME,
          password = rawToken,
          expiresAtEpochMs = jwtExpiryEpochMs(rawToken),
        ),
      )
    }
    val username = params["username"]
    val password = params["password"]
    if (!username.isNullOrBlank() && password != null && activeChallenge != null) {
      pendingProxyBrowserAuth = null
      return findWithProxyAfterBrowserLogin(
        activeChallenge.serverUrl,
        ProxyAuth(username = username.trim(), password = password),
      )
    }
    val code = params["code"]?.takeIf { it.isNotBlank() }
    val state = params["state"]?.takeIf { it.isNotBlank() }
    val pending = pendingProxyBrowserAuth
    if (pending == null || code == null || state != pending.state) return ProxyLoginResult.Failed
    pendingProxyBrowserAuth = null
    val exchange =
      http.exchangeAuthentikCode(
        tokenEndpoint = pending.details.tokenEndpoint,
        clientId = pending.clientId,
        code = code,
        redirectUri = OAUTH_REDIRECT_URI,
        codeVerifier = pending.codeVerifier,
        proxyClientId = pending.details.proxyClientId,
      )
    return when (exchange) {
      is OAuthExchangeResult.Success ->
        findWithProxyAfterBrowserLogin(pending.challenge.serverUrl, exchange.proxyAuth)
      OAuthExchangeResult.Rejected -> ProxyLoginResult.Failed
      OAuthExchangeResult.Unreachable -> ProxyLoginResult.Unreachable
      OAuthExchangeResult.Failed -> ProxyLoginResult.Failed
    }
  }

  private suspend fun findWithProxyAfterBrowserLogin(
    serverUrl: String,
    proxyAuth: ProxyAuth,
  ): ProxyLoginResult {
    val result = serverFinder.findWithProxy(serverUrl, proxyAuth)
    if (result != ProxyLoginResult.WrongCredentials) return result
    Logger.w("The proxy declined access after the browser sign in")
    return ProxyLoginResult.Failed
  }

  override suspend fun loginToProxy(
    challenge: ProxyAuthChallenge,
    username: String,
    password: String,
  ): ProxyLoginResult {
    val trimmedUsername = username.trim()
    if (trimmedUsername.isBlank()) return ProxyLoginResult.WrongCredentials
    return serverFinder.findWithProxy(
      challenge.serverUrl,
      ProxyAuth(username = trimmedUsername, password = password),
    )
  }

  override suspend fun login(
    server: AudiobookshelfServer,
    username: String,
    password: String,
  ): LoginResult {
    return signIn(server, username, password).also { result ->
      analytics.event(
        "audiobookshelf_login",
        mapOf(
          "result" to
            when (result) {
              is LoginResult.Success -> "success"
              LoginResult.WrongCredentials -> "wrong_credentials"
              LoginResult.Unreachable -> "unreachable"
              LoginResult.Failed -> "failed"
            },
        ),
      )
    }
  }

  override suspend fun startOidcLogin(
    server: AudiobookshelfServer,
    provider: OidcProvider,
  ): BrowserLoginStartResult {
    if (server.kind != ServerKind.BookOrbit) return BrowserLoginStartResult.Failed
    browserAuthCallbacks.clear()
    val proxyAuth = server.proxyAuth as? ProxyAuth
    val pkce = generatePkce()
    val nonce = generateRandomToken(16)
    val stateResponse =
      try {
        http.bookOrbitApi(server.url, proxyAuth).oidcState(provider.slug)
      } catch (e: IOException) {
        Logger.w(e, "Could not start the OIDC login")
        return BrowserLoginStartResult.Unreachable
      } catch (e: HttpException) {
        Logger.w(e, "Could not start the OIDC login: HTTP ${e.code()}")
        return BrowserLoginStartResult.Failed
      } catch (e: SerializationException) {
        Logger.w(e, "Could not start the OIDC login")
        return BrowserLoginStartResult.Failed
      }
    val authorizeEndpoint =
      stateResponse.authorizationEndpoint.toHttpUrlOrNull() ?: return BrowserLoginStartResult.Failed
    pendingOidcAuth =
      PendingOidcAuth(
        server = server,
        state = stateResponse.state,
        codeVerifier = pkce.codeVerifier,
        nonce = nonce,
      )
    val url =
      authorizeEndpoint
        .newBuilder()
        .addQueryParameter("response_type", "code")
        .addQueryParameter("client_id", provider.clientId)
        .addQueryParameter("redirect_uri", OAUTH_REDIRECT_URI)
        .addQueryParameter("scope", provider.scopes.ifBlank { "openid profile email" })
        .addQueryParameter("code_challenge", pkce.codeChallenge)
        .addQueryParameter("code_challenge_method", "S256")
        .addQueryParameter("state", stateResponse.state)
        .addQueryParameter("nonce", nonce)
        .build()
        .toString()
    return BrowserLoginStartResult.OpenBrowser(url)
  }

  override suspend fun completeOidcLogin(callbackUri: String): LoginResult {
    browserAuthCallbacks.clear()
    val params = parseRedirectCallback(callbackUri) ?: return LoginResult.Failed
    if (params["error"] != null) {
      pendingOidcAuth = null
      analytics.event("audiobookshelf_login", mapOf("result" to "wrong_credentials"))
      return LoginResult.WrongCredentials
    }
    val code = params["code"]?.takeIf { it.isNotBlank() }
    val state = params["state"]
    val pending = pendingOidcAuth
    if (pending == null || code == null || state != pending.state) return LoginResult.Failed
    pendingOidcAuth = null
    val proxyAuth = pending.server.proxyAuth as? ProxyAuth
    val response =
      try {
        http
          .bookOrbitApi(pending.server.url, proxyAuth)
          .oidcCallback(
            BookOrbitOidcCallbackRequest(
              code = code,
              codeVerifier = pending.codeVerifier,
              redirectUri = OAUTH_REDIRECT_URI,
              nonce = pending.nonce,
              state = pending.state,
              clientKind = "native",
              deviceLabel = deviceLabel(),
            ),
          )
      } catch (e: HttpException) {
        if (e.code() == 401 || e.code() == 403) {
          analytics.event("audiobookshelf_login", mapOf("result" to "wrong_credentials"))
          return LoginResult.WrongCredentials
        }
        analytics.event("audiobookshelf_login", mapOf("result" to "failed"))
        return LoginResult.Failed
      } catch (_: IOException) {
        analytics.event("audiobookshelf_login", mapOf("result" to "unreachable"))
        return LoginResult.Unreachable
      } catch (e: SerializationException) {
        Logger.w(e, "Could not finish the OIDC login")
        analytics.event("audiobookshelf_login", mapOf("result" to "failed"))
        return LoginResult.Failed
      }
    val accessToken = response.accessToken
    val refreshToken = response.refreshToken
    val user = response.user
    if (response.mode != "login" || accessToken == null || refreshToken == null || user == null) {
      analytics.event("audiobookshelf_login", mapOf("result" to "failed"))
      return LoginResult.Failed
    }
    analytics.event("audiobookshelf_login", mapOf("result" to "success"))
    return LoginResult.Success(
      AccountLogin(
        Account(
          kind = ServerKind.BookOrbit,
          instanceId = pending.server.instanceId,
          serverUrl = pending.server.url,
          userId = "${pending.server.instanceKey}:${user.id}",
          username = user.username,
          accessToken = accessToken,
          refreshToken = refreshToken,
          libraryIds = emptyList(),
          serverVersion = pending.server.version,
          proxyAuth = proxyAuth,
        ),
      ),
    )
  }

  private suspend fun signIn(
    server: AudiobookshelfServer,
    username: String,
    password: String,
  ): LoginResult {
    val proxyAuth = server.proxyAuth as? ProxyAuth
    return try {
      when (server.kind) {
        ServerKind.Audiobookshelf -> {
          val user =
            http
              .api(server.url, proxyAuth)
              .login(LoginRequest(username = username.trim(), password = password))
              .user
          val accessToken = user.accessToken
          val refreshToken = user.refreshToken
          if (accessToken == null || refreshToken == null) return LoginResult.Failed
          LoginResult.Success(
            AccountLogin(
              Account(
                serverUrl = server.url,
                userId = user.id,
                username = user.username,
                accessToken = accessToken,
                refreshToken = refreshToken,
                libraryIds = emptyList(),
                serverVersion = server.version,
                kind = ServerKind.Audiobookshelf,
                proxyAuth = proxyAuth,
              ),
            ),
          )
        }
        ServerKind.BookOrbit -> {
          val response =
            http
              .bookOrbitApi(server.url, proxyAuth)
              .login(
                BookOrbitLoginRequest(
                  username = username.trim(),
                  password = password,
                  clientKind = "native",
                  deviceLabel = deviceLabel(),
                ),
              )
          val accessToken = response.accessToken
          val refreshToken = response.refreshToken
          if (accessToken == null || refreshToken == null) return LoginResult.Failed
          val user = response.user
          LoginResult.Success(
            AccountLogin(
              Account(
                kind = ServerKind.BookOrbit,
                instanceId = server.instanceId,
                serverUrl = server.url,
                userId = "${server.instanceKey}:${user.id}",
                username = user.username,
                accessToken = accessToken,
                refreshToken = refreshToken,
                libraryIds = emptyList(),
                serverVersion = server.version,
                proxyAuth = proxyAuth,
              ),
            ),
          )
        }
      }
    } catch (e: HttpException) {
      if (e.code() == 401 || e.code() == 403) LoginResult.WrongCredentials else LoginResult.Failed
    } catch (_: IOException) {
      LoginResult.Unreachable
    } catch (e: SerializationException) {
      // guard: something in front of the server, like a proxy with its own login page, answered
      // instead
      Logger.w(e, "Could not log in")
      LoginResult.Failed
    }
  }

  override suspend fun preview(login: PendingLogin): LibrariesPreview? =
    previews.load(login.account, stored = false)

  override suspend fun connect(
    login: PendingLogin,
    libraryIds: List<String>,
  ) {
    analytics.event("audiobookshelf_connected", mapOf("libraries" to libraryIds.size.toString()))
    val current = accountStore.data.first()
    if (
      current != null &&
        (current.kind != login.account.kind || current.userId != login.account.userId)
    ) {
      serverAccount.signOut()
    }
    accountStore.updateData { login.account.copy(libraryIds = libraryIds) }
    sync.sync(force = true)
  }

  override suspend fun renewLogin(login: PendingLogin): Boolean {
    val current = accountStore.data.first()
    if (
      current != null &&
        (current.kind != login.account.kind || current.userId != login.account.userId)
    ) {
      return false
    }
    accountStore.updateData { stored ->
      login.account.copy(
        libraryIds = stored?.libraryIds.orEmpty(),
        libraryNames = stored?.libraryNames.orEmpty(),
      )
    }
    sync.sync(force = true)
    return true
  }
}

private data class PendingProxyBrowserAuth(
  val challenge: ProxyAuthChallenge,
  val details: AuthentikProxyDetails,
  val clientId: String,
  val state: String,
  val codeVerifier: String,
)

private data class PendingOidcAuth(
  val server: AudiobookshelfServer,
  val state: String,
  val codeVerifier: String,
  val nonce: String,
)

private val AudiobookshelfServer.instanceKey: String
  get() = instanceId?.takeIf { it.isNotBlank() && '/' !in it } ?: serverName(url).replace('/', '_')

private fun deviceLabel(): String =
  Build.MODEL?.takeIf { it.isNotBlank() }?.let { "Voice ($it)" }?.take(100) ?: "Voice"

internal class AccountLogin(val account: Account) : PendingLogin {
  override val serverName: String
    get() = serverName(account.serverUrl)
}

private val PendingLogin.account: Account
  get() = (this as AccountLogin).account
