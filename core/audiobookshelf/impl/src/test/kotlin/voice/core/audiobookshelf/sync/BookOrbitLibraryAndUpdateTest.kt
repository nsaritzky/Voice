package voice.core.audiobookshelf.sync

import io.mockk.coEvery
import io.mockk.mockk
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import voice.core.audiobookshelf.BookOrbitIds
import voice.core.audiobookshelf.MemoryBookRepository
import voice.core.audiobookshelf.MemoryDataStore
import voice.core.audiobookshelf.ServerBookEdit
import voice.core.audiobookshelf.ServerEdit
import voice.core.audiobookshelf.ServerKind
import voice.core.audiobookshelf.account.Account
import voice.core.audiobookshelf.account.AccountStore
import voice.core.audiobookshelf.account.BookOrbitBooksStore
import voice.core.audiobookshelf.account.BookOrbitStoredBook
import voice.core.audiobookshelf.api.BookOrbitBookCard
import voice.core.audiobookshelf.api.BookOrbitManifest
import voice.core.audiobookshelf.api.BookOrbitManifestAsset
import voice.core.audiobookshelf.api.BookOrbitManifestBook
import voice.core.audiobookshelf.api.BookOrbitSeriesMembership
import voice.core.audiobookshelf.http.AudiobookshelfHttp
import voice.core.data.Book
import voice.core.data.BookContent
import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.data.CustomMetadata
import voice.core.data.repo.BookContentRepo
import voice.core.data.repo.BookmarkRepo
import voice.core.data.repo.ChapterRepo

class BookOrbitLibraryAndUpdateTest {

  private val server = MockWebServer()
  private lateinit var account: Account

  @Before
  fun setUp() {
    server.start()
    account =
      Account(
        kind = ServerKind.BookOrbit,
        instanceId = "inst-1",
        serverUrl = server.url("/").toString(),
        userId = "inst-1:7",
        username = "paul",
        accessToken = "bo-token",
        refreshToken = "bo-refresh",
        libraryIds = listOf("1"),
        serverVersion = "1",
      )
  }

  @After
  fun tearDown() {
    server.close()
  }

  @Test
  fun `syncs BookOrbit books and stores library names and manifest revision`() = runTest {
    val accountData = MemoryDataStore<Account?>(account)
    val store = AccountStore(accountData)
    val storedBooks = MemoryDataStore<Map<String, BookOrbitStoredBook>>(emptyMap())
    val contents = mutableListOf<BookContent>()
    val chaptersMap = mutableMapOf<ChapterId, Chapter>()
    val contentRepo = mockk<BookContentRepo>(relaxUnitFun = true)
    coEvery { contentRepo.all() } answers { contents.toList() }
    coEvery { contentRepo.get(any()) } answers { contents.find { it.id == firstArg() } }
    coEvery { contentRepo.put(any<BookContent>()) } answers { contents += firstArg<BookContent>() }
    coEvery { contentRepo.put(any<List<BookContent>>()) } answers
      {
        contents += firstArg<List<BookContent>>()
      }
    val chapterRepo = mockk<ChapterRepo>(relaxUnitFun = true)
    coEvery { chapterRepo.get(any<ChapterId>()) } answers { chaptersMap[firstArg()] }
    coEvery { chapterRepo.put(any<List<Chapter>>()) } answers
      {
        firstArg<List<Chapter>>().forEach { chaptersMap[it.id] = it }
      }
    val bookRepo = MemoryBookRepository()
    server.enqueue(
      MockResponse(
        code = 200,
        body =
          """{"items":[{"id":42,"status":"present","title":"Dune","authors":["Frank Herbert"],"narrators":["Scott Brick"],"addedAt":"2026-11-28T10:00:00.000Z","coverVersion":"v1","hasCover":true}],"total":1,"page":0,"size":200}""",
      ),
    )
    server.enqueue(
      MockResponse(
        code = 200,
        body =
          """{"revision":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","book":{"id":42,"title":"Dune","authors":["Frank Herbert"],"narrators":["Scott Brick"],"hasCover":true},"assets":[{"assetId":"aud_00000000-0000-4000-8000-000000000001","fileId":10,"sequence":0,"format":"m4b","durationMs":3600000,"sizeBytes":1024}],"chapters":[{"id":"ch_1","title":"Part I","assetId":"aud_00000000-0000-4000-8000-000000000001","sequence":0,"startMs":0,"endMs":3600000,"assetOffsetMs":0}],"totalDurationMs":3600000}""",
      ),
    )
    server.enqueue(
      MockResponse(
        code = 200,
        body = """[{"id":1,"name":"Sci-Fi","allowedFormats":["m4b"]}]""",
      ),
    )

    val librarySync =
      BookOrbitLibrarySync(
        http = AudiobookshelfHttp(store, OkHttpClient()),
        contentRepo = contentRepo,
        bookRepository = bookRepo,
        chapterRepo = chapterRepo,
        bookmarkRepo = mockk<BookmarkRepo>(relaxUnitFun = true),
        accountStore = store,
        bookOrbitBooksStore = BookOrbitBooksStore(storedBooks),
      )

    val syncedCards = librarySync.sync(account)

    assertEquals(1, syncedCards.size)
    val expectedId = BookOrbitIds.bookId("inst-1", 42)
    assertEquals(1, contents.size)
    assertEquals(expectedId, contents.single().id)
    assertEquals("Dune", contents.single().metadata.name)
    assertEquals("Frank Herbert", contents.single().metadata.author)
    assertEquals("Scott Brick", contents.single().metadata.narrator)
    assertEquals("1", contents.single().serverLibraryId)
    assertEquals(mapOf("1" to "Sci-Fi"), accountData.data.first()?.libraryNames)
    assertEquals(
      "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
      storedBooks.data.first()[expectedId.value]?.manifestRevision,
    )
    val queryReq = server.takeRequest(1, TimeUnit.SECONDS)!!
    val filter =
      Json.parseToJsonElement(queryReq.body!!.utf8()).jsonObject.getValue("filter").jsonObject
    assertEquals("group", filter.getValue("type").jsonPrimitive.content)
    assertEquals("AND", filter.getValue("join").jsonPrimitive.content)
    val rule = filter.getValue("rules").jsonArray.single().jsonObject
    assertEquals("rule", rule.getValue("type").jsonPrimitive.content)
    assertEquals("format", rule.getValue("field").jsonPrimitive.content)
  }

