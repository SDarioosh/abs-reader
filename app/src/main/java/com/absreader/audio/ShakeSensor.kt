package com.absreader.audio

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Listens to the accelerometer for a shake ([ShakeDetector]), only while [start]ed: the player
 * starts it while a sleep timer runs and stops it otherwise, so the sensor isn't kept on. Callbacks
 * come on the main thread.
 */
class ShakeSensor(context: Context, private val onShake: () -> Unit) : SensorEventListener {
    private val app = context.applicationContext
    private val sensors = app.getSystemService(SensorManager::class.java)
    private val accelerometer: Sensor? = sensors?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val detector = ShakeDetector()
    private var listening = false

    val available: Boolean get() = accelerometer != null

    fun start() {
        if (listening) return
        val sensor = accelerometer ?: return
        detector.reset()
        listening = sensors?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI) == true
    }

    fun stop() {
        if (!listening) return
        sensors?.unregisterListener(this)
        listening = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.values.size < 3) return
        if (detector.onReading(event.values[0], event.values[1], event.values[2], SystemClock.elapsedRealtime())) onShake()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** A short buzz, so the listener knows the shake was taken without looking. */
    fun buzz() {
        runCatching {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                app.getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                app.getSystemService(Vibrator::class.java)
            }
            vibrator?.takeIf { it.hasVibrator() }?.vibrate(VibrationEffect.createOneShot(BUZZ_MS, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private companion object {
        const val BUZZ_MS = 80L
    }
}
