package com.example.dualcamerarecorder

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.dualcamerarecorder.databinding.ActivityMainBinding
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraManager: CameraManager

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var backCameraId: String? = null
    private var frontCameraId: String? = null

    private var backDevice: CameraDevice? = null
    private var frontDevice: CameraDevice? = null

    private var backSession: CameraCaptureSession? = null
    private var frontSession: CameraCaptureSession? = null

    private var backRecorder: MediaRecorder? = null
    private var frontRecorder: MediaRecorder? = null

    private var backPfd: ParcelFileDescriptor? = null
    private var frontPfd: ParcelFileDescriptor? = null

    private var isRecording = false
    private val timerHandler = Handler(Looper.getMainLooper())
    private var recordingStartMs = 0L

    private val videoSize = Size(1280, 720)

    private val timerRunnable = object : Runnable {
        override fun run() {
            val elapsed = System.currentTimeMillis() - recordingStartMs
            val mins = TimeUnit.MILLISECONDS.toMinutes(elapsed)
            val secs = TimeUnit.MILLISECONDS.toSeconds(elapsed) % 60
            binding.timerText.text = String.format(Locale.US, "%02d:%02d", mins, secs)
            timerHandler.postDelayed(this, 500)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions.values.all { it }) {
            tryOpenBothCameras()
        } else {
            binding.statusText.text = "Camera & Audio permissions are required."
            binding.recordButton.isEnabled = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        findCameraIds()

        binding.recordButton.setOnClickListener {
            if (isRecording) stopDualRecording() else startDualRecording()
        }

        val listener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
                tryOpenBothCameras()
            }
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }

        binding.backTextureView.surfaceTextureListener = listener
        binding.frontTextureView.surfaceTextureListener = listener
    }

    override fun onResume() {
        super.onResume()
        startBackgroundThread()
        if (hasAllPermissions()) {
            tryOpenBothCameras()
        } else {
            permissionLauncher.launch(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            )
        }
    }

    override fun onPause() {
        if (isRecording) stopDualRecording()
        closeCameras()
        stopBackgroundThread()
        super.onPause()
    }

    private fun hasAllPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("DualCamBg").also { it.start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try {
            backgroundThread?.join()
            backgroundThread = null
            backgroundHandler = null
        } catch (_: InterruptedException) {}
    }

    private fun findCameraIds() {
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK && backCameraId == null) {
                backCameraId = id
            } else if (facing == CameraCharacteristics.LENS_FACING_FRONT && frontCameraId == null) {
                frontCameraId = id
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryOpenBothCameras() {
        if (!hasAllPermissions()) return
        if (!binding.backTextureView.isAvailable || !binding.frontTextureView.isAvailable) return

        val bId = backCameraId
        val fId = frontCameraId
        if (bId == null || fId == null) {
            binding.statusText.text = "Front or Back camera not found."
            return
        }

        if (backDevice == null) {
            try {
                cameraManager.openCamera(bId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        backDevice = camera
                        startPreview(camera, binding.backTextureView, isBack = true)
                        openFrontCamera(fId)
                    }
                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        backDevice = null
                    }
                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        backDevice = null
                        runOnUiThread {
                            binding.statusText.text = "Back camera error: $error"
                        }
                    }
                }, backgroundHandler)
            } catch (e: Exception) {
                binding.statusText.text = "Error opening back camera: ${e.localizedMessage}"
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openFrontCamera(fId: String) {
        if (frontDevice != null) return
        try {
            cameraManager.openCamera(fId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    frontDevice = camera
                    startPreview(camera, binding.frontTextureView, isBack = false)
                    runOnUiThread {
                        binding.statusText.text = "Dual Camera Ready (Front + Back)"
                    }
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    frontDevice = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    frontDevice = null
                    runOnUiThread {
                        binding.statusText.text = "Back Camera Ready (Front blocked by hardware: err $error)"
                    }
                }
            }, backgroundHandler)
        } catch (e: Exception) {
            runOnUiThread {
                binding.statusText.text = "Front camera error: ${e.localizedMessage}"
            }
        }
    }

    private fun startPreview(device: CameraDevice, textureView: TextureView, isBack: Boolean) {
        val texture = textureView.surfaceTexture ?: return
        texture.setDefaultBufferSize(videoSize.width, videoSize.height)
        val surface = Surface(texture)

        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
            }
            @Suppress("DEPRECATION")
            device.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (isBack) backSession = session else frontSession = session
                    try {
                        session.setRepeatingRequest(builder.build(), null, backgroundHandler)
                    } catch (_: Exception) {}
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {}
            }, backgroundHandler)
        } catch (_: Exception) {}
    }

    private fun startDualRecording() {
        val bDev = backDevice
        if (bDev == null) {
            Toast.makeText(this, "Camera not ready", Toast.LENGTH_SHORT).show()
            return
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())

        val backStarted = startSingleCameraRecord(bDev, binding.backTextureView, "DualCam_BACK_$timestamp", withAudio = true, isBack = true)
        val frontStarted = frontDevice?.let {
            startSingleCameraRecord(it, binding.frontTextureView, "DualCam_FRONT_$timestamp", withAudio = false, isBack = false)
        } ?: false

        if (backStarted || frontStarted) {
            isRecording = true
            binding.recordButton.text = "STOP"
            binding.statusText.text = if (frontStarted) "Recording Both Cameras..." else "Recording Back Camera..."
            recordingStartMs = System.currentTimeMillis()
            binding.timerText.visibility = View.VISIBLE
            timerHandler.post(timerRunnable)
        }
    }

    @Suppress("DEPRECATION")
    private fun startSingleCameraRecord(
        device: CameraDevice,
        textureView: TextureView,
        fileName: String,
        withAudio: Boolean,
        isBack: Boolean
    ): Boolean {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$fileName.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/DualCameraRecorder")
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            val pfd = contentResolver.openFileDescriptor(uri, "w") ?: return false

            val recorder = MediaRecorder().apply {
                if (withAudio) setAudioSource(MediaRecorder.AudioSource.MIC)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(pfd.fileDescriptor)
                setVideoEncodingBitRate(4_000_000)
                setVideoFrameRate(30)
                setVideoSize(videoSize.width, videoSize.height)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                if (withAudio) setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setOrientationHint(if (isBack) 90 else 270)
                prepare()
            }

            if (isBack) {
                backPfd = pfd
                backRecorder = recorder
                backSession?.close()
            } else {
                frontPfd = pfd
                frontRecorder = recorder
                frontSession?.close()
            }

            val texture = textureView.surfaceTexture ?: return false
            texture.setDefaultBufferSize(videoSize.width, videoSize.height)
            val previewSurface = Surface(texture)
            val recordSurface = recorder.surface

            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(previewSurface)
                addTarget(recordSurface)
            }

            device.createCaptureSession(listOf(previewSurface, recordSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (isBack) backSession = session else frontSession = session
                    try {
                        session.setRepeatingRequest(builder.build(), null, backgroundHandler)
                        recorder.start()
                    } catch (_: Exception) {}
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {}
            }, backgroundHandler)
            true
        } catch (e: Exception) {
            runOnUiThread {
                Toast.makeText(this, "Record err: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
            }
            false
        }
    }

    private fun stopDualRecording() {
        isRecording = false
        timerHandler.removeCallbacks(timerRunnable)
        binding.timerText.visibility = View.GONE
        binding.recordButton.text = "REC"

        listOf(backRecorder, frontRecorder).forEach { rec ->
            try {
                rec?.stop()
                rec?.reset()
                rec?.release()
            } catch (_: Exception) {}
        }
        backRecorder = null
        frontRecorder = null

        try { backPfd?.close() } catch (_: Exception) {}
        try { frontPfd?.close() } catch (_: Exception) {}
        backPfd = null
        frontPfd = null

        backDevice?.let { startPreview(it, binding.backTextureView, isBack = true) }
        frontDevice?.let { startPreview(it, binding.frontTextureView, isBack = false) }
        binding.statusText.text = "Saved to Movies/DualCameraRecorder"
    }

    private fun closeCameras() {
        backSession?.close(); backSession = null
        frontSession?.close(); frontSession = null
        backDevice?.close(); backDevice = null
        frontDevice?.close(); frontDevice = null
    }
}
