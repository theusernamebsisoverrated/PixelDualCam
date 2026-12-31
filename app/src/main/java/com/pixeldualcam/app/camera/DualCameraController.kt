package com.pixeldualcam.app.camera

import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Size
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.AspectRatio
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.pixeldualcam.app.gl.DualCamGlRenderer
import com.pixeldualcam.app.model.ActiveZoomTarget
import com.pixeldualcam.app.model.CameraUiState
import com.pixeldualcam.app.model.CaptureMode
import com.pixeldualcam.app.model.FlashOption
import com.pixeldualcam.app.model.PipConfig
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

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
        val backPreview = Preview.Builder()
            .setTargetAspectRatio(AspectRatio.RATIO_4_3)
            .setTargetRotation(Surface.ROTATION_0)
            .build().apply {
            setSurfaceProvider(cameraExecutor) { request ->
                val res = request.resolution
                renderer.setStreamInfo(true, res.width, res.height, 0)
                request.setTransformationInfoListener(cameraExecutor) { info ->
                    renderer.setStreamTransform(true, info.rotationDegrees, info.cropRect.left, info.cropRect.top, info.cropRect.right, info.cropRect.bottom)
                }
                val surface = renderer.createCameraInputSurface(true, res.width, res.height)
                request.provideSurface(surface, cameraExecutor) { surface.release() }
            }
        }

        val frontPreview = Preview.Builder()
            .setTargetAspectRatio(AspectRatio.RATIO_4_3)
            .setTargetRotation(Surface.ROTATION_0)
            .build().apply {
            setSurfaceProvider(cameraExecutor) { request ->
                val res = request.resolution
                renderer.setStreamInfo(false, res.width, res.height, 0)
                request.setTransformationInfoListener(cameraExecutor) { info ->
                    renderer.setStreamTransform(false, info.rotationDegrees, info.cropRect.left, info.cropRect.top, info.cropRect.right, info.cropRect.bottom)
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
                banner = "Dual ISP session unavailable: ${e.localizedMessage ?: "fallback to single lens"}"
            )
        }
    }

    private fun bindSingleCamera(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        isFront: Boolean,
        banner: String?
    ) {
        val selector = if (isFront) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }

        val preview = Preview.Builder()
            .setTargetAspectRatio(AspectRatio.RATIO_4_3)
            .setTargetRotation(Surface.ROTATION_0)
            .build().apply {
            setSurfaceProvider(cameraExecutor) { request ->
                val res = request.resolution
                renderer.setStreamInfo(true, res.width, res.height, 0)
                request.setTransformationInfoListener(cameraExecutor) { info ->
                    renderer.setStreamTransform(true, info.rotationDegrees, info.cropRect.left, info.cropRect.top, info.cropRect.right, info.cropRect.bottom)
                }
                val surface = renderer.createCameraInputSurface(true, res.width, res.height)
                request.provideSurface(surface, cameraExecutor) { surface.release() }
            }
        }

        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .build()
        imageCapture = capture

        try {
            primaryCamera = provider.bindToLifecycle(lifecycleOwner, selector, preview, capture)
            secondaryCamera = null
            syncCameraCapabilities(dualActive = false, banner = banner)
            pushRenderParams()
        } catch (e: Exception) {
            _state.update { it.copy(statusBanner = "Camera bind error: ${e.localizedMessage}") }
        }
    }

    private fun syncCameraCapabilities(dualActive: Boolean, banner: String? = null) {
        val pZoomMax = primaryCamera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 8.0f
        val sZoomMax = (secondaryCamera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1.0f)
            .coerceAtLeast(4.0f)
        val expRange = primaryCamera?.cameraInfo?.exposureState?.exposureCompensationRange

        _state.update {
            it.copy(
                dualActive = dualActive,
                primaryMaxZoom = pZoomMax.coerceAtMost(10.0f),
                secondaryMaxZoom = sZoomMax.coerceAtMost(4.0f),
                exposureMin = expRange?.lower ?: -6,
                exposureMax = expRange?.upper ?: 6,
                exposureIndex = 0,
                statusBanner = banner
            )
        }
        applyFlashOption(_state.value.flashOption)
    }

    fun setMode(mode: CaptureMode, lifecycleOwner: LifecycleOwner) {
        if (_state.value.isRecording) return
        _state.update { it.copy(mode = mode) }
        rebindUseCases(lifecycleOwner)
    }

    fun toggleSingleCameraLens(lifecycleOwner: LifecycleOwner) {
        if (_state.value.dualActive) {
            updatePipConfig { it.copy(swapCameras = !it.swapCameras) }
        } else {
            _state.update { it.copy(isFrontPrimarySingle = !it.isFrontPrimarySingle) }
            rebindUseCases(lifecycleOwner)
        }
    }

    fun updatePipConfig(transform: (PipConfig) -> PipConfig) {
        _state.update { it.copy(pipConfig = transform(it.pipConfig)) }
        pushRenderParams()
    }

    fun setActiveZoomTarget(target: ActiveZoomTarget) {
        _state.update { it.copy(activeZoomTarget = target) }
    }

    fun setZoom(target: ActiveZoomTarget, requestedZoom: Float) {
        val current = _state.value
        if (target == ActiveZoomTarget.PRIMARY) {
            val clamped = requestedZoom.coerceIn(1.0f, current.primaryMaxZoom)
            val hwMax = primaryCamera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1.0f
            val hwZoom = clamped.coerceAtMost(hwMax)
            primaryCamera?.cameraControl?.setZoomRatio(hwZoom)
            _state.update { it.copy(primaryZoom = clamped) }
        } else {
            val clamped = requestedZoom.coerceIn(1.0f, current.secondaryMaxZoom)
            val hwMax = secondaryCamera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1.0f
            if (hwMax > 1.05f) {
                secondaryCamera?.cameraControl?.setZoomRatio(clamped.coerceAtMost(hwMax))
            }
            _state.update { it.copy(secondaryZoom = clamped) }
        }
        pushRenderParams()
    }

    fun setExposure(index: Int) {
        val clamped = index.coerceIn(_state.value.exposureMin, _state.value.exposureMax)
        primaryCamera?.cameraControl?.setExposureCompensationIndex(clamped)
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
            com.pixeldualcam.app.model.TimerOption.OFF -> com.pixeldualcam.app.model.TimerOption.THREE
            com.pixeldualcam.app.model.TimerOption.THREE -> com.pixeldualcam.app.model.TimerOption.TEN
            com.pixeldualcam.app.model.TimerOption.TEN -> com.pixeldualcam.app.model.TimerOption.OFF
        }
        _state.update { it.copy(timerOption = next) }
    }

    fun toggleGrid() {
        _state.update { it.copy(showGrid = !it.showGrid) }
    }

    fun togglePipDrawer() {
        _state.update { it.copy(showPipDrawer = !it.showPipDrawer) }
    }

    fun tapToFocus(normalizedX: Float, normalizedY: Float) {
        val factory = SurfaceOrientedMeteringPointFactory(1f, 1f)
        val point = factory.createPoint(normalizedX, normalizedY)
        val action = FocusMeteringAction.Builder(point)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        primaryCamera?.cameraControl?.startFocusAndMetering(action)
    }

    fun triggerPhotoCapture(onSaved: (Uri?) -> Unit) {
        val delaySec = _state.value.timerOption.seconds
        scope.launch {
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

    private fun executePhotoCapture(onSaved: (Uri?) -> Unit) {
        val current = _state.value
        if (!current.dualActive && imageCapture != null && current.mode == CaptureMode.PHOTO) {
            // Native full-sensor Pixel ImageCapture saved directly into DCIM/Camera
            val contentValues = android.content.ContentValues().apply {
                val ts = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                    .format(java.util.Date())
                put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "PXL_CAM_${ts}.jpg")
                put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(
                    android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                    "${android.os.Environment.DIRECTORY_DCIM}/Camera"
                )
            }
            val output = ImageCapture.OutputFileOptions.Builder(
                context.contentResolver,
                android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                contentValues
            ).build()

            imageCapture?.takePicture(
                output,
                ContextCompat.getMainExecutor(context),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                        val uri = outputFileResults.savedUri
                        _state.update {
                            it.copy(
                                lastCapturedUri = uri,
                                statusBanner = "Saved to DCIM/Camera (Google Photos auto-sync)"
                            )
                        }
                        onSaved(uri)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        _state.update { it.copy(statusBanner = "Capture failed: ${exception.message}") }
                        onSaved(null)
                    }
                }
            )
        } else {
            // Composited Dual PiP capture straight from GLES30 framebuffer
            renderer.captureCompositedStill { bitmap ->
                scope.launch(Dispatchers.IO) {
                    val uri = bitmap?.let {
                        val saved = mediaRepo.saveBitmapToGooglePhotosFolder(it)
                        it.recycle()
                        saved
                    }
                    _state.update {
                        it.copy(
                            lastCapturedUri = uri ?: it.lastCapturedUri,
                            statusBanner = if (uri != null) {
                                "Dual PiP photo saved (Google Photos auto-sync)"
                            } else {
                                "Dual photo save failed"
                            }
                        )
                    }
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

    private fun startVideoRecording() {
        val uri = mediaRepo.createPendingVideoUri() ?: return
        val pfd = context.contentResolver.openFileDescriptor(uri, "rw") ?: run {
            mediaRepo.deletePendingUri(uri)
            return
        }

        val videoSize = Size(1080, 1920)
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        try {
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(pfd.fileDescriptor)
                setVideoEncodingBitRate(12_000_000)
                setVideoFrameRate(30)
                setVideoSize(videoSize.width, videoSize.height)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(128_000)
                setAudioSamplingRate(44_100)
                prepare()
            }

            renderer.setEncoderSurface(recorder.surface, videoSize.width, videoSize.height)
            recorder.start()

            mediaRecorder = recorder
            activeVideoUri = uri
            activeVideoPfd = pfd
            _state.update { it.copy(isRecording = true, recordingSeconds = 0L, statusBanner = null) }

            recordingTimerJob?.cancel()
            recordingTimerJob = scope.launch {
                while (_state.value.isRecording) {
                    delay(1000L)
                    _state.update { it.copy(recordingSeconds = it.recordingSeconds + 1L) }
                }
            }
        } catch (e: Exception) {
            recorder.release()
            pfd.close()
            mediaRepo.deletePendingUri(uri)
            _state.update { it.copy(statusBanner = "Video start error: ${e.localizedMessage}") }
        }
    }

    private fun stopVideoRecording() {
        recordingTimerJob?.cancel()
        renderer.setEncoderSurface(null, 0, 0)

        val uri = activeVideoUri
        try {
            mediaRecorder?.stop()
        } catch (_: Exception) {
        } finally {
            mediaRecorder?.release()
            mediaRecorder = null
            activeVideoPfd?.close()
            activeVideoPfd = null
        }

        if (uri != null) {
            mediaRepo.finalizePendingVideo(uri)
            _state.update {
                it.copy(
                    isRecording = false,
                    recordingSeconds = 0L,
                    lastCapturedUri = uri,
                    statusBanner = "Video saved to DCIM/Camera (Google Photos auto-sync)"
                )
            }
        } else {
            _state.update { it.copy(isRecording = false, recordingSeconds = 0L) }
        }
        activeVideoUri = null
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
                mirrorPrimary = !s.dualActive && s.isFrontPrimarySingle,
                mirrorSecondary = true
            )
        )
    }

    fun release() {
        if (_state.value.isRecording) stopVideoRecording()
        renderer.release()
        cameraExecutor.shutdown()
    }
}
