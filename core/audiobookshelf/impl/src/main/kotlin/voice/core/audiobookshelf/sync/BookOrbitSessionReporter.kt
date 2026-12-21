package voice.core.audiobookshelf.sync

import android.os.SystemClock
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import java.io.IOException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import voice.core.audiobookshelf.ServerKind
import voice.core.audiobookshelf.account.Account
import voice.core.audiobookshelf.account.AccountStore
import voice.core.audiobookshelf.api.SaveBookOrbitSession
import voice.core.audiobookshelf.bookOrbitRef
import voice.core.audiobookshelf.bookOrbitTrackRef
import voice.core.audiobookshelf.http.AudiobookshelfHttp
import voice.core.data.BookId
import voice.core.data.ChapterId
import voice.core.data.repo.BookRepository
import voice.core.data.store.CurrentBookStore
import voice.core.logging.api.Logger
import voice.core.playback.PlayerController
import voice.core.playback.overlay
import voice.core.playback.playstate.PlayStateManager

private val BOOKORBIT_REPORT_INTERVAL = 30.seconds
private val BOOKORBIT_CLOSE_AFTER_PAUSE = 10.minutes

/**
 * format: Tells BookOrbit what is played, so its listening stats fill up and the position stays
 * current while the book plays. The [BookOrbitProgressSync] sends the position after a pause.
 */
@SingleIn(AppScope::class)
@Inject
internal class BookOrbitSessionReporter(
  private val http: AudiobookshelfHttp,
  private val accountStore: AccountStore,
  private val currentBookStore: CurrentBookStore,
  private val bookRepository: BookRepository,
  private val playStateManager: PlayStateManager,
  private val bookOrbitProgressSync: BookOrbitProgressSync,
  private val playerController: PlayerController,
) {

  private data class Session(
    val id: String,
    val bookId: BookId,
    val chapterId: ChapterId,
    val fileId: Long,
    val startedAt: Instant,
    val durationMs: Long,
    val startPositionMs: Long,
    var positionMs: Long,
    var accumulatedMs: Long,
  )

  private val mutex = Mutex()
  private var session: Session? = null

  fun start(scope: CoroutineScope) {
    scope.launch {
      combine(
          playStateManager.playStateFlow,
          currentBookStore.data,
          bookRepository.flow(),
        ) { playState, bookId, books ->
          playState to (bookId to books.firstOrNull { it.id == bookId }?.currentChapter?.id)
        }
        .distinctUntilChanged()
        .collectLatest { (playState, active) ->
          val bookId = active.first
          if (bookId == null || bookId.bookOrbitRef == null) {
            close()
            return@collectLatest
          }
          if (playState == PlayStateManager.PlayState.Playing(bookId)) {
            var reportedAt = SystemClock.elapsedRealtime()
            try {
              while (true) {
                delay(BOOKORBIT_REPORT_INTERVAL)
                val now = SystemClock.elapsedRealtime()
                report(bookId, listenedMs = now - reportedAt)
                reportedAt = now
              }
            } finally {
              withContext(NonCancellable) {
                val listenedMs = SystemClock.elapsedRealtime() - reportedAt
                // order: the position of the pause is written a moment after the pause itself
                delay(500.milliseconds)
                report(bookId, listenedMs)
              }
            }
          } else {
            delay(BOOKORBIT_CLOSE_AFTER_PAUSE)
            close()
          }
        }
    }
  }

  private suspend fun report(
    bookId: BookId,
    listenedMs: Long,
  ) = mutex.withLock {
    val account = accountStore.data.first()?.takeUnless { it.needsLogin } ?: return@withLock
    if (account.kind != ServerKind.BookOrbit) return@withLock
    val stored = bookRepository.get(bookId) ?: return@withLock
    val book = playerController.livePlaybackState(bookId)?.let(stored::overlay) ?: stored
    val chapter = book.currentChapter
    val track = chapter.id.bookOrbitTrackRef ?: return@withLock
    val current = session
    if (current != null && (current.bookId != bookId || current.chapterId != chapter.id)) {
      sendSession(account, current)
      session = null
    }
    if (session == null) {
      session =
        Session(
          id = Uuid.random().toString(),
          bookId = bookId,
          chapterId = chapter.id,
          fileId = track.fileId,
          startedAt = Clock.System.now(),
          durationMs = book.duration.coerceAtLeast(1),
          startPositionMs = book.position,
          positionMs = book.position,
          accumulatedMs = 0,
        )
    }
    val active = session ?: return@withLock
    active.accumulatedMs += listenedMs
    active.positionMs = book.position
    @Suppress("RETURN_VALUE_NOT_USED") bookOrbitProgressSync.push(account, bookId)
    sendSession(account, active)
  }

  private suspend fun sendSession(
    account: Account,
    session: Session,
  ) {
    val now = Clock.System.now()
    val endedAt = if (now < session.startedAt) session.startedAt else now
    val wallClockSeconds = (endedAt - session.startedAt).inWholeSeconds
    val durationSeconds = (session.accumulatedMs / 1000).coerceIn(0L, wallClockSeconds).toInt()
    if (durationSeconds < 10) return
    val startProgress =
      (session.startPositionMs.toDouble() / session.durationMs * 100.0).coerceIn(0.0, 100.0)
    val endProgress =
      (session.positionMs.toDouble() / session.durationMs * 100.0).coerceIn(0.0, 100.0)
    try {
      @Suppress("RETURN_VALUE_NOT_USED")
      http
        .authenticatedBookOrbitApi(account.serverUrl)
        .saveSession(
          session.fileId,
          SaveBookOrbitSession(
            sessionId = session.id,
            startedAt = session.startedAt.toString(),
            endedAt = endedAt.toString(),
            durationSeconds = durationSeconds,
            progressDelta = endProgress - startProgress,
            endProgress = endProgress,
            sessionType = "listen",
            source = "android",
          ),
        )
    } catch (_: IOException) {} catch (e: HttpException) {
      Logger.w(e, "Could not send a listening session: HTTP ${e.code()}")
    }
  }

  private suspend fun close() = mutex.withLock {
    session = null
  }
}
