package com.sarotech.sarovidpro.lut

import android.content.Context
import android.net.Uri
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class CubeLutData(
    val name: String,
    val size: Int,
    val rgbBytes: ByteBuffer
)

object CubeLutParser {

    fun loadFromAsset(context: Context, assetPath: String, displayName: String): CubeLutData? {
        return try {
            context.assets.open(assetPath).use { stream ->
                parseStream(stream, displayName)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    fun loadFromUri(context: Context, uri: Uri, displayName: String = "Custom LUT"): CubeLutData? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                parseStream(stream, displayName)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun parseStream(inputStream: InputStream, defaultName: String): CubeLutData? {
        var lutSize = 0
        var title = defaultName
        val rgbValues = ArrayList<Float>(17 * 17 * 17 * 3)

        BufferedReader(InputStreamReader(inputStream)).use { reader ->
            var line: String? = reader.readLine()
            while (line != null) {
                val trimmed = line.trim()
                if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                    when {
                        trimmed.startsWith("TITLE", ignoreCase = true) -> {
                            title = trimmed.substringAfter("TITLE").trim().trim('"')
                        }
                        trimmed.startsWith("LUT_3D_SIZE", ignoreCase = true) -> {
                            val parts = trimmed.split(Regex("\\s+"))
                            if (parts.size >= 2) {
                                lutSize = parts[1].toIntOrNull() ?: 0
                            }
                        }
                        trimmed.startsWith("DOMAIN_MIN", ignoreCase = true) ||
                        trimmed.startsWith("DOMAIN_MAX", ignoreCase = true) ||
                        trimmed.startsWith("LUT_1D_SIZE", ignoreCase = true) -> {
                            // Handled with normalized [0..1] domain
                        }
                        else -> {
                            val parts = trimmed.split(Regex("\\s+"))
                            if (parts.size >= 3) {
                                val r = parts[0].toFloatOrNull()
                                val g = parts[1].toFloatOrNull()
                                val b = parts[2].toFloatOrNull()
                                if (r != null && g != null && b != null) {
                                    rgbValues.add(r.coerceIn(0f, 1f))
                                    rgbValues.add(g.coerceIn(0f, 1f))
                                    rgbValues.add(b.coerceIn(0f, 1f))
                                }
                            }
                        }
                    }
                }
                line = reader.readLine()
            }
        }

        if (lutSize <= 1) return null
        val expectedFloats = lutSize * lutSize * lutSize * 3
        if (rgbValues.size < expectedFloats) return null

        // Pack into GL_RGB8 direct ByteBuffer for zero-lag hardware trilinear sampling
        val buffer = ByteBuffer.allocateDirect(expectedFloats).order(ByteOrder.nativeOrder())
        for (i in 0 until expectedFloats) {
            val byteVal = (rgbValues[i] * 255f + 0.5f).toInt().coerceIn(0, 255)
            buffer.put(byteVal.toByte())
        }
        buffer.position(0)

        return CubeLutData(name = title, size = lutSize, rgbBytes = buffer)
    }
}
