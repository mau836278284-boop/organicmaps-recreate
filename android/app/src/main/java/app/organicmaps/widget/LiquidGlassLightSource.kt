package app.organicmaps.widget

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.hypot

/**
 * Provides a smoothed 2D light direction driven by device gravity/tilt so Liquid Glass
 * specular rim lobes and internal reflections respond subtly to phone angle.
 */
internal object LiquidGlassLightSource : SensorEventListener {
    private const val DEFAULT_LX = -0.52f
    private const val DEFAULT_LY = -0.85f
    private const val ALPHA = 0.14f

    @Volatile
    var lightX: Float = DEFAULT_LX
        private set

    @Volatile
    var lightY: Float = DEFAULT_LY
        private set

    private var sensorManager: SensorManager? = null
    private val listeners = LinkedHashSet<() -> Unit>()
    private var registered = false

    fun register(context: Context, onLightChanged: () -> Unit) {
        listeners.add(onLightChanged)
        if (!registered && !LiquidGlassHelper.areAnimationsReduced(context)) {
            val sm = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val sensor = sm?.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (sm != null && sensor != null) {
                sensorManager = sm
                registered = sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
            }
        }
    }

    fun unregister(onLightChanged: () -> Unit) {
        listeners.remove(onLightChanged)
        if (listeners.isEmpty() && registered) {
            sensorManager?.unregisterListener(this)
            registered = false
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val gx = event.values[0]
        val gy = event.values[1]
        // Map gravity vector to upper-side illumination direction (flipped Y for screen coordinates)
        var targetX = DEFAULT_LX - (gx / 9.81f) * 0.45f
        var targetY = DEFAULT_LY + ((gy - 5.0f) / 9.81f) * 0.35f
        val len = hypot(targetX, targetY)
        if (len > 0.001f) {
            targetX /= len
            targetY /= len
        } else {
            targetX = DEFAULT_LX
            targetY = DEFAULT_LY
        }

        val nx = lightX + (targetX - lightX) * ALPHA
        val ny = lightY + (targetY - lightY) * ALPHA
        val nLen = hypot(nx, ny)
        val finalX = if (nLen > 0.001f) nx / nLen else DEFAULT_LX
        val finalY = if (nLen > 0.001f) ny / nLen else DEFAULT_LY

        if (kotlin.math.abs(finalX - lightX) > 0.008f || kotlin.math.abs(finalY - lightY) > 0.008f) {
            lightX = finalX
            lightY = finalY
            for (cb in listeners.toList()) {
                cb()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
