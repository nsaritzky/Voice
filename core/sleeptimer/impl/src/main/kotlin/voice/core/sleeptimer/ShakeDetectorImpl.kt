package voice.core.sleeptimer

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.core.content.getSystemService
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import kotlin.time.Duration.Companion.nanoseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first

@ContributesBinding(AppScope::class)
class ShakeDetectorImpl(
  private val context: Context,
  private val sleepTimerPreferenceStore: SleepTimerPreferenceStore,
) : ShakeDetector {

  override suspend fun detect() {
    val threshold = sleepTimerPreferenceStore.data.first().shakeSensitivity.accelerationThreshold()
    val sensorManager = context.getSystemService<SensorManager>() ?: awaitCancellation()
    val accelerometer =
      sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: awaitCancellation()
    val shaken = CompletableDeferred<Unit>()
    val shakeWindow = ShakeWindow()
    val listener =
      object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
          if (shakeWindow.add(event.timestamp.nanoseconds, event.isAccelerating(threshold))) {
            shaken.complete(Unit)
          }
        }

        override fun onAccuracyChanged(
          sensor: Sensor,
          accuracy: Int,
        ) {}
      }
    sensorManager.registerListener(listener, accelerometer, SensorManager.SENSOR_DELAY_GAME)
    try {
      shaken.await()
    } finally {
      sensorManager.unregisterListener(listener)
    }
  }
}

// platform: In m/s², including gravity. Lower values get too close to gravity alone on devices
// whose accelerometer is a bit off.
private fun ShakeSensitivity.accelerationThreshold(): Float =
  when (this) {
    ShakeSensitivity.Low -> 12F
    ShakeSensitivity.Medium -> 11F
    ShakeSensitivity.High -> 10.2F
  }

private fun SensorEvent.isAccelerating(threshold: Float): Boolean {
  val (x, y, z) = values
  return x * x + y * y + z * z > threshold * threshold
}
