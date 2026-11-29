package voice.core.audiobookshelf.login

import io.mockk.coVerify
import io.mockk.mockk
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Credentials
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import voice.core.audiobookshelf.BookOrbitIds
import voice.core.audiobookshelf.BrowserLoginStartResult
import voice.core.audiobookshelf.FindServerResult
import voice.core.audiobookshelf.LoginResult
import voice.core.audiobookshelf.MemoryDataStore
import voice.core.audiobookshelf.ProxyLoginResult
import voice.core.audiobookshelf.ServerAccount
import voice.core.audiobookshelf.ServerKind
import voice.core.audiobookshelf.account.Account
import voice.core.audiobookshelf.account.AccountStore
import voice.core.audiobookshelf.account.ProxyAuth
import voice.core.audiobookshelf.account.SyncedProgress
import voice.core.audiobookshelf.audiobookshelfJson
import voice.core.audiobookshelf.bookOrbitRef
import voice.core.audiobookshelf.bookOrbitTrackRef
import voice.core.audiobookshelf.http.AUTHENTIK_TOKEN_USERNAME
import voice.core.audiobookshelf.http.AudiobookshelfHttp
import voice.core.data.BookId
import voice.core.data.isRemote

class BookOrbitLoginTest {

  private val server = MockWebServer()

  @Before
  fun setUp() {
    server.start()
  }

  @After
  fun tearDown() {
    server.close()
  }

  @Test
  fun `a BookOrbit server is auto-detected and signed in to`() = runTest {
    server.enqueue(MockResponse(code = 404))
    server.enqueue(
      MockResponse(
        code = 200,
        body = """{"product":"bookorbit","protocolVersion":1,"instanceId":"inst-1"}""",
      ),
    )
    server.enqueue(
      MockResponse(code = 200, body = """{"needsSetup":false,"allowRegistration":false}"""),
    )
    server.enqueue(MockResponse(code = 200, body = """{"passwordLoginEnabled":true}"""))
    server.enqueue(
      MockResponse(
        code = 200,
        body =
          """{"accessToken":"bo-access","refreshToken":"bo-refresh","user":{"id":7,"username":"paul"}}""",
      ),
    )
    val accountStore = MemoryDataStore<Account?>(null)
    val serverLogin = serverLogin(accountStore)

    val found = assertIs<FindServerResult.Found>(serverLogin.findServer(server.url("/").toString()))
    assertEquals(ServerKind.BookOrbit, found.server.kind)
    assertEquals("inst-1", found.server.instanceId)

    val login = assertIs<LoginResult.Success>(serverLogin.login(found.server, "paul", "secret"))
    serverLogin.connect(login.login, listOf("3"))

    val stored = accountStore.data.first()!!
    assertEquals(ServerKind.BookOrbit, stored.kind)
    assertEquals("inst-1:7", stored.userId)
    assertEquals(listOf("3"), stored.libraryIds)

    val requests = List(5) { server.takeRequest() }
    val loginBody = Json.parseToJsonElement(requests.last().body!!.utf8()).jsonObject
    assertEquals("native", loginBody.getValue("clientKind").jsonPrimitive.content)
    assertEquals("paul", loginBody.getValue("username").jsonPrimitive.content)
  }

  @Test
  fun `a BookOrbit server that has not completed setup reports NotSetUp`() = runTest {
    server.enqueue(MockResponse(code = 200, body = "<html>BookOrbit SPA</html>"))
    server.enqueue(
      MockResponse(
        code = 200,
        body = """{"product":"bookorbit","protocolVersion":1,"instanceId":"inst-1"}""",
      ),
    )
    server.enqueue(
      MockResponse(code = 200, body = """{"needsSetup":true,"allowRegistration":false}"""),
    )

    assertEquals(
      FindServerResult.NotSetUp,
      serverLogin().findServer(server.url("/").toString()),
    )
  }

  @Test
  fun `a BookOrbit server that redirects keeps the target address`() = runTest {
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse =
          when (request.url.encodedPath) {
            "/status" -> MockResponse(code = 404)
            "/api/v1/server-identity" ->
              MockResponse(
                code = 308,
                headers = Headers.headersOf("Location", "/orbit/api/v1/server-identity"),
              )
            "/orbit/api/v1/server-identity" ->
              MockResponse(
                code = 200,
                body = """{"product":"bookorbit","protocolVersion":1,"instanceId":"inst-1"}""",
              )
            "/orbit/api/v1/auth/setup-status" ->
              MockResponse(code = 200, body = """{"needsSetup":false}""")
            "/orbit/api/v1/auth/login-options" ->
              MockResponse(code = 200, body = """{"passwordLoginEnabled":false}""")
            else -> MockResponse(code = 404)
          }
      }