  @Test
  fun `editing series on BookOrbit replaces the shown series and keeps others`() = runTest {
    val bookId = BookOrbitIds.bookId("inst-1", 42)
    val manifest =
      BookOrbitManifest(
        revision = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        book = BookOrbitManifestBook(id = 42, title = "Leviathan Wakes"),
        assets =
          listOf(
            BookOrbitManifestAsset(
              "aud_00000000-0000-4000-8000-000000000001",
              10,
              0,
              "m4b",
              60_000,
            ),
          ),
        totalDurationMs = 60_000,
      )
    val chapters = manifest.chapters("inst-1", 1_000)
    val card =
      BookOrbitBookCard(
        id = 42,
        title = "Leviathan Wakes",
        seriesMemberships =
          listOf(
            BookOrbitSeriesMembership(seriesName = "The Expanse", seriesIndex = "1"),
            BookOrbitSeriesMembership(seriesName = "Space Operas", seriesIndex = "4"),
          ),
      )
    val repo =
      MemoryBookRepository(
        Book(
          card.toBookContent("inst-1", manifest, chapters, null),
          chapters,
          CustomMetadata(bookId),
        ),
      )
    val store = AccountStore(MemoryDataStore<Account?>(account))
    val http = AudiobookshelfHttp(store, OkHttpClient())
    val updater = BookOrbitBookUpdate(http, store, repo)

    server.enqueue(
      MockResponse(
        code = 200,
        body =
          """{"id":42,"seriesName":"The Expanse","seriesIndex":"1","seriesMemberships":[{"seriesName":"The Expanse","seriesIndex":"1"},{"seriesName":"Space Operas","seriesIndex":"4"}]}""",
      ),
    )
    server.enqueue(MockResponse(code = 200, body = "{}"))

    val result = updater.update(bookId, ServerBookEdit(series = "Expanse", part = "1.5"))

    assertEquals(ServerEdit.Saved, result)
    val _ = server.takeRequest(1, TimeUnit.SECONDS)
    val patch = server.takeRequest(1, TimeUnit.SECONDS)!!
    assertEquals("PATCH", patch.method)
    assertEquals("/api/v1/books/42/metadata", patch.url.encodedPath)
    val body = Json.parseToJsonElement(patch.body!!.utf8()).jsonObject
    assertEquals("Expanse", body.getValue("seriesName").jsonPrimitive.content)
    assertEquals("1.5", body.getValue("seriesIndex").jsonPrimitive.content)
    assertEquals(2, body.getValue("seriesMemberships").jsonArray.size)
    assertEquals("Expanse", repo.get(bookId)!!.series)
    assertEquals("1.5", repo.get(bookId)!!.part)
  }

  @Test
  fun `invalid non-numeric series index is rejected before calling BookOrbit`() = runTest {
    val bookId = BookOrbitIds.bookId("inst-1", 42)
    val manifest =
      BookOrbitManifest(
        revision = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        book = BookOrbitManifestBook(id = 42, title = "Dune"),
        assets =
          listOf(
            BookOrbitManifestAsset(
              "aud_00000000-0000-4000-8000-000000000001",
              10,
              0,
              "m4b",
              60_000,
            ),
          ),
        totalDurationMs = 60_000,
      )
    val chapters = manifest.chapters("inst-1", 1_000)
    val card = BookOrbitBookCard(id = 42, title = "Dune")
    val repo =
      MemoryBookRepository(
        Book(
          card.toBookContent("inst-1", manifest, chapters, null),
          chapters,
          CustomMetadata(bookId),
        ),
      )
    val store = AccountStore(MemoryDataStore<Account?>(account))
    val updater = BookOrbitBookUpdate(AudiobookshelfHttp(store, OkHttpClient()), store, repo)

    assertEquals(
      ServerEdit.Failed,
      updater.update(bookId, ServerBookEdit(series = "Dune", part = "Book One")),
    )
    assertEquals(0, server.requestCount)
  }
}
