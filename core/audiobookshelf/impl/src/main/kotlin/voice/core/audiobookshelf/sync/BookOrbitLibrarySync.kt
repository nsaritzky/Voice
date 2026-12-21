package voice.core.audiobookshelf.sync

import dev.zacsweers.metro.Inject
import kotlin.time.Clock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import voice.core.audiobookshelf.BookOrbitIds
import voice.core.audiobookshelf.account.Account
import voice.core.audiobookshelf.account.AccountStore
import voice.core.audiobookshelf.account.BookOrbitBooksStore
import voice.core.audiobookshelf.account.BookOrbitStoredBook
import voice.core.audiobookshelf.account.instanceKey
import voice.core.audiobookshelf.api.BookOrbitApi
import voice.core.audiobookshelf.api.BookOrbitBookCard
import voice.core.audiobookshelf.api.BookOrbitBookQuery
import voice.core.audiobookshelf.api.BookOrbitPagination
import voice.core.audiobookshelf.api.audioFormatFilter
import voice.core.audiobookshelf.http.AudiobookshelfHttp
import voice.core.data.Book
import voice.core.data.BookContent
import voice.core.data.CustomMetadata
import voice.core.data.isRemote
import voice.core.data.repo.BookContentRepo
import voice.core.data.repo.BookRepository
import voice.core.data.repo.BookmarkRepo
import voice.core.data.repo.ChapterRepo
import voice.core.logging.api.Logger

private const val BOOKORBIT_PAGE_SIZE = 200
private const val BOOKORBIT_DETAILS_CHUNK_SIZE = 50

