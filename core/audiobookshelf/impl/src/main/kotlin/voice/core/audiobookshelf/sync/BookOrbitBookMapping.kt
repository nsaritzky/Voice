package voice.core.audiobookshelf.sync

import kotlin.time.Clock
import kotlin.time.Instant
import voice.core.audiobookshelf.BookOrbitIds
import voice.core.audiobookshelf.api.BookOrbitBookCard
import voice.core.audiobookshelf.api.BookOrbitManifest
import voice.core.audiobookshelf.api.BookOrbitSeriesMembership
import voice.core.data.BookContent
import voice.core.data.BookMetadata
import voice.core.data.Chapter
import voice.core.data.MarkData

// format: the durations of the tracks and the chapters don't line up to the millisecond
private const val BOUNDARY_TOLERANCE_MS = 500L

internal fun parseIsoInstantOrZero(value: String): Instant =
  runCatching { Instant.parse(value) }.getOrNull() ?: Instant.fromEpochMilliseconds(0)

internal fun parseIsoInstantOrNow(value: String): Instant =
  runCatching { Instant.parse(value) }.getOrNull() ?: Clock.System.now()

internal fun BookOrbitBookCard.stamp(): String {
  return listOf(
      updatedAt ?: addedAt,
      coverVersion,
      title.orEmpty(),
      authors.joinToString(","),
      narrators.joinToString(","),
      genres.joinToString(","),
      seriesName.orEmpty(),
      seriesIndex.orEmpty(),
      seriesMemberships.orEmpty().joinToString(",") { membership ->
        listOf(
            membership.seriesName,
            membership.seriesIndex,
            membership.unit,
            membership.volumeIndex,
            membership.expectedBookCount,
          )
          .joinToString(":")
      },
      files.joinToString(",") { "${it.id}:${it.format}:${it.sizeBytes}" },
    )
    .joinToString("\u0000")
}

internal fun BookOrbitManifest.chapters(
  instanceKey: String,
  coverStampMs: Long,
): List<Chapter> {
  val sortedAssets = assets.sortedBy { it.sequence }
  val sortedChapters = chapters.sortedBy { it.startMs }
  var trackStartMs = 0L
  return sortedAssets.map { asset ->
    val durationMs =
      (asset.durationMs?.takeIf { it > 0 }
          ?: if (sortedAssets.size == 1 && totalDurationMs > 0) totalDurationMs else 1L)
        .coerceAtLeast(1L)
    val trackEndMs = trackStartMs + durationMs
    val running = sortedChapters.lastOrNull { it.startMs <= trackStartMs + BOUNDARY_TOLERANCE_MS }
    val startingInside = sortedChapters.filter {
      it.startMs > trackStartMs + BOUNDARY_TOLERANCE_MS &&
        it.startMs < trackEndMs - BOUNDARY_TOLERANCE_MS
    }
    val marks = buildList {
      if (running != null) add(MarkData(startMs = 0, name = running.title))
      startingInside.forEach { chapter ->
        add(MarkData(startMs = chapter.startMs - trackStartMs, name = chapter.title))
      }
    }
    val chapter =
      Chapter(
        id =
          BookOrbitIds.chapterId(instanceKey, book.id, asset.sequence, asset.assetId, asset.fileId),
        name =
          marks.singleOrNull()?.name?.takeIf { it.isNotBlank() } ?: "Track ${asset.sequence + 1}",
        duration = durationMs,
        fileLastModified = Instant.fromEpochMilliseconds(coverStampMs),
        fileSize = asset.sizeBytes ?: 0L,
        markData = marks,
      )
    trackStartMs = trackEndMs
    chapter
  }
}

internal fun BookOrbitBookCard.toBookContent(
  instanceKey: String,
  manifest: BookOrbitManifest,
  chapters: List<Chapter>,
  existing: BookContent?,
  previousChapters: List<Chapter> = emptyList(),
): BookContent {
  val chapterIds = chapters.map { it.id }
  val position =
    existing?.let { content ->
      if (content.currentChapter in chapterIds) {
        BookPosition(content.currentChapter, content.positionInChapter)
      } else {
        previousChapters
          .positionInBook(content.currentChapter, content.positionInChapter)
          ?.let(chapters::positionAt)
      }
    } ?: BookPosition(chapterIds.first(), 0L)
  val membership = seriesMemberships?.shown(existing?.metadata?.series)
  return BookContent(
    id = BookOrbitIds.bookId(instanceKey, id),
    playbackSpeed = existing?.playbackSpeed ?: 1F,
    skipSilence = existing?.skipSilence ?: false,
    isActive = true,
    lastPlayedAt = existing?.lastPlayedAt ?: Instant.fromEpochMilliseconds(0),
    addedAt = existing?.addedAt ?: parseIsoInstantOrZero(addedAt),
    chapters = chapterIds,
    currentChapter = position.chapterId,
    positionInChapter =
      position.positionInChapter.coerceIn(
        0,
        chapters.first { it.id == position.chapterId }.duration,
      ),
    gain = existing?.gain ?: 0F,
    metadata =
      BookMetadata(
        name =
          title?.takeIf { it.isNotBlank() }
            ?: manifest.book.title.takeIf { it.isNotBlank() }
            ?: chapters.first().name
            ?: id.toString(),
        author =
          (authors.ifEmpty { manifest.book.authors }).joinToString(", ").takeIf { it.isNotBlank() },
        album = null,
        title = null,
        genre = genres.joinToString(", ").takeIf { it.isNotBlank() },
        narrator =
          (narrators.ifEmpty { manifest.book.narrators }).joinToString(", ").takeIf {
            it.isNotBlank()
          },
        series =
          membership?.seriesName?.takeIf { it.isNotBlank() }
            ?: seriesName?.takeIf { it.isNotBlank() },
        part =
          membership?.seriesIndex?.takeIf { it.isNotBlank() }
            ?: seriesIndex?.takeIf { it.isNotBlank() },
        cover = null,
        fileLastModified = null,
      ),
    serverLibraryId = libraryId?.toString(),
    markedCompletedAt = existing?.markedCompletedAt,
    startedBeforeMark = existing?.startedBeforeMark ?: false,
  )
}

private fun List<BookOrbitSeriesMembership>.shown(current: String?): BookOrbitSeriesMembership? {
  return firstOrNull { it.seriesName.equals(current, ignoreCase = true) } ?: firstOrNull()
}
