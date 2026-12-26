package com.sarotech.sarovidpro.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import kotlin.math.abs

/**
 * Dual-purpose Gyro EIS:
 * 1. Real-time low-latency EMA high-pass jitter compensation (for 10% crop GPU EIS).
 * 2. Ultra-lightweight sidecar .gyro recording (0% lag) for optional two-pass Post EIS.
 */
class GyroEisHelper(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    @Volatile var offsetX: Float = 0f
        private set
    @Volatile var offsetY: Float = 0f
        private set

    private var smoothX = 0f
    private var smoothY = 0f
    private var lastTimestampNs = 0L

    private var logWriter: BufferedWriter? = null
    @Volatile private var isLogging = false
    var lastGyroFile: File? = null
        private set

    fun start() {
        gyroSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun stop() {
        stopLogging()
        sensorManager.unregisterListener(this)
    }

    fun startLogging(outputFile: File) {
        try {
            lastGyroFile = outputFile
            logWriter = BufferedWriter(FileWriter(outputFile))
            logWriter?.write("timestamp_ns,gx,gy,gz\n")
            isLogging = true
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun stopLogging() {
        isLogging = false
        try {
            logWriter?.flush()
            logWriter?.close()
        } catch (_: Exception) {
        } finally {
            logWriter = null
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_GYROSCOPE) return
        val gx = event.values[0]
        val gy = event.values[1]
        val gz = event.values[2]

        if (isLogging) {
            try {
                logWriter?.write("${event.timestamp},$gx,$gy,$gz\n")
            } catch (_: Exception) {
            }
        }

        if (lastTimestampNs != 0L) {
            val dt = (event.timestamp - lastTimestampNs) * 1e-9f
            if (dt in 0.0001f..0.1f) {
                // High-pass shake isolation with smooth decay back to center
                val rawDx = gy * dt * 0.35f
                val rawDy = gx * dt * 0.35f

                smoothX = (smoothX + rawDx) * 0.88f
                smoothY = (smoothY + rawDy) * 0.88f

                // Clamp within 5% UV margin (10% total crop budget)
                offsetX = if (abs(smoothX) < 0.0005f) 0f else smoothX.coerceIn(-0.045f, 0.045f)
                offsetY = if (abs(smoothY) < 0.0005f) 0f else smoothY.coerceIn(-0.045f, 0.045f)
            }
        }
        lastTimestampNs = event.timestamp
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