@Inject
internal class BookOrbitLibrarySync(
  private val http: AudiobookshelfHttp,
  private val contentRepo: BookContentRepo,
  private val bookRepository: BookRepository,
  private val chapterRepo: ChapterRepo,
  private val bookmarkRepo: BookmarkRepo,
  private val accountStore: AccountStore,
  private val bookOrbitBooksStore: BookOrbitBooksStore,
) {

  @IgnorableReturnValue
  suspend fun sync(account: Account): List<BookOrbitBookCard> {
    val api = http.authenticatedBookOrbitApi(account.serverUrl)
    val cards =
      account.libraryIds
        .mapNotNull { it.toLongOrNull() }
        .flatMap { libraryId -> allBooks(api, libraryId) }
    val items = cards.filter { it.status != "missing" }
    // format: the server flags books whose files it can't reach right now, their books stay as they
    // are
    val flagged =
      cards
        .filter { it.status == "missing" }
        .map { BookOrbitIds.bookId(account.instanceKey, it.id) }
        .toSet()

    val stored = bookOrbitBooksStore.data.first()
    val changed = items.filter { item ->
      val bookId = BookOrbitIds.bookId(account.instanceKey, item.id)
      val content = contentRepo.get(bookId)
      val storedBook = stored[bookId.value]
      content == null ||
        storedBook == null ||
        storedBook.cardStamp != item.stamp() ||
        chapterRepo.get(content.chapters.first()) == null
    }
    Logger.d("BookOrbit has ${items.size} books, ${changed.size} of them changed")

    changed.chunked(BOOKORBIT_DETAILS_CHUNK_SIZE).forEach { books -> store(api, account, books) }

    val onServer = items.map { BookOrbitIds.bookId(account.instanceKey, it.id) }.toSet()
    val libraryOf = cards.associate { card ->
      BookOrbitIds.bookId(account.instanceKey, card.id) to card.libraryId?.toString()
    }
    val remote = contentRepo.all().filter { it.id.isRemote }
    // compat: a backup leaves out the cover files of older versions, the cover then loads from the
    // server
    val missingCovers = remote.filter { it.metadata.cover?.exists() == false }.map { it.id }.toSet()
    fun BookContent.synced(): BookContent {
      val active = if (id in flagged) isActive else id in onServer
      return copy(
        isActive = active,
        serverLibraryId = libraryOf[id] ?: serverLibraryId,
        metadata = if (id in missingCovers) metadata.copy(cover = null) else metadata,
      )
    }
    val outdated = remote.filter { it.synced() != it }.map { it.id }
    bookRepository.updateBooks(outdated.toSet()) { it.synced() }
    val libraryNames = api.libraries().associate { it.id.toString() to it.name }
    accountStore.updateData { it?.copy(libraryNames = libraryNames) }
    return cards
  }

  private suspend fun allBooks(
    api: BookOrbitApi,
    libraryId: Long,
  ): List<BookOrbitBookCard> {
    val books = mutableListOf<BookOrbitBookCard>()
    var page = 0
    while (true) {
      val response =
        try {
          api.libraryBooks(
            libraryId = libraryId,
            query =
              BookOrbitBookQuery(
                filter = audioFormatFilter(),
                pagination = BookOrbitPagination(page = page, size = BOOKORBIT_PAGE_SIZE),
              ),
          )
        } catch (e: HttpException) {
          // format: a library that was deleted or that the user can't see anymore has no books for
          // Voice
          if (e.code() == 404 || e.code() == 403) {
            Logger.d("A selected library is gone: HTTP ${e.code()}")
            return emptyList()
          }
          throw e
        }
      books += response.items.map { it.copy(libraryId = libraryId) }
      val total = response.bookTotal ?: response.total
      if (response.items.size < BOOKORBIT_PAGE_SIZE || books.size >= total) break
      page++
    }
    return books
  }

  private suspend fun store(
    api: BookOrbitApi,
    account: Account,
    items: List<BookOrbitBookCard>,
  ) {
    val storedBooks = mutableMapOf<String, BookOrbitStoredBook>()
    val stored = bookOrbitBooksStore.data.first()
    items.forEach { item ->
      val bookId = BookOrbitIds.bookId(account.instanceKey, item.id)
      val existing = contentRepo.get(bookId)
      val storedBook = stored[bookId.value]
      val manifest =
        try {
          api.manifest(item.id)
        } catch (e: HttpException) {
          // format: the book lost its audio files
          if (e.code() == 404) return@forEach
          throw e
        }
      val coverStampMs =
        when {
          storedBook == null ->
            parseIsoInstantOrNow(item.updatedAt ?: item.addedAt).toEpochMilliseconds()
          storedBook.coverVersion != item.coverVersion ->
            maxOf(Clock.System.now().toEpochMilliseconds(), storedBook.coverStampMs + 1)
          else -> storedBook.coverStampMs
        }
      val chapters = manifest.chapters(account.instanceKey, coverStampMs)
      if (chapters.isEmpty()) return@forEach
      val previousChapters = existing?.chapters?.mapNotNull { chapterRepo.get(it) }.orEmpty()
      val content =
        skipBrokenBookOrbit {
          val candidate =
            item.toBookContent(
              instanceKey = account.instanceKey,
              manifest = manifest,
              chapters = chapters,
              existing = existing,
              previousChapters = previousChapters,
            )
          @Suppress("RETURN_VALUE_NOT_USED") Book(candidate, chapters, CustomMetadata(candidate.id))
          candidate
        } ?: return@forEach
      chapterRepo.put(chapters)
      withContext(NonCancellable) {
        if (existing == null) {
          contentRepo.put(content)
        } else {
          bookRepository.updateBook(bookId) { current ->
            skipBrokenBookOrbit {
              item.toBookContent(
                instanceKey = account.instanceKey,
                manifest = manifest,
                chapters = chapters,
                existing = current,
                previousChapters = previousChapters,
              )
            } ?: current
          }
          existing.metadata.cover?.delete()
          // guard: the books point at the new files right away, their bookmarks have to follow
          moveBookmarks(bookmarkRepo, existing, previousChapters, chapters)
        }
      }
      storedBooks[bookId.value] =
        BookOrbitStoredBook(
          cardStamp = item.stamp(),
          coverVersion = item.coverVersion,
          coverStampMs = coverStampMs,
          manifestRevision = manifest.revision,
        )
    }
    if (storedBooks.isNotEmpty()) {
      bookOrbitBooksStore.updateData { it + storedBooks }
    }
  }

  private inline fun <T> skipBrokenBookOrbit(block: () -> T): T? =
    try {
      block()
    } catch (e: IllegalStateException) {
      Logger.w(e, "Skipping a server book")
      null
    } catch (e: IllegalArgumentException) {
      Logger.w(e, "Skipping a server book")
      null
    }
}
