package com.example.autocam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var previewContainer: View
    private lateinit var previewBox: FrameLayout
    private lateinit var previewView: PreviewView
    private lateinit var frontPreviewView: PreviewView
    private lateinit var pipContainer: FrameLayout
    private lateinit var pipImage: ImageView
    private lateinit var gridOverlay: View
    private lateinit var flashButton: Button
    private lateinit var zoomButton: Button
    private lateinit var dualButton: Button
    private lateinit var gridButton: Button
    private lateinit var flipButton: Button
    private lateinit var shutterButton: Button
    private lateinit var thumbView: ImageView
    private lateinit var thumbSpinner: ProgressBar
    private lateinit var exposureSlider: SeekBar

    private lateinit var cameraProvider: ProcessCameraProvider
    private var imageCapture: ImageCapture? = null   // back camera burst
    private var frontCapture: ImageCapture? = null   // front shot, only in concurrent Dual mode
    private var camera: Camera? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var dualMode = true
    private var concurrentSupported = false
    private var backActive = true
    private var pipCorner = 0
    private var pipW = 0
    private var pipH = 0
    private var zoomRatio = 1f
    private var lastSavedUri: Uri? = null
    private var dragStartX = 0f
    private var dragStartY = 0f

    // Flash modes: 0 = Off, 1 = On (light during the shot only), 2 = Always On (continuous light)
    private var flashIndex = 0
    private val flashLabels = arrayOf("Flash Off", "Flash On", "Always On")

    private lateinit var cameraExecutor: ExecutorService
    private lateinit var processExecutor: ExecutorService
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingShots = AtomicInteger(0)

    private lateinit var scaleDetector: ScaleGestureDetector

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
    @Volatile private var shotIsFront = false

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
        frontPreviewView = findViewById(R.id.frontPreviewView)
        pipContainer = findViewById(R.id.pipContainer)
        pipImage = findViewById(R.id.pipImage)
        gridOverlay = findViewById(R.id.gridOverlay)
        flashButton = findViewById(R.id.flashButton)
        zoomButton = findViewById(R.id.zoomButton)
        dualButton = findViewById(R.id.dualButton)
        gridButton = findViewById(R.id.gridButton)
        flipButton = findViewById(R.id.flipButton)
        shutterButton = findViewById(R.id.shutterButton)
        thumbView = findViewById(R.id.thumbView)
        thumbSpinner = findViewById(R.id.thumbSpinner)
        exposureSlider = findViewById(R.id.exposureSlider)

        cameraExecutor = Executors.newSingleThreadExecutor()
        processExecutor = Executors.newSingleThreadExecutor()

        // Make the preview a 4:3 box (portrait: 3 wide, 4 tall)
        previewContainer.post { sizePreviewBox() }

        shutterButton.setOnClickListener { onShutterPressed() }

        flipButton.setOnClickListener {
            if (dualMode) return@setOnClickListener
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraSelector.LENS_FACING_FRONT
            } else {
                CameraSelector.LENS_FACING_BACK
            }
            zoomRatio = 1f
            startCamera()
        }

        dualButton.setOnClickListener {
            dualMode = !dualMode
            zoomRatio = 1f
            startCamera()
        }

        flashButton.setOnClickListener {
            flashIndex = (flashIndex + 1) % flashLabels.size
            updateFlashButton()
            applyFlash()
        }

        zoomButton.setOnClickListener {
            setZoom(if (zoomRatio < 1.5f) 2f else 1f)
        }

        gridButton.setOnClickListener {
            val showing = gridOverlay.visibility == View.VISIBLE
            gridOverlay.visibility = if (showing) View.GONE else View.VISIBLE
            gridButton.text = if (showing) "Grid Off" else "Grid On"
        }

        thumbView.setOnClickListener { openLastShot() }

        exposureSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val cam = camera ?: return
                val range = cam.cameraInfo.exposureState.exposureCompensationRange
                cam.cameraControl.setExposureCompensationIndex(progress + range.lower)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Drag the small window; it snaps to the nearest corner when released
        pipContainer.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = event.rawX - view.translationX
                    dragStartY = event.rawY - view.translationY
                }
                MotionEvent.ACTION_MOVE -> {
                    view.translationX = event.rawX - dragStartX
                    view.translationY = event.rawY - dragStartY
                }
                MotionEvent.ACTION_UP -> snapPipToCorner(view)
            }
            true
        }

        // Pinch to zoom
        scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    setZoom(zoomRatio * detector.scaleFactor)
                    return true
                }
            }
        )

        // Pinch to zoom, tap to focus and measure brightness
        previewView.setOnTouchListener { view, event ->
            scaleDetector.onTouchEvent(event)
            if (event.action == MotionEvent.ACTION_UP && !scaleDetector.isInProgress) {
                view.performClick()
                meterAtView(event.x, event.y)
            }
            true
        }

        updateFlashButton()
        updateZoomLabel()
        updateModeUi()

        if (allPermissionsGranted()) {
            startCamera()
        } else {
            permissionLauncher.launch(requiredPermissions)
        }
    }

    private fun allPermissionsGranted() = requiredPermissions.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun sizePreviewBox() {
        val width = previewContainer.width
        previewBox.layoutParams = FrameLayout.LayoutParams(width, width * 4 / 3, Gravity.CENTER)

        // Small window: 30% of the photo width, same 3:4 portrait ratio
        pipW = (width * 0.3f).roundToInt()
        pipH = pipW * 4 / 3
        applyPipCorner(pipCorner)
    }

    // Place the small window in one of the four corners (0 = TL, 1 = TR, 2 = BL, 3 = BR)
    private fun applyPipCorner(corner: Int) {
        val m = dp(12)
        pipContainer.layoutParams = FrameLayout.LayoutParams(pipW, pipH, CORNER_GRAVITY[corner])
            .apply { setMargins(m, m, m, m) }
        pipContainer.translationX = 0f
        pipContainer.translationY = 0f
    }

    private fun snapPipToCorner(view: View) {
        val centerX = view.left + view.translationX + view.width / 2f
        val centerY = view.top + view.translationY + view.height / 2f
        val right = centerX > previewBox.width / 2f
        val bottom = centerY > previewBox.height / 2f
        pipCorner = (if (right) 1 else 0) + (if (bottom) 2 else 0)
        applyPipCorner(pipCorner)
    }

    private fun updateModeUi() {
        dualButton.text = if (dualMode) "Dual" else "Single"
        flipButton.isEnabled = !dualMode
        flipButton.alpha = if (dualMode) 0.4f else 1f
    }

    // Show the small window: live (concurrent) or as a still image (fallback)
    private fun showPip(visible: Boolean, live: Boolean) {
        pipContainer.visibility = if (visible) View.VISIBLE else View.GONE
        frontPreviewView.visibility = if (visible && live) View.VISIBLE else View.GONE
        pipImage.visibility = if (visible && !live) View.VISIBLE else View.GONE
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)

        future.addListener({
            cameraProvider = future.get()
            concurrentSupported = hasConcurrentBackFront(cameraProvider)

            try {
                if (dualMode && concurrentSupported) {
                    bindConcurrent()
                } else if (dualMode) {
                    bindSingle(CameraSelector.LENS_FACING_BACK)
                } else {
                    bindSingle(lensFacing)
                }
            } catch (exc: Exception) {
                Log.e(TAG, "Camera binding failed", exc)
                // Some phones list concurrent cameras but still refuse them; fall back to single
                if (dualMode) {
                    try {
                        bindSingle(CameraSelector.LENS_FACING_BACK)
                    } catch (exc2: Exception) {
                        Log.e(TAG, "Fallback binding failed", exc2)
                    }
                }
            }
            updateModeUi()
        }, ContextCompat.getMainExecutor(this))
    }

    // True if the phone can run a back and a front camera at the same time
    private fun hasConcurrentBackFront(provider: ProcessCameraProvider): Boolean {
        return provider.availableConcurrentCameraInfos.any { group ->
            CameraSelector.DEFAULT_BACK_CAMERA.filter(group).isNotEmpty() &&
                CameraSelector.DEFAULT_FRONT_CAMERA.filter(group).isNotEmpty()
        }
    }

    private fun currentRotation(): Int = previewView.display?.rotation ?: Surface.ROTATION_0

    private fun buildImageCapture(): ImageCapture {
        return ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setTargetRotation(currentRotation())
            .build()
    }

    private fun buildAnalysis(): ImageAnalysis {
        return ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { it.setAnalyzer(cameraExecutor) { frame -> detectFace(frame) } }
    }

    // Back and front cameras at the same time: back is the big picture, front is the small window
    private fun bindConcurrent() {
        cameraProvider.unbindAll()

        val backPreview = Preview.Builder().build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val frontPreview = Preview.Builder().build()
            .also { it.setSurfaceProvider(frontPreviewView.surfaceProvider) }

        val backCap = buildImageCapture()
        val frontCap = buildImageCapture()
        imageCapture = backCap
        frontCapture = frontCap

        val backGroup = UseCaseGroup.Builder()
            .addUseCase(backPreview)
            .addUseCase(backCap)
            .addUseCase(buildAnalysis())
            .build()
        val frontGroup = UseCaseGroup.Builder()
            .addUseCase(frontPreview)
            .addUseCase(frontCap)
            .build()

        val concurrent = cameraProvider.bindToLifecycle(
            listOf(
                ConcurrentCamera.SingleCameraConfig(CameraSelector.DEFAULT_BACK_CAMERA, backGroup, this),
                ConcurrentCamera.SingleCameraConfig(CameraSelector.DEFAULT_FRONT_CAMERA, frontGroup, this)
            )
        )

        camera = concurrent.cameras.firstOrNull {
            CameraSelector.DEFAULT_BACK_CAMERA.filter(listOf(it.cameraInfo)).isNotEmpty()
        } ?: concurrent.cameras[0]

        backActive = true
        showPip(visible = true, live = true)
        afterBind()
    }

    // One camera at a time. Used for Single mode and for the fallback in Dual mode.
    private fun bindSingle(facing: Int) {
        cameraProvider.unbindAll()

        val preview = Preview.Builder().build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val cap = buildImageCapture()
        imageCapture = cap
        frontCapture = null

        val selector = CameraSelector.Builder().requireLensFacing(facing).build()
        camera = cameraProvider.bindToLifecycle(this, selector, preview, cap, buildAnalysis())

        backActive = facing == CameraSelector.LENS_FACING_BACK
        // In Dual fallback the small window shows the last front shot as a still
        showPip(visible = dualMode, live = false)
        afterBind()
    }

    private fun afterBind() {
        val boostIndex = applyExposureBoost()
        setupExposureSlider(boostIndex)
        setZoom(zoomRatio)
        applyFlash()
        flashButton.isEnabled = backActive
    }

    // Always On keeps the light on. On uses the light only during a shot.
    private fun applyFlash() {
        camera?.cameraControl?.enableTorch(backActive && flashIndex == 2)
    }

    private fun updateFlashButton() {
        flashButton.text = flashLabels[flashIndex]
    }

    private fun setZoom(ratio: Float) {
        val cam = camera ?: return
        val zoomState = cam.cameraInfo.zoomState.value ?: return
        zoomRatio = ratio.coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
        cam.cameraControl.setZoomRatio(zoomRatio)
        updateZoomLabel()
    }

    private fun updateZoomLabel() {
        zoomButton.text = if (zoomRatio % 1f == 0f) {
            "${zoomRatio.toInt()}x"
        } else {
            String.format(Locale.US, "%.1fx", zoomRatio)
        }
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

    // Brighten the image slightly. Returns the index used, or null if unsupported.
    private fun applyExposureBoost(): Int? {
        val cam = camera ?: return null
        val state = cam.cameraInfo.exposureState
        if (!state.isExposureCompensationSupported) return null

        val stepEv = state.exposureCompensationStep.toFloat()
        val range = state.exposureCompensationRange
        val index = (EXPOSURE_BOOST_EV / stepEv).roundToInt()
            .coerceIn(range.lower, range.upper)

        cam.cameraControl.setExposureCompensationIndex(index)
        return index
    }

    private fun setupExposureSlider(boostIndex: Int?) {
        val cam = camera
        if (boostIndex == null || cam == null) {
            exposureSlider.visibility = View.GONE
            return
        }
        val range = cam.cameraInfo.exposureState.exposureCompensationRange
        exposureSlider.max = range.upper - range.lower
        exposureSlider.progress = boostIndex - range.lower
        exposureSlider.visibility = View.VISIBLE
    }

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
        shotIsFront = !dualMode && lensFacing == CameraSelector.LENS_FACING_FRONT

        // Meter on the face first if one is visible, then give the camera a moment to settle
        val face = faceCenter
        val faceDelay = if (face != null && backActive) {
            meterAtView(face.first * previewView.width, face.second * previewView.height)
            METERING_SETTLE_MS
        } else {
            0L
        }

        // Flash On: light the scene for the burst only, and wait briefly for it to warm up
        val pulse = backActive && flashIndex == 1
        if (pulse) {
            camera?.cameraControl?.enableTorch(true)
        }
        val delay = if (pulse) max(faceDelay, TORCH_WARMUP_MS) else faceDelay

        val shotDir = File(cacheDir, "shots/${System.currentTimeMillis()}").apply { mkdirs() }

        previewView.postDelayed({
            when {
                // Single mode: back or front burst only
                !dualMode -> captureBurst(capture, shotDir) { files, rot ->
                    finishShot(shotDir, files, rot, null, 0)
                }
                // Dual, concurrent: front shot and back burst at the same time
                frontCapture != null -> captureConcurrent(capture, shotDir)
                // Dual, fallback: back burst, then a quick front shot after rebinding
                else -> captureBurst(capture, shotDir) { files, rot ->
                    runOnUiThread { captureFrontAfterRebind(shotDir, files, rot) }
                }
            }
        }, delay)
    }

    private fun imageBytes(image: ImageProxy): ByteArray {
        val buffer = image.planes[0].buffer
        return ByteArray(buffer.remaining()).also { buffer.get(it) }
    }

    private fun captureBurst(
        capture: ImageCapture,
        shotDir: File,
        onDone: (List<File>, Int) -> Unit
    ) {
        captureFrame(capture, shotDir, 0, mutableListOf(), 0, onDone)
    }

    // Capture each burst frame as fast as the camera allows, saving each to a temp file
    private fun captureFrame(
        capture: ImageCapture,
        shotDir: File,
        index: Int,
        files: MutableList<File>,
        rotation: Int,
        onDone: (List<File>, Int) -> Unit
    ) {
        if (index == BURST_COUNT) {
            onDone(files, rotation)
            return
        }

        capture.takePicture(
            cameraExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val frameRotation = image.imageInfo.rotationDegrees
                    val bytes = imageBytes(image)
                    image.close()

                    val file = File(shotDir, "frame_$index.jpg")
                    file.writeBytes(bytes)
                    files.add(file)

                    captureFrame(capture, shotDir, index + 1, files, frameRotation, onDone)
                }

                override fun onError(exc: ImageCaptureException) {
                    Log.e(TAG, "Burst frame failed", exc)
                    captureFrame(capture, shotDir, index + 1, files, rotation, onDone)
                }
            }
        )
    }

    // Dual, concurrent: the front shot and the back burst run together.
    // The shot is finished when both are done.
    private fun captureConcurrent(back: ImageCapture, shotDir: File) {
        val front = frontCapture
        val lock = Any()
        var frontFile: File? = null
        var frontRot = 0
        var frontDone = front == null
        var backResult: Pair<List<File>, Int>? = null
        var finished = false

        fun tryFinish() {
            synchronized(lock) {
                val result = backResult ?: return
                if (!frontDone || finished) return
                finished = true
                finishShot(shotDir, result.first, result.second, frontFile, frontRot)
            }
        }

        front?.takePicture(
            cameraExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val rot = image.imageInfo.rotationDegrees
                    val bytes = imageBytes(image)
                    image.close()
                    val file = File(shotDir, "front.jpg").also { it.writeBytes(bytes) }
                    synchronized(lock) {
                        frontFile = file
                        frontRot = rot
                        frontDone = true
                    }
                    tryFinish()
                }

                override fun onError(exc: ImageCaptureException) {
                    Log.e(TAG, "Front capture failed", exc)
                    synchronized(lock) { frontDone = true }
                    tryFinish()
                }
            }
        )

        captureBurst(back, shotDir) { files, rot ->
            synchronized(lock) { backResult = Pair(files, rot) }
            tryFinish()
        }
    }

    // Dual, fallback: switch to the front camera for one quick shot, then back to the back camera
    private fun captureFrontAfterRebind(shotDir: File, backFiles: List<File>, backRot: Int) {
        cameraProvider.unbindAll()
        val frontCap = buildImageCapture()
        cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, frontCap)

        frontCap.takePicture(
            cameraExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val rot = image.imageInfo.rotationDegrees
                    val bytes = imageBytes(image)
                    image.close()
                    val file = File(shotDir, "front.jpg").also { it.writeBytes(bytes) }
                    setPipThumb(file, rot)
                    runOnUiThread { bindSingle(CameraSelector.LENS_FACING_BACK) }
                    finishShot(shotDir, backFiles, backRot, file, rot)
                }

                override fun onError(exc: ImageCaptureException) {
                    Log.e(TAG, "Front fallback capture failed", exc)
                    runOnUiThread { bindSingle(CameraSelector.LENS_FACING_BACK) }
                    finishShot(shotDir, backFiles, backRot, null, 0)
                }
            }
        )
    }

    // Show the last front shot in the small window (fallback mode)
    private fun setPipThumb(file: File, rotation: Int) {
        val options = BitmapFactory.Options().apply { inSampleSize = 8 }
        val raw = BitmapFactory.decodeFile(file.absolutePath, options) ?: return
        val matrix = Matrix().apply {
            postRotate(rotation.toFloat())
            postScale(-1f, 1f)
        }
        val thumb = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        mainHandler.post { pipImage.setImageBitmap(thumb) }
    }

    // Hand the frames to the background and free the shutter right away
    private fun finishShot(
        shotDir: File,
        backFiles: List<File>,
        backRot: Int,
        frontFile: File?,
        frontRot: Int
    ) {
        if (flashIndex == 1) {
            camera?.cameraControl?.enableTorch(false)
        }

        if (backFiles.isEmpty()) {
            showToast("Capture failed")
            shotDir.deleteRecursively()
            isShooting = false
            return
        }

        pendingShots.incrementAndGet()
        updateSpinner()
        isShooting = false

        val mirrorBack = shotIsFront
        val corner = pipCorner

        processExecutor.execute {
            try {
                val result = ImageProcessor.processShot(
                    this, backFiles, backRot, mirrorBack, frontFile, frontRot, corner
                )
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

    // Open the latest shot inside AutoCam
    private fun openLastShot() {
        val uri = lastSavedUri
        if (uri == null) {
            showToast("No photos yet")
            return
        }
        val intent = Intent(this, PhotoViewActivity::class.java)
            .putExtra(PhotoViewActivity.EXTRA_URI, uri.toString())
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
        private const val BURST_COUNT = 5
        private const val METERING_SETTLE_MS = 400L
        private const val TORCH_WARMUP_MS = 300L

        // Gravity for each corner: 0 = TL, 1 = TR, 2 = BL, 3 = BR
        private val CORNER_GRAVITY = intArrayOf(
            Gravity.TOP or Gravity.START,
            Gravity.TOP or Gravity.END,
            Gravity.BOTTOM or Gravity.START,
            Gravity.BOTTOM or Gravity.END
        )
    }
}