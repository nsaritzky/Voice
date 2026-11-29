package voice.core.audiobookshelf.api

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.ResponseBody
import voice.core.audiobookshelf.audiobookshelfJson

internal val AUDIO_FORMATS = listOf("m4b", "mp3", "m4a", "opus", "ogg", "flac")

internal fun audioFormatFilter() =
  BookOrbitFilterGroup(
    rules =
      listOf(
        BookOrbitFilterRule(
          field = "format",
          operator = "includesAny",
          value = AUDIO_FORMATS,
        ),
      ),
  )

@Serializable
internal data class BookOrbitServerIdentity(
  val product: String = "",
  val protocolVersion: Int = 0,
  val instanceId: String? = null,
)

@Serializable
internal data class BookOrbitSetupStatus(
  val needsSetup: Boolean = false,
  val allowRegistration: Boolean = false,
)

@Serializable
internal data class BookOrbitLoginOptions(
  val passwordLoginEnabled: Boolean = true,
  val oidcProviders: List<BookOrbitOidcProvider> = emptyList(),
)

@Serializable
internal data class BookOrbitOidcProvider(
  val slug: String,
  val displayName: String,
  val enabled: Boolean = true,
  val clientId: String,
  val scopes: String = "openid profile email",
)

@Serializable
internal data class BookOrbitOidcStateResponse(
  val state: String,
  val authorizationEndpoint: String = "",
)

@Serializable
internal data class BookOrbitOidcCallbackRequest(
  val code: String,
  val codeVerifier: String,
  val redirectUri: String,
  val nonce: String,
  val state: String,
  @EncodeDefault val clientKind: String = "native",
  val deviceLabel: String? = null,
)

@Serializable
internal data class BookOrbitOidcCallbackResponse(
  val mode: String = "",
  val accessToken: String? = null,
  val refreshToken: String? = null,
  val user: BookOrbitUser? = null,
)

@Serializable
internal data class OAuthTokenResponse(
  @SerialName("access_token") val accessToken: String? = null,
  @SerialName("refresh_token") val refreshToken: String? = null,
  @SerialName("expires_in") val expiresIn: Long? = null,
)

@Serializable
internal data class BookOrbitLoginRequest(
  val username: String,
  val password: String,
  @EncodeDefault val clientKind: String = "native",
  val deviceLabel: String? = null,
)

@Serializable
internal data class BookOrbitLoginResponse(
  val accessToken: String? = null,
  val refreshToken: String? = null,
  val user: BookOrbitUser,
)

@Serializable internal data class BookOrbitUser(val id: Long, val username: String)

@Serializable internal data class BookOrbitRefreshRequest(val refreshToken: String)

@Serializable
internal data class BookOrbitRefreshResponse(
  val accessToken: String? = null,
  val refreshToken: String? = null,
)

@Serializable
internal data class BookOrbitLibrary(
  val id: Long,
  val name: String,
  val allowedFormats: List<String> = emptyList(),
)

@Serializable
internal data class BookOrbitBookQuery(
  val filter: BookOrbitFilterGroup? = null,
  val sort: List<BookOrbitSortSpec> = emptyList(),
  val pagination: BookOrbitPagination,
)

@Serializable
internal data class BookOrbitFilterGroup(
  @EncodeDefault val type: String = "group",
  @EncodeDefault val join: String = "AND",
  val rules: List<BookOrbitFilterRule>,
)

@Serializable
internal data class BookOrbitFilterRule(
  @EncodeDefault val type: String = "rule",
  val field: String,
  val operator: String,
  val value: List<String>,
)

@Serializable internal data class BookOrbitSortSpec(val field: String, val dir: String)

@Serializable internal data class BookOrbitPagination(val page: Int, val size: Int)

@Serializable
internal data class BookOrbitBooksPage(
  val items: List<BookOrbitBookCard> = emptyList(),
  val total: Int = 0,
  val bookTotal: Int? = null,
)

