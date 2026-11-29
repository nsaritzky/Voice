package voice.core.audiobookshelf

import kotlinx.serialization.Serializable

@Serializable
enum class ServerKind {
  Audiobookshelf,
  BookOrbit,
}
