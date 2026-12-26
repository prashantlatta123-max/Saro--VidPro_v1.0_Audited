package com.sarotech.sarovidpro

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.sarotech.sarovidpro.camera.Camera2VideoController
import com.sarotech.sarovidpro.databinding.ActivityMainBinding
import com.sarotech.sarovidpro.gl.VideoGlRenderer
import com.sarotech.sarovidpro.lut.CubeLutParser
import com.sarotech.sarovidpro.post.PostVideoProcessor
import com.sarotech.sarovidpro.recorder.HardwareVideoRecorder
import com.sarotech.sarovidpro.sensor.GyroEisHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var binding: ActivityMainBinding
    private lateinit var gyroEisHelper: GyroEisHelper
    private lateinit var glRenderer: VideoGlRenderer
    private lateinit var cameraController: Camera2VideoController
    private lateinit var videoRecorder: HardwareVideoRecorder

    private var activeSurfaceTexture: SurfaceTexture? = null
    private var isRecording = false
    private var recordStartMs = 0L

    private val uiHandler = Handler(Looper.getMainLooper())
    private val timerRunnable = object : Runnable {
        override fun run() {
            if (!isRecording) return
            val elapsedSec = (System.currentTimeMillis() - recordStartMs) / 1000L
            val mins = elapsedSec / 60
            val secs = elapsedSec % 60
            binding.tvRecTimer.text = String.format(Locale.US, "%02d:%02d", mins, secs)
            uiHandler.postDelayed(this, 500L)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[Manifest.permission.CAMERA] == true &&
            results[Manifest.permission.RECORD_AUDIO] == true
        if (granted) {
            activeSurfaceTexture?.let { cameraController.openCamera(it, false) }
        } else {
            Toast.makeText(this, "Camera & Audio permissions required", Toast.LENGTH_LONG).show()
        }
    }

    private val importLutLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val lut = CubeLutParser.loadFromUri(this, uri, "Custom LUT")
            if (lut != null) {
                glRenderer.setLut(lut)
                showBanner("Loaded Custom LUT: ${lut.name} (${lut.size}x${lut.size}x${lut.size})")
            } else {
                Toast.makeText(this, "Invalid .cube LUT file", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        gyroEisHelper = GyroEisHelper(this)
        videoRecorder = HardwareVideoRecorder(this)

        cameraController = Camera2VideoController(this) { isFront, _ ->
            runOnUiThread {
                glRenderer.isFrontCamera = isFront
                val lensTag = if (isFront) "FRONT" else "BACK"
                binding.tvSpecBadge.text = "$lensTag • 1080p 30fps • EIS"
            }
        }

        glRenderer = VideoGlRenderer(gyroEisHelper) { surfaceTexture ->
            activeSurfaceTexture = surfaceTexture
            runOnUiThread {
                loadBuiltInLut("luts/iphone_natural.cube", "iPhone Natural")
                if (hasPermissions()) {
                    cameraController.openCamera(surfaceTexture, false)
                } else {
                    requestPermissions()
                }
            }
        }

        binding.previewSurface.holder.addCallback(this)
        setupControls()
    }

    private fun setupControls() {
        // Record Button
        binding.btnRecordContainer.setOnClickListener {
            if (isRecording) stopRecording() else startRecording()
        }

        // Flip Front / Back Camera
        binding.btnFlipCamera.setOnClickListener {
            if (isRecording) {
                showBanner("Stop recording before flipping lens")
                return@setOnClickListener
            }
            activeSurfaceTexture?.let { cameraController.flipCamera(it) }
        }

        // Auto / Pro Toggle
        binding.btnProToggle.setOnClickListener {
            val enablePro = !cameraController.isProMode
            cameraController.setProMode(enablePro)
            binding.btnProToggle.text = if (enablePro) "PRO" else "AUTO"
            binding.btnProToggle.setTextColor(
                ContextCompat.getColor(this, if (enablePro) R.color.accent_gold else R.color.text_primary)
            )
            binding.proControlsPanel.visibility = if (enablePro) View.VISIBLE else View.GONE
            binding.evSliderContainer.visibility = if (enablePro) View.GONE else View.VISIBLE
        }

        // Live Bake vs Preview-Only LUT Toggle
        binding.btnLutMode.setOnClickListener {
            glRenderer.bakeLutInVideo = !glRenderer.bakeLutInVideo
            binding.btnLutMode.text = if (glRenderer.bakeLutInVideo) "BAKE" else "PREV"
            showBanner(if (glRenderer.bakeLutInVideo) "LUT Baked Live into Video" else "LUT Preview-Only (Clean Video)")
        }

        // AE Lock Toggle
        binding.btnAeLock.setOnClickListener {
            val lock = !cameraController.isAeLocked
            cameraController.setAeLock(lock)
            binding.btnAeLock.text = if (lock) "AE LOCK" else "AE"
            binding.btnAeLock.setTextColor(
                ContextCompat.getColor(this, if (lock) R.color.accent_gold else R.color.text_secondary)
            )
        }

        // Smooth EV Sun Slider
        binding.seekEv.setOnSeekBarChangeListener(simpleSeekListener { progress ->
            val evNorm = (progress - 20) / 20f
            binding.tvEvValue.text = String.format(Locale.US, "EV %+.1f", evNorm * 2f)
            cameraController.setSmoothExposureCompensation(evNorm)
        })

        // Pro Mode Sliders
        binding.seekIso.setOnSeekBarChangeListener(simpleSeekListener { p ->
            val iso = cameraController.updateProIso(p)
            binding.tvIsoLabel.text = "ISO $iso"
        })
        binding.seekShutter.setOnSeekBarChangeListener(simpleSeekListener { p ->
            val s = cameraController.updateProShutter(p)
            binding.tvShutterLabel.text = "S $s"
        })
        binding.seekWb.setOnSeekBarChangeListener(simpleSeekListener { p ->
            val k = 2500 + p * 100
            binding.tvWbLabel.text = "WB ${k}K"
            cameraController.updateProKelvin(k)
        })
        binding.seekFocus.setOnSeekBarChangeListener(simpleSeekListener { p ->
            binding.tvFocusLabel.text = if (p == 0) "MF AUTO" else "MF $p%"
            cameraController.updateProFocus(p / 100f)
        })

        // LUT Presets
        binding.btnLutOff.setOnClickListener {
            glRenderer.setLut(null)
            showBanner("LUT Off (Natural Sensor)")
        }
        binding.btnLutNatural.setOnClickListener {
            loadBuiltInLut("luts/iphone_natural.cube", "iPhone Natural")
        }
        binding.btnLutWarm.setOnClickListener {
            loadBuiltInLut("luts/iphone_warm_sun.cube", "Warm Sun")
        }
        binding.btnLutCine.setOnClickListener {
            loadBuiltInLut("luts/iphone_cinematic.cube", "Cinematic")
        }
        binding.btnLutNight.setOnClickListener {
            loadBuiltInLut("luts/iphone_night_clean.cube", "Night Clean")
        }
        binding.btnImportLut.setOnClickListener {
            importLutLauncher.launch(arrayOf("*/*"))
        }

        // LUT Strength
        binding.seekLutStrength.setOnSeekBarChangeListener(simpleSeekListener { p ->
            glRenderer.lutIntensity = p / 100f
            binding.tvLutStrength.text = "LUT $p%"
        })

        // Tap-to-Focus on Preview
        binding.previewSurface.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                val xNorm = (event.x / v.width).coerceIn(0f, 1f)
                val yNorm = (event.y / v.height).coerceIn(0f, 1f)
                cameraController.tapToFocus(xNorm, yNorm)
                showFocusBox(event.x, event.y)
            }
            true
        }

        // 10% Optional Post-Processing Ultra Gyro EIS
        binding.btnPostStabilize.setOnClickListener {
            val videoFile = videoRecorder.lastSavedFile
            val gyroFile = gyroEisHelper.lastGyroFile
            if (videoFile == null || gyroFile == null) {
                showBanner("Record a video first for Post EIS")
                return@setOnClickListener
            }
            showBanner("Running Zero-Phase Post EIS...")
            CoroutineScope(Dispatchers.Main).launch {
                val res = PostVideoProcessor.runZeroPhaseGyroSmoothing(videoFile, gyroFile)
                showBanner(res.message)
            }
        }
    }

    private fun loadBuiltInLut(assetPath: String, name: String) {
        val lut = CubeLutParser.loadFromAsset(this, assetPath, name)
        if (lut != null) {
            glRenderer.setLut(lut)
            showBanner("LUT: $name")
        }
    }

    private fun startRecording() {
        try {
            val encoderSurface = videoRecorder.start(width = 1080, height = 1920, fps = 30, bitrate = 24_000_000)
            val gyroFile = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "last_clip.gyro")
            gyroEisHelper.startLogging(gyroFile)
            glRenderer.startRecordingSurface(encoderSurface, 1080, 1920)

            isRecording = true
            recordStartMs = System.currentTimeMillis()
            binding.btnRecordCore.setBackgroundResource(R.drawable.bg_record_active)
            uiHandler.post(timerRunnable)
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "Start recording failed: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopRecording() {
        isRecording = false
        uiHandler.removeCallbacks(timerRunnable)
        glRenderer.stopRecordingSurface()
        gyroEisHelper.stopLogging()
        val saved = videoRecorder.stop()

        binding.btnRecordCore.setBackgroundResource(R.drawable.bg_record_idle)
        binding.tvRecTimer.text = "00:00"
        if (saved != null) {
            showBanner("Saved to Movies/SaroVidPro")
        }
    }

    private fun showFocusBox(x: Float, y: Float) {
        binding.focusIndicator.apply {
            translationX = x - width / 2f
            translationY = y - height / 2f
            visibility = View.VISIBLE
            alpha = 1f
            animate().alpha(0f).setDuration(900).withEndAction { visibility = View.GONE }.start()
        }
    }

    private fun showBanner(msg: String) {
        binding.tvStatusBanner.text = msg
        binding.tvStatusBanner.visibility = View.VISIBLE
        uiHandler.removeCallbacksAndMessages("banner")
        uiHandler.postDelayed({ binding.tvStatusBanner.visibility = View.GONE }, 2600L)
    }

    private fun simpleSeekListener(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChange(progress)
        }
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }

    private fun hasPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPermissions() {
        permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        glRenderer.attachPreviewSurface(holder.surface, binding.previewSurface.width, binding.previewSurface.height)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        glRenderer.updatePreviewSize(width, height)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {}

    override fun onResume() {
        super.onResume()
        gyroEisHelper.start()
    }

    override fun onPause() {
        super.onPause()
        if (isRecording) stopRecording()
        gyroEisHelper.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraController.release()
        glRenderer.release()
    }
}
