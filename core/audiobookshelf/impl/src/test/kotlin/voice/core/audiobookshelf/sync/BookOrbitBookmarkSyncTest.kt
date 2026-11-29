package voice.core.audiobookshelf.sync

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import voice.core.audiobookshelf.MemoryBookRepository
import voice.core.audiobookshelf.MemoryDataStore
import voice.core.audiobookshelf.ServerKind
import voice.core.audiobookshelf.account.Account
import voice.core.audiobookshelf.account.AccountStore
import voice.core.audiobookshelf.account.SyncedBookmarksStore
import voice.core.audiobookshelf.api.BookOrbitBookCard
import voice.core.audiobookshelf.api.BookOrbitManifest
import voice.core.audiobookshelf.api.BookOrbitManifestAsset
import voice.core.audiobookshelf.api.BookOrbitManifestBook
import voice.core.audiobookshelf.api.BookOrbitManifestChapter
import voice.core.audiobookshelf.http.AudiobookshelfHttp
import voice.core.data.Book
import voice.core.data.Bookmark
import voice.core.data.CustomMetadata
import voice.core.data.repo.BookmarkRepo

class BookOrbitBookmarkSyncTest {

  private val server = MockWebServer()
  private lateinit var account: Account

  private val manifest =
    BookOrbitManifest(
      revision = "1111111111111111111111111111111111111111111111111111111111111111",
      book = BookOrbitManifestBook(id = 42, title = "Dune"),
      assets =
        listOf(
          BookOrbitManifestAsset("aud_00000000-0000-4000-8000-000000000001", 10, 0, "mp3", 60_000),
          BookOrbitManifestAsset("aud_00000000-0000-4000-8000-000000000002", 11, 1, "mp3", 60_000),
        ),
      chapters =
        listOf(
          BookOrbitManifestChapter(title = "Chapter One", startMs = 0, endMs = 60_000),
          BookOrbitManifestChapter(title = "Chapter Two", startMs = 60_000, endMs = 120_000),
        ),
      totalDurationMs = 120_000,
    )
  private val chapters = manifest.chapters("inst-1", coverStampMs = 1_000)
  private val book =
    BookOrbitBookCard(id = 42, libraryId = 1, title = "Dune")
      .toBookContent("inst-1", manifest, chapters, existing = null)
      .let { Book(it, chapters, CustomMetadata(it.id)) }

  private val synced = MemoryDataStore<Map<String, String>>(emptyMap())
  private val bookmarkRepo =
    mockk<BookmarkRepo>(relaxUnitFun = true) {
      coEvery { bookmarks(any()) } returns emptyList()
    }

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
  fun `a local bookmark is sent with its UUID and chapter title`() = runTest {
    val uuid = Uuid.parse("123e4567-e89b-12d3-a456-426614174000")
    coEvery { bookmarkRepo.bookmarks(book.content) } returns
      listOf(
        Bookmark(
          bookId = book.id,
          chapterId = chapters[1].id,
          title = null,
          time = 15_000,
          addedAt = Instant.fromEpochMilliseconds(0),
          id = Bookmark.Id(uuid),
        ),
      )
    server.enqueue(MockResponse(code = 200, body = "[]"))
    server.enqueue(
      MockResponse(
        code = 201,
        body =
          """{"id":"$uuid","bookId":42,"positionMs":75000,"chapterId":null,"title":"Chapter Two","note":null,"createdAt":"2026-11-28T10:00:00.000Z","updatedAt":"2026-11-28T10:00:00.000Z"}""",
      ),
    )

    bookmarkSync().syncAll(account)

    val _ = server.takeRequest(1, TimeUnit.SECONDS)
    val post = server.takeRequest(1, TimeUnit.SECONDS)!!
    assertEquals("POST", post.method)
    assertEquals("/api/v1/audiobooks/42/bookmarks", post.url.encodedPath)
    val body = Json.parseToJsonElement(post.body!!.utf8()).jsonObject
    assertEquals(uuid.toString(), body.getValue("clientId").jsonPrimitive.content)
    assertEquals(75_000L, body.getValue("positionMs").jsonPrimitive.long)
    assertEquals("Chapter Two", body.getValue("title").jsonPrimitive.content)
    assertEquals(mapOf("${book.id.value}#$uuid" to "Chapter Two"), synced.data.first())
  }

  @Test
  fun `a server bookmark is imported with the same UUID`() = runTest {
    val uuid = Uuid.parse("123e4567-e89b-12d3-a456-426614174001")
    server.enqueue(
      MockResponse(
        code = 200,
        body =
          """[{"id":"$uuid","bookId":42,"positionMs":90000,"chapterId":null,"title":"Great quote","note":null,"createdAt":"2026-11-28T10:00:00.000Z","updatedAt":"2026-11-28T10:00:00.000Z"}]""",
      ),
    )

    bookmarkSync().syncAll(account)

    val added = slot<Bookmark>()
    coVerify(exactly = 1) { bookmarkRepo.addBookmark(capture(added)) }
    assertEquals(Bookmark.Id(uuid), added.captured.id)
    assertEquals(chapters[1].id, added.captured.chapterId)
    assertEquals(30_000L, added.captured.time)
    assertEquals("Great quote", added.captured.title)
  }

  @Test
  fun `a bookmark deleted locally is deleted on BookOrbit`() = runTest {
    val uuid = "123e4567-e89b-12d3-a456-426614174002"
    synced.updateData { mapOf("${book.id.value}#$uuid" to "Old") }
    server.enqueue(
      MockResponse(
        code = 200,
        body =
          """[{"id":"$uuid","bookId":42,"positionMs":10000,"chapterId":null,"title":"Old","note":null,"createdAt":"2026-11-28T10:00:00.000Z","updatedAt":"2026-11-28T10:00:00.000Z"}]""",
      ),
    )
    server.enqueue(MockResponse(code = 204))

    bookmarkSync().syncAll(account)

    val _ = server.takeRequest(1, TimeUnit.SECONDS)
    val delete = server.takeRequest(1, TimeUnit.SECONDS)!!
    assertEquals("DELETE", delete.method)
    assertEquals("/api/v1/audiobooks/42/bookmarks/$uuid", delete.url.encodedPath)
    assertEquals(emptyMap(), synced.data.first())
  }

  @Test
  fun `a failed bookmark fetch does not delete local bookmarks`() = runTest {
    val uuid = Uuid.parse("123e4567-e89b-12d3-a456-426614174003")
    synced.updateData { mapOf("${book.id.value}#$uuid" to "Keep me") }
    coEvery { bookmarkRepo.bookmarks(book.content) } returns
      listOf(
        Bookmark(
          bookId = book.id,
          chapterId = chapters[0].id,
          title = "Keep me",
          time = 5_000,
          addedAt = Instant.fromEpochMilliseconds(0),
          id = Bookmark.Id(uuid),
        ),
      )
    server.enqueue(MockResponse(code = 500))

    bookmarkSync().syncAll(account)

    coVerify(exactly = 0) { bookmarkRepo.deleteBookmark(any()) }
  }

  private fun bookmarkSync(): BookOrbitBookmarkSync {
    val store = AccountStore(MemoryDataStore<Account?>(account))
    return BookOrbitBookmarkSync(
      http = AudiobookshelfHttp(store, OkHttpClient()),
      bookRepository = MemoryBookRepository(book),
      bookmarkRepo = bookmarkRepo,
      syncedBookmarksStore = SyncedBookmarksStore(synced),
    )
  }
}
