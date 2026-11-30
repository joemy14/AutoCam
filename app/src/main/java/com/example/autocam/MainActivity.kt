package com.example.autocam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var previewContainer: View
    private lateinit var previewBox: FrameLayout
    private lateinit var previewView: PreviewView
    private lateinit var gridOverlay: View
    private lateinit var flashButton: Button
    private lateinit var gridButton: Button
    private lateinit var flipButton: Button
    private lateinit var shutterButton: Button
    private lateinit var thumbView: ImageView
    private lateinit var thumbSpinner: ProgressBar

    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var flashOn = false
    private var lastSavedUri: Uri? = null

    // cameraExecutor: captures and face analysis
    // processExecutor: background merge and save, one shot at a time
    private lateinit var cameraExecutor: ExecutorService
    private lateinit var processExecutor: ExecutorService
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingShots = AtomicInteger(0)

    private val faceDetector by lazy {
        FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .build()
        )
    }

    // Center of the largest face, as fractions of the frame (0.0 to 1.0)
    @Volatile private var faceCenter: Pair<Float, Float>? = null
    @Volatile private var isShooting = false

    private val requiredPermissions = arrayOf(Manifest.permission.CAMERA)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            if (granted[Manifest.permission.CAMERA] == true) {
                startCamera()
            } else {
                showToast("Camera permission is required")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewContainer = findViewById(R.id.previewContainer)
        previewBox = findViewById(R.id.previewBox)
        previewView = findViewById(R.id.previewView)
        gridOverlay = findViewById(R.id.gridOverlay)
        flashButton = findViewById(R.id.flashButton)
        gridButton = findViewById(R.id.gridButton)
        flipButton = findViewById(R.id.flipButton)
        shutterButton = findViewById(R.id.shutterButton)
        thumbView = findViewById(R.id.thumbView)
        thumbSpinner = findViewById(R.id.thumbSpinner)

        cameraExecutor = Executors.newSingleThreadExecutor()
        processExecutor = Executors.newSingleThreadExecutor()

        // Once the layout is measured, make the preview a 4:3 box (portrait: 3 wide, 4 tall)
        previewContainer.post { sizePreviewBox() }

        shutterButton.setOnClickListener { onShutterPressed() }

        flipButton.setOnClickListener {
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraSelector.LENS_FACING_FRONT
            } else {
                CameraSelector.LENS_FACING_BACK
            }
            startCamera()
        }

        flashButton.setOnClickListener {
            flashOn = !flashOn
            updateFlashButton()
            imageCapture?.flashMode = currentFlashMode()
        }

        gridButton.setOnClickListener {
            val showing = gridOverlay.visibility == View.VISIBLE
            gridOverlay.visibility = if (showing) View.GONE else View.VISIBLE
            gridButton.text = if (showing) "Grid Off" else "Grid On"
        }

        thumbView.setOnClickListener { openLastShot() }

        // Tap anywhere on the preview to focus and measure brightness there
        previewView.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                view.performClick()
                meterAtView(event.x, event.y)
            }
            true
        }

        updateFlashButton()

        if (allPermissionsGranted()) {
            startCamera()
        } else {
            permissionLauncher.launch(requiredPermissions)
        }
    }

    private fun allPermissionsGranted() = requiredPermissions.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun sizePreviewBox() {
        val width = previewContainer.width
        previewBox.layoutParams = FrameLayout.LayoutParams(width, width * 4 / 3, Gravity.CENTER)
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)

        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val rotation = previewView.display?.rotation ?: Surface.ROTATION_0

            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setTargetRotation(rotation)
                .setFlashMode(currentFlashMode())
                .build()

            val imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { it.setAnalyzer(cameraExecutor) { frame -> detectFace(frame) } }

            val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()

            try {
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(
                    this, selector, preview, imageCapture, imageAnalysis
                )
                applyExposureBoost()
                // Flash only works on the back camera
                flashButton.isEnabled = lensFacing == CameraSelector.LENS_FACING_BACK
            } catch (exc: Exception) {
                Log.e(TAG, "Camera binding failed", exc)
            }

        }, ContextCompat.getMainExecutor(this))
    }

    private fun currentFlashMode(): Int {
        return if (flashOn && lensFacing == CameraSelector.LENS_FACING_BACK) {
            ImageCapture.FLASH_MODE_ON
        } else {
            ImageCapture.FLASH_MODE_OFF
        }
    }

    private fun updateFlashButton() {
        flashButton.text = if (flashOn) "Flash On" else "Flash Off"
    }

    // Find the largest face in the live preview and remember where its center is
    @OptIn(ExperimentalGetImage::class)
    private fun detectFace(imageProxy: ImageProxy) {
        val mediaImage = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        val rotation = imageProxy.imageInfo.rotationDegrees
        val input = InputImage.fromMediaImage(mediaImage, rotation)
        val swapped = rotation == 90 || rotation == 270
        val frameWidth = (if (swapped) imageProxy.height else imageProxy.width).toFloat()
        val frameHeight = (if (swapped) imageProxy.width else imageProxy.height).toFloat()

        faceDetector.process(input)
            .addOnSuccessListener { faces ->
                val largest = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
                faceCenter = largest?.let {
                    Pair(
                        it.boundingBox.centerX() / frameWidth,
                        it.boundingBox.centerY() / frameHeight
                    )
                }
            }
            .addOnCompleteListener { imageProxy.close() }
    }

    // Brighten the image slightly, so dim scenes look closer to how an iPhone shows them
    private fun applyExposureBoost() {
        val cam = camera ?: return
        val state = cam.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return

        val stepEv = state.exposureCompensationStep.toFloat()
        val range = state.exposureCompensationRange
        val index = (EXPOSURE_BOOST_EV / stepEv).roundToInt()
            .coerceIn(range.lower, range.upper)

        cam.cameraControl.setExposureCompensationIndex(index)
    }

    // Focus and set brightness at a point on the screen (in view pixels)
    private fun meterAtView(x: Float, y: Float) {
        val cam = camera ?: return
        val point = previewView.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        ).build()
        cam.cameraControl.startFocusAndMetering(action)
    }

    private fun onShutterPressed() {
        val capture = imageCapture ?: return
        if (isShooting) return
        isShooting = true

        // Meter on the face first if one is visible, then give the camera a moment to settle
        val face = faceCenter
        val delay = if (face != null) {
            meterAtView(face.first * previewView.width, face.second * previewView.height)
            METERING_SETTLE_MS
        } else {
            0L
        }

        val shotDir = File(cacheDir, "shots/${System.currentTimeMillis()}").apply { mkdirs() }

        previewView.postDelayed({
            captureBurst(capture, shotDir, 0, mutableListOf(), 0)
        }, delay)
    }

    // Capture the burst frames as fast as the camera allows, saving each one to a temp file.
    // The shutter becomes ready again as soon as the last frame is saved.
    private fun captureBurst(
        capture: ImageCapture,
        shotDir: File,
        index: Int,
        files: MutableList<File>,
        rotation: Int
    ) {
        if (index == BURST_COUNT) {
            finishBurst(shotDir, files, rotation)
            return
        }

        capture.takePicture(
            cameraExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val frameRotation = image.imageInfo.rotationDegrees
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
                    image.close()

                    val file = File(shotDir, "frame_$index.jpg")
                    file.writeBytes(bytes)
                    files.add(file)

                    captureBurst(capture, shotDir, index + 1, files, frameRotation)
                }

                override fun onError(exc: ImageCaptureException) {
                    Log.e(TAG, "Burst frame failed", exc)
                    captureBurst(capture, shotDir, index + 1, files, rotation)
                }
            }
        )
    }

    private fun finishBurst(shotDir: File, files: List<File>, rotation: Int) {
        if (files.isEmpty()) {
            showToast("Capture failed")
            shotDir.deleteRecursively()
            isShooting = false
            return
        }

        // Hand the frames off to the background and free the shutter right away
        pendingShots.incrementAndGet()
        updateSpinner()
        isShooting = false

        processExecutor.execute {
            try {
                val result = ImageProcessor.processShot(this, files, rotation)
                mainHandler.post {
                    lastSavedUri = result.uri
                    thumbView.setImageBitmap(result.thumb)
                    Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
                }
            } catch (exc: Exception) {
                Log.e(TAG, "Processing failed", exc)
                showToast("Processing failed")
            } finally {
                shotDir.deleteRecursively()
                pendingShots.decrementAndGet()
                updateSpinner()
            }
        }
    }

    private fun updateSpinner() {
        mainHandler.post {
            thumbSpinner.visibility = if (pendingShots.get() > 0) View.VISIBLE else View.GONE
        }
    }

    // Open the latest shot in the phone's gallery app
    private fun openLastShot() {
        val uri = lastSavedUri
        if (uri == null) {
            showToast("No photos yet")
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "image/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(intent)
    }

    private fun showToast(message: String) {
        runOnUiThread {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        processExecutor.shutdown()
        faceDetector.close()
    }

    companion object {
        private const val TAG = "AutoCam"
        private const val EXPOSURE_BOOST_EV = 0.7f
        private const val BURST_COUNT = 3
        private const val METERING_SETTLE_MS = 400L
    }
}
