package voice.core.audiobookshelf.sync

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.io.IOException
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import retrofit2.HttpException
import retrofit2.Response
import voice.core.audiobookshelf.account.Account
import voice.core.audiobookshelf.account.BookOrbitBooksStore
import voice.core.audiobookshelf.account.SyncedProgress
import voice.core.audiobookshelf.account.SyncedProgressStore
import voice.core.audiobookshelf.account.instanceKey
import voice.core.audiobookshelf.api.BookOrbitApi
import voice.core.audiobookshelf.api.BookOrbitBookCard
import voice.core.audiobookshelf.api.BookOrbitPlaybackState
import voice.core.audiobookshelf.api.PutBookOrbitPlaybackState
import voice.core.audiobookshelf.api.toBookOrbitPlaybackState
import voice.core.audiobookshelf.bookOrbitRef
import voice.core.audiobookshelf.bookOrbitTrackRef
import voice.core.audiobookshelf.http.AudiobookshelfHttp
import voice.core.data.Book
import voice.core.data.BookCategory
import voice.core.data.BookContent
import voice.core.data.BookId
import voice.core.data.ListeningEvent
import voice.core.data.category
import voice.core.data.isRemote
import voice.core.data.repo.BookRepository
import voice.core.data.repo.ChapterRepo
import voice.core.logging.api.Logger
import voice.core.playback.PlayerController
import voice.core.playback.overlay
import voice.core.playback.playstate.PlayStateManager

/**
 * Keeps the position of BookOrbit books in step with the server. BookOrbit numbers every change, so
 * a conflicting position is re-read before it is sent again.
 */
