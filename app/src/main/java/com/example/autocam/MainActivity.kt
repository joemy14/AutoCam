package com.example.autocam

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import android.widget.Button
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
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private lateinit var previewView: PreviewView
    private lateinit var cameraExecutor: ExecutorService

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

        previewView = findViewById(R.id.previewView)
        cameraExecutor = Executors.newSingleThreadExecutor()

        findViewById<Button>(R.id.shutterButton).setOnClickListener {
            onShutterPressed()
        }

        // Tap anywhere on the preview to focus and measure brightness there
        previewView.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                view.performClick()
                meterAtView(event.x, event.y)
            }
            true
        }

        if (allPermissionsGranted()) {
            startCamera()
        } else {
            permissionLauncher.launch(requiredPermissions)
        }
    }

    private fun allPermissionsGranted() = requiredPermissions.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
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
                .build()

            val imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { it.setAnalyzer(cameraExecutor) { frame -> detectFace(frame) } }

            try {
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture, imageAnalysis
                )
                applyExposureBoost()
            } catch (exc: Exception) {
                Log.e(TAG, "Camera binding failed", exc)
            }

        }, ContextCompat.getMainExecutor(this))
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

        // If a face is visible, meter on it first, then give the camera a moment to settle
        val face = faceCenter
        val delay = if (face != null) {
            meterAtView(face.first * previewView.width, face.second * previewView.height)
            METERING_SETTLE_MS
        } else {
            0L
        }

        previewView.postDelayed({ captureBurst(capture, BURST_COUNT, mutableListOf()) }, delay)
    }

    private fun captureBurst(capture: ImageCapture, remaining: Int, frames: MutableList<Bitmap>) {
        if (remaining == 0) {
            finishShot(frames)
            return
        }

        capture.takePicture(
            cameraExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val bitmap = ImageProcessor.decode(image)
                    image.close()
                    if (bitmap != null) frames.add(bitmap)
                    captureBurst(capture, remaining - 1, frames)
                }

                override fun onError(exc: ImageCaptureException) {
                    Log.e(TAG, "Burst frame failed", exc)
                    captureBurst(capture, remaining - 1, frames)
                }
            }
        )
    }

    private fun finishShot(frames: List<Bitmap>) {
        if (frames.isEmpty()) {
            showToast("Capture failed")
            isShooting = false
            return
        }

        try {
            val merged = ImageProcessor.average(frames)
            val finished = ImageProcessor.enhance(merged)
            saveBitmap(finished)
            showToast("Saved")
        } catch (exc: Exception) {
            Log.e(TAG, "Processing failed", exc)
            showToast("Processing failed")
        } finally {
            isShooting = false
        }
    }

    private fun saveBitmap(bitmap: Bitmap) {
        val name = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
            .format(System.currentTimeMillis())

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "AutoCam_$name.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AutoCam")
            }
        }

        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create file")

        contentResolver.openOutputStream(uri)?.use { stream ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)
        }
    }

    private fun showToast(message: String) {
        runOnUiThread {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
        faceDetector.close()
    }

    companion object {
        private const val TAG = "AutoCam"
        private const val EXPOSURE_BOOST_EV = 0.7f
        private const val BURST_COUNT = 3
        private const val METERING_SETTLE_MS = 400L
        private const val JPEG_QUALITY = 95
    }
}
