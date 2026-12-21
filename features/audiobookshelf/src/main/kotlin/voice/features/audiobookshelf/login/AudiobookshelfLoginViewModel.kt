package voice.features.audiobookshelf.login

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import voice.core.audiobookshelf.AudiobookshelfServer
import voice.core.audiobookshelf.BrowserLoginStartResult
import voice.core.audiobookshelf.FindServerResult
import voice.core.audiobookshelf.LoginResult
import voice.core.audiobookshelf.OidcProvider
import voice.core.audiobookshelf.PendingLogin
import voice.core.audiobookshelf.ProxyAuthChallenge
import voice.core.audiobookshelf.ProxyLoginResult
import voice.core.audiobookshelf.ServerAccount
import voice.core.audiobookshelf.ServerLogin
import voice.core.common.DispatcherProvider
import voice.core.common.MainScope
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.navigation.Origin

@AssistedInject
class AudiobookshelfLoginViewModel(
  private val serverLogin: ServerLogin,
  private val serverAccount: ServerAccount,
  private val navigator: Navigator,
  dispatcherProvider: DispatcherProvider,
  @Assisted private val origin: Origin,
  @Assisted private val renew: Boolean,
) {

  private val scope = MainScope(dispatcherProvider)

  private var server: AudiobookshelfServer? = null
  private var proxyChallenge: ProxyAuthChallenge? = null
  private var login: PendingLogin? = null
  private var knownUsername = ""

  // guard: the request of the step on screen. Going back cancels it, so its answer can't take over
  // another step.
  private var request: Job? = null

  internal var state: AudiobookshelfLoginViewState by
    mutableStateOf(AudiobookshelfLoginViewState.Address())
    private set

  init {
    scope.launch {
      serverLogin.browserAuthRedirects.collect { onBrowserRedirect(it) }
    }
    if (renew) {
      scope.launch {
        val connection = serverAccount.connection.first() ?: return@launch
        knownUsername = connection.username
        state = AudiobookshelfLoginViewState.Address(address = connection.serverName)
        onFindServer()
      }
    }
  }

  internal fun onAddressChange(address: String) {
    val current = state as? AudiobookshelfLoginViewState.Address ?: return
    state = current.copy(address = address, error = null)
  }

  internal fun onFindServer() {
    val current = state as? AudiobookshelfLoginViewState.Address ?: return
    if (current.busy || current.address.isBlank()) return
    state = current.copy(busy = true, error = null)
    request = scope.launch {
      when (val result = serverLogin.findServer(current.address)) {
        is FindServerResult.Found -> {
          proxyChallenge = null
          server = result.server
          state =
            AudiobookshelfLoginViewState.Credentials(
              serverName = current.address.trim().removeSuffix("/"),
              username = knownUsername,
              passwordLogin = result.server.passwordLogin,
              oidcProviders = result.server.oidcProviders,
            )
        }
        is FindServerResult.ProxyAuthRequired -> {
          proxyChallenge = result.challenge
          val mode =
            if (
              result.challenge.browserAuthAvailable &&
                (result.challenge.knownClientId.isNotEmpty() ||
                  result.challenge.knownUsername.isEmpty())
            ) {
              ProxyLoginMode.Browser
            } else {
              ProxyLoginMode.Basic
            }
          state =
            AudiobookshelfLoginViewState.Proxy(
              serverName = current.address.trim().removeSuffix("/"),
              browserAuthAvailable = result.challenge.browserAuthAvailable,
              userSettingsUrl = result.challenge.userSettingsUrl,
              mode = mode,
              clientId = result.challenge.knownClientId,
              username = result.challenge.knownUsername,
            )
        }
        FindServerResult.NotFound -> state = current.copy(error = AddressError.NotFound)
        FindServerResult.CertificateNotTrusted ->
          state = current.copy(error = AddressError.CertificateNotTrusted)
        FindServerResult.NotSetUp -> state = current.copy(error = AddressError.NotSetUp)
        is FindServerResult.TooOld ->
          state = current.copy(error = AddressError.TooOld(result.version))
      }
    }
  }

  internal fun onUsernameChange(username: String) {
    val current = state as? AudiobookshelfLoginViewState.Credentials ?: return
    state = current.copy(username = username, error = null)
  }

  internal fun onPasswordChange(password: String) {
    val current = state as? AudiobookshelfLoginViewState.Credentials ?: return
    state = current.copy(password = password, error = null)
  }

  internal fun onLogin() {
    val current = state as? AudiobookshelfLoginViewState.Credentials ?: return
    val server = server ?: return
    if (current.busy || current.username.isBlank()) return
    state = current.copy(busy = true, error = null)
    request = scope.launch {
      handleLoginResult(current, serverLogin.login(server, current.username, current.password))
    }
  }

  internal fun onOidcLogin(provider: OidcProvider) {
    val current = state as? AudiobookshelfLoginViewState.Credentials ?: return
    val server = server ?: return
    if (current.busy) return
    state = current.copy(busy = true, error = null)
    request = scope.launch {
      when (val result = serverLogin.startOidcLogin(server, provider)) {
        is BrowserLoginStartResult.OpenBrowser -> {
          state = current.copy(busy = false, error = null)
          navigator.goTo(Destination.Website(result.url))
        }
        BrowserLoginStartResult.Unreachable ->
          state = current.copy(busy = false, error = CredentialsError.Unreachable)
        BrowserLoginStartResult.Failed ->
          state = current.copy(busy = false, error = CredentialsError.Failed)
      }
    }
  }

  private suspend fun handleLoginResult(
    current: AudiobookshelfLoginViewState.Credentials,
    result: LoginResult,
  ) {
    when (result) {
      is LoginResult.Success -> {
        login = result.login
        if (renew) {
          if (serverLogin.renewLogin(result.login)) {
            navigator.goBack()
          } else {
            state = current.copy(busy = false, error = CredentialsError.OtherAccount)
          }
        } else {
          showLibraries(result.login, current.serverName)
        }
      }
      LoginResult.WrongCredentials ->
        state = current.copy(busy = false, error = CredentialsError.WrongCredentials)
      LoginResult.Unreachable ->
        state = current.copy(busy = false, error = CredentialsError.Unreachable)
      LoginResult.Failed -> state = current.copy(busy = false, error = CredentialsError.Failed)
    }
  }

  internal fun onProxyModeChange(mode: ProxyLoginMode) {
    val current = state as? AudiobookshelfLoginViewState.Proxy ?: return
    state = current.copy(mode = mode, error = null)
  }

  internal fun onProxyClientIdChange(clientId: String) {
    val current = state as? AudiobookshelfLoginViewState.Proxy ?: return
    state = current.copy(clientId = clientId, error = null)
  }

  internal fun onProxyUsernameChange(username: String) {
    val current = state as? AudiobookshelfLoginViewState.Proxy ?: return
    state = current.copy(username = username, error = null)
  }

  internal fun onProxyPasswordChange(password: String) {
    val current = state as? AudiobookshelfLoginViewState.Proxy ?: return
    state = current.copy(password = password, error = null)
  }

  internal fun onOpenProxySettings() {
    val current = state as? AudiobookshelfLoginViewState.Proxy ?: return
    val url = current.userSettingsUrl ?: return
    navigator.goTo(Destination.Website(url))
  }

  internal fun onProxyBrowserLogin() {
    val current = state as? AudiobookshelfLoginViewState.Proxy ?: return
    val challenge = proxyChallenge ?: return
    if (current.busy || current.clientId.isBlank()) return
    state = current.copy(busy = true, error = null)
    request = scope.launch {
      when (val result = serverLogin.startProxyBrowserLogin(challenge, current.clientId)) {
        is BrowserLoginStartResult.OpenBrowser -> {
          state = current.copy(busy = false, error = null)
          navigator.goTo(Destination.Website(result.url))
        }
        BrowserLoginStartResult.Unreachable ->
          state = current.copy(busy = false, error = ProxyError.Unreachable)
        BrowserLoginStartResult.Failed ->
          state = current.copy(busy = false, error = ProxyError.Failed)
      }
    }
  }

  internal fun onProxyBasicLogin() {
    val current = state as? AudiobookshelfLoginViewState.Proxy ?: return
    val challenge = proxyChallenge ?: return
    if (current.busy || current.username.isBlank()) return
    state = current.copy(busy = true, error = null)
    request = scope.launch {
      handleProxyLoginResult(
        current,
        serverLogin.loginToProxy(challenge, current.username, current.password),
      )
    }
  }

  private suspend fun handleProxyLoginResult(
    current: AudiobookshelfLoginViewState.Proxy,
    result: ProxyLoginResult,
  ) {
    when (result) {
      is ProxyLoginResult.Found -> {
        server = result.server
        state =
          AudiobookshelfLoginViewState.Credentials(
            serverName = current.serverName,
            username = knownUsername,
            passwordLogin = result.server.passwordLogin,
            oidcProviders = result.server.oidcProviders,
          )
      }
      ProxyLoginResult.WrongCredentials ->
        state = current.copy(busy = false, error = ProxyError.WrongCredentials)
      ProxyLoginResult.Unreachable ->
        state = current.copy(busy = false, error = ProxyError.Unreachable)
      ProxyLoginResult.Failed -> state = current.copy(busy = false, error = ProxyError.Failed)
      ProxyLoginResult.NotFound ->
        state =
          AudiobookshelfLoginViewState.Address(
            address = current.serverName,
            error = AddressError.NotFound,
          )
      ProxyLoginResult.NotSetUp ->
        state =
          AudiobookshelfLoginViewState.Address(
            address = current.serverName,
            error = AddressError.NotSetUp,
          )
      is ProxyLoginResult.TooOld ->
        state =
          AudiobookshelfLoginViewState.Address(
            address = current.serverName,
            error = AddressError.TooOld(result.version),
          )
    }
  }

  private suspend fun onBrowserRedirect(callbackUri: String) {
    when (val current = state) {
      is AudiobookshelfLoginViewState.Proxy -> {
        request?.cancel()
        state = current.copy(busy = true, error = null)
        scope.launch {
          handleProxyLoginResult(current, serverLogin.completeProxyBrowserLogin(callbackUri))
        }
      }
      is AudiobookshelfLoginViewState.Credentials -> {
        request?.cancel()
        state = current.copy(busy = true, error = null)
        scope.launch {
          handleLoginResult(current, serverLogin.completeOidcLogin(callbackUri))
        }
      }
      is AudiobookshelfLoginViewState.Address,
      is AudiobookshelfLoginViewState.Libraries -> Unit
    }
  }

  private suspend fun showLibraries(
    login: PendingLogin,
    serverName: String,
  ) {
    state = AudiobookshelfLoginViewState.Libraries(serverName = serverName, loading = true)
    val preview = serverLogin.preview(login)
    state =
      AudiobookshelfLoginViewState.Libraries(
        serverName = serverName,
        loading = false,
        failed = preview == null,
        libraries =
          preview?.libraries.orEmpty().map { library ->
            LibraryViewState(
              id = library.id,
              name = library.name,
              bookCount = library.bookCount,
              selected = true,
            )
          },
        covers = preview?.covers.orEmpty(),
      )
  }

  internal fun onRetryLibraries() {
    val current = state as? AudiobookshelfLoginViewState.Libraries ?: return
    val login = login ?: return
    request = scope.launch {
      showLibraries(login, current.serverName)
    }
  }

  internal fun onLibraryToggle(id: String) {
    val current = state as? AudiobookshelfLoginViewState.Libraries ?: return
    state =
      current.copy(
        libraries =
          current.libraries.map {
            if (it.id == id) it.copy(selected = !it.selected) else it
          },
      )
  }

  internal fun onConnect() {
    val current = state as? AudiobookshelfLoginViewState.Libraries ?: return
    val login = login ?: return
    if (current.busy) return
    state = current.copy(busy = true)
    scope.launch {
      serverLogin.connect(login, current.libraries.filter { it.selected }.map { it.id })
      when (origin) {
        Origin.Default -> navigator.setRoot(Destination.BookOverview)
        Origin.Onboarding -> navigator.goTo(Destination.OnboardingCompletion)
      }
    }
  }

  internal fun onBack() {
    request?.cancel()
    state =
      when (val current = state) {
        is AudiobookshelfLoginViewState.Address -> {
          navigator.goBack()
          return
        }
        is AudiobookshelfLoginViewState.Proxy ->
          AudiobookshelfLoginViewState.Address(address = current.serverName)
        is AudiobookshelfLoginViewState.Credentials -> {
          val challenge = proxyChallenge
          if (challenge != null) {
            AudiobookshelfLoginViewState.Proxy(
              serverName = current.serverName,
              browserAuthAvailable = challenge.browserAuthAvailable,
              userSettingsUrl = challenge.userSettingsUrl,
              clientId = challenge.knownClientId,
              username = challenge.knownUsername,
            )
          } else {
            AudiobookshelfLoginViewState.Address(address = current.serverName)
          }
        }
        is AudiobookshelfLoginViewState.Libraries ->
          AudiobookshelfLoginViewState.Credentials(
            serverName = current.serverName,
            username = knownUsername,
            passwordLogin = server?.passwordLogin ?: true,
            oidcProviders = server?.oidcProviders.orEmpty(),
          )
      }
  }

  @AssistedFactory
  interface Factory {
    fun create(
      origin: Origin,
      renew: Boolean,
    ): AudiobookshelfLoginViewModel
  }
}
