package dev.vtlinh.noveldownloader

import android.content.Context
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager

/* Shaking the phone, which restarts the sleep timer. The reader listens for
   it while reading aloud, and the settings page while its tester is shown:
   the level tried out there has to be the one the reader goes by. */
object Shake {

    const val ENABLED_KEY = "shakeEnabled"
    const val LEVEL_KEY = "shakeLevel"

    fun level(prefs: SharedPreferences): Int = prefs.getInt(LEVEL_KEY, 5).coerceIn(1, 10)

    /* Is this movement a shake at a level from 1 to 10? What is left of the
       acceleration once gravity is off has to pass a fifth of the level. */
    fun passes(x: Float, y: Float, z: Float, level: Int): Boolean {
        val g = Math.sqrt((x * x + y * y + z * z).toDouble()) - SensorManager.GRAVITY_EARTH
        return Math.abs(g) > level / 5f
    }

    /* Calls `onShake` for each one until the returned function is called; null
       when the phone has no motion sensor. */
    fun watch(ctx: Context, level: () -> Int, onShake: () -> Unit): (() -> Unit)? {
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return null
        val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return null
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                if (passes(e.values[0], e.values[1], e.values[2], level())) onShake()
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }
        sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_GAME)
        return { sm.unregisterListener(listener) }
    }
}
