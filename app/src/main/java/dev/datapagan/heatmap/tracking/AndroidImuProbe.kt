package dev.datapagan.heatmap.tracking

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

private const val IMU_PERIOD_US = 8_000

/**
 * Register independently before ARCore starts: this mitigated repeated tracking drops on an S24+.
 * See https://github.com/google-ar/arcore-android-sdk/issues/1799. No values are read or retained.
 */
internal fun imuProbe(context: Context): ImuProbe =
    ImuProbe(SystemClock::elapsedRealtime) { kind, delivered ->
        val manager = context.getSystemService(SensorManager::class.java) ?: return@ImuProbe null
        val type =
            when (kind) {
                ImuKind.ACCEL -> Sensor.TYPE_ACCELEROMETER_UNCALIBRATED
                ImuKind.GYRO -> Sensor.TYPE_GYROSCOPE_UNCALIBRATED
            }
        val sensor = manager.getDefaultSensor(type) ?: return@ImuProbe null
        val listener =
            object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) = delivered()

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
        var registered = false
        try {
            registered =
                manager.registerListener(
                    listener,
                    sensor,
                    IMU_PERIOD_US,
                    Handler(Looper.getMainLooper()),
                )
            if (registered) ({ manager.unregisterListener(listener) }) else null
        } finally {
            if (!registered) runCatching { manager.unregisterListener(listener) }
        }
    }
