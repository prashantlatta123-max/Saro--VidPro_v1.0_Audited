package com.sarotech.sarovidpro.camera

import android.hardware.camera2.params.RggbChannelVector
import kotlin.math.ln
import kotlin.math.pow

/**
 * Handles iPhone-style Zero-Jerk Exposure Damping (EMA)
 * and accurate Kelvin-to-RGGB White Balance mapping for Pro Mode.
 */
class SmoothExposureController {

    private var smoothedEvSteps: Float = 0f
    private val dampingAlpha = 0.14f // Smooth transition across ~15-20 frames

    fun updateSmoothEv(targetEvSteps: Float): Int {
        smoothedEvSteps += dampingAlpha * (targetEvSteps - smoothedEvSteps)
        return Math.round(smoothedEvSteps)
    }

    fun resetEv(evSteps: Float = 0f) {
        smoothedEvSteps = evSteps
    }

    /**
     * Converts Kelvin color temperature (2500K - 8000K) to Camera2 RggbChannelVector.
     */
    fun kelvinToRggb(kelvin: Int): RggbChannelVector {
        val temp = (kelvin.coerceIn(2500, 8000)) / 100.0
        val red: Double
        val green: Double
        val blue: Double

        if (temp <= 66.0) {
            red = 255.0
            green = (99.4708025861 * ln(temp) - 161.1195681661).coerceIn(0.0, 255.0)
            blue = if (temp <= 19.0) {
                0.0
            } else {
                (138.5177312231 * ln(temp - 10.0) - 305.0447927307).coerceIn(0.0, 255.0)
            }
        } else {
            red = (329.698727446 * (temp - 60.0).pow(-0.1332047592)).coerceIn(0.0, 255.0)
            green = (288.1221695283 * (temp - 60.0).pow(-0.0755148492)).coerceIn(0.0, 255.0)
            blue = 255.0
        }

        // Convert to inverse gain factors for white balance compensation
        val rGain = (255.0 / red.coerceAtLeast(30.0)).toFloat().coerceIn(0.8f, 3.0f)
        val gGain = (255.0 / green.coerceAtLeast(30.0)).toFloat().coerceIn(0.8f, 2.5f)
        val bGain = (255.0 / blue.coerceAtLeast(30.0)).toFloat().coerceIn(0.8f, 3.0f)

        return RggbChannelVector(rGain, gGain, gGain, bGain)
    }
}
