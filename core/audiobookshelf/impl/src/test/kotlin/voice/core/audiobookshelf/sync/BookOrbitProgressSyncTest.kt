package voice.core.audiobookshelf.sync

import io.mockk.coEvery
import io.mockk.mockk
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import voice.core.audiobookshelf.BookOrbitIds
import voice.core.audiobookshelf.MemoryBookRepository
import voice.core.audiobookshelf.MemoryDataStore
import voice.core.audiobookshelf.ServerKind
import voice.core.audiobookshelf.account.Account
import voice.core.audiobookshelf.account.AccountStore
import voice.core.audiobookshelf.account.BookOrbitBooksStore
import voice.core.audiobookshelf.account.BookOrbitStoredBook
import voice.core.audiobookshelf.account.SyncedProgress
import voice.core.audiobookshelf.account.SyncedProgressStore
import voice.core.audiobookshelf.api.BookOrbitBookCard
import voice.core.audiobookshelf.api.BookOrbitManifest
import voice.core.audiobookshelf.api.BookOrbitManifestAsset
import voice.core.audiobookshelf.api.BookOrbitManifestBook
import voice.core.audiobookshelf.http.AudiobookshelfHttp
import voice.core.data.Book
import voice.core.data.BookCategory
import voice.core.data.BookContent
import voice.core.data.BookId
import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.data.CustomMetadata
import voice.core.data.category
import voice.core.data.repo.BookRepository
import voice.core.data.repo.ChapterRepo
import voice.core.playback.PlayerController
import voice.core.playback.playstate.PlayStateManager

private const val MANIFEST_REV_1 =
  "1111111111111111111111111111111111111111111111111111111111111111"
private const val MANIFEST_REV_2 =
  "2222222222222222222222222222222222222222222222222222222222222222"
private const val ASSET_1 = "aud_00000000-0000-4000-8000-000000000001"
private const val ASSET_2 = "aud_00000000-0000-4000-8000-000000000002"

class BookOrbitProgressSyncTest {

  private val server = MockWebServer()
  private lateinit var account: Account
  private val syncedProgress = MemoryDataStore<Map<String, SyncedProgress>>(emptyMap())
  private val storedBooks =
    MemoryDataStore<Map<String, BookOrbitStoredBook>>(
      mapOf(
        "bookorbit://book/inst-1/42" to
          BookOrbitStoredBook(
            cardStamp = "s1",
            coverVersion = "v1",
            coverStampMs = 1_000,
            manifestRevision = MANIFEST_REV_1,
          ),
      ),
    )

  private val manifest =
    BookOrbitManifest(
      revision = MANIFEST_REV_1,
      book = BookOrbitManifestBook(id = 42, title = "Dune"),
      assets =
        listOf(
          BookOrbitManifestAsset(
            assetId = ASSET_1,
            fileId = 10,
            sequence = 0,
            format = "mp3",
            durationMs = 60_000,
          ),
          BookOrbitManifestAsset(
            assetId = ASSET_2,
            fileId = 11,
            sequence = 1,
            format = "mp3",
            durationMs = 60_000,
          ),
        ),
      totalDurationMs = 120_000,
    )
  private val card =
    BookOrbitBookCard(id = 42, libraryId = 1, title = "Dune", readingProgress = 50.0)
  private val chapters = manifest.chapters("inst-1", coverStampMs = 1_000)
  private val bookId = BookOrbitIds.bookId("inst-1", 42)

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
  fun `progress from another device is taken over`() = runTest {
    val repo = MemoryBookRepository(book(positionMs = 0))
    server.enqueue(
      MockResponse(
        code = 200,
        body =
          """{"assetId":"$ASSET_2","positionMs":20000,"percentage":66.6,"completed":false,"capturedAt":"2026-11-28T10:00:00.000Z","revision":3,"manifestRevision":"$MANIFEST_REV_1"}""",
      ),
    )

    progressSync(repo).syncAll(account, mapOf(42L to card))

    assertEquals(80_000, repo.get(bookId)!!.position)
    assertEquals(chapters[1].id, repo.get(bookId)!!.content.currentChapter)
    assertEquals(3, syncedProgress.data.first()[bookId.value]!!.revision)
  }

