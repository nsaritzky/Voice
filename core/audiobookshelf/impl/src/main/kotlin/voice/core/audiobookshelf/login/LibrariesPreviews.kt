package voice.core.audiobookshelf.login

import android.content.Context
import dev.zacsweers.metro.Inject
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import okhttp3.Request
import retrofit2.HttpException
import voice.core.audiobookshelf.AudiobookshelfLibrary
import voice.core.audiobookshelf.LibrariesPreview
import voice.core.audiobookshelf.ServerKind
import voice.core.audiobookshelf.account.Account
import voice.core.audiobookshelf.account.instanceKey
import voice.core.audiobookshelf.api.AUDIO_FORMATS
import voice.core.audiobookshelf.api.BookOrbitBookQuery
import voice.core.audiobookshelf.api.BookOrbitPagination
import voice.core.audiobookshelf.api.audioFormatFilter
import voice.core.audiobookshelf.http.AudiobookshelfHttp
import voice.core.logging.api.Logger

@Inject
internal class LibrariesPreviews(
  private val http: AudiobookshelfHttp,
  private val context: Context,
) {

  suspend fun load(
    account: Account,
    stored: Boolean,
  ): LibrariesPreview? =
    withContext(Dispatchers.IO) {
      try {
        when (account.kind) {
          ServerKind.Audiobookshelf -> loadAudiobookshelf(account, stored)
          ServerKind.BookOrbit -> loadBookOrbit(account, stored)
        }
      } catch (_: IOException) {
        null
      } catch (e: HttpException) {
        Logger.w(e, "Could not load the libraries: HTTP ${e.code()}")
        null
      } catch (e: SerializationException) {
        Logger.w(e, "Could not load the libraries")
        null
      }
    }

  private suspend fun loadAudiobookshelf(
    account: Account,
    stored: Boolean,
  ): LibrariesPreview {
    val api =
      if (stored) {
        http.authenticatedApi(account.serverUrl)
      } else {
        http.forAccount(account)
      }
    val libraries = api.libraries().libraries.filter { it.mediaType == "book" }
    val firstItems = libraries.associate { library ->
      library.id to api.libraryItems(libraryId = library.id, limit = 8, page = 0)
    }
    val covers =
      firstItems.values
        .flatMap { it.results }
        .filter { it.media.coverPath != null }
        .take(5)
        .mapNotNull { item -> downloadCover(account, item.id, stored) }
    return LibrariesPreview(
      libraries =
        libraries.map { library ->
          AudiobookshelfLibrary(
            id = library.id,
            name = library.name,
            bookCount = firstItems[library.id]?.total ?: 0,
          )
        },
      covers = covers,
    )
  }

  private suspend fun loadBookOrbit(
    account: Account,
    stored: Boolean,
  ): LibrariesPreview {
    val api =
      if (stored) {
        http.authenticatedBookOrbitApi(account.serverUrl)
      } else {
        http.bookOrbitForAccount(account)
      }
    val libraries =
      api.libraries().filter { library ->
        library.allowedFormats.isEmpty() ||
          library.allowedFormats.any { it.lowercase() in AUDIO_FORMATS }
      }
    val firstPages = libraries.associate { library ->
      library.id to
        api.libraryBooks(
          libraryId = library.id,
          query =
            BookOrbitBookQuery(
              filter = audioFormatFilter(),
              pagination = BookOrbitPagination(page = 0, size = 8),
            ),
        )
    }
    val covers =
      firstPages.values
        .flatMap { it.items }
        .filter { it.hasCover }
        .distinctBy { it.id }
        .take(5)
        .mapNotNull { book -> downloadBookOrbitCover(account, book.id, stored) }
    return LibrariesPreview(
      libraries =
        libraries.map { library ->
          AudiobookshelfLibrary(
            id = library.id.toString(),
            name = library.name,
            bookCount = firstPages[library.id]?.let { page -> page.bookTotal ?: page.total } ?: 0,
          )
        },
      covers = covers,
    )
  }

  private fun downloadCover(
    account: Account,
    itemId: String,
    stored: Boolean,
  ): File? {
    val folder = File(context.cacheDir, "audiobookshelfPreview").apply { mkdirs() }
    val file = File(folder, "$itemId.jpg")
    if (file.exists()) return file
    val url = "${account.serverUrl}api/items/$itemId/cover?width=400&format=jpeg"
    return download(account, stored, url, file)
  }

  private fun downloadBookOrbitCover(
    account: Account,
    bookId: Long,
    stored: Boolean,
  ): File? {
    val folder = File(context.cacheDir, "audiobookshelfPreview").apply { mkdirs() }
    val file = File(folder, "bookorbit_${account.instanceKey}_$bookId.jpg")
    if (file.exists()) return file
    val url = "${account.serverUrl}api/v1/books/$bookId/thumbnail?medium=audio"
    return download(account, stored, url, file)
  }

  private fun download(
    account: Account,
    stored: Boolean,
    url: String,
    file: File,
  ): File? {
    val request = Request.Builder().url(url).build()
    val client = if (stored) http.authenticatedClient else http.clientForAccount(account)
    return try {
      client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) return null
        file.outputStream().use { output -> response.body.byteStream().copyTo(output) }
        file
      }
    } catch (_: IOException) {
      null
    }
  }
}
