package voice.features.audiobookshelf.login

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import voice.core.audiobookshelf.AudiobookshelfLibrary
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
import voice.core.common.DispatcherProvider
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.navigation.Origin

@OptIn(ExperimentalCoroutinesApi::class)
class AudiobookshelfLoginViewModelTest {

  private val scope = TestScope()
  private val dispatcher = StandardTestDispatcher(scope.testScheduler)
  private val navigator = mockk<Navigator>(relaxUnitFun = true)
  private val redirects = MutableSharedFlow<String>(extraBufferCapacity = 1)
  private val serverLogin = mockk<ServerLogin>()
  private val serverAccount = mockk<ServerAccount>(relaxUnitFun = true)
  private val pendingLogin =
    object : PendingLogin {
      override val serverName: String
        get() = "proxy.example.com"
    }

  @Test
  fun `proxy and OIDC login reach the libraries`() = scope.runTest {
    val provider =
      OidcProvider(
        slug = "authentik",
        name = "Authentik",
        clientId = "bookorbit-client",
        scopes = "openid profile email",
      )
    val challenge =
      ProxyAuthChallenge(
        serverUrl = "https://proxy.example.com/",
        serverName = "proxy.example.com",
        browserAuthAvailable = true,
      )
    val server = bookOrbitServer(passwordLogin = false, oidcProviders = listOf(provider))
    every { serverLogin.browserAuthRedirects } returns redirects
    coEvery { serverLogin.findServer("proxy.example.com") } returns
      FindServerResult.ProxyAuthRequired(challenge)
    coEvery { serverLogin.startProxyBrowserLogin(challenge, "voice-client") } returns
      BrowserLoginStartResult.OpenBrowser("https://authentik.example.com/application/o/authorize/")
    coEvery { serverLogin.completeProxyBrowserLogin(any()) } returns ProxyLoginResult.Found(server)
    coEvery { serverLogin.startOidcLogin(server, provider) } returns
      BrowserLoginStartResult.OpenBrowser(
        "https://authentik.example.com/application/o/authorize/?client_id=bookorbit-client",
      )
    coEvery { serverLogin.completeOidcLogin(any()) } returns LoginResult.Success(pendingLogin)
    coEvery { serverLogin.preview(pendingLogin) } returns
      LibrariesPreview(
        libraries = listOf(AudiobookshelfLibrary(id = "1", name = "Audiobooks", bookCount = 3)),
        covers = emptyList(),
      )
    coEvery { serverLogin.connect(pendingLogin, listOf("1")) } returns Unit
    val viewModel = viewModel()
    runCurrent()

    viewModel.onAddressChange("proxy.example.com")
    viewModel.onFindServer()
    advanceUntilIdle()

    val proxy = assertIs<AudiobookshelfLoginViewState.Proxy>(viewModel.state)
    assertEquals(ProxyLoginMode.Browser, proxy.mode)
    assertEquals("", proxy.clientId)

    viewModel.onProxyClientIdChange("voice-client")
    viewModel.onProxyBrowserLogin()
    advanceUntilIdle()

    assertEquals(false, assertIs<AudiobookshelfLoginViewState.Proxy>(viewModel.state).busy)
    verify {
      navigator.goTo(Destination.Website("https://authentik.example.com/application/o/authorize/"))
    }

    redirects.emit("bookorbit://oauth2-callback?code=code-1&state=state-1")
    advanceUntilIdle()

    val credentials = assertIs<AudiobookshelfLoginViewState.Credentials>(viewModel.state)
    assertEquals(false, credentials.passwordLogin)
    assertEquals(listOf(provider), credentials.oidcProviders)

    viewModel.onOidcLogin(provider)
    advanceUntilIdle()

    assertEquals(false, assertIs<AudiobookshelfLoginViewState.Credentials>(viewModel.state).busy)
    verify {
      navigator.goTo(
        Destination.Website(
          "https://authentik.example.com/application/o/authorize/?client_id=bookorbit-client",
        ),
      )
    }

    redirects.emit("bookorbit://oauth2-callback?code=oidc-code&state=oidc-state")
    advanceUntilIdle()

    val libraries = assertIs<AudiobookshelfLoginViewState.Libraries>(viewModel.state)
    assertEquals(3, libraries.bookCount)
    assertEquals(false, libraries.loading)

    viewModel.onConnect()
    advanceUntilIdle()

    coVerify { serverLogin.connect(pendingLogin, listOf("1")) }
    verify { navigator.setRoot(Destination.BookOverview) }
  }