  @Test
  fun `empty playback state body means unstarted and sends local progress`() = runTest {
    val repo = MemoryBookRepository(book(positionMs = 30_000))
    server.enqueue(MockResponse(code = 200, body = ""))
    server.enqueue(
      MockResponse(
        code = 200,
        body =
          """{"assetId":"$ASSET_1","positionMs":30000,"percentage":25.0,"completed":false,"capturedAt":"2026-11-28T10:05:00.000Z","revision":1,"manifestRevision":"$MANIFEST_REV_1"}""",
      ),
    )

    progressSync(repo).syncAll(account, mapOf(42L to card))

    val _ = server.takeRequest(1, TimeUnit.SECONDS)
    val put = server.takeRequest(1, TimeUnit.SECONDS)!!
    assertEquals("PUT", put.method)
    assertEquals("/api/v1/audiobooks/42/playback-state", put.url.encodedPath)
    val body = Json.parseToJsonElement(put.body!!.utf8()).jsonObject
    assertEquals(ASSET_1, body.getValue("assetId").jsonPrimitive.content)
    assertEquals(30_000L, body.getValue("positionMs").jsonPrimitive.long)
    assertEquals(0, body.getValue("baseRevision").jsonPrimitive.int)
    assertEquals(MANIFEST_REV_1, body.getValue("manifestRevision").jsonPrimitive.content)
    assertEquals(1, syncedProgress.data.first()[bookId.value]!!.revision)
  }

  @Test
  fun `a server error on playback state does not reset local progress`() = runTest {
    val repo = MemoryBookRepository(book(positionMs = 45_000))
    syncedProgress.updateData {
      mapOf(
        bookId.value to
          SyncedProgress(
            positionMs = 45_000,
            finished = false,
            serverLastUpdate = 1_000,
            revision = 2,
            manifestRevision = MANIFEST_REV_1,
          ),
      )
    }
    server.enqueue(MockResponse(code = 502, body = "Bad Gateway"))

    progressSync(repo).syncAll(account, mapOf(42L to card))

    assertEquals(45_000, repo.get(bookId)!!.position)
    assertEquals(2, syncedProgress.data.first()[bookId.value]!!.revision)
  }

  @Test
  fun `409 revision conflict retries with the latest server revision when local is newer`() =
    runTest {
      val repo =
        MemoryBookRepository(book(positionMs = 50_000, lastPlayedAtMs = 2_000_000_000_000L))
      syncedProgress.updateData {
        mapOf(
          bookId.value to
            SyncedProgress(
              positionMs = 10_000,
              finished = false,
              serverLastUpdate = 1_000,
              revision = 1,
              manifestRevision = MANIFEST_REV_1,
            ),
        )
      }
      server.enqueue(MockResponse(code = 409, body = """{"message":"conflict"}"""))
      server.enqueue(
        MockResponse(
          code = 200,
          body =
            """{"assetId":"$ASSET_1","positionMs":20000,"percentage":16.6,"completed":false,"capturedAt":"2026-01-01T00:00:00.000Z","revision":4,"manifestRevision":"$MANIFEST_REV_1"}""",
        ),
      )
      server.enqueue(
        MockResponse(
          code = 200,
          body =
            """{"assetId":"$ASSET_1","positionMs":50000,"percentage":41.6,"completed":false,"capturedAt":"2026-11-28T10:05:00.000Z","revision":5,"manifestRevision":"$MANIFEST_REV_1"}""",
        ),
      )

      assertTrue(progressSync(repo).push(account, bookId))

      val firstPut = server.takeRequest(1, TimeUnit.SECONDS)!!
      assertEquals(
        1,
        Json.parseToJsonElement(firstPut.body!!.utf8())
          .jsonObject
          .getValue("baseRevision")
          .jsonPrimitive
          .int,
      )
      val _ = server.takeRequest(1, TimeUnit.SECONDS)
      val retryPut = server.takeRequest(1, TimeUnit.SECONDS)!!
      assertEquals(
        4,
        Json.parseToJsonElement(retryPut.body!!.utf8())
          .jsonObject
          .getValue("baseRevision")
          .jsonPrimitive
          .int,
      )
      assertEquals(5, syncedProgress.data.first()[bookId.value]!!.revision)
    }

