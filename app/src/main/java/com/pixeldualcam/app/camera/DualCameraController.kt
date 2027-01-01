package com.pixeldualcam.app.camera

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Size
import android.view.Display
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.DisplayOrientedMeteringPointFactory
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.pixeldualcam.app.gl.DualCamGlRenderer
import com.pixeldualcam.app.model.ActiveZoomTarget
import com.pixeldualcam.app.model.AspectRatioOption
import com.pixeldualcam.app.model.CameraUiState
import com.pixeldualcam.app.model.CaptureMode
import com.pixeldualcam.app.model.FlashOption
import com.pixeldualcam.app.model.PipConfig
import com.pixeldualcam.app.model.TimerOption
import com.pixeldualcam.app.storage.MediaStoreRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

class DualCameraController(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val _state = MutableStateFlow(CameraUiState())
    val state: StateFlow<CameraUiState> = _state.asStateFlow()

    val renderer = DualCamGlRenderer()
    private val mediaRepo = MediaStoreRepository(context)
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    private var cameraProvider: ProcessCameraProvider? = null
    private var primaryCamera: Camera? = null
    private var secondaryCamera: Camera? = null
    private var imageCapture: ImageCapture? = null

    private var mediaRecorder: MediaRecorder? = null
    private var activeVideoUri: Uri? = null
    private var activeVideoPfd: ParcelFileDescriptor? = null
    private var recordingTimerJob: Job? = null
    private var bannerClearJob: Job? = null
    private var timerCaptureJob: Job? = null

    private var lastViewportWidth = 1080
    private var lastViewportHeight = 1920

    private val orientationListener = object : OrientationEventListener(context) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation == ORIENTATION_UNKNOWN) return
            val current = _state.value.deviceOrientationDegrees
            val snapped = snapOrientationWithHysteresis(orientation, current)
            if (snapped != current) {
                _state.update { it.copy(deviceOrientationDegrees = snapped) }
                // Sync native ImageCapture rotation so single-lens photos are always upright
                imageCapture?.targetRotation = degreesToSurfaceRotation((360 - snapped) % 360)
            }
        }
    }

    init {
        if (orientationListener.canDetectOrientation()) {
            orientationListener.enable()
        }
    }

    fun updateViewportSize(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            lastViewportWidth = width
            lastViewportHeight = height
        }
    }

    fun bind(lifecycleOwner: LifecycleOwner) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            cameraProvider = future.get()
            rebindUseCases(lifecycleOwner)
        }, ContextCompat.getMainExecutor(context))
    }

    fun rebindUseCases(lifecycleOwner: LifecycleOwner) {
        val provider = cameraProvider ?: return
        val current = _state.value

        val hasHardwareConcurrent = context.packageManager
            .hasSystemFeature(PackageManager.FEATURE_CAMERA_CONCURRENT)
        val concurrentPair = findFrontBackConcurrentPair(provider)
        val canRunDual = hasHardwareConcurrent && concurrentPair != null

        _state.update { it.copy(concurrentSupported = canRunDual) }

        provider.unbindAll()
        renderer.resetStreams()
        primaryCamera = null
        secondaryCamera = null
        imageCapture = null

        if (current.mode == CaptureMode.DUAL_PIP && canRunDual && concurrentPair != null) {
            bindConcurrentDual(provider, lifecycleOwner, concurrentPair.first, concurrentPair.second)
        } else {
            val fallbackBanner = if (current.mode == CaptureMode.DUAL_PIP && !canRunDual) {
                "Concurrent front/back camera hardware not reported on this device. Using single lens."
            } else {
                null
            }
            bindSingleCamera(provider, lifecycleOwner, current.isFrontPrimarySingle, fallbackBanner)
        }
    }

    private fun buildResolutionSelector(aspectRatio: AspectRatioOption, mode: CaptureMode): ResolutionSelector {
        val use4x3 = mode != CaptureMode.VIDEO && aspectRatio == AspectRatioOption.RATIO_4_3
        val strategy = if (use4x3) {
            AspectRatioStrategy(
                AspectRatio.RATIO_4_3,
                AspectRatioStrategy.FALLBACK_RULE_AUTO
            )
        } else {
            AspectRatioStrategy(
                AspectRatio.RATIO_16_9,
                AspectRatioStrategy.FALLBACK_RULE_AUTO
            )
        }
        return ResolutionSelector.Builder()
            .setAspectRatioStrategy(strategy)
            .build()
    }

    private fun findFrontBackConcurrentPair(
        provider: ProcessCameraProvider
    ): Pair<CameraSelector, CameraSelector>? {
        for (infos in provider.availableConcurrentCameraInfos) {
            val back = infos.firstOrNull { it.lensFacing == CameraSelector.LENS_FACING_BACK }
            val front = infos.firstOrNull { it.lensFacing == CameraSelector.LENS_FACING_FRONT }
            if (back != null && front != null) {
                return Pair(back.cameraSelector, front.cameraSelector)
            }
        }
        return null
    }

    private fun bindConcurrentDual(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        backSelector: CameraSelector,
        frontSelector: CameraSelector
    ) {
        val current = _state.value
        val selector = buildResolutionSelector(current.aspectRatio, current.mode)

        val backPreview = Preview.Builder()
            .setResolutionSelector(selector)
            .setTargetRotation(Surface.ROTATION_0)
            .build().apply {
                setSurfaceProvider(cameraExecutor) { request ->
                    val res = request.resolution
                    renderer.setStreamInfo(
                        primary = true,
                        width = res.width,
                        height = res.height,
                        rotationDegrees = 90,
                        targetRotationDegrees = 0
                    )
                    request.setTransformationInfoListener(cameraExecutor) { info ->
                        renderer.setStreamTransform(
                            primary = true,
                            rotationDegrees = info.rotationDegrees,
                            targetRotationDegrees = surfaceRotationToDegrees(info.targetRotation)
                        )
                    }
                    val surface = renderer.createCameraInputSurface(true, res.width, res.height)
                    request.provideSurface(surface, cameraExecutor) { surface.release() }
                }
            }

        val frontPreview = Preview.Builder()
            .setResolutionSelector(selector)
            .setTargetRotation(Surface.ROTATION_0)
            .build().apply {
                setSurfaceProvider(cameraExecutor) { request ->
                    val res = request.resolution
                    renderer.setStreamInfo(
                        primary = false,
                        width = res.width,
                        height = res.height,
                        rotationDegrees = 270,
                        targetRotationDegrees = 0
                    )
                    request.setTransformationInfoListener(cameraExecutor) { info ->
                        renderer.setStreamTransform(
                            primary = false,
                            rotationDegrees = info.rotationDegrees,
                            targetRotationDegrees = surfaceRotationToDegrees(info.targetRotation)
                        )
                    }
                    val surface = renderer.createCameraInputSurface(false, res.width, res.height)
                    request.provideSurface(surface, cameraExecutor) { surface.release() }
                }
            }

        val backGroup = UseCaseGroup.Builder().addUseCase(backPreview).build()
        val frontGroup = UseCaseGroup.Builder().addUseCase(frontPreview).build()

        val primaryConfig = ConcurrentCamera.SingleCameraConfig(
            backSelector, backGroup, lifecycleOwner
        )
        val secondaryConfig = ConcurrentCamera.SingleCameraConfig(
            frontSelector, frontGroup, lifecycleOwner
        )

        try {
            val concurrentCamera = provider.bindToLifecycle(listOf(primaryConfig, secondaryConfig))
            primaryCamera = concurrentCamera.cameras.firstOrNull {
                it.cameraInfo.lensFacing == CameraSelector.LENS_FACING_BACK
            }
            secondaryCamera = concurrentCamera.cameras.firstOrNull {
                it.cameraInfo.lensFacing == CameraSelector.LENS_FACING_FRONT
            }

            syncCameraCapabilities(dualActive = true)
            pushRenderParams()
        } catch (e: Exception) {
            bindSingleCamera(
                provider,
                lifecycleOwner,
                isFront = false,
                banner = "Dual camera session unavailable: ${e.localizedMessage ?: "using single lens"}"
            )
        }
    }

    private fun bindSingleCamera(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        isFront: Boolean,
        banner: String?
    ) {
        val current = _state.value
        val cameraSelector = if (isFront) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }
        val resSelector = buildResolutionSelector(current.aspectRatio, current.mode)

        val preview = Preview.Builder()
            .setResolutionSelector(resSelector)
            .setTargetRotation(Surface.ROTATION_0)
            .build().apply {
                setSurfaceProvider(cameraExecutor) { request ->
                    val res = request.resolution
                    renderer.setStreamInfo(
                        primary = true,
                        width = res.width,
                        height = res.height,
                        rotationDegrees = if (isFront) 270 else 90,
                        targetRotationDegrees = 0
                    )
                    request.setTransformationInfoListener(cameraExecutor) { info ->
                        renderer.setStreamTransform(
                            primary = true,
                            rotationDegrees = info.rotationDegrees,
                            targetRotationDegrees = surfaceRotationToDegrees(info.targetRotation)
                        )
                    }
                    val surface = renderer.createCameraInputSurface(true, res.width, res.height)
                    request.provideSurface(surface, cameraExecutor) { surface.release() }
                }
            }

        val capture = ImageCapture.Builder()
            .setResolutionSelector(resSelector)
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setTargetRotation(degreesToSurfaceRotation((360 - current.deviceOrientationDegrees) % 360))
            .build()
        imageCapture = capture

        try {
            primaryCamera = provider.bindToLifecycle(lifecycleOwner, cameraSelector, preview, capture)
            secondaryCamera = null
            syncCameraCapabilities(dualActive = false, banner = banner)
            pushRenderParams()
        } catch (e: Exception) {
            showTransientBanner("Camera bind error: ${e.localizedMessage}")
        }
    }

    private fun syncCameraCapabilities(dualActive: Boolean, banner: String? = null) {
        val pZoomState = primaryCamera?.cameraInfo?.zoomState?.value
        val sZoomState = secondaryCamera?.cameraInfo?.zoomState?.value

        val pMin = (pZoomState?.minZoomRatio ?: 1.0f).coerceAtMost(1.0f)
        val pMax = (pZoomState?.maxZoomRatio ?: 8.0f).coerceIn(2.0f, 10.0f)
        val sMin = (sZoomState?.minZoomRatio ?: 1.0f).coerceAtMost(1.0f)
        val sMax = (sZoomState?.maxZoomRatio ?: 1.0f).coerceAtLeast(4.0f).coerceAtMost(6.0f)
        val expRange = primaryCamera?.cameraInfo?.exposureState?.exposureCompensationRange

        val initialPrimaryZoom = 1.0f.coerceIn(pMin, pMax)
        val initialSecondaryZoom = 1.0f.coerceIn(sMin, sMax)

        primaryCamera?.cameraControl?.setZoomRatio(initialPrimaryZoom)
        if ((sZoomState?.maxZoomRatio ?: 1.0f) > 1.05f) {
            secondaryCamera?.cameraControl?.setZoomRatio(initialSecondaryZoom)
        }

        _state.update {
            it.copy(
                dualActive = dualActive,
                primaryMinZoom = pMin,
                primaryZoom = initialPrimaryZoom,
                primaryMaxZoom = pMax,
                secondaryMinZoom = sMin,
                secondaryZoom = initialSecondaryZoom,
                secondaryMaxZoom = sMax,
                activeZoomTarget = if (!dualActive) ActiveZoomTarget.PRIMARY else it.activeZoomTarget,
                exposureMin = expRange?.lower ?: -6,
                exposureMax = expRange?.upper ?: 6,
                exposureIndex = 0
            )
        }
        if (banner != null) {
            showTransientBanner(banner, durationMs = 4000L)
        }
        applyFlashOption(_state.value.flashOption)
    }

    fun setMode(mode: CaptureMode, lifecycleOwner: LifecycleOwner) {
        if (_state.value.isRecording) return
        _state.update { it.copy(mode = mode) }
        rebindUseCases(lifecycleOwner)
    }

    fun cycleAspectRatio(lifecycleOwner: LifecycleOwner) {
        if (_state.value.isRecording) return
        val next = when (_state.value.aspectRatio) {
            AspectRatioOption.RATIO_4_3 -> AspectRatioOption.RATIO_16_9
            AspectRatioOption.RATIO_16_9 -> AspectRatioOption.FULL
            AspectRatioOption.FULL -> AspectRatioOption.RATIO_4_3
        }
        setAspectRatio(next, lifecycleOwner)
    }

    fun setAspectRatio(option: AspectRatioOption, lifecycleOwner: LifecycleOwner) {
        if (_state.value.isRecording || _state.value.aspectRatio == option) return
        _state.update { it.copy(aspectRatio = option) }
        rebindUseCases(lifecycleOwner)
    }

    fun toggleSingleCameraLens(lifecycleOwner: LifecycleOwner) {
        if (_state.value.dualActive) {
            updatePipConfig { it.copy(swapCameras = !it.swapCameras) }
        } else {
            if (_state.value.isRecording) return
            _state.update { it.copy(isFrontPrimarySingle = !it.isFrontPrimarySingle) }
            rebindUseCases(lifecycleOwner)
        }
    }

    fun updatePipConfig(transform: (PipConfig) -> PipConfig) {
        _state.update { it.copy(pipConfig = transform(it.pipConfig)) }
        pushRenderParams()
    }

    fun toggleMirrorSelfie() {
        updatePipConfig { it.copy(mirrorSelfie = !it.mirrorSelfie) }
    }

    fun toggleMuteAudio() {
        if (_state.value.isRecording) return
        _state.update { it.copy(muteAudio = !it.muteAudio) }
    }

    fun setActiveZoomTarget(target: ActiveZoomTarget) {
        _state.update { it.copy(activeZoomTarget = target) }
    }

    fun setZoom(target: ActiveZoomTarget, requestedZoom: Float) {
        val current = _state.value
        if (target == ActiveZoomTarget.PRIMARY) {
            val clamped = requestedZoom.coerceIn(current.primaryMinZoom, current.primaryMaxZoom)
            val hwMin = primaryCamera?.cameraInfo?.zoomState?.value?.minZoomRatio ?: 1.0f
            val hwMax = primaryCamera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1.0f
            val hwZoom = clamped.coerceIn(hwMin, hwMax)
            primaryCamera?.cameraControl?.setZoomRatio(hwZoom)
            _state.update { it.copy(primaryZoom = clamped) }
        } else {
            val clamped = requestedZoom.coerceIn(current.secondaryMinZoom, current.secondaryMaxZoom)
            val hwMin = secondaryCamera?.cameraInfo?.zoomState?.value?.minZoomRatio ?: 1.0f
            val hwMax = secondaryCamera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1.0f
            if (hwMax > 1.05f || hwMin < 0.99f) {
                secondaryCamera?.cameraControl?.setZoomRatio(clamped.coerceIn(hwMin, hwMax))
            }
            _state.update { it.copy(secondaryZoom = clamped) }
        }
        pushRenderParams()
    }

    fun setExposure(index: Int) {
        val clamped = index.coerceIn(_state.value.exposureMin, _state.value.exposureMax)
        val targetCam = if (_state.value.dualActive && _state.value.pipConfig.swapCameras) {
            secondaryCamera ?: primaryCamera
        } else {
            primaryCamera
        }
        targetCam?.cameraControl?.setExposureCompensationIndex(clamped)
        _state.update { it.copy(exposureIndex = clamped) }
    }

    fun cycleFlash() {
        val next = when (_state.value.flashOption) {
            FlashOption.OFF -> FlashOption.AUTO
            FlashOption.AUTO -> FlashOption.ON
            FlashOption.ON -> FlashOption.TORCH
            FlashOption.TORCH -> FlashOption.OFF
        }
        applyFlashOption(next)
    }

    private fun applyFlashOption(option: FlashOption) {
        _state.update { it.copy(flashOption = option) }
        primaryCamera?.cameraControl?.enableTorch(option == FlashOption.TORCH)
        imageCapture?.flashMode = when (option) {
            FlashOption.OFF, FlashOption.TORCH -> ImageCapture.FLASH_MODE_OFF
            FlashOption.AUTO -> ImageCapture.FLASH_MODE_AUTO
            FlashOption.ON -> ImageCapture.FLASH_MODE_ON
        }
    }

    fun cycleTimer() {
        val next = when (_state.value.timerOption) {
            TimerOption.OFF -> TimerOption.THREE
            TimerOption.THREE -> TimerOption.TEN
            TimerOption.TEN -> TimerOption.OFF
        }
        _state.update { it.copy(timerOption = next) }
    }

    fun toggleGrid() {
        _state.update { it.copy(showGrid = !it.showGrid) }
    }

    fun togglePipDrawer() {
        _state.update { it.copy(showPipDrawer = !it.showPipDrawer) }
    }

    /**
     * Focuses & meters on the exact camera tapped (PiP camera if tapped inside PiP,
     * otherwise background camera) using DisplayOrientedMeteringPointFactory for accurate mapping.
     */
    fun tapToFocus(
        tapX: Float,
        tapY: Float,
        viewWidth: Float,
        viewHeight: Float,
        display: Display?,
        focusSecondaryStream: Boolean
    ) {
        val targetCamera = if (_state.value.dualActive) {
            val useSecondary = if (_state.value.pipConfig.swapCameras) !focusSecondaryStream else focusSecondaryStream
            if (useSecondary) secondaryCamera ?: primaryCamera else primaryCamera
        } else {
            primaryCamera
        } ?: return

        val safeW = viewWidth.coerceAtLeast(1f)
        val safeH = viewHeight.coerceAtLeast(1f)

        val factory = if (display != null) {
            DisplayOrientedMeteringPointFactory(display, targetCamera.cameraInfo, safeW, safeH)
        } else {
            SurfaceOrientedMeteringPointFactory(safeW, safeH)
        }

        val point = factory.createPoint(tapX, tapY)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(4, TimeUnit.SECONDS)
            .build()
        targetCamera.cameraControl.startFocusAndMetering(action)
    }

    fun triggerPhotoCapture(onSaved: (Uri?) -> Unit) {
        // Cancel an active countdown if tapped again
        if (_state.value.timerCountdown > 0) {
            timerCaptureJob?.cancel()
            _state.update { it.copy(timerCountdown = 0) }
            onSaved(null)
            return
        }

        val delaySec = _state.value.timerOption.seconds
        timerCaptureJob = scope.launch {
            if (delaySec > 0) {
                for (i in delaySec downTo 1) {
                    _state.update { it.copy(timerCountdown = i) }
                    delay(1000L)
                }
                _state.update { it.copy(timerCountdown = 0) }
            }
            executePhotoCapture(onSaved)
        }
    }

    private fun computeCompositedCaptureSize(): Size {
        val current = _state.value
        return when (current.aspectRatio) {
            AspectRatioOption.RATIO_4_3 -> Size(1440, 1920)
            AspectRatioOption.RATIO_16_9 -> Size(1080, 1920)
            AspectRatioOption.FULL -> {
                val aspect = lastViewportHeight.toFloat() / lastViewportWidth.coerceAtLeast(1).toFloat()
                val w = 1080
                val h = ((w * aspect) / 16f).roundToInt().coerceAtLeast(60) * 16
                Size(w, h)
            }
        }
    }

    private fun computeVideoEncoderSize(): Size {
        val current = _state.value
        return when {
            current.mode == CaptureMode.VIDEO -> Size(1080, 1920)
            current.aspectRatio == AspectRatioOption.RATIO_4_3 -> Size(1080, 1440)
            current.aspectRatio == AspectRatioOption.RATIO_16_9 -> Size(1080, 1920)
            else -> {
                // Keep H.264 dimensions <= 1080x2160 and divisible by 16 for universal hardware support
                val aspect = (lastViewportHeight.toFloat() / lastViewportWidth.coerceAtLeast(1).toFloat())
                    .coerceIn(1.2f, 2.0f)
                val w = 1080
                val h = ((w * aspect) / 16f).roundToInt().coerceIn(80, 135) * 16
                Size(w, h)
            }
        }
    }

    private fun executePhotoCapture(onSaved: (Uri?) -> Unit) {
        val current = _state.value
        val captureOrientation = current.deviceOrientationDegrees

        if (!current.dualActive && imageCapture != null && current.mode == CaptureMode.PHOTO && !current.isRecording) {
            // Native full-sensor Pixel ImageCapture saved directly into DCIM/Camera
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val contentValues = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "PXL_CAM_${ts}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/Camera")
            }
            val output = ImageCapture.OutputFileOptions.Builder(
                context.contentResolver,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                contentValues
            ).apply {
                if (current.isFrontPrimarySingle) {
                    setMetadata(ImageCapture.Metadata().apply {
                        isReversedHorizontal = current.pipConfig.mirrorSelfie
                    })
                }
            }.build()

            imageCapture?.takePicture(
                output,
                ContextCompat.getMainExecutor(context),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                        val uri = outputFileResults.savedUri
                        _state.update { it.copy(lastCapturedUri = uri ?: it.lastCapturedUri) }
                        showTransientBanner("Saved to DCIM/Camera")
                        onSaved(uri)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        showTransientBanner("Capture failed: ${exception.message}")
                        onSaved(null)
                    }
                }
            )
        } else {
            // High-res WYSIWYG Dual PiP (or mid-recording snapshot) from offscreen GLES30 FBO
            val capSize = computeCompositedCaptureSize()
            renderer.captureCompositedStill(capSize.width, capSize.height) { bitmap ->
                scope.launch(Dispatchers.IO) {
                    val uri = bitmap?.let {
                        val saved = mediaRepo.saveBitmapToGooglePhotosFolder(
                            bitmap = it,
                            prefix = if (current.dualActive) "PXL_DUAL" else "PXL_SNAP",
                            deviceOrientationDegrees = captureOrientation
                        )
                        it.recycle()
                        saved
                    }
                    _state.update {
                        it.copy(lastCapturedUri = uri ?: it.lastCapturedUri)
                    }
                    showTransientBanner(
                        if (uri != null) "Dual photo saved to DCIM/Camera" else "Photo save failed"
                    )
                    onSaved(uri)
                }
            }
        }
    }

    fun toggleVideoRecording() {
        if (_state.value.isRecording) {
            stopVideoRecording()
        } else {
            startVideoRecording()
        }
    }

    fun togglePauseRecording() {
        if (!_state.value.isRecording) return
        val recorder = mediaRecorder ?: return
        val nowPaused = !_state.value.isRecordingPaused
        try {
            if (nowPaused) {
                renderer.setEncoderPaused(true)
                recorder.pause()
            } else {
                recorder.resume()
                renderer.setEncoderPaused(false)
            }
            _state.update { it.copy(isRecordingPaused = nowPaused) }
        } catch (e: Exception) {
            showTransientBanner("Pause error: ${e.localizedMessage}")
        }
    }

    private fun startVideoRecording() {
        val current = _state.value
        val uri = mediaRepo.createPendingVideoUri(
            prefix = if (current.dualActive) "PXL_DUAL_VID" else "PXL_VID"
        ) ?: return
        val pfd = context.contentResolver.openFileDescriptor(uri, "rw") ?: run {
            mediaRepo.deletePendingUri(uri)
            return
        }

        val videoSize = computeVideoEncoderSize()
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        val mp4OrientationHint = (360 - current.deviceOrientationDegrees) % 360

        try {
            recorder.apply {
                if (!current.muteAudio) {
                    setAudioSource(MediaRecorder.AudioSource.MIC)
                }
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(pfd.fileDescriptor)
                setVideoEncodingBitRate(14_000_000)
                setVideoFrameRate(30)
                setVideoSize(videoSize.width, videoSize.height)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                if (!current.muteAudio) {
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioEncodingBitRate(128_000)
                    setAudioSamplingRate(48_000)
                }
                setOrientationHint(mp4OrientationHint)
                prepare()
            }

            renderer.setEncoderSurface(recorder.surface, videoSize.width, videoSize.height)
            recorder.start()

            mediaRecorder = recorder
            activeVideoUri = uri
            activeVideoPfd = pfd
            _state.update {
                it.copy(
                    isRecording = true,
                    isRecordingPaused = false,
                    recordingSeconds = 0L,
                    statusBanner = null
                )
            }

            recordingTimerJob?.cancel()
            recordingTimerJob = scope.launch {
                while (_state.value.isRecording) {
                    delay(1000L)
                    if (!_state.value.isRecordingPaused) {
                        _state.update { it.copy(recordingSeconds = it.recordingSeconds + 1L) }
                    }
                }
            }
        } catch (e: Exception) {
            runCatching { recorder.release() }
            runCatching { pfd.close() }
            mediaRepo.deletePendingUri(uri)
            showTransientBanner("Video start error: ${e.localizedMessage}")
        }
    }

    private fun stopVideoRecording() {
        recordingTimerJob?.cancel()
        renderer.setEncoderSurface(null, 0, 0)

        val uri = activeVideoUri
        var stopSucceeded = false
        try {
            mediaRecorder?.stop()
            stopSucceeded = true
        } catch (_: Exception) {
        } finally {
            runCatching { mediaRecorder?.release() }
            mediaRecorder = null
            runCatching { activeVideoPfd?.close() }
            activeVideoPfd = null
        }

        if (uri != null && stopSucceeded) {
            mediaRepo.finalizePendingVideo(uri)
            _state.update {
                it.copy(
                    isRecording = false,
                    isRecordingPaused = false,
                    recordingSeconds = 0L,
                    lastCapturedUri = uri
                )
            }
            showTransientBanner("Video saved to DCIM/Camera")
        } else {
            if (uri != null) mediaRepo.deletePendingUri(uri)
            _state.update {
                it.copy(isRecording = false, isRecordingPaused = false, recordingSeconds = 0L)
            }
        }
        activeVideoUri = null
    }

    private fun showTransientBanner(message: String, durationMs: Long = 2600L) {
        bannerClearJob?.cancel()
        _state.update { it.copy(statusBanner = message) }
        bannerClearJob = scope.launch {
            delay(durationMs)
            _state.update { current ->
                if (current.statusBanner == message) current.copy(statusBanner = null) else current
            }
        }
    }

    private fun pushRenderParams() {
        val s = _state.value
        val hwPrimaryMax = primaryCamera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1.0f
        val hwSecondaryMax = secondaryCamera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1.0f

        val primaryDigital = if (s.primaryZoom > hwPrimaryMax) s.primaryZoom / hwPrimaryMax else 1.0f
        val secondaryDigital = if (s.secondaryZoom > hwSecondaryMax) {
            s.secondaryZoom / hwSecondaryMax
        } else {
            1.0f
        }

        renderer.updateParams(
            DualCamGlRenderer.RenderParams(
                pipConfig = s.pipConfig,
                dualEnabled = s.dualActive,
                primaryDigitalZoom = primaryDigital,
                secondaryDigitalZoom = secondaryDigital,
                mirrorPrimary = !s.dualActive && s.isFrontPrimarySingle && s.pipConfig.mirrorSelfie,
                mirrorSecondary = s.pipConfig.mirrorSelfie
            )
        )
    }

    fun release() {
        orientationListener.disable()
        timerCaptureJob?.cancel()
        bannerClearJob?.cancel()
        if (_state.value.isRecording) stopVideoRecording()
        renderer.release()
        cameraExecutor.shutdown()
    }

    companion object {
        private const val HYSTERESIS_DEGREES = 15

        private fun snapOrientationWithHysteresis(orientation: Int, previous: Int): Int {
            val diff = abs(orientation - previous)
            val wrappedDiff = minOf(diff, 360 - diff)
            if (wrappedDiff < 45 + HYSTERESIS_DEGREES) {
                return previous
            }
            return (((orientation + 45) / 90) * 90) % 360
        }

        private fun surfaceRotationToDegrees(rotation: Int): Int = when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

        private fun degreesToSurfaceRotation(degrees: Int): Int = when (((degrees % 360) + 360) % 360) {
            90 -> Surface.ROTATION_90
            180 -> Surface.ROTATION_180
            270 -> Surface.ROTATION_270
            else -> Surface.ROTATION_0
        }
    }
}
