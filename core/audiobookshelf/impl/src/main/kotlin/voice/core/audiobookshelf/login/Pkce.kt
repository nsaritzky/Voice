package voice.core.audiobookshelf.login

import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.io.encoding.Base64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import voice.core.audiobookshelf.audiobookshelfJson

internal const val OAUTH_REDIRECT_URI = "bookorbit://oauth2-callback"
private val ACCEPTED_SCHEMES = setOf("bookorbit", "voice")
private const val ACCEPTED_HOST = "oauth2-callback"

private val secureRandom = SecureRandom()
private val urlBase64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

internal data class PkcePair(
  val codeVerifier: String,
  val codeChallenge: String,
)

internal fun generatePkce(): PkcePair {
  val verifier = generateRandomToken(32)
  val digest = MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray())
  return PkcePair(
    codeVerifier = verifier,
    codeChallenge = urlBase64.encode(digest),
  )
}

internal fun generateRandomToken(byteCount: Int = 16): String {
  val bytes = ByteArray(byteCount)
  secureRandom.nextBytes(bytes)
  return urlBase64.encode(bytes)
}

internal fun parseRedirectCallback(rawUri: String): Map<String, String>? {
  val uri =
    try {
      URI(rawUri)
    } catch (_: IllegalArgumentException) {
      return null
    }
  val scheme = uri.scheme?.lowercase() ?: return null
  val host = uri.host?.lowercase() ?: return null
  if (scheme !in ACCEPTED_SCHEMES || host != ACCEPTED_HOST) return null
  return buildMap {
    parseUrlParameters(uri.rawFragment, this)
    parseUrlParameters(uri.rawQuery, this)
  }
}

private fun parseUrlParameters(
  raw: String?,
  target: MutableMap<String, String>,
) {
  if (raw.isNullOrBlank()) return
  for (entry in raw.split('&')) {
    if (entry.isEmpty()) continue
    val parts = entry.split('=', limit = 2)
    val name = decodeComponent(parts[0]) ?: continue
    if (name.isEmpty()) continue
    val value = if (parts.size > 1) decodeComponent(parts[1]) ?: continue else ""
    target[name] = value
  }
}

private fun decodeComponent(value: String): String? =
  try {
    URLDecoder.decode(value, "UTF-8")
  } catch (_: IllegalArgumentException) {
    null
  }

internal fun jwtExpiryEpochMs(token: String): Long? {
  val payloadSegment = token.split('.').getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
  val decoded =
    try {
      Base64.UrlSafe.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)
        .decode(payloadSegment)
        .decodeToString()
    } catch (_: IllegalArgumentException) {
      return null
    }
  val json =
    try {
      audiobookshelfJson.decodeFromString<JsonObject>(decoded)
    } catch (_: Exception) {
      return null
    }
  val expSeconds = json["exp"]?.jsonPrimitive?.longOrNull ?: return null
  return expSeconds * 1000L
}