@Serializable
internal data class BookOrbitBookCard(
  val id: Long,
  val libraryId: Long? = null,
  val status: String = "present",
  val title: String? = null,
  val authors: List<String> = emptyList(),
  val narrators: List<String> = emptyList(),
  val genres: List<String> = emptyList(),
  val seriesName: String? = null,
  val seriesIndex: String? = null,
  val seriesMemberships: List<BookOrbitSeriesMembership>? = null,
  val files: List<BookOrbitFileRef> = emptyList(),
  val readingProgress: Double? = null,
  val readStatus: BookOrbitReadStatus? = null,
  val addedAt: String = "",
  val updatedAt: String? = null,
  val coverVersion: String = "",
  val hasCover: Boolean = false,
)

@Serializable
internal data class BookOrbitSeriesMembership(
  val seriesName: String,
  val seriesIndex: String? = null,
  val unit: String? = null,
  val volumeIndex: String? = null,
  val expectedBookCount: Int? = null,
)

@Serializable
internal data class BookOrbitFileRef(
  val id: Long,
  val format: String? = null,
  val role: String = "",
  val sizeBytes: Long? = null,
)

@Serializable
internal data class BookOrbitReadStatus(val status: String = "", val updatedAt: String = "")

@Serializable
internal data class BookOrbitBookDetail(
  val id: Long,
  val seriesName: String? = null,
  val seriesIndex: String? = null,
  val seriesMemberships: List<BookOrbitSeriesMembership>? = null,
)

@Serializable
internal data class BookOrbitManifest(
  val revision: String,
  val book: BookOrbitManifestBook,
  val assets: List<BookOrbitManifestAsset>,
  val chapters: List<BookOrbitManifestChapter> = emptyList(),
  val totalDurationMs: Long = 0L,
)

@Serializable
internal data class BookOrbitManifestBook(
  val id: Long,
  val title: String,
  val authors: List<String> = emptyList(),
  val narrators: List<String> = emptyList(),
  val hasCover: Boolean = false,
)

@Serializable
internal data class BookOrbitManifestAsset(
  val assetId: String,
  val fileId: Long,
  val sequence: Int,
  val format: String,
  val durationMs: Long? = null,
  val sizeBytes: Long? = null,
  val etag: String = "",
)

@Serializable
internal data class BookOrbitManifestChapter(
  val id: String = "",
  val title: String = "",
  val assetId: String = "",
  val sequence: Int = 0,
  val startMs: Long = 0L,
  val endMs: Long = 0L,
  val assetOffsetMs: Long = 0L,
)

@Serializable
internal data class BookOrbitPlaybackState(
  val assetId: String,
  val positionMs: Long,
  val percentage: Double = 0.0,
  val completed: Boolean = false,
  val capturedAt: String,
  val revision: Int,
  val manifestRevision: String,
)

@Serializable
internal data class PutBookOrbitPlaybackState(
  val assetId: String,
  val positionMs: Long,
  val capturedAt: String,
  val operationId: String,
  val baseRevision: Int,
  val manifestRevision: String,
)

@Serializable
internal data class BookOrbitBookmark(
  val id: String,
  val bookId: Long,
  val positionMs: Long,
  val chapterId: String? = null,
  val title: String = "",
  val note: String? = null,
  val createdAt: String = "",
  val updatedAt: String = "",
)

@Serializable
internal data class CreateBookOrbitBookmark(
  val clientId: String,
  val positionMs: Long,
  val title: String,
)

@Serializable internal data class UpdateBookOrbitBookmark(val title: String)

@Serializable
internal data class SaveBookOrbitSession(
  val sessionId: String,
  val startedAt: String,
  val endedAt: String,
  val durationSeconds: Int,
  val progressDelta: Double? = null,
  val endProgress: Double? = null,
  @EncodeDefault val sessionType: String = "listen",
  @EncodeDefault val source: String = "android",
)

internal fun ResponseBody?.toBookOrbitPlaybackState(): BookOrbitPlaybackState? {
  val text = this?.string().orEmpty()
  if (text.isBlank() || text == "null") return null
  return audiobookshelfJson.decodeFromString<BookOrbitPlaybackState>(text)
}
