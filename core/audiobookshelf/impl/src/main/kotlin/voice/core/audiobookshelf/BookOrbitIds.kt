package voice.core.audiobookshelf

import voice.core.data.BOOKORBIT_SCHEME
import voice.core.data.BookId
import voice.core.data.ChapterId

private const val BOOK_PREFIX = "$BOOKORBIT_SCHEME://book/"

internal object BookOrbitIds {

  fun bookId(
    instanceKey: String,
    bookId: Long,
  ): BookId = BookId("$BOOK_PREFIX$instanceKey/$bookId")

  fun chapterId(
    instanceKey: String,
    bookId: Long,
    sequence: Int,
    assetId: String,
    fileId: Long,
  ): ChapterId = ChapterId("$BOOK_PREFIX$instanceKey/$bookId/track/$sequence/$assetId/$fileId")
}

internal data class BookOrbitBookRef(
  val instanceKey: String,
  val bookId: Long,
)

internal val BookId.bookOrbitRef: BookOrbitBookRef?
  get() {
    if (!value.startsWith(BOOK_PREFIX)) return null
    val segments = value.removePrefix(BOOK_PREFIX).split('/')
    if (segments.size != 2) return null
    val instanceKey = segments[0].takeIf { it.isNotEmpty() } ?: return null
    val bookId = segments[1].toLongOrNull() ?: return null
    return BookOrbitBookRef(instanceKey = instanceKey, bookId = bookId)
  }

internal data class BookOrbitTrackRef(
  val instanceKey: String,
  val bookId: Long,
  val sequence: Int,
  val assetId: String,
  val fileId: Long,
)

internal fun bookOrbitTrackRef(uri: String): BookOrbitTrackRef? {
  if (!uri.startsWith(BOOK_PREFIX)) return null
  val segments = uri.removePrefix(BOOK_PREFIX).split('/')
  if (segments.size != 6 || segments[2] != "track") return null
  val instanceKey = segments[0].takeIf { it.isNotEmpty() } ?: return null
  val bookId = segments[1].toLongOrNull() ?: return null
  val sequence = segments[3].toIntOrNull() ?: return null
  val assetId = segments[4].takeIf { it.isNotEmpty() } ?: return null
  val fileId = segments[5].toLongOrNull() ?: return null
  return BookOrbitTrackRef(
    instanceKey = instanceKey,
    bookId = bookId,
    sequence = sequence,
    assetId = assetId,
    fileId = fileId,
  )
}

internal val ChapterId.bookOrbitTrackRef: BookOrbitTrackRef?
  get() = bookOrbitTrackRef(value)
