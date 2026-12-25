package voice.core.playback.player

import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

internal val DYNAMIC_REWIND_MIN = 3.seconds
internal val DYNAMIC_REWIND_MAX = 30.seconds
internal val DYNAMIC_REWIND_MAX_ELAPSED = 4.hours

internal fun dynamicRewindAmount(elapsed: Duration): Duration {
  val fraction = (elapsed / DYNAMIC_REWIND_MAX_ELAPSED).coerceIn(0.0, 1.0)
  return DYNAMIC_REWIND_MIN + (DYNAMIC_REWIND_MAX - DYNAMIC_REWIND_MIN) * fraction
}
