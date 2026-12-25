package voice.core.playback.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class DynamicRewindTest {

  @Test
  fun `negative elapsed returns 3 seconds`() {
    assertEquals(expected = 3.seconds, actual = dynamicRewindAmount((-5).seconds))
  }

  @Test
  fun `zero elapsed returns 3 seconds`() {
    assertEquals(expected = 3.seconds, actual = dynamicRewindAmount(0.seconds))
  }

  @Test
  fun `elapsed scales linearly over 4 hours`() {
    assertEquals(expected = 9_750.milliseconds, actual = dynamicRewindAmount(1.hours))
    assertEquals(expected = 16_500.milliseconds, actual = dynamicRewindAmount(2.hours))
    assertEquals(expected = 23_250.milliseconds, actual = dynamicRewindAmount(3.hours))
  }

  @Test
  fun `4 hours elapsed returns 30 seconds`() {
    assertEquals(expected = 30.seconds, actual = dynamicRewindAmount(4.hours))
  }

  @Test
  fun `past 4 hours clamps to 30 seconds`() {
    assertEquals(expected = 30.seconds, actual = dynamicRewindAmount(10.hours))
  }
}