    val found =
      assertIs<FindServerResult.Found>(serverLogin().findServer(server.url("/").toString()))

    assertEquals(server.url("/orbit/").toString(), found.server.url)
    assertFalse(found.server.passwordLogin)
  }

  @Test
  fun `connecting BookOrbit signs out a connected Audiobookshelf account`() = runTest {
    server.enqueue(MockResponse(code = 404))
    server.enqueue(
      MockResponse(
        code = 200,
        body = """{"product":"bookorbit","protocolVersion":1,"instanceId":"inst-1"}""",
      ),
    )
    server.enqueue(MockResponse(code = 200, body = """{"needsSetup":false}"""))
    server.enqueue(MockResponse(code = 200, body = """{"passwordLoginEnabled":true}"""))
    server.enqueue(
      MockResponse(
        code = 200,
        body = """{"accessToken":"a","refreshToken":"r","user":{"id":1,"username":"paul"}}""",
      ),
    )
    val existingAbs =
      Account(
        serverUrl = server.url("/").toString(),
        userId = "1",
        username = "paul",
        accessToken = "old",
        refreshToken = "old",
        libraryIds = listOf("lib"),
        serverVersion = "2.37.1",
      )
    val accountStore = MemoryDataStore<Account?>(existingAbs)
    val serverAccount = mockk<ServerAccount>(relaxUnitFun = true)
    val serverLogin = serverLogin(accountStore, serverAccount)

    val found = assertIs<FindServerResult.Found>(serverLogin.findServer(server.url("/").toString()))
    val login = assertIs<LoginResult.Success>(serverLogin.login(found.server, "paul", "pw"))
    serverLogin.connect(login.login, listOf("2"))

    coVerify { serverAccount.signOut() }
    assertEquals(ServerKind.BookOrbit, accountStore.data.first()?.kind)
  }

  @Test
  fun `an expired BookOrbit token is refreshed automatically`() = runTest {
    val initial =
      Account(
        kind = ServerKind.BookOrbit,
        instanceId = "inst-1",
        serverUrl = server.url("/").toString(),
        userId = "inst-1:1",
        username = "paul",
        accessToken = "expired",
        refreshToken = "refresh-1",
        libraryIds = listOf("1"),
        serverVersion = "1",
      )
    val store = MemoryDataStore<Account?>(initial)
    val http = AudiobookshelfHttp(AccountStore(store), OkHttpClient())
    server.enqueue(MockResponse(code = 401))
    server.enqueue(
      MockResponse(
        code = 200,
        body = """{"accessToken":"fresh","refreshToken":"refresh-2"}""",
      ),
    )
    server.enqueue(MockResponse(code = 200, body = """{"id":1,"username":"paul"}"""))

    val me = withContext(Dispatchers.IO) { http.authenticatedBookOrbitApi(initial.serverUrl).me() }

    assertEquals("paul", me.username)
    assertEquals("fresh", store.data.first()?.accessToken)
    assertEquals("refresh-2", store.data.first()?.refreshToken)
  }

  @Test
  fun `a proxy in front of BookOrbit signs in through Authentik and uses the token`() = runTest {
    val serverUrl = server.url("/").toString()
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          val path = request.url.encodedPath
          return when {
            path == "/status" ->
              if (request.headers["Authorization"] != null) {
                MockResponse(code = 404)
              } else {
                MockResponse(
                  code = 302,
                  headers =
                    Headers.headersOf(
                      "Location",
                      server.url("/outpost.goauthentik.io/start").toString(),
                    ),
                )
              }
            path == "/outpost.goauthentik.io/start" ->
              MockResponse(
                code = 302,
                headers =
                  Headers.headersOf(
                    "Location",
                    server.url("/application/o/authorize/?client_id=proxy-client").toString(),
                  ),
              )
            path.startsWith("/application/o/token") ->
              if (request.body!!.utf8().contains("grant_type=client_credentials")) {
                MockResponse(
                  code = 200,
                  body = """{"access_token":"proxy-token","expires_in":3600}""",
                )
              } else {
                MockResponse(
                  code = 200,
                  body =
                    """{"access_token":"subject-token","refresh_token":"subject-refresh","expires_in":3600}""",
                )
              }
            path == "/api/v1/server-identity" ->
              MockResponse(
                code = 200,
                body = """{"product":"bookorbit","protocolVersion":1,"instanceId":"inst-auth"}""",
              )
            path == "/api/v1/auth/setup-status" ->
              MockResponse(code = 200, body = """{"needsSetup":false}""")
            path == "/api/v1/auth/login-options" ->
              MockResponse(
                code = 200,
                body =
                  """{"passwordLoginEnabled":false,"oidcProviders":[{"slug":"authentik","displayName":"Authentik","clientId":"bookorbit-client"}]}""",
              )
            path == "/api/v1/auth/oidc/authentik/state" ->
              MockResponse(
                code = 200,
                body =
                  """{"state":"oidc-state","authorizationEndpoint":"${server.url("/application/o/authorize/")}"}""",
              )
            path == "/api/v1/auth/oidc/callback" ->
              MockResponse(
                code = 200,
                body =
                  """{"mode":"login","accessToken":"bo-access","refreshToken":"bo-refresh","user":{"id":7,"username":"paul"}}""",
              )
            path == "/api/v1/auth/me" ->
              MockResponse(code = 200, body = """{"id":7,"username":"paul"}""")
            else -> MockResponse(code = 404)
          }
        }
      }
    val accountStore = MemoryDataStore<Account?>(null)
    val store = AccountStore(accountStore)
    val http = AudiobookshelfHttp(store, OkHttpClient())
    val serverLogin = serverLogin(accountStore = accountStore, store = store, http = http)

    val challenge = assertIs<FindServerResult.ProxyAuthRequired>(serverLogin.findServer(serverUrl))
    assertTrue(challenge.challenge.browserAuthAvailable)
    assertEquals("proxy-client", (challenge.challenge.token as AuthentikProxyDetails).proxyClientId)

    val start =
      assertIs<BrowserLoginStartResult.OpenBrowser>(
        serverLogin.startProxyBrowserLogin(challenge.challenge, "voice-client"),
      )
    val state = start.url.toHttpUrl().queryParameter("state")!!
    val proxyLogin =
      serverLogin.completeProxyBrowserLogin("bookorbit://oauth2-callback?code=code-1&state=$state")
    val found = assertIs<ProxyLoginResult.Found>(proxyLogin)
    assertEquals(ServerKind.BookOrbit, found.server.kind)
    assertEquals("inst-auth", found.server.instanceId)
    assertEquals(listOf("authentik"), found.server.oidcProviders.map { it.slug })
    assertFalse(found.server.passwordLogin)

    val oidcStart =
      assertIs<BrowserLoginStartResult.OpenBrowser>(
        serverLogin.startOidcLogin(found.server, found.server.oidcProviders.single()),
      )
    val authorize = oidcStart.url.toHttpUrl()
    assertEquals("bookorbit-client", authorize.queryParameter("client_id"))
    assertEquals(
      "bookorbit://oauth2-callback",
      authorize.queryParameter("redirect_uri"),
    )

    val login =
      assertIs<LoginResult.Success>(
        serverLogin.completeOidcLogin(
          "bookorbit://oauth2-callback?code=oidc-code&state=oidc-state",
        ),
      )
    serverLogin.connect(login.login, listOf("1"))

    val me = withContext(Dispatchers.IO) { http.authenticatedBookOrbitApi(found.server.url).me() }
    assertEquals("paul", me.username)

    val requests = List(11) { nextRequest() }
    val codeExchange = requests[2].body!!.utf8()
    assertTrue(codeExchange.contains("grant_type=authorization_code"))
    assertTrue(codeExchange.contains("client_id=voice-client"))
    assertTrue(codeExchange.contains("code=code-1"))
    assertTrue(codeExchange.contains("code_verifier="))
    val federation = requests[3].body!!.utf8()
    assertTrue(federation.contains("grant_type=client_credentials"))
    assertTrue(federation.contains("client_id=proxy-client"))
    assertTrue(federation.contains("client_assertion=subject-token"))
    val callbackBody = Json.parseToJsonElement(requests[9].body!!.utf8()).jsonObject
    assertEquals(
      "bookorbit://oauth2-callback",
      callbackBody.getValue("redirectUri").jsonPrimitive.content,
    )
    assertEquals("native", callbackBody.getValue("clientKind").jsonPrimitive.content)
    val authenticated = requests.last()
    assertEquals(
      Credentials.basic(AUTHENTIK_TOKEN_USERNAME, "proxy-token", Charsets.UTF_8),
      authenticated.headers["Authorization"],
    )
    assertEquals("access_token=bo-access", authenticated.headers["Cookie"])
  }

  @Test
  fun `signing in to the proxy with an app password finds the server`() = runTest {
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          val path = request.url.encodedPath
          val authorized =
            request.headers["Authorization"] ==
              Credentials.basic("kim", "app-password", Charsets.UTF_8)
          if (!authorized && path == "/status") {
            return MockResponse(
              code = 401,
              headers = Headers.headersOf("WWW-Authenticate", "Basic realm=\"proxy\""),
            )
          }
          if (!authorized) return MockResponse(code = 401)
          return when (path) {
            "/status" -> MockResponse(code = 404)
            "/api/v1/server-identity" ->
              MockResponse(
                code = 200,
                body = """{"product":"bookorbit","protocolVersion":1,"instanceId":"inst-auth"}""",
              )
            "/api/v1/auth/setup-status" ->
              MockResponse(code = 200, body = """{"needsSetup":false}""")
            "/api/v1/auth/login-options" ->
              MockResponse(code = 200, body = """{"passwordLoginEnabled":false}""")
            else -> MockResponse(code = 404)
          }
        }
      }
    val serverLogin = serverLogin()

    val challenge =
      assertIs<FindServerResult.ProxyAuthRequired>(
        serverLogin.findServer(server.url("/").toString()),
      )
    assertFalse(challenge.challenge.browserAuthAvailable)

    val found =
      assertIs<ProxyLoginResult.Found>(
        serverLogin.loginToProxy(challenge.challenge, "kim", "app-password"),
      )
    assertEquals(ServerKind.BookOrbit, found.server.kind)

    assertEquals(
      ProxyLoginResult.WrongCredentials,
      serverLogin.loginToProxy(challenge.challenge, "kim", "wrong"),
    )
  }

  @Test
  fun `a rejected authorization code exchange after the browser login fails`() = runTest {
    server.dispatcher = proxyBrowserDispatcher(codeExchange = MockResponse(code = 400))

    assertEquals(ProxyLoginResult.Failed, serverLogin().completeBrowserProxyLogin())
  }

  @Test
  fun `a rejected proxy federation after the browser login fails`() = runTest {
    server.dispatcher =
      proxyBrowserDispatcher(
        codeExchange =
          MockResponse(
            code = 200,
            body = """{"access_token":"subject-token","expires_in":3600}""",
          ),
        federation = MockResponse(code = 403),
      )

    assertEquals(ProxyLoginResult.Failed, serverLogin().completeBrowserProxyLogin())
  }

  @Test
  fun `a proxy that declines access after the browser login fails`() = runTest {
    server.dispatcher =
      proxyBrowserDispatcher(
        codeExchange =
          MockResponse(
            code = 200,
            body = """{"access_token":"subject-token","expires_in":3600}""",
          ),
        federation = MockResponse(code = 200, body = """{"access_token":"proxy-token"}"""),
        authorized = MockResponse(code = 401),
      )

    assertEquals(ProxyLoginResult.Failed, serverLogin().completeBrowserProxyLogin())
  }

  @Test
  fun `an expired Authentik proxy token is refreshed before an authenticated request`() = runTest {
    val tokenEndpoint = server.url("/application/o/token/").toString()
    server.dispatcher =
      object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
          val path = request.url.encodedPath
          return when {
            path.startsWith("/application/o/token") ->
              if (request.body!!.utf8().contains("grant_type=client_credentials")) {
                MockResponse(code = 200, body = """{"access_token":"proxy-2","expires_in":3600}""")
              } else {
                MockResponse(
                  code = 200,
                  body =
                    """{"access_token":"subject-2","refresh_token":"subject-refresh-2","expires_in":3600}""",
                )
              }
            path == "/api/v1/auth/me" ->
              MockResponse(code = 200, body = """{"id":7,"username":"paul"}""")
            else -> MockResponse(code = 404)
          }
        }
      }
    val initial =
      Account(
        kind = ServerKind.BookOrbit,
        instanceId = "inst-auth",
        serverUrl = server.url("/").toString(),
        userId = "inst-auth:7",
        username = "paul",
        accessToken = "bo-access",
        refreshToken = "bo-refresh",
        libraryIds = listOf("1"),
        serverVersion = "1",
        proxyAuth =
          ProxyAuth(
            username = AUTHENTIK_TOKEN_USERNAME,
            password = "expired",
            expiresAtEpochMs = 0,
            tokenEndpoint = tokenEndpoint,
            clientId = "voice-client",
            proxyClientId = "proxy-client",
            refreshToken = "subject-refresh",
          ),
      )
    val store = MemoryDataStore<Account?>(initial)
    val http = AudiobookshelfHttp(AccountStore(store), OkHttpClient())

    val me = withContext(Dispatchers.IO) { http.authenticatedBookOrbitApi(initial.serverUrl).me() }

    assertEquals("paul", me.username)
    val stored = store.data.first()!!
    assertEquals("proxy-2", stored.proxyAuth?.password)
    assertEquals("subject-refresh-2", stored.proxyAuth?.refreshToken)
    val refresh = nextRequest()
    assertTrue(refresh.body!!.utf8().contains("grant_type=refresh_token"))
    val federate = nextRequest()
    assertTrue(federate.body!!.utf8().contains("grant_type=client_credentials"))
    val authenticated = nextRequest()
    assertEquals(
      Credentials.basic(AUTHENTIK_TOKEN_USERNAME, "proxy-2", Charsets.UTF_8),
      authenticated.headers["Authorization"],
    )
    assertEquals("access_token=bo-access", authenticated.headers["Cookie"])
  }

  @Test
  fun `stored Audiobookshelf JSON without kind or revision still decodes`() {
    val account =
      audiobookshelfJson.decodeFromString<Account>(
        """{"serverUrl":"https://abs.example.com/","userId":"u1","username":"paul","accessToken":"a","refreshToken":"r","libraryIds":["l1"],"serverVersion":"2.37.1"}""",
      )
    val progress =
      audiobookshelfJson.decodeFromString<SyncedProgress>(
        """{"positionMs":12000,"finished":false,"serverLastUpdate":99}""",
      )

    assertEquals(ServerKind.Audiobookshelf, account.kind)
    assertEquals(0, progress.revision)
    assertEquals(null, progress.manifestRevision)
  }

  @Test
  fun `BookOrbit ids are remote and parse strictly`() {
    val bookId = BookOrbitIds.bookId("inst-1", 42)
    val chapterId = BookOrbitIds.chapterId("inst-1", 42, 0, "aud_123", 99)

    assertTrue(bookId.isRemote)
    assertEquals("inst-1", bookId.bookOrbitRef?.instanceKey)
    assertEquals(42L, bookId.bookOrbitRef?.bookId)
    assertEquals("aud_123", chapterId.bookOrbitTrackRef?.assetId)
    assertEquals(99L, chapterId.bookOrbitTrackRef?.fileId)
    assertEquals(null, BookId("bookorbit://book/inst-1/not-a-number").bookOrbitRef)
  }

  private fun proxyBrowserDispatcher(
    codeExchange: MockResponse = MockResponse(code = 500),
    federation: MockResponse = MockResponse(code = 500),
    authorized: MockResponse = MockResponse(code = 404),
  ): Dispatcher =
    object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath
        return when {
          path == "/status" && request.headers["Authorization"] == null ->
            MockResponse(
              code = 302,
              headers =
                Headers.headersOf(
                  "Location",
                  server.url("/outpost.goauthentik.io/start").toString(),
                ),
            )
          path == "/outpost.goauthentik.io/start" ->
            MockResponse(
              code = 302,
              headers =
                Headers.headersOf(
                  "Location",
                  server.url("/application/o/authorize/?client_id=proxy-client").toString(),
                ),
            )
          path.startsWith("/application/o/token") &&
            request.body!!.utf8().contains("grant_type=client_credentials") -> federation
          path.startsWith("/application/o/token") -> codeExchange
          else -> authorized
        }
      }
    }

  private suspend fun AudiobookshelfLogin.completeBrowserProxyLogin(): ProxyLoginResult {
    val challenge =
      assertIs<FindServerResult.ProxyAuthRequired>(findServer(server.url("/").toString()))
    val start =
      assertIs<BrowserLoginStartResult.OpenBrowser>(
        startProxyBrowserLogin(challenge.challenge, "voice-client"),
      )
    val state = start.url.toHttpUrl().queryParameter("state")!!
    return completeProxyBrowserLogin("bookorbit://oauth2-callback?code=code-1&state=$state")
  }

  private fun nextRequest(): RecordedRequest =
    server.takeRequest(5, TimeUnit.SECONDS) ?: error("the server did not get another request")

  private fun serverLogin(
    accountStore: MemoryDataStore<Account?> = MemoryDataStore(null),
    serverAccount: ServerAccount = mockk(relaxUnitFun = true),
    browserAuthCallbacks: BrowserAuthCallbacks = BrowserAuthCallbacks(),
    store: AccountStore = AccountStore(accountStore),
    http: AudiobookshelfHttp = AudiobookshelfHttp(store, OkHttpClient()),
  ): AudiobookshelfLogin {
    return AudiobookshelfLogin(
      serverFinder = ServerFinder(http),
      previews = LibrariesPreviews(http, context = mockk()),
      serverAccount = serverAccount,
      accountStore = store,
      http = http,
      sync = mockk(relaxed = true),
      analytics = mockk(relaxed = true),
      browserAuthCallbacks = browserAuthCallbacks,
    )
  }
}
