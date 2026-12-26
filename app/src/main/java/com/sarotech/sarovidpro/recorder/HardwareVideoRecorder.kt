package com.sarotech.sarovidpro.recorder

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.*
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Direct GPU-Surface MediaCodec H.264 (24Mbps) + 48kHz AAC Audio Recorder.
 * Zero CPU frame copy = Zero Lag & No Thermal Throttling.
 */
class HardwareVideoRecorder(private val context: Context) {

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var mediaMuxer: MediaMuxer? = null

    var inputSurface: Surface? = null
        private set

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private val isRecording = AtomicBoolean(false)

    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    private var tempOutputFile: File? = null
    var lastSavedFile: File? = null
        private set
    var lastSavedUri: Uri? = null
        private set

    private val muxerLock = Any()

    @SuppressLint("MissingPermission")
    fun start(width: Int = 1080, height: Int = 1920, fps: Int = 30, bitrate: Int = 24_000_000): Surface {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outFile = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "SaroVid_$timestamp.mp4")
        tempOutputFile = outFile

        // 1. Video Encoder (H.264 High-Bitrate)
        val vFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = createInputSurface()
            start()
        }

        // 2. Audio Encoder (48kHz 192kbps AAC)
        val sampleRate = 48000
        val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.CAMCORDER,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )

        mediaMuxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        videoTrackIndex = -1
        audioTrackIndex = -1
        muxerStarted = false
        isRecording.set(true)

        audioRecord?.startRecording()

        videoThread = Thread { drainVideoEncoder() }.apply { start() }
        audioThread = Thread { recordAndDrainAudio(minBuf) }.apply { start() }

        return inputSurface!!
    }

    fun stop(): File? {
        if (!isRecording.getAndSet(false)) return lastSavedFile

        try {
            videoEncoder?.signalEndOfInputStream()
        } catch (_: Exception) {
        }

        try {
            videoThread?.join(2000)
            audioThread?.join(2000)
        } catch (_: Exception) {
        }

        releaseEncoders()

        val recorded = tempOutputFile
        if (recorded != null && recorded.exists() && recorded.length() > 0L) {
            lastSavedFile = recorded
            lastSavedUri = exportToGallery(recorded)
        }
        return lastSavedFile
    }

    private fun drainVideoEncoder() {
        val encoder = videoEncoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()

        while (true) {
            val outIndex = encoder.dequeueOutputBuffer(bufferInfo, 10_000)
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    videoTrackIndex = mediaMuxer!!.addTrack(encoder.outputFormat)
                    tryStartMuxerLocked()
                }
            } else if (outIndex >= 0) {
                val encodedData = encoder.getOutputBuffer(outIndex)
                if (encodedData != null && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bufferInfo.size > 0) {
                    synchronized(muxerLock) {
                        if (muxerStarted) {
                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)
                            mediaMuxer?.writeSampleData(videoTrackIndex, encodedData, bufferInfo)
                        }
                    }
                }
                encoder.releaseOutputBuffer(outIndex, false)
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            } else if (!isRecording.get()) {
                break
            }
        }
    }

    private fun recordAndDrainAudio(chunkSize: Int) {
        val encoder = audioEncoder ?: return
        val recorder = audioRecord ?: return
        val pcmBuffer = ByteArray(chunkSize)
        val bufferInfo = MediaCodec.BufferInfo()
        val startTimeUs = System.nanoTime() / 1000L

        while (isRecording.get()) {
            val read = recorder.read(pcmBuffer, 0, pcmBuffer.size)
            if (read > 0) {
                val inIndex = encoder.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    val inBuf = encoder.getInputBuffer(inIndex)
                    inBuf?.clear()
                    inBuf?.put(pcmBuffer, 0, read)
                    val ptsUs = (System.nanoTime() / 1000L) - startTimeUs
                    encoder.queueInputBuffer(inIndex, 0, read, ptsUs, 0)
                }
            }
            drainAudioOutput(encoder, bufferInfo)
        }

        // Signal EOS for audio
        val inIndex = encoder.dequeueInputBuffer(10_000)
        if (inIndex >= 0) {
            val ptsUs = (System.nanoTime() / 1000L) - startTimeUs
            encoder.queueInputBuffer(inIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        }
        drainAudioOutput(encoder, bufferInfo)
    }

    private fun drainAudioOutput(encoder: MediaCodec, bufferInfo: MediaCodec.BufferInfo) {
        while (true) {
            val outIndex = encoder.dequeueOutputBuffer(bufferInfo, 0)
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    audioTrackIndex = mediaMuxer!!.addTrack(encoder.outputFormat)
                    tryStartMuxerLocked()
                }
            } else if (outIndex >= 0) {
                val outBuf = encoder.getOutputBuffer(outIndex)
                if (outBuf != null && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bufferInfo.size > 0) {
                    synchronized(muxerLock) {
                        if (muxerStarted) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            mediaMuxer?.writeSampleData(audioTrackIndex, outBuf, bufferInfo)
                        }
                    }
                }
                encoder.releaseOutputBuffer(outIndex, false)
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            } else {
                break
            }
        }
    }

    private fun tryStartMuxerLocked() {
        if (!muxerStarted && videoTrackIndex >= 0 && audioTrackIndex >= 0) {
            mediaMuxer?.start()
            muxerStarted = true
        }
    }

    private fun releaseEncoders() {
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        try { videoEncoder?.stop(); videoEncoder?.release() } catch (_: Exception) {}
        try { audioEncoder?.stop(); audioEncoder?.release() } catch (_: Exception) {}
        try { if (muxerStarted) mediaMuxer?.stop(); mediaMuxer?.release() } catch (_: Exception) {}
        audioRecord = null
        videoEncoder = null
        audioEncoder = null
        mediaMuxer = null
        inputSurface = null
    }

    private fun exportToGallery(sourceFile: File): Uri? {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, sourceFile.name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/SaroVidPro")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }
}
