package voice.core.audiobookshelf

import java.io.File
import kotlinx.coroutines.flow.Flow

interface ServerLogin {

  val browserAuthRedirects: Flow<String>

  suspend fun findServer(address: String): FindServerResult

  suspend fun startProxyBrowserLogin(
    challenge: ProxyAuthChallenge,
    clientId: String,
  ): BrowserLoginStartResult

  suspend fun completeProxyBrowserLogin(callbackUri: String): ProxyLoginResult

  suspend fun loginToProxy(
    challenge: ProxyAuthChallenge,
    username: String,
    password: String,
  ): ProxyLoginResult

  suspend fun login(
    server: AudiobookshelfServer,
    username: String,
    password: String,
  ): LoginResult

  suspend fun startOidcLogin(
    server: AudiobookshelfServer,
    provider: OidcProvider,
  ): BrowserLoginStartResult

  suspend fun completeOidcLogin(callbackUri: String): LoginResult

  suspend fun preview(login: PendingLogin): LibrariesPreview?

  /**
   * Stores the login, which brings the books of [libraryIds] into the library. Another account that
   * is connected is signed out first, as it would hand its books, downloads and positions to this
   * one.
   */
  suspend fun connect(
    login: PendingLogin,
    libraryIds: List<String>,
  )

  /**
   * Signs in again after the server declined the stored login. Returns false for another account,
   * which would take over the books, downloads and positions of this one.
   */
  suspend fun renewLogin(login: PendingLogin): Boolean
}

data class OidcProvider(
  val slug: String,
  val name: String,
  val clientId: String,
  val scopes: String,
)

interface ProxyChallengeToken

interface ProxyServerAuth

data class ProxyAuthChallenge(
  val serverUrl: String,
  val serverName: String,
  val browserAuthAvailable: Boolean,
  val userSettingsUrl: String? = null,
  val knownClientId: String = "",
  val knownUsername: String = "",
  val token: ProxyChallengeToken? = null,
)

data class AudiobookshelfServer(
  val url: String,
  val version: String,
  val passwordLogin: Boolean,
  val kind: ServerKind = ServerKind.Audiobookshelf,
  val instanceId: String? = null,
  val oidcProviders: List<OidcProvider> = emptyList(),
  val proxyAuth: ProxyServerAuth? = null,
)

sealed interface FindServerResult {
  data class Found(val server: AudiobookshelfServer) : FindServerResult

  data class ProxyAuthRequired(val challenge: ProxyAuthChallenge) : FindServerResult

  data object NotFound : FindServerResult

  data object CertificateNotTrusted : FindServerResult

  data object NotSetUp : FindServerResult

  data class TooOld(val version: String) : FindServerResult
}

sealed interface BrowserLoginStartResult {
  data class OpenBrowser(val url: String) : BrowserLoginStartResult

  data object Unreachable : BrowserLoginStartResult

  data object Failed : BrowserLoginStartResult
}

sealed interface ProxyLoginResult {
  data class Found(val server: AudiobookshelfServer) : ProxyLoginResult

  data object WrongCredentials : ProxyLoginResult

  data object Unreachable : ProxyLoginResult

  data object NotFound : ProxyLoginResult

  data object NotSetUp : ProxyLoginResult

  data class TooOld(val version: String) : ProxyLoginResult

  data object Failed : ProxyLoginResult
}

/** A successful login that isn't stored yet, so the listener can still pick the libraries. */
interface PendingLogin {
  val serverName: String
}

sealed interface LoginResult {
  data class Success(val login: PendingLogin) : LoginResult

  data object WrongCredentials : LoginResult

  data object Unreachable : LoginResult

  data object Failed : LoginResult
}

data class AudiobookshelfLibrary(
  val id: String,
  val name: String,
  val bookCount: Int,
)

data class LibrariesPreview(
  val libraries: List<AudiobookshelfLibrary>,
  val covers: List<File>,
)
