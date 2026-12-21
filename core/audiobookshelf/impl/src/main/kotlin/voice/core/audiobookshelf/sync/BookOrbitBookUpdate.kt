package voice.core.audiobookshelf.sync

import dev.zacsweers.metro.Inject
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import retrofit2.HttpException
import voice.core.audiobookshelf.ServerBookEdit
import voice.core.audiobookshelf.ServerEdit
import voice.core.audiobookshelf.ServerKind
import voice.core.audiobookshelf.account.AccountStore
import voice.core.audiobookshelf.account.instanceKey
import voice.core.audiobookshelf.api.BookOrbitSeriesMembership
import voice.core.audiobookshelf.bookOrbitRef
import voice.core.audiobookshelf.http.AudiobookshelfHttp
import voice.core.data.BookId
import voice.core.data.repo.BookRepository
import voice.core.logging.api.Logger

private val SERIES_INDEX_REGEX = Regex("^\\d+(?:\\.\\d+)?$")

@Inject
internal class BookOrbitBookUpdate(
  private val http: AudiobookshelfHttp,
  private val accountStore: AccountStore,
  private val bookRepository: BookRepository,
) {

  suspend fun update(
    bookId: BookId,
    edit: ServerBookEdit,
  ): ServerEdit {
    val ref = bookId.bookOrbitRef ?: return ServerEdit.Failed
    val account =
      accountStore.data.first()?.takeUnless { it.needsLogin } ?: return ServerEdit.Failed
    if (account.kind != ServerKind.BookOrbit || account.instanceKey != ref.instanceKey) {
      return ServerEdit.Failed
    }
    val title = edit.title?.trim()?.takeIf { it.isNotEmpty() }
    // format: Voice shows the authors of a server book joined by commas
    val authors = edit.author?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
    val series = edit.series?.trim()
    val part = edit.part?.trim().orEmpty()
    if (series != null && part.isNotEmpty() && !part.matches(SERIES_INDEX_REGEX)) {
      return ServerEdit.Failed
    }
    if (series != null && part.length > 20) return ServerEdit.Failed
    return try {
      val api = http.authenticatedBookOrbitApi(account.serverUrl)
      val update =
        JsonObject(
          buildMap<String, JsonElement> {
            if (title != null) this["title"] = JsonPrimitive(title)
            if (authors != null) this["authors"] = JsonArray(authors.map(::JsonPrimitive))
            if (series != null) {
              val detail = api.bookDetail(ref.bookId)
              val shown = bookRepository.get(bookId)?.content?.metadata?.series
              val memberships = detail.seriesMemberships.orEmpty()
              val replaced = memberships.firstOrNull {
                it.seriesName.equals(shown, ignoreCase = true)
              }
              val others = memberships.filter {
                it != replaced && !it.seriesName.equals(series, ignoreCase = true)
              }
              val edited =
                series
                  .takeIf { it.isNotEmpty() }
                  ?.let {
                    BookOrbitSeriesMembership(
                      seriesName = it,
                      seriesIndex = part.takeIf(String::isNotEmpty),
                    )
                  }
              this["seriesName"] = edited?.seriesName?.let(::JsonPrimitive) ?: JsonNull
              this["seriesIndex"] = edited?.seriesIndex?.let(::JsonPrimitive) ?: JsonNull
              this["seriesMemberships"] =
                JsonArray(
                  (listOfNotNull(edited) + others).map { membership ->
                    JsonObject(
                      mapOf(
                        "seriesName" to JsonPrimitive(membership.seriesName),
                        "seriesIndex" to (membership.seriesIndex?.let(::JsonPrimitive) ?: JsonNull),
                        "unit" to (membership.unit?.let(::JsonPrimitive) ?: JsonNull),
                        "volumeIndex" to (membership.volumeIndex?.let(::JsonPrimitive) ?: JsonNull),
                        "expectedBookCount" to
                          (membership.expectedBookCount?.let(::JsonPrimitive) ?: JsonNull),
                      ),
                    )
                  },
                )
            }
          },
        )
      val response = api.updateMetadata(ref.bookId, update)
      when {
        response.isSuccessful -> {
          bookRepository.updateBook(bookId) { content ->
            var metadata = content.metadata
            if (title != null) metadata = metadata.copy(name = title)
            if (authors != null) {
              metadata = metadata.copy(author = authors.joinToString().ifEmpty { null })
            }
            if (series != null) {
              metadata =
                metadata.copy(
                  series = series.takeIf { it.isNotEmpty() },
                  part = part.takeIf { it.isNotEmpty() },
                )
            }
            content.copy(metadata = metadata)
          }
          ServerEdit.Saved
        }
        response.code() == 403 || response.code() == 409 -> ServerEdit.NotAllowed
        else -> {
          Logger.w("Could not save the book: HTTP ${response.code()}")
          ServerEdit.Failed
        }
      }
    } catch (_: IOException) {
      ServerEdit.Unreachable
    } catch (e: HttpException) {
      if (e.code() == 403 || e.code() == 409) ServerEdit.NotAllowed else ServerEdit.Failed
    } catch (e: SerializationException) {
      Logger.w(e, "The server answered in an unexpected way")
      ServerEdit.Failed
    }
  }
}
