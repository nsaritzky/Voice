package voice.core.audiobookshelf

import coil3.ImageLoader
import coil3.Uri
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.pathSegments
import coil3.request.Options
import coil3.toUri
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import java.io.IOException
import kotlinx.coroutines.flow.first
import voice.core.audiobookshelf.account.AccountStore
import voice.core.audiobookshelf.account.instanceKey
import voice.core.audiobookshelf.http.AudiobookshelfHttp
import voice.core.data.AUDIOBOOKSHELF_SCHEME
import voice.core.data.BOOKORBIT_SCHEME

@ContributesIntoSet(AppScope::class, binding = binding<Fetcher.Factory<Uri>>())
@Inject
public class ServerCovers
internal constructor(
  private val accountStore: AccountStore,
  http: AudiobookshelfHttp,
) : Fetcher.Factory<Uri> {

  private val networkFetcher =
    OkHttpNetworkFetcherFactory(callFactory = { http.authenticatedClient })

  override fun create(
    data: Uri,
    options: Options,
    imageLoader: ImageLoader,
  ): Fetcher? {
    val bookOrbitInstanceKey: String?
    val coverUrl: (String) -> String
    when {
      data.scheme == AUDIOBOOKSHELF_SCHEME && data.authority == "item" -> {
        val itemId = data.pathSegments.firstOrNull() ?: return null
        bookOrbitInstanceKey = null
        coverUrl = { serverUrl -> "${serverUrl}api/items/$itemId/cover?width=800&format=jpeg" }
      }
      data.scheme == BOOKORBIT_SCHEME && data.authority == "book" -> {
        val instanceKey = data.pathSegments.getOrNull(0) ?: return null
        val bookId = data.pathSegments.getOrNull(1)?.toLongOrNull() ?: return null
        bookOrbitInstanceKey = instanceKey
        coverUrl = { serverUrl ->
          "${serverUrl}api/v1/books/$bookId/cover?medium=audio&size=display"
        }
      }
      else -> return null
    }
    // perf: the server address isn't part of the key, so the cache stays when it changes
    val cacheOptions = options.copy(diskCacheKey = options.diskCacheKey ?: data.toString())
    return Fetcher {
      val account = accountStore.data.first() ?: throw IOException("Signed out")
      when {
        bookOrbitInstanceKey != null -> {
          if (account.kind != ServerKind.BookOrbit || account.instanceKey != bookOrbitInstanceKey) {
            throw IOException("The book is on another server")
          }
        }
        else -> {
          if (account.kind != ServerKind.Audiobookshelf) {
            throw IOException("The book is on another server")
          }
        }
      }
      val url = coverUrl(account.serverUrl).toUri()
      val result =
        networkFetcher.create(url, cacheOptions, imageLoader)?.fetch()
          ?: throw IOException("No fetcher for the cover")
      // guard: a captive portal answers with a page, which must not stay in the cache as the cover
      if (result is SourceFetchResult && result.mimeType?.startsWith("image/") != true) {
        result.source.close()
        imageLoader.diskCache?.remove(cacheOptions.diskCacheKey!!)
        throw IOException("The server sent no image")
      }
      result
    }
  }
}
