package com.example.autocam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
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
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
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
    private lateinit var flashButton: ImageButton
    private lateinit var zoomButton: ImageButton
    private lateinit var zoomLabel: TextView
    private lateinit var dualButton: ImageButton
    private lateinit var gridButton: ImageButton
    private lateinit var flipButton: ImageButton
    private lateinit var shutterButton: Button
    private lateinit var thumbView: ImageView
    private lateinit var thumbSpinner: ProgressBar
    private lateinit var exposureSlider: SeekBar

    private lateinit var cameraProvider: ProcessCameraProvider

    // lensFacing is the big camera in Dual mode, or the only camera in Single mode
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var dualMode = true

    private var imageCapture: ImageCapture? = null   // big camera, used for the burst
    private var smallCapture: ImageCapture? = null   // small camera, only when both run at once
    private var camera: Camera? = null               // big camera: zoom, exposure, focus
    private var backCamera: Camera? = null          // back camera: torch (flash)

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
        zoomLabel = findViewById(R.id.zoomLabel)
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

        // Flip swaps which camera is the big picture in Dual mode, and switches cameras in Single mode
        flipButton.setOnClickListener {
            if (isShooting) return@setOnClickListener
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraSelector.LENS_FACING_FRONT
            } else {
                CameraSelector.LENS_FACING_BACK
            }
            zoomRatio = 1f
            Log.i(TAG, "Flip: big camera facing=$lensFacing")
            startCamera()
        }

        dualButton.setOnClickListener {
            if (isShooting) return@setOnClickListener
            dualMode = !dualMode
            zoomRatio = 1f
            updateModeUi()
            Log.i(TAG, "Dual toggled: dualMode=$dualMode")
            startCamera()
        }

        flashButton.setOnClickListener {
            flashIndex = (flashIndex + 1) % flashLabels.size
            updateFlashIcon()
            applyFlash()
        }

        zoomButton.setOnClickListener {
            setZoom(if (zoomRatio < 1.5f) 2f else 1f)
        }

        gridButton.setOnClickListener {
            val showing = gridOverlay.visibility == View.VISIBLE
            gridOverlay.visibility = if (showing) View.GONE else View.VISIBLE
            tint(gridButton, !showing)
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

        updateFlashIcon()
        updateZoomLabel()
        updateModeUi()
        tint(gridButton, false)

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

    // Yellow when a setting is active, white when it's off
    private fun tint(view: ImageView, active: Boolean) {
        view.setColorFilter(if (active) ACTIVE_COLOR else Color.WHITE)
    }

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
        dualButton.setImageResource(if (dualMode) R.drawable.ic_dual else R.drawable.ic_single)
        dualButton.contentDescription = if (dualMode) "Dual camera" else "Single camera"
        tint(dualButton, dualMode)
    }

    private fun updateFlashIcon() {
        flashButton.setImageResource(
            when (flashIndex) {
                1 -> R.drawable.ic_flash_on
                2 -> R.drawable.ic_torch
                else -> R.drawable.ic_flash_off
            }
        )
        flashButton.contentDescription = flashLabels[flashIndex]
        tint(flashButton, flashIndex != 0)
    }

    private fun updateZoomLabel() {
        zoomLabel.text = if (zoomRatio % 1f == 0f) {
            "${zoomRatio.toInt()}x"
        } else {
            String.format(Locale.US, "%.1fx", zoomRatio)
        }
        tint(zoomButton, zoomRatio > 1.01f)
    }

    private fun selectorFor(facing: Int): CameraSelector =
        CameraSelector.Builder().requireLensFacing(facing).build()

    private fun findCamera(cameras: List<Camera>, facing: Int): Camera? {
        val selector = selectorFor(facing)
        return cameras.firstOrNull { selector.filter(listOf(it.cameraInfo)).isNotEmpty() }
    }

    // Show the small window: live (both cameras running) or as a still image (fallback)
    private fun showPip(visible: Boolean, live: Boolean) {
        pipContainer.visibility = if (visible) View.VISIBLE else View.GONE
        frontPreviewView.visibility = if (visible && live) View.VISIBLE else View.GONE
        pipImage.visibility = if (visible && !live) View.VISIBLE else View.GONE
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)

        future.addListener({
            cameraProvider = future.get()
            val concurrent = hasConcurrentBackFront(cameraProvider)
            Log.i(TAG, "startCamera: dual=$dualMode concurrent=$concurrent big=$lensFacing")

            try {
                if (dualMode && concurrent) {
                    bindConcurrent()
                    showToast("Dual: live")
                } else {
                    bindSingle(lensFacing)
                    if (dualMode) showToast("Dual: fallback (quick shot)")
                }
            } catch (exc: Exception) {
                Log.e(TAG, "Binding failed, using single camera", exc)
                try {
                    bindSingle(lensFacing)
                } catch (exc2: Exception) {
                    Log.e(TAG, "Single camera binding failed", exc2)
                    showToast("Camera could not start")
                }
            }
            updateModeUi()
        }, ContextCompat.getMainExecutor(this))
    }

    // True if the phone can run a back and a front camera at the same time
    private fun hasConcurrentBackFront(provider: ProcessCameraProvider): Boolean {
        val groups = provider.availableConcurrentCameraInfos
        Log.i(TAG, "Concurrent camera groups reported: ${groups.size}")
        return groups.any { group ->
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

    // Both cameras at the same time. The big one (lensFacing) fills the screen, the other is the small window.
    private fun bindConcurrent() {
        cameraProvider.unbindAll()

        val bigIsBack = lensFacing == CameraSelector.LENS_FACING_BACK
        val backView = if (bigIsBack) previewView else frontPreviewView
        val frontView = if (bigIsBack) frontPreviewView else previewView

        val backPreview = Preview.Builder().build()
            .also { it.setSurfaceProvider(backView.surfaceProvider) }
        val frontPreview = Preview.Builder().build()
            .also { it.setSurfaceProvider(frontView.surfaceProvider) }

        val backCap = buildImageCapture()
        val frontCap = buildImageCapture()

        // Face detection runs on the big camera
        val backGroup = UseCaseGroup.Builder()
            .addUseCase(backPreview)
            .addUseCase(backCap)
            .apply { if (bigIsBack) addUseCase(buildAnalysis()) }
            .build()
        val frontGroup = UseCaseGroup.Builder()
            .addUseCase(frontPreview)
            .addUseCase(frontCap)
            .apply { if (!bigIsBack) addUseCase(buildAnalysis()) }
            .build()

        val concurrent = cameraProvider.bindToLifecycle(
            listOf(
                ConcurrentCamera.SingleCameraConfig(CameraSelector.DEFAULT_BACK_CAMERA, backGroup, this),
                ConcurrentCamera.SingleCameraConfig(CameraSelector.DEFAULT_FRONT_CAMERA, frontGroup, this)
            )
        )

        camera = findCamera(concurrent.cameras, lensFacing)
        backCamera = findCamera(concurrent.cameras, CameraSelector.LENS_FACING_BACK)
        imageCapture = if (bigIsBack) backCap else frontCap
        smallCapture = if (bigIsBack) frontCap else backCap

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
        smallCapture = null

        camera = cameraProvider.bindToLifecycle(this, selectorFor(facing), preview, cap, buildAnalysis())
        backCamera = if (facing == CameraSelector.LENS_FACING_BACK) camera else null

        // In Dual fallback the small window shows the last quick shot as a still image
        showPip(visible = dualMode, live = false)
        afterBind()
    }

    private fun afterBind() {
        val boostIndex = applyExposureBoost()
        setupExposureSlider(boostIndex)
        setZoom(zoomRatio)
        applyFlash()
        flashButton.isEnabled = backCamera != null
        updateModeUi()
    }

    // Always On keeps the back camera's light on. On uses the light only during a shot.
    private fun applyFlash() {
        backCamera?.cameraControl?.enableTorch(flashIndex == 2)
    }

    private fun setZoom(ratio: Float) {
        val cam = camera ?: return
        val zoomState = cam.cameraInfo.zoomState.value ?: return
        zoomRatio = ratio.coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
        cam.cameraControl.setZoomRatio(zoomRatio)
        updateZoomLabel()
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
        val big = imageCapture ?: return
        if (isShooting) return
        isShooting = true
        shotIsFront = lensFacing == CameraSelector.LENS_FACING_FRONT

        // Meter on the face first if one is visible, then give the camera a moment to settle
        val face = faceCenter
        val faceDelay = if (face != null) {
            meterAtView(face.first * previewView.width, face.second * previewView.height)
            METERING_SETTLE_MS
        } else {
            0L
        }

        // Flash On: light the scene for the burst only, and wait briefly for it to warm up
        val pulse = backCamera != null && flashIndex == 1
        if (pulse) {
            backCamera?.cameraControl?.enableTorch(true)
        }
        val delay = if (pulse) max(faceDelay, TORCH_WARMUP_MS) else faceDelay

        val shotDir = File(cacheDir, "shots/${System.currentTimeMillis()}").apply { mkdirs() }

        previewView.postDelayed({
            val small = smallCapture
            when {
                // Single mode: one camera, burst only
                !dualMode -> captureBurst(big, shotDir) { files, rot ->
                    finishShot(shotDir, files, rot, null, 0, false)
                }
                // Dual, both cameras running: small shot and big burst at the same time
                small != null -> captureConcurrent(big, small, shotDir)
                // Dual fallback: big burst, then a quick shot from the other camera
                else -> captureBurst(big, shotDir) { files, rot ->
                    runOnUiThread { captureSmallAfterRebind(shotDir, files, rot) }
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

    // Dual, both cameras running: the small shot and the big burst run together.
    // The shot is finished when both are done.
    private fun captureConcurrent(big: ImageCapture, small: ImageCapture, shotDir: File) {
        val smallIsFront = lensFacing == CameraSelector.LENS_FACING_BACK
        val lock = Any()
        var smallFile: File? = null
        var smallRot = 0
        var smallDone = false
        var bigResult: Pair<List<File>, Int>? = null
        var finished = false

        fun tryFinish() {
            synchronized(lock) {
                val result = bigResult ?: return
                if (!smallDone || finished) return
                finished = true
                finishShot(shotDir, result.first, result.second, smallFile, smallRot, smallIsFront)
            }
        }

        small.takePicture(
            cameraExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val rot = image.imageInfo.rotationDegrees
                    val bytes = imageBytes(image)
                    image.close()
                    val file = File(shotDir, "small.jpg").also { it.writeBytes(bytes) }
                    synchronized(lock) {
                        smallFile = file
                        smallRot = rot
                        smallDone = true
                    }
                    tryFinish()
                }

                override fun onError(exc: ImageCaptureException) {
                    Log.e(TAG, "Small window capture failed", exc)
                    synchronized(lock) { smallDone = true }
                    tryFinish()
                }
            }
        )

        captureBurst(big, shotDir) { files, rot ->
            synchronized(lock) { bigResult = Pair(files, rot) }
            tryFinish()
        }
    }

    // Dual fallback: switch to the other camera for one quick shot, then switch back to the big one
    private fun captureSmallAfterRebind(shotDir: File, bigFiles: List<File>, bigRot: Int) {
        val smallFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
            CameraSelector.LENS_FACING_FRONT
        } else {
            CameraSelector.LENS_FACING_BACK
        }
        val smallIsFront = smallFacing == CameraSelector.LENS_FACING_FRONT

        cameraProvider.unbindAll()
        val cap = buildImageCapture()
        try {
            cameraProvider.bindToLifecycle(this, selectorFor(smallFacing), cap)
        } catch (exc: Exception) {
            Log.e(TAG, "Quick shot camera bind failed", exc)
            restoreBig()
            finishShot(shotDir, bigFiles, bigRot, null, 0, smallIsFront)
            return
        }

        cap.takePicture(
            cameraExecutor,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val rot = image.imageInfo.rotationDegrees
                    val bytes = imageBytes(image)
                    image.close()
                    val file = File(shotDir, "small.jpg").also { it.writeBytes(bytes) }
                    setPipThumb(file, rot, smallIsFront)
                    restoreBig()
                    finishShot(shotDir, bigFiles, bigRot, file, rot, smallIsFront)
                }

                override fun onError(exc: ImageCaptureException) {
                    Log.e(TAG, "Quick shot capture failed", exc)
                    restoreBig()
                    finishShot(shotDir, bigFiles, bigRot, null, 0, smallIsFront)
                }
            }
        )
    }

    // Switch the preview back to the big camera (must run on the main thread)
    private fun restoreBig() {
        mainHandler.post {
            try {
                bindSingle(lensFacing)
            } catch (exc: Exception) {
                Log.e(TAG, "Restoring the big camera failed", exc)
            }
        }
    }

    // Show the last quick shot in the small window (fallback mode)
    private fun setPipThumb(file: File, rotation: Int, mirror: Boolean) {
        val options = BitmapFactory.Options().apply { inSampleSize = 8 }
        val raw = BitmapFactory.decodeFile(file.absolutePath, options) ?: return
        val matrix = Matrix().apply {
            postRotate(rotation.toFloat())
            if (mirror) postScale(-1f, 1f)
        }
        val thumb = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        mainHandler.post { pipImage.setImageBitmap(thumb) }
    }

    // Hand the frames to the background and free the shutter right away
    private fun finishShot(
        shotDir: File,
        bigFiles: List<File>,
        bigRot: Int,
        smallFile: File?,
        smallRot: Int,
        smallIsFront: Boolean
    ) {
        if (flashIndex == 1) {
            backCamera?.cameraControl?.enableTorch(false)
        }

        if (bigFiles.isEmpty()) {
            showToast("Capture failed")
            shotDir.deleteRecursively()
            isShooting = false
            return
        }

        pendingShots.incrementAndGet()
        updateSpinner()
        isShooting = false

        val mirrorBig = shotIsFront
        val corner = pipCorner

        processExecutor.execute {
            try {
                val result = ImageProcessor.processShot(
                    this, bigFiles, bigRot, mirrorBig,
                    smallFile, smallRot, smallIsFront, corner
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
        private const val EXPOSURE_BOOST_EV = 0.3f
        private const val BURST_COUNT = 3
        private const val METERING_SETTLE_MS = 400L
        private const val TORCH_WARMUP_MS = 300L
        private const val ACTIVE_COLOR = 0xFFFFD54F.toInt()

        // Gravity for each corner: 0 = TL, 1 = TR, 2 = BL, 3 = BR
        private val CORNER_GRAVITY = intArrayOf(
            Gravity.TOP or Gravity.START,
            Gravity.TOP or Gravity.END,
            Gravity.BOTTOM or Gravity.START,
            Gravity.BOTTOM or Gravity.END
        )
    }
}