@SingleIn(AppScope::class)
@Inject
internal class BookOrbitProgressSync(
  private val http: AudiobookshelfHttp,
  private val bookRepository: BookRepository,
  private val chapterRepo: ChapterRepo,
  private val syncedProgressStore: SyncedProgressStore,
  private val bookOrbitBooksStore: BookOrbitBooksStore,
  private val playStateManager: PlayStateManager,
  private val playerController: PlayerController,
) {

  private val mutex = Mutex()

  suspend fun syncAll(
    account: Account,
    cardsByBookId: Map<Long, BookOrbitBookCard>,
  ): Unit = mutex.withLock {
    val api = http.authenticatedBookOrbitApi(account.serverUrl)
    val syncedProgress = syncedProgressStore.data.first()
    val changes = BookOrbitChanges()
    bookRepository
      .all()
      .filter { it.id.isRemote && it.content.isActive }
      .forEach { stale ->
        val ref = stale.id.bookOrbitRef ?: return@forEach
        if (ref.instanceKey != account.instanceKey) return@forEach
        val book = bookRepository.get(stale.id) ?: return@forEach
        val card = cardsByBookId[ref.bookId]
        sync(account, api, book, ref.bookId, syncedProgress[book.id.value], card, changes)
      }
    bookRepository.updateBooks(changes.positions.keys) { changes.positions.getValue(it.id)(it) }
    if (changes.synced.isNotEmpty()) {
      syncedProgressStore.updateData { it + changes.synced }
    }
  }

  /**
   * Sends the position of [bookId] if it moved since it was last synced. Returns whether the server
   * is up to date.
   */
  suspend fun push(
    account: Account,
    bookId: BookId,
  ): Boolean = mutex.withLock {
    val book = bookRepository.get(bookId) ?: return@withLock true
    val synced = syncedProgressStore.data.first()[bookId.value]
    if (!book.movedAwayFromBookOrbit(synced) || book.id.bookOrbitRef == null) return@withLock true
    val sent = send(account, book)
    if (sent != null) remember(bookId, sent)
    sent != null
  }

  suspend fun forget(bookIds: Set<BookId>) {
    val keys = bookIds.map { it.value }.toSet()
    syncedProgressStore.updateData { it - keys }
  }

  private suspend fun sync(
    account: Account,
    api: BookOrbitApi,
    book: Book,
    bookId: Long,
    synced: SyncedProgress?,
    card: BookOrbitBookCard?,
    changes: BookOrbitChanges,
  ) {
    val localChanged = book.movedAwayFromBookOrbit(synced)
    if (
      synced == null &&
        !localChanged &&
        card != null &&
        (card.readingProgress == null || card.readingProgress == 0.0) &&
        card.readStatus == null
    ) {
      return
    }
    val server =
      try {
        val response = api.playbackState(bookId)
        if (!response.isSuccessful) return
        response.body().toBookOrbitPlaybackState()
      } catch (_: IOException) {
        return
      } catch (_: HttpException) {
        return
      } catch (_: SerializationException) {
        return
      }
    val serverLastUpdate =
      server?.let { parseIsoInstantOrZero(it.capturedAt).toEpochMilliseconds() } ?: 0
    if (server == null && synced != null && synced.positionMs > 0 && !localChanged) {
      resetToStart(book)
      changes.synced[book.id.value] =
        SyncedProgress(
          positionMs = 0,
          finished = false,
          serverLastUpdate = 0,
          revision = 0,
          manifestRevision = synced.manifestRevision,
        )
      return
    }
    val serverPositionMs = server?.let { book.serverPositionMs(it) }
    val serverProgress =
      if (server != null && serverPositionMs != null) {
        SyncedProgress(
          positionMs = serverPositionMs,
          finished = server.completed,
          serverLastUpdate = serverLastUpdate,
          revision = server.revision,
          manifestRevision = server.manifestRevision,
        )
      } else {
        null
      }
    val serverChanged =
      server != null &&
        serverProgress != null &&
        serverLastUpdate > (synced?.serverLastUpdate ?: -1) &&
        (synced == null || serverProgress.differsFromBookOrbit(synced))
    if (
      server != null &&
        synced != null &&
        !serverChanged &&
        serverLastUpdate > synced.serverLastUpdate
    ) {
      changes.synced[book.id.value] =
        synced.copy(
          serverLastUpdate = serverLastUpdate,
          revision = server.revision,
          manifestRevision = server.manifestRevision,
        )
    }

    when {
      serverChanged && !localChanged -> applyServer(book, serverProgress, changes)
      serverChanged && localChanged -> {
        if (
          isPlaying(book.id) || book.content.lastPlayedAt.toEpochMilliseconds() > serverLastUpdate
        ) {
          send(account, book)?.let {
            changes.synced[book.id.value] = it
          }
        } else {
          applyServer(book, serverProgress, changes)
        }
      }
      localChanged -> {
        send(account, book)?.let {
          changes.synced[book.id.value] = it
        }
      }
    }
  }

  private suspend fun applyServer(
    book: Book,
    server: SyncedProgress,
    changes: BookOrbitChanges,
  ) {
    if (isPlaying(book.id)) {
      // what plays here is newer than anything on the server
      return
    }
    if (book.movedAwayFromBookOrbit(server)) {
      val position = book.positionAt(server.positionMs)
      Logger.d("Taking over the position ${server.positionMs} from the server")
      val live = playerController.livePlaybackState(book.id)
      if (live != null) {
        playerController.setPosition(
          time = position.positionInChapter,
          id = position.chapterId,
          source = ListeningEvent.Source.OtherDevice,
        )
      }
      changes.positions[book.id] = { content ->
        // a pause, a seek or a play since then is newer
        if (
          content.currentChapter != book.content.currentChapter ||
            content.positionInChapter != book.content.positionInChapter ||
            content.lastPlayedAt != book.content.lastPlayedAt
        ) {
          content
        } else {
          content.copy(
            currentChapter = position.chapterId,
            positionInChapter = position.positionInChapter,
            lastPlayedAt =
              maxOf(content.lastPlayedAt, Instant.fromEpochMilliseconds(server.serverLastUpdate)),
          )
        }
      }
    }
    changes.synced[book.id.value] = server
  }

  private suspend fun send(
    account: Account,
    stored: Book,
  ): SyncedProgress? {
    // while the book plays, the stored position lags behind
    val book =
      playerController.livePlaybackState(stored.id)?.takeIf { it.isPlaying }?.let(stored::overlay)
        ?: stored
    val ref = book.id.bookOrbitRef ?: return null
    val synced = syncedProgressStore.data.first()[book.id.value]
    return try {
      val api = http.authenticatedBookOrbitApi(account.serverUrl)
      val manifestRevision =
        synced?.manifestRevision
          ?: bookOrbitBooksStore.data.first()[book.id.value]?.manifestRevision
          ?: api.manifest(ref.bookId).revision
      if (book.position == 0L && synced != null && synced.positionMs > 0) {
        val response = api.deletePlaybackState(ref.bookId)
        if (response.isSuccessful || response.code() == 404) {
          val progress =
            SyncedProgress(
              positionMs = 0,
              finished = false,
              serverLastUpdate = Clock.System.now().toEpochMilliseconds(),
              revision = 0,
              manifestRevision = manifestRevision,
            )
          remember(book.id, progress)
          return progress
        }
      }
      val response =
        putOnce(api, book, ref.bookId, manifestRevision, synced?.revision ?: 0) ?: return null
      when {
        response.isSuccessful -> response.body()?.let { body -> book.syncedProgress(body) }
        response.code() == 409 -> resolveConflict(api, book, ref.bookId, manifestRevision)
        response.code() == 412 -> resolvePrecondition(account, api, book, ref.bookId, synced)
        else -> {
          Logger.w("Could not send the progress: HTTP ${response.code()}")
          null
        }
      }
    } catch (_: IOException) {
      null
    } catch (_: HttpException) {
      null
    } catch (_: SerializationException) {
      null
    }
  }

  private suspend fun resolveConflict(
    api: BookOrbitApi,
    book: Book,
    bookId: Long,
    manifestRevision: String,
  ): SyncedProgress? {
    val stateResponse = api.playbackState(bookId)
    if (!stateResponse.isSuccessful) return null
    val server = stateResponse.body().toBookOrbitPlaybackState() ?: return null
    val capturedAtMs = Clock.System.now().toEpochMilliseconds()
    val serverChangedAt = parseIsoInstantOrZero(server.capturedAt).toEpochMilliseconds()
    return if (
      isPlaying(book.id) ||
        maxOf(book.content.lastPlayedAt.toEpochMilliseconds(), capturedAtMs) >= serverChangedAt
    ) {
      val response = putOnce(api, book, bookId, manifestRevision, server.revision)
      if (response != null && response.isSuccessful) {
        response.body()?.let { body -> book.syncedProgress(body) }
      } else {
        null
      }
    } else {
      applyServerNow(book, server)?.also { remember(book.id, it) }
    }
  }

  private suspend fun resolvePrecondition(
    account: Account,
    api: BookOrbitApi,
    book: Book,
    bookId: Long,
    synced: SyncedProgress?,
  ): SyncedProgress? {
    val manifest = api.manifest(bookId)
    val stored = bookOrbitBooksStore.data.first()[book.id.value]
    val coverStampMs = stored?.coverStampMs ?: Clock.System.now().toEpochMilliseconds()
    val chapters = manifest.chapters(account.instanceKey, coverStampMs)
    if (chapters.isEmpty()) return null
    chapterRepo.put(chapters)
    val position =
      book.chapters
        .positionInBook(book.content.currentChapter, book.content.positionInChapter)
        ?.let(chapters::positionAt) ?: BookPosition(chapters.first().id, 0L)
    bookRepository.updateBook(book.id) { content ->
      content.copy(
        chapters = chapters.map { it.id },
        currentChapter = position.chapterId,
        positionInChapter =
          position.positionInChapter.coerceIn(
            0,
            chapters.first { it.id == position.chapterId }.duration,
          ),
      )
    }
    bookOrbitBooksStore.updateData { store ->
      val entry = store[book.id.value]
      if (entry == null) store
      else store + (book.id.value to entry.copy(manifestRevision = manifest.revision))
    }
    val refreshed = bookRepository.get(book.id) ?: return null
    val response = putOnce(api, refreshed, bookId, manifest.revision, synced?.revision ?: 0)
    return if (response != null && response.isSuccessful) {
      response.body()?.let { body -> refreshed.syncedProgress(body) }
    } else {
      null
    }
  }

  private suspend fun putOnce(
    api: BookOrbitApi,
    book: Book,
    bookId: Long,
    manifestRevision: String,
    baseRevision: Int,
  ): Response<BookOrbitPlaybackState>? {
    val point = book.playbackPoint() ?: return null
    return api.putPlaybackState(
      bookId,
      PutBookOrbitPlaybackState(
        assetId = point.first,
        positionMs = point.second,
        capturedAt = Clock.System.now().toString(),
        operationId = Uuid.random().toString(),
        baseRevision = baseRevision,
        manifestRevision = manifestRevision,
      ),
    )
  }

  private suspend fun applyServerNow(
    book: Book,
    server: BookOrbitPlaybackState,
  ): SyncedProgress? {
    val positionMs = book.serverPositionMs(server) ?: return null
    val progress =
      SyncedProgress(
        positionMs = positionMs,
        finished = server.completed,
        serverLastUpdate = parseIsoInstantOrZero(server.capturedAt).toEpochMilliseconds(),
        revision = server.revision,
        manifestRevision = server.manifestRevision,
      )
    if (isPlaying(book.id) || !book.movedAwayFromBookOrbit(progress)) return progress
    val position = book.positionAt(positionMs)
    val live = playerController.livePlaybackState(book.id)
    if (live != null) {
      playerController.setPosition(
        time = position.positionInChapter,
        id = position.chapterId,
        source = ListeningEvent.Source.OtherDevice,
      )
    }
    bookRepository.updateBook(book.id) { content ->
      if (
        content.currentChapter != book.content.currentChapter ||
          content.positionInChapter != book.content.positionInChapter ||
          content.lastPlayedAt != book.content.lastPlayedAt
      ) {
        content
      } else {
        content.copy(
          currentChapter = position.chapterId,
          positionInChapter = position.positionInChapter,
          lastPlayedAt =
            maxOf(content.lastPlayedAt, Instant.fromEpochMilliseconds(progress.serverLastUpdate)),
        )
      }
    }
    return progress
  }

  private suspend fun resetToStart(book: Book) {
    val first = book.chapters.first()
    val live = playerController.livePlaybackState(book.id)
    if (live != null) {
      playerController.setPosition(
        time = 0,
        id = first.id,
        source = ListeningEvent.Source.OtherDevice,
      )
    }
    bookRepository.updateBook(book.id) { content ->
      if (
        content.currentChapter != book.content.currentChapter ||
          content.positionInChapter != book.content.positionInChapter ||
          content.lastPlayedAt != book.content.lastPlayedAt
      ) {
        content
      } else {
        content.copy(currentChapter = first.id, positionInChapter = 0)
      }
    }
  }

  private fun Book.playbackPoint(): Pair<String, Long>? {
    val finished = category == BookCategory.FINISHED || isFinished
    val chapter = if (finished) chapters.last() else currentChapter
    val assetId = chapter.id.bookOrbitTrackRef?.assetId ?: return null
    val positionMs =
      if (finished) chapter.duration else content.positionInChapter.coerceIn(0, chapter.duration)
    return assetId to positionMs
  }

  private fun Book.serverPositionMs(server: BookOrbitPlaybackState): Long? {
    if (server.completed) return duration
    val index = chapters.indexOfFirst { it.id.bookOrbitTrackRef?.assetId == server.assetId }
    if (index == -1) return null
    val chapter = chapters[index]
    return chapters.take(index).sumOf { it.duration } +
      server.positionMs.coerceIn(0, chapter.duration)
  }

  private fun Book.syncedProgress(server: BookOrbitPlaybackState): SyncedProgress {
    return SyncedProgress(
      positionMs = position,
      finished = server.completed,
      serverLastUpdate = parseIsoInstantOrZero(server.capturedAt).toEpochMilliseconds(),
      revision = server.revision,
      manifestRevision = server.manifestRevision,
    )
  }

  private fun isPlaying(bookId: BookId): Boolean {
    return playStateManager.playState == PlayStateManager.PlayState.Playing(bookId)
  }

  private suspend fun remember(
    bookId: BookId,
    progress: SyncedProgress,
  ) {
    syncedProgressStore.updateData { it + (bookId.value to progress) }
  }
}

private fun Book.movedAwayFromBookOrbit(progress: SyncedProgress?): Boolean {
  if (progress == null) return position > 0
  return isFinished != progress.finished ||
    abs(position - progress.positionMs) > BOOKORBIT_POSITION_TOLERANCE_MS
}

private fun SyncedProgress.differsFromBookOrbit(other: SyncedProgress): Boolean {
  return finished != other.finished ||
    abs(positionMs - other.positionMs) > BOOKORBIT_POSITION_TOLERANCE_MS
}

private const val BOOKORBIT_POSITION_TOLERANCE_MS = 1_500

private class BookOrbitChanges {
  val synced = mutableMapOf<String, SyncedProgress>()
  val positions = mutableMapOf<BookId, (BookContent) -> BookContent>()
}
