package com.sarotech.sarovidpro.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.view.Surface

class Camera2VideoController(
    private val context: Context,
    private val onCameraReady: (isFront: Boolean, hasManualSupport: Boolean) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val cameraThread = HandlerThread("SaroVidCameraThread").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var targetSurface: Surface? = null

    private var currentCharacteristics: CameraCharacteristics? = null
    var isFrontCamera = false
        private set

    // Pro & Auto states
    var isProMode = false
        private set
    var isAeLocked = false
        private set

    private var manualIso = 200
    private var manualShutterNs = 16_666_667L // 1/60s cinematic default
    private var manualKelvin = 5200
    private var manualFocusDist = 0f // 0 = auto/infinity
    private var targetEvSteps = 0f

    private val smoothExposure = SmoothExposureController()
    private var evRampRunnable: Runnable? = null

    fun openCamera(surfaceTexture: SurfaceTexture, front: Boolean = false) {
        isFrontCamera = front
        targetSurface?.release()
        targetSurface = Surface(surfaceTexture)

        cameraHandler.post {
            closeCameraInternal()
            val cameraId = findCameraId(front) ?: return@post
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            currentCharacteristics = chars
            openCameraInternal(cameraId)
        }
    }

    fun flipCamera(surfaceTexture: SurfaceTexture) {
        openCamera(surfaceTexture, !isFrontCamera)
    }

    private fun findCameraId(front: Boolean): String? {
        val targetFacing = if (front) CameraCharacteristics.LENS_FACING_FRONT
        else CameraCharacteristics.LENS_FACING_BACK
        return cameraManager.cameraIdList.firstOrNull { id ->
            val chars = cameraManager.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.LENS_FACING) == targetFacing
        } ?: cameraManager.cameraIdList.firstOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal(cameraId: String) {
        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createCaptureSession()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                }
            }, cameraHandler)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun createCaptureSession() {
        val device = cameraDevice ?: return
        val surface = targetSurface ?: return

        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            builder.addTarget(surface)
            previewRequestBuilder = builder
            applyCommonVideoSettings(builder)

            @Suppress("DEPRECATION")
            device.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        updateRepeatingRequest()
                        val caps = currentCharacteristics?.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                        val hasManual = caps?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
                        onCameraReady(isFrontCamera, hasManual)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {}
                },
                cameraHandler
            )
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun applyCommonVideoSettings(builder: CaptureRequest.Builder) {
        val chars = currentCharacteristics ?: return

        // 1. Constant Frame Rate (CFR) Lock [30, 30] for zero stutter
        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        val cfr30 = fpsRanges?.firstOrNull { it.lower == 30 && it.upper == 30 } ?: Range(30, 30)
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, cfr30)

        // 2. Natural sharpness (disable harsh stock Android over-sharpening)
        builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)

        // 3. Hardware Video Stabilization (EIS) + OIS if present
        val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        if (eisModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
        }
        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        if (oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }

        // 4. Auto vs Pro mode controls
        if (!isProMode) {
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, isAeLocked)
        } else {
            applyProSettings(builder, chars)
        }
    }

    private fun applyProSettings(builder: CaptureRequest.Builder, chars: CameraCharacteristics) {
        // Safe clamping against Moto G31 / budget sensor hardware limits
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)

        if (isoRange != null && expRange != null) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, manualIso.coerceIn(isoRange.lower, isoRange.upper))
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, manualShutterNs.coerceIn(expRange.lower, expRange.upper))
        }

        // Manual Kelvin White Balance
        builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
        builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, smoothExposure.kelvinToRggb(manualKelvin))

        // Manual Focus (if > 0)
        val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        if (manualFocusDist > 0.01f && minFocus > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, (manualFocusDist * minFocus).coerceIn(0f, minFocus))
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
    }

    fun setProMode(enabled: Boolean) {
        isProMode = enabled
        cameraHandler.post {
            previewRequestBuilder?.let { applyCommonVideoSettings(it) }
            updateRepeatingRequest()
        }
    }

    fun setAeLock(locked: Boolean) {
        isAeLocked = locked
        cameraHandler.post {
            previewRequestBuilder?.set(CaptureRequest.CONTROL_AE_LOCK, locked)
            updateRepeatingRequest()
        }
    }

    /**
     * Zero-Jerk Smooth Exposure Compensation Ramp (iPhone feel)
     */
    fun setSmoothExposureCompensation(evNormalized: Float) {
        val chars = currentCharacteristics ?: return
        val range = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return
        val clamped = evNormalized.coerceIn(-1f, 1f)
        targetEvSteps = if (clamped >= 0f) clamped * range.upper else -clamped * range.lower

        evRampRunnable?.let { cameraHandler.removeCallbacks(it) }
        val stepRunnable = object : Runnable {
            override fun run() {
                if (isProMode) return
                val nextStep = smoothExposure.updateSmoothEv(targetEvSteps)
                previewRequestBuilder?.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, nextStep)
                updateRepeatingRequest()
                if (kotlin.math.abs(nextStep - targetEvSteps) > 0.35f) {
                    cameraHandler.postDelayed(this, 33L) // ~30fps smooth ramp
                }
            }
        }
        evRampRunnable = stepRunnable
        cameraHandler.post(stepRunnable)
    }

    fun updateProIso(percent: Int): Int {
        val range = currentCharacteristics?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?: Range(100, 3200)
        val iso = range.lower + ((range.upper - range.lower) * (percent / 100f)).toInt()
        manualIso = iso
        if (isProMode) {
            cameraHandler.post {
                previewRequestBuilder?.let { applyCommonVideoSettings(it) }
                updateRepeatingRequest()
            }
        }
        return iso
    }

    fun updateProShutter(percent: Int): String {
        // Maps 0..100 to 1/30s .. 1/1000s (cinematic video range)
        val denom = (30 + (percent / 100f) * 970f).toInt().coerceIn(30, 1000)
        manualShutterNs = 1_000_000_000L / denom
        if (isProMode) {
            cameraHandler.post {
                previewRequestBuilder?.let { applyCommonVideoSettings(it) }
                updateRepeatingRequest()
            }
        }
        return "1/$denom"
    }

    fun updateProKelvin(kelvin: Int) {
        manualKelvin = kelvin.coerceIn(2500, 8000)
        if (isProMode) {
            cameraHandler.post {
                previewRequestBuilder?.let { applyCommonVideoSettings(it) }
                updateRepeatingRequest()
            }
        }
    }

    fun updateProFocus(normalized: Float) {
        manualFocusDist = normalized.coerceIn(0f, 1f)
        if (isProMode) {
            cameraHandler.post {
                previewRequestBuilder?.let { applyCommonVideoSettings(it) }
                updateRepeatingRequest()
            }
        }
    }

    fun tapToFocus(xNorm: Float, yNorm: Float) {
        val chars = currentCharacteristics ?: return
        val sensorArray: Rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return

        val cx = (yNorm * sensorArray.width()).toInt().coerceIn(100, sensorArray.width() - 100)
        val cy = ((1f - xNorm) * sensorArray.height()).toInt().coerceIn(100, sensorArray.height() - 100)
        val half = 120
        val rect = Rect(
            (cx - half).coerceAtLeast(0),
            (cy - half).coerceAtLeast(0),
            (cx + half).coerceAtMost(sensorArray.width()),
            (cy + half).coerceAtMost(sensorArray.height())
        )
        val metering = arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX))

        cameraHandler.post {
            previewRequestBuilder?.apply {
                set(CaptureRequest.CONTROL_AF_REGIONS, metering)
                set(CaptureRequest.CONTROL_AE_REGIONS, metering)
                set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            }
            updateRepeatingRequest()
        }
    }

    private fun updateRepeatingRequest() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        try {
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun closeCameraInternal() {
        try {
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
        } catch (_: Exception) {
        }
    }

    fun release() {
        cameraHandler.post {
            closeCameraInternal()
            targetSurface?.release()
            targetSurface = null
            cameraThread.quitSafely()
        }
    }
}