  @Test
  fun `the proxy step toggles modes and goes back step by step`() = scope.runTest {
    val userSettingsUrl = "https://authentik.example.com/if/user/#/settings"
    val challenge =
      ProxyAuthChallenge(
        serverUrl = "https://proxy.example.com/",
        serverName = "proxy.example.com",
        browserAuthAvailable = true,
        userSettingsUrl = userSettingsUrl,
        knownClientId = "proxy-client",
        knownUsername = "kim",
      )
    val server = bookOrbitServer()
    every { serverLogin.browserAuthRedirects } returns redirects
    coEvery { serverLogin.findServer("proxy.example.com") } returns
      FindServerResult.ProxyAuthRequired(challenge)
    coEvery { serverLogin.loginToProxy(challenge, "kim", "app-password") } returns
      ProxyLoginResult.Found(server)
    coEvery { serverLogin.login(server, "kim", "pw") } returns LoginResult.Success(pendingLogin)
    coEvery { serverLogin.preview(pendingLogin) } returns
      LibrariesPreview(
        libraries = listOf(AudiobookshelfLibrary(id = "1", name = "Audiobooks", bookCount = 3)),
        covers = emptyList(),
      )
    val viewModel = viewModel()
    runCurrent()

    viewModel.onAddressChange("proxy.example.com")
    viewModel.onFindServer()
    advanceUntilIdle()

    val proxy = assertIs<AudiobookshelfLoginViewState.Proxy>(viewModel.state)
    assertEquals(ProxyLoginMode.Browser, proxy.mode)
    assertEquals("proxy-client", proxy.clientId)
    assertEquals("kim", proxy.username)

    viewModel.onProxyModeChange(ProxyLoginMode.Basic)
    assertEquals(
      ProxyLoginMode.Basic,
      assertIs<AudiobookshelfLoginViewState.Proxy>(viewModel.state).mode,
    )
    viewModel.onProxyModeChange(ProxyLoginMode.Browser)
    assertEquals(
      ProxyLoginMode.Browser,
      assertIs<AudiobookshelfLoginViewState.Proxy>(viewModel.state).mode,
    )

    viewModel.onOpenProxySettings()
    verify { navigator.goTo(Destination.Website(userSettingsUrl)) }

    viewModel.onProxyModeChange(ProxyLoginMode.Basic)
    viewModel.onProxyPasswordChange("app-password")
    viewModel.onProxyBasicLogin()
    advanceUntilIdle()

    val credentials = assertIs<AudiobookshelfLoginViewState.Credentials>(viewModel.state)
    assertEquals(true, credentials.passwordLogin)

    viewModel.onUsernameChange("kim")
    viewModel.onPasswordChange("pw")
    viewModel.onLogin()
    advanceUntilIdle()
    assertIs<AudiobookshelfLoginViewState.Libraries>(viewModel.state)

    viewModel.onBack()
    val backToCredentials = assertIs<AudiobookshelfLoginViewState.Credentials>(viewModel.state)
    assertEquals(true, backToCredentials.passwordLogin)

    viewModel.onBack()
    val backToProxy = assertIs<AudiobookshelfLoginViewState.Proxy>(viewModel.state)
    assertEquals(true, backToProxy.browserAuthAvailable)
    assertEquals(userSettingsUrl, backToProxy.userSettingsUrl)
    assertEquals("proxy-client", backToProxy.clientId)
    assertEquals("kim", backToProxy.username)

    viewModel.onBack()
    assertEquals(
      AudiobookshelfLoginViewState.Address(address = "proxy.example.com"),
      viewModel.state,
    )
  }

  private fun viewModel(): AudiobookshelfLoginViewModel =
    AudiobookshelfLoginViewModel(
      serverLogin = serverLogin,
      serverAccount = serverAccount,
      navigator = navigator,
      dispatcherProvider = DispatcherProvider(dispatcher, dispatcher, dispatcher),
      origin = Origin.Default,
      renew = false,
    )
}

private fun bookOrbitServer(
  passwordLogin: Boolean = true,
  oidcProviders: List<OidcProvider> = emptyList(),
): AudiobookshelfServer =
  AudiobookshelfServer(
    url = "https://proxy.example.com/",
    version = "1",
    passwordLogin = passwordLogin,
    kind = ServerKind.BookOrbit,
    instanceId = "inst-auth",
    oidcProviders = oidcProviders,
  )
