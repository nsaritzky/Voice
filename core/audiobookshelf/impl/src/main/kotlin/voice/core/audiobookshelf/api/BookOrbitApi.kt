package voice.core.audiobookshelf.api

import kotlinx.serialization.json.JsonObject
import okhttp3.ResponseBody
import retrofit2.Call
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path

internal interface BookOrbitApi {

  @GET("api/v1/server-identity") suspend fun serverIdentity(): Response<BookOrbitServerIdentity>

  @GET("api/v1/auth/setup-status") suspend fun setupStatus(): BookOrbitSetupStatus

  @GET("api/v1/auth/login-options") suspend fun loginOptions(): BookOrbitLoginOptions

  @POST("api/v1/auth/login")
  suspend fun login(@Body request: BookOrbitLoginRequest): BookOrbitLoginResponse

  @POST("api/v1/auth/oidc/{slug}/state")
  suspend fun oidcState(@Path("slug") slug: String): BookOrbitOidcStateResponse

  @POST("api/v1/auth/oidc/callback")
  suspend fun oidcCallback(
    @Body request: BookOrbitOidcCallbackRequest,
  ): BookOrbitOidcCallbackResponse

  @POST("api/v1/auth/refresh")
  fun refresh(@Body request: BookOrbitRefreshRequest): Call<BookOrbitRefreshResponse>

  @POST("api/v1/auth/logout")
  suspend fun logout(@Body request: BookOrbitRefreshRequest): Response<Unit>

  @GET("api/v1/auth/me") suspend fun me(): BookOrbitUser

  @GET("api/v1/libraries") suspend fun libraries(): List<BookOrbitLibrary>

  @POST("api/v1/libraries/{id}/books")
  suspend fun libraryBooks(
    @Path("id") libraryId: Long,
    @Body query: BookOrbitBookQuery,
  ): BookOrbitBooksPage

  @GET("api/v1/books/{id}") suspend fun bookDetail(@Path("id") bookId: Long): BookOrbitBookDetail

  @PATCH("api/v1/books/{id}/metadata")
  suspend fun updateMetadata(
    @Path("id") bookId: Long,
    @Body update: JsonObject,
  ): Response<ResponseBody>

  @GET("api/v1/audiobooks/{bookId}/manifest")
  suspend fun manifest(@Path("bookId") bookId: Long): BookOrbitManifest

  @GET("api/v1/audiobooks/{bookId}/playback-state")
  suspend fun playbackState(@Path("bookId") bookId: Long): Response<ResponseBody>

  @PUT("api/v1/audiobooks/{bookId}/playback-state")
  suspend fun putPlaybackState(
    @Path("bookId") bookId: Long,
    @Body body: PutBookOrbitPlaybackState,
  ): Response<BookOrbitPlaybackState>

  @DELETE("api/v1/audiobooks/{bookId}/playback-state")
  suspend fun deletePlaybackState(@Path("bookId") bookId: Long): Response<Unit>

  @GET("api/v1/audiobooks/{bookId}/bookmarks")
  suspend fun bookmarks(@Path("bookId") bookId: Long): List<BookOrbitBookmark>

  @POST("api/v1/audiobooks/{bookId}/bookmarks")
  suspend fun createBookmark(
    @Path("bookId") bookId: Long,
    @Body body: CreateBookOrbitBookmark,
  ): Response<BookOrbitBookmark>

  @PATCH("api/v1/audiobooks/{bookId}/bookmarks/{bookmarkId}")
  suspend fun updateBookmark(
    @Path("bookId") bookId: Long,
    @Path("bookmarkId") bookmarkId: String,
    @Body body: UpdateBookOrbitBookmark,
  ): Response<BookOrbitBookmark>

  @DELETE("api/v1/audiobooks/{bookId}/bookmarks/{bookmarkId}")
  suspend fun deleteBookmark(
    @Path("bookId") bookId: Long,
    @Path("bookmarkId") bookmarkId: String,
  ): Response<Unit>

  @POST("api/v1/books/files/{fileId}/sessions")
  suspend fun saveSession(
    @Path("fileId") fileId: Long,
    @Body body: SaveBookOrbitSession,
  ): Response<Unit>
}
