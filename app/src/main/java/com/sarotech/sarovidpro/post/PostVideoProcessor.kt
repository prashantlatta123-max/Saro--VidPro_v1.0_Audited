package com.sarotech.sarovidpro.post

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 10% Optional Post-Processing Engine:
 * Reads the lightweight .gyro sidecar captured with zero lag during recording,
 * computes a zero-phase forward-backward smoothed trajectory (gimbal feel),
 * and writes a smoothed motion profile ready for offline stabilization.
 */
object PostVideoProcessor {

    data class PostResult(
        val success: Boolean,
        val sampleCount: Int,
        val message: String
    )

    suspend fun runZeroPhaseGyroSmoothing(videoFile: File, gyroFile: File): PostResult =
        withContext(Dispatchers.IO) {
            if (!videoFile.exists() || !gyroFile.exists()) {
                return@withContext PostResult(false, 0, "No recent clip or gyro data found")
            }

            val timestamps = ArrayList<Long>()
            val gxList = ArrayList<Float>()
            val gyList = ArrayList<Float>()

            gyroFile.forEachLine { line ->
                if (!line.startsWith("timestamp")) {
                    val p = line.split(",")
                    if (p.size >= 4) {
                        val ts = p[0].toLongOrNull()
                        val gx = p[1].toFloatOrNull()
                        val gy = p[2].toFloatOrNull()
                        if (ts != null && gx != null && gy != null) {
                            timestamps.add(ts)
                            gxList.add(gx)
                            gyList.add(gy)
                        }
                    }
                }
            }

            if (timestamps.size < 10) {
                return@withContext PostResult(false, timestamps.size, "Clip too short for Post EIS")
            }

            // Two-pass Zero-Phase EMA (Forward + Backward = Zero Lag Shift)
            val smoothX = zeroPhaseSmooth(gxList, alpha = 0.12f)
            val smoothY = zeroPhaseSmooth(gyList, alpha = 0.12f)

            val outProfile = File(videoFile.parentFile, videoFile.nameWithoutExtension + "_stabilized.gyroprof")
            outProfile.bufferedWriter().use { w ->
                w.write("# Zero-Phase Smoothed Gyro Trajectory for ${videoFile.name}\n")
                for (i in timestamps.indices) {
                    w.write("${timestamps[i]},${smoothX[i]},${smoothY[i]}\n")
                }
            }

            PostResult(
                success = true,
                sampleCount = timestamps.size,
                message = "Post EIS Profile Ready (${timestamps.size} gyro samples smoothed)"
            )
        }

    private fun zeroPhaseSmooth(input: List<Float>, alpha: Float): FloatArray {
        val n = input.size
        val fwd = FloatArray(n)
        val bwd = FloatArray(n)

        fwd[0] = input[0]
        for (i in 1 until n) {
            fwd[i] = fwd[i - 1] + alpha * (input[i] - fwd[i - 1])
        }

        bwd[n - 1] = fwd[n - 1]
        for (i in n - 2 downTo 0) {
            bwd[i] = bwd[i + 1] + alpha * (fwd[i] - bwd[i + 1])
        }
        return bwd
    }
}
