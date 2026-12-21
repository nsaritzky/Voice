package voice.core.audiobookshelf.sync

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.io.IOException
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException
import retrofit2.Response
import voice.core.audiobookshelf.account.Account
import voice.core.audiobookshelf.account.SyncedBookmarksStore
import voice.core.audiobookshelf.account.instanceKey
import voice.core.audiobookshelf.api.BookOrbitApi
import voice.core.audiobookshelf.api.BookOrbitBookmark
import voice.core.audiobookshelf.api.CreateBookOrbitBookmark
import voice.core.audiobookshelf.api.UpdateBookOrbitBookmark
import voice.core.audiobookshelf.bookOrbitRef
import voice.core.audiobookshelf.http.AudiobookshelfHttp
import voice.core.data.Book
import voice.core.data.BookId
import voice.core.data.Bookmark
import voice.core.data.isRemote
import voice.core.data.markForPosition
import voice.core.data.repo.BookRepository
import voice.core.data.repo.BookmarkRepo

@SingleIn(AppScope::class)
@Inject
internal class BookOrbitBookmarkSync(
  private val http: AudiobookshelfHttp,
  private val bookRepository: BookRepository,
  private val bookmarkRepo: BookmarkRepo,
  private val syncedBookmarksStore: SyncedBookmarksStore,
) {

  private val mutex = Mutex()

  suspend fun syncAll(account: Account): Unit = mutex.withLock {
    val api = http.authenticatedBookOrbitApi(account.serverUrl)
    val synced = syncedBookmarksStore.data.first().toMutableMap()
    bookRepository
      .all()
      .filter { it.id.isRemote && it.content.isActive }
      .forEach { book ->
        val ref = book.id.bookOrbitRef ?: return@forEach
        if (ref.instanceKey != account.instanceKey) return@forEach
        syncBook(api, book, ref.bookId, synced)
      }
    syncedBookmarksStore.updateData { synced.toMap() }
  }

  suspend fun syncBook(
    account: Account,
    bookId: BookId,
  ): Unit = mutex.withLock {
    val book = bookRepository.get(bookId) ?: return@withLock
    val ref = book.id.bookOrbitRef ?: return@withLock
    if (ref.instanceKey != account.instanceKey) return@withLock
    val api = http.authenticatedBookOrbitApi(account.serverUrl)
    val synced = syncedBookmarksStore.data.first().toMutableMap()
    syncBook(api, book, ref.bookId, synced)
    syncedBookmarksStore.updateData { synced.toMap() }
  }

  private suspend fun syncBook(
    api: BookOrbitApi,
    book: Book,
    bookId: Long,
    synced: MutableMap<String, String>,
  ) {
    val server =
      try {
        api.bookmarks(bookId)
      } catch (_: IOException) {
        return
      } catch (_: HttpException) {
        return
      }
    val local = bookmarkRepo.bookmarks(book.content).associateBy { it.id.value.toString() }
    val onServer = server.associateBy { it.uuidOrNull()?.toString() }

    onServer.forEach { (uuid, bookmark) ->
      if (uuid == null || uuid in local) return@forEach
      val key = key(book.id, uuid)
      if (key in synced) {
        if (api.deleteBookmark(bookId, bookmark.id).isSuccessfulOrGoneOnBookOrbit()) synced -= key
      } else {
        bookmarkRepo.addBookmark(book.bookmarkAt(bookmark))
        synced[key] = bookmark.title
      }
    }

    local.forEach { (uuid, bookmark) ->
      val key = key(book.id, uuid)
      val serverBookmark = onServer[uuid]
      val title = bookmark.title?.takeIf { it.isNotBlank() } ?: book.bookOrbitMarkNameAt(bookmark)
      val syncedTitle = synced[key]
      when {
        serverBookmark != null -> {
          val serverTitle = serverBookmark.title
          synced[key] =
            when {
              syncedTitle == null || serverTitle == title -> title
              title == syncedTitle -> {
                bookmarkRepo.addBookmark(bookmark.copy(title = serverTitle))
                serverTitle
              }
              serverTitle == syncedTitle -> {
                val response =
                  api.updateBookmark(bookId, serverBookmark.id, UpdateBookOrbitBookmark(title))
                if (!response.isSuccessful) return@forEach
                title
              }
              else -> {
                val response =
                  api.updateBookmark(bookId, serverBookmark.id, UpdateBookOrbitBookmark(title))
                if (!response.isSuccessful) return@forEach
                title
              }
            }
        }
        syncedTitle != null -> {
          bookmarkRepo.deleteBookmark(bookmark.id)
          synced -= key
        }
        else -> {
          val response =
            api.createBookmark(
              bookId,
              CreateBookOrbitBookmark(
                clientId = uuid,
                positionMs = book.positionOf(bookmark),
                title = title,
              ),
            )
          if (response.isSuccessful) synced[key] = title
        }
      }
    }
  }

  private fun key(
    bookId: BookId,
    uuid: String,
  ): String = "${bookId.value}#$uuid"
}

private fun BookOrbitBookmark.uuidOrNull(): Uuid? = Uuid.parseOrNull(id)

private fun Response<Unit>.isSuccessfulOrGoneOnBookOrbit(): Boolean = isSuccessful || code() == 404

private fun Book.positionOf(bookmark: Bookmark): Long {
  val chapterStart = chapters.takeWhile { it.id != bookmark.chapterId }.sumOf { it.duration }
  return chapterStart + bookmark.time
}

private fun Book.bookmarkAt(bookmark: BookOrbitBookmark): Bookmark {
  val position = positionAt(bookmark.positionMs)
  return Bookmark(
    bookId = id,
    chapterId = position.chapterId,
    title = bookmark.title.takeIf { it.isNotBlank() },
    time = position.positionInChapter,
    addedAt =
      parseIsoInstantOrZero(bookmark.createdAt).takeIf { it.toEpochMilliseconds() > 0 }
        ?: Clock.System.now(),
    id = Bookmark.Id(bookmark.uuidOrNull() ?: Uuid.random()),
  )
}

/**
 * format: The server needs a title, and the chapter tells most about where an untitled bookmark is.
 */
private fun Book.bookOrbitMarkNameAt(bookmark: Bookmark): String {
  val chapter = chapters.firstOrNull { it.id == bookmark.chapterId }
  return chapter?.markForPosition(bookmark.time)?.name?.takeIf { it.isNotBlank() }
    ?: chapter?.name?.takeIf { it.isNotBlank() }
    ?: name
}