  @Test
  fun `412 stale manifest refreshes chapters and retries with the new manifest revision`() =
    runTest {
      val chapterStore = chapters.associateBy { it.id }.toMutableMap()
      val repo = ChapterAwareBookRepository(book(positionMs = 75_000), chapterStore)
      val newAsset = "aud_00000000-0000-4000-8000-000000000099"
      server.enqueue(MockResponse(code = 412, body = """{"message":"stale manifest"}"""))
      server.enqueue(
        MockResponse(
          code = 200,
          body =
            """{"revision":"$MANIFEST_REV_2","book":{"id":42,"title":"Dune"},"assets":[{"assetId":"$newAsset","fileId":99,"sequence":0,"format":"m4b","durationMs":120000}],"chapters":[],"totalDurationMs":120000}""",
        ),
      )
      server.enqueue(
        MockResponse(
          code = 200,
          body =
            """{"assetId":"$newAsset","positionMs":75000,"percentage":62.5,"completed":false,"capturedAt":"2026-11-28T10:05:00.000Z","revision":1,"manifestRevision":"$MANIFEST_REV_2"}""",
        ),
      )

      assertTrue(progressSync(repo, chapterStore).push(account, bookId))

      val _ = server.takeRequest(1, TimeUnit.SECONDS)
      assertEquals(
        "/api/v1/audiobooks/42/manifest",
        server.takeRequest(1, TimeUnit.SECONDS)!!.url.encodedPath,
      )
      val retryPut =
        Json.parseToJsonElement(server.takeRequest(1, TimeUnit.SECONDS)!!.body!!.utf8()).jsonObject
      assertEquals(newAsset, retryPut.getValue("assetId").jsonPrimitive.content)
      assertEquals(75_000L, retryPut.getValue("positionMs").jsonPrimitive.long)
      assertEquals(MANIFEST_REV_2, retryPut.getValue("manifestRevision").jsonPrimitive.content)
      assertEquals(MANIFEST_REV_2, storedBooks.data.first()[bookId.value]!!.manifestRevision)
    }

  @Test
  fun `a completed book on the server marks the book finished locally`() = runTest {
    val repo = MemoryBookRepository(book(positionMs = 0))
    server.enqueue(
      MockResponse(
        code = 200,
        body =
          """{"assetId":"$ASSET_2","positionMs":60000,"percentage":100.0,"completed":true,"capturedAt":"2026-11-28T10:00:00.000Z","revision":2,"manifestRevision":"$MANIFEST_REV_1"}""",
      ),
    )

    progressSync(repo).syncAll(account, mapOf(42L to card))

    assertEquals(BookCategory.FINISHED, repo.get(bookId)!!.category)
  }

  private fun book(
    positionMs: Long,
    lastPlayedAtMs: Long = 100L,
  ): Book {
    val pos = chapters.positionAt(positionMs)
    val content =
      card
        .toBookContent("inst-1", manifest, chapters, existing = null)
        .copy(
          currentChapter = pos.chapterId,
          positionInChapter = pos.positionInChapter,
          lastPlayedAt = Instant.fromEpochMilliseconds(lastPlayedAtMs),
        )
    return Book(content, chapters, CustomMetadata(content.id))
  }

  private fun progressSync(
    repo: BookRepository,
    chapterStore: MutableMap<ChapterId, Chapter> = mutableMapOf(),
  ): BookOrbitProgressSync {
    val store = AccountStore(MemoryDataStore<Account?>(account))
    val chapterRepo = mockk<ChapterRepo>(relaxUnitFun = true)
    coEvery { chapterRepo.put(any<List<Chapter>>()) } answers
      {
        firstArg<List<Chapter>>().forEach { chapterStore[it.id] = it }
      }
    val playStateManager = PlayStateManager()
    val playerController =
      mockk<PlayerController>(relaxUnitFun = true) {
        coEvery { livePlaybackState(any()) } returns null
      }
    return BookOrbitProgressSync(
      http = AudiobookshelfHttp(store, OkHttpClient()),
      bookRepository = repo,
      chapterRepo = chapterRepo,
      syncedProgressStore = SyncedProgressStore(syncedProgress),
      bookOrbitBooksStore = BookOrbitBooksStore(storedBooks),
      playStateManager = playStateManager,
      playerController = playerController,
    )
  }
}

private class ChapterAwareBookRepository(
  initial: Book,
  private val chapters: Map<ChapterId, Chapter>,
) : BookRepository {
  private val books = MutableStateFlow(listOf(initial))

  override fun flow(): Flow<List<Book>> = books

  override suspend fun all(): List<Book> = books.value

  override fun flow(id: BookId): Flow<Book?> = books.map { list -> list.find { it.id == id } }

  override suspend fun get(id: BookId): Book? = books.value.find { it.id == id }

  override suspend fun updateBook(
    id: BookId,
    update: (BookContent) -> BookContent,
  ) {
    updateBooks(setOf(id), update)
  }

  override suspend fun updateBooks(
    ids: Set<BookId>,
    update: (BookContent) -> BookContent,
  ) {
    books.update { list ->
      list.map { book ->
        if (book.id !in ids) return@map book
        val updated = update(book.content)
        Book(updated, updated.chapters.map(chapters::getValue), book.custom)
      }
    }
  }

  override suspend fun updateCustomMetadata(
    id: BookId,
    update: (CustomMetadata) -> CustomMetadata,
  ) {}
}
