package com.pixeldualcam.app.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.util.Size
import android.view.Display
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.FlashAuto
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.FlashlightOn
import androidx.compose.material.icons.filled.Flip
import androidx.compose.material.icons.filled.GridOff
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pixeldualcam.app.camera.DualCameraController
import com.pixeldualcam.app.model.ActiveZoomTarget
import com.pixeldualcam.app.model.CaptureMode
import com.pixeldualcam.app.model.DefaultOutlinePresets
import com.pixeldualcam.app.model.FlashOption
import com.pixeldualcam.app.model.PipConfig
import com.pixeldualcam.app.model.PipShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot

private data class FocusReticleState(
    val position: Offset,
    val isSecondaryLens: Boolean,
    val id: Long
)

@Composable
fun CameraScreen(controller: DualCameraController) {
    val state by controller.state.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val hostView = LocalView.current

    var viewportSize by remember { mutableStateOf(IntSize(1080, 1920)) }
    var focusReticle by remember { mutableStateOf<FocusReticleState?>(null) }
    var showShutterFlash by remember { mutableStateOf(false) }
    var thumbnailBitmap by remember { mutableStateOf<Bitmap?>(null) }

    // Keep latest references for stable pointerInput blocks (prevents gesture cancellation mid-drag!)
    val currentState by rememberUpdatedState(state)
    val currentViewportSize by rememberUpdatedState(viewportSize)
    val currentLifecycleOwner by rememberUpdatedState(lifecycleOwner)

    // Smooth icon counter-rotation matching physical phone orientation
    val targetIconRotation = when (state.deviceOrientationDegrees) {
        90 -> -90f
        180 -> 180f
        270 -> 90f
        else -> 0f
    }
    val iconRotation by animateFloatAsState(
        targetValue = targetIconRotation,
        animationSpec = tween(durationMillis = 220),
        label = "iconRotation"
    )

    // Auto-dismiss focus reticle after 1.6s
    LaunchedEffect(focusReticle?.id) {
        if (focusReticle != null) {
            delay(1600L)
            focusReticle = null
        }
    }

    // Auto-dismiss crisp shutter flash
    LaunchedEffect(showShutterFlash) {
        if (showShutterFlash) {
            delay(120L)
            showShutterFlash = false
        }
    }

    // Load thumbnail of the latest saved photo/video asynchronously
    LaunchedEffect(state.lastCapturedUri) {
        val uri = state.lastCapturedUri
        if (uri != null) {
            thumbnailBitmap = withContext(Dispatchers.IO) {
                loadThumbnailSafely(context, uri)
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        controller.bind(lifecycleOwner)
        onDispose { }
    }

    // WYSIWYG viewfinder aspect ratio matching captured photo/video output
    val viewfinderRatio = when {
        state.mode == CaptureMode.VIDEO -> 9f / 16f
        else -> state.aspectRatio.ratioPortrait
    }
    val viewfinderModifier = if (viewfinderRatio != null) {
        Modifier
            .fillMaxWidth()
            .aspectRatio(viewfinderRatio)
    } else {
        Modifier.fillMaxSize()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // 1. WYSIWYG Centered Viewfinder Container (GL Surface + Grid + Focus Reticle + Gestures)
        Box(
            modifier = viewfinderModifier
                .align(Alignment.Center)
                .clip(RoundedCornerShape(if (viewfinderRatio != null) 14.dp else 0.dp))
                .onSizeChanged { size ->
                    viewportSize = size
                    controller.updateViewportSize(size.width, size.height)
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { offset ->
                            val s = currentState
                            val vp = currentViewportSize
                            val w = vp.width.coerceAtLeast(1).toFloat()
                            val h = vp.height.coerceAtLeast(1).toFloat()
                            val tappedPip = s.dualActive && isPointInSecondaryView(
                                offset.x / w,
                                offset.y / h,
                                h / w,
                                s.pipConfig
                            )
                            focusReticle = FocusReticleState(
                                position = offset,
                                isSecondaryLens = tappedPip,
                                id = System.nanoTime()
                            )
                            val display: Display? = hostView.display
                            controller.tapToFocus(
                                tapX = offset.x,
                                tapY = offset.y,
                                viewWidth = w,
                                viewHeight = h,
                                display = display,
                                focusSecondaryStream = tappedPip
                            )
                        },
                        onDoubleTap = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            controller.toggleSingleCameraLens(currentLifecycleOwner)
                        }
                    )
                }
                .pointerInput(Unit) {
                    var draggingPip = false
                    detectDragGestures(
                        onDragStart = { startOffset ->
                            val s = currentState
                            val vp = currentViewportSize
                            val w = vp.width.coerceAtLeast(1).toFloat()
                            val h = vp.height.coerceAtLeast(1).toFloat()
                            draggingPip = s.dualActive &&
                                !s.pipConfig.shape.isSplit &&
                                isPointInFloatingPip(
                                    startOffset.x / w,
                                    startOffset.y / h,
                                    h / w,
                                    s.pipConfig,
                                    hitPadding = 0.04f
                                )
                        },
                        onDragEnd = { draggingPip = false },
                        onDragCancel = { draggingPip = false },
                        onDrag = { change, dragAmount ->
                            if (!draggingPip) return@detectDragGestures
                            val s = currentState
                            val vp = currentViewportSize
                            val w = vp.width.coerceAtLeast(1).toFloat()
                            val h = vp.height.coerceAtLeast(1).toFloat()
                            change.consume()

                            val (minX, maxX, minY, maxY) = computePipBounds(s.pipConfig, h / w)
                            val newX = (s.pipConfig.centerX + dragAmount.x / w).coerceIn(minX, maxX)
                            val newY = (s.pipConfig.centerY + dragAmount.y / h).coerceIn(minY, maxY)
                            controller.updatePipConfig { it.copy(centerX = newX, centerY = newY) }
                        }
                    )
                }
                .pointerInput(Unit) {
                    detectTransformGestures { centroid, _, zoom, _ ->
                        if (abs(zoom - 1f) < 0.002f) return@detectTransformGestures
                        val s = currentState
                        val vp = currentViewportSize
                        val w = vp.width.coerceAtLeast(1).toFloat()
                        val h = vp.height.coerceAtLeast(1).toFloat()

                        val pinchingOnPip = s.dualActive &&
                            !s.pipConfig.shape.isSplit &&
                            isPointInFloatingPip(
                                centroid.x / w,
                                centroid.y / h,
                                h / w,
                                s.pipConfig,
                                hitPadding = 0.05f
                            )

                        if (pinchingOnPip) {
                            val newScale = (s.pipConfig.scale * zoom).coerceIn(0.18f, 0.50f)
                            val (minX, maxX, minY, maxY) = computePipBounds(
                                s.pipConfig.copy(scale = newScale),
                                h / w
                            )
                            controller.updatePipConfig {
                                it.copy(
                                    scale = newScale,
                                    centerX = it.centerX.coerceIn(minX, maxX),
                                    centerY = it.centerY.coerceIn(minY, maxY)
                                )
                            }
                        } else {
                            val currentZoom = if (s.activeZoomTarget == ActiveZoomTarget.PRIMARY) {
                                s.primaryZoom
                            } else {
                                s.secondaryZoom
                            }
                            controller.setZoom(s.activeZoomTarget, currentZoom * zoom)
                        }
                    }
                }
        ) {
            // Live OpenGL ES 3.0 Dual-Camera Surface
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    TextureView(ctx).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            private var surface: Surface? = null

                            override fun onSurfaceTextureAvailable(
                                st: SurfaceTexture,
                                width: Int,
                                height: Int
                            ) {
                                surface = Surface(st)
                                controller.renderer.setDisplaySurface(surface, width, height)
                            }

                            override fun onSurfaceTextureSizeChanged(
                                st: SurfaceTexture,
                                width: Int,
                                height: Int
                            ) {
                                // Resize viewport safely without destroying/recreating the Surface mid-frame
                                controller.renderer.updateDisplaySize(width, height)
                            }

                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                // Synchronously detaches EGLSurface on GL thread before releasing Surface
                                controller.renderer.setDisplaySurface(null, 0, 0)
                                surface?.release()
                                surface = null
                                return true
                            }

                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                        }
                    }
                }
            )

            // 2. Rule-of-Thirds Composition Grid (aligned directly to viewfinder frame)
            if (state.showGrid) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val stroke = 1.dp.toPx()
                    val lineColor = Color.White.copy(alpha = 0.22f)
                    drawLine(lineColor, Offset(size.width / 3f, 0f), Offset(size.width / 3f, size.height), stroke)
                    drawLine(lineColor, Offset(size.width * 2f / 3f, 0f), Offset(size.width * 2f / 3f, size.height), stroke)
                    drawLine(lineColor, Offset(0f, size.height / 3f), Offset(size.width, size.height / 3f), stroke)
                    drawLine(lineColor, Offset(0f, size.height * 2f / 3f), Offset(size.width, size.height * 2f / 3f), stroke)
                }
            }

            // 3. Tap-to-Focus Reticle
            focusReticle?.let { reticle ->
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val ringColor = if (reticle.isSecondaryLens) Color(0xFFC5F82A) else Color(0xFFA8C7FA)
                    drawCircle(
                        color = ringColor,
                        radius = 28.dp.toPx(),
                        center = reticle.position,
                        style = Stroke(width = 2.dp.toPx())
                    )
                    drawCircle(
                        color = ringColor.copy(alpha = 0.85f),
                        radius = 3.dp.toPx(),
                        center = reticle.position
                    )
                }
            }

            // 4. Shutter Flash Feedback
            AnimatedVisibility(
                visible = showShutterFlash,
                enter = fadeIn(tween(35)),
                exit = fadeOut(tween(110))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.White.copy(alpha = 0.45f))
                )
            }

            // 5. Countdown Overlay
            if (state.timerCountdown > 0) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = state.timerCountdown.toString(),
                        color = Color.White,
                        fontSize = 84.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.rotate(iconRotation)
                    )
                }
            }
        }

        // 6. Top Floating Control Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { controller.cycleFlash() }) {
                val icon = when (state.flashOption) {
                    FlashOption.OFF -> Icons.Default.FlashOff
                    FlashOption.AUTO -> Icons.Default.FlashAuto
                    FlashOption.ON -> Icons.Default.FlashOn
                    FlashOption.TORCH -> Icons.Default.FlashlightOn
                }
                Icon(
                    icon,
                    contentDescription = "Flash",
                    tint = if (state.flashOption == FlashOption.OFF) Color.White else Color(0xFFFFD166),
                    modifier = Modifier.rotate(iconRotation)
                )
            }

            IconButton(onClick = { controller.cycleTimer() }) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.rotate(iconRotation)
                ) {
                    Icon(
                        Icons.Default.Timer,
                        contentDescription = "Timer",
                        tint = if (state.timerOption.seconds > 0) Color(0xFFA8C7FA) else Color.White
                    )
                    if (state.timerOption.seconds > 0) {
                        Text(
                            text = state.timerOption.label,
                            color = Color(0xFFA8C7FA),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            // Center Status: Recording timer or Aspect Ratio / Live badge
            if (state.isRecording) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (state.isRecordingPaused) Color(0xFF5F6368) else Color(0xFFD93025))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(Color.White)
                    )
                    Text(
                        text = if (state.isRecordingPaused) {
                            "PAUSED ${formatDuration(state.recordingSeconds)}"
                        } else {
                            formatDuration(state.recordingSeconds)
                        },
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (state.mode != CaptureMode.VIDEO) {
                        Text(
                            text = state.aspectRatio.label,
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color.White.copy(alpha = 0.16f))
                                .clickable { controller.cycleAspectRatio(lifecycleOwner) }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                                .rotate(iconRotation)
                        )
                    }
                    Text(
                        text = if (state.dualActive) "DUAL" else "SINGLE",
                        color = if (state.dualActive) Color(0xFFC5F82A) else Color.White.copy(alpha = 0.7f),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.8.sp
                    )
                }
            }

            IconButton(
                onClick = { controller.toggleMuteAudio() },
                enabled = !state.isRecording
            ) {
                Icon(
                    if (state.muteAudio) Icons.Default.MicOff else Icons.Default.Mic,
                    contentDescription = "Microphone",
                    tint = if (state.muteAudio) Color(0xFFFF6B6B) else Color.White.copy(
                        alpha = if (state.isRecording) 0.4f else 1f
                    ),
                    modifier = Modifier.rotate(iconRotation)
                )
            }

            IconButton(onClick = { controller.toggleGrid() }) {
                Icon(
                    if (state.showGrid) Icons.Default.GridOn else Icons.Default.GridOff,
                    contentDescription = "Grid",
                    tint = if (state.showGrid) Color(0xFFA8C7FA) else Color.White,
                    modifier = Modifier.rotate(iconRotation)
                )
            }

            IconButton(onClick = { controller.togglePipDrawer() }) {
                Icon(
                    Icons.Default.Tune,
                    contentDescription = "Studio Controls",
                    tint = if (state.showPipDrawer) Color(0xFFA8C7FA) else Color.White,
                    modifier = Modifier.rotate(iconRotation)
                )
            }
        }

        // 7. Auto-Dismissing Status Banner
        AnimatedVisibility(
            visible = state.statusBanner != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 66.dp)
        ) {
            state.statusBanner?.let { msg ->
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black.copy(alpha = 0.72f))
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Text(text = msg, color = Color.White, fontSize = 12.sp)
                }
            }
        }

        // 8. Bottom Controls Stack
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .background(Color.Black.copy(alpha = 0.62f))
                .padding(top = 8.dp, bottom = 14.dp, start = 14.dp, end = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Collapsible PiP Shape, Mirror, Outline, Size & Exposure Studio Drawer
            AnimatedVisibility(visible = state.showPipDrawer, enter = fadeIn(), exit = fadeOut()) {
                PipCustomizationPanel(controller = controller)
            }

            // Independent Front/Back Zoom Control Bar + Quick Presets (including 0.5x Ultrawide)
            IndependentZoomBar(controller = controller)

            Spacer(modifier = Modifier.height(6.dp))

            // Mode Switcher
            Row(
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CaptureMode.entries.forEach { mode ->
                    val selected = state.mode == mode
                    Text(
                        text = mode.label,
                        color = if (selected) Color(0xFFA8C7FA) else Color.White.copy(alpha = 0.65f),
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .clickable(enabled = !state.isRecording) {
                                controller.setMode(mode, lifecycleOwner)
                            }
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Primary Shutter Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Left: Pause/Resume during video recording, otherwise Gallery Thumbnail
                if (state.isRecording) {
                    Box(
                        modifier = Modifier
                            .size(50.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.16f))
                            .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape)
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                controller.togglePauseRecording()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            if (state.isRecordingPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                            contentDescription = if (state.isRecordingPaused) "Resume" else "Pause",
                            tint = Color.White,
                            modifier = Modifier
                                .size(26.dp)
                                .rotate(iconRotation)
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .size(50.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.14f))
                            .border(1.5.dp, Color.White.copy(alpha = 0.4f), CircleShape)
                            .clickable {
                                openInGooglePhotos(context, state.lastCapturedUri)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        val thumb = thumbnailBitmap
                        if (thumb != null) {
                            Image(
                                bitmap = thumb.asImageBitmap(),
                                contentDescription = "Last Capture",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            Icon(
                                Icons.Default.PhotoLibrary,
                                contentDescription = "Google Photos",
                                tint = Color.White,
                                modifier = Modifier
                                    .size(22.dp)
                                    .rotate(iconRotation)
                            )
                        }
                    }
                }

                // Center: Main Shutter Button
                Box(
                    modifier = Modifier
                        .size(76.dp)
                        .clip(CircleShape)
                        .border(4.dp, Color.White, CircleShape)
                        .padding(6.dp)
                        .clip(if (state.isRecording) RoundedCornerShape(14.dp) else CircleShape)
                        .background(
                            when {
                                state.isRecording -> Color(0xFFD93025)
                                state.mode == CaptureMode.VIDEO -> Color(0xFFEA4335)
                                else -> Color.White
                            }
                        )
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            if (state.mode == CaptureMode.VIDEO || state.isRecording) {
                                controller.toggleVideoRecording()
                            } else {
                                showShutterFlash = true
                                controller.triggerPhotoCapture { }
                            }
                        }
                )

                // Right: Record / Mid-Video Snapshot + Swap/Switch Camera
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (state.isRecording) {
                        // Snap high-res still photo while recording video!
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.2f))
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    showShutterFlash = true
                                    controller.triggerPhotoCapture { }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.CameraAlt,
                                contentDescription = "Snap Photo While Recording",
                                tint = Color.White,
                                modifier = Modifier.rotate(iconRotation)
                            )
                        }
                    } else if (state.mode == CaptureMode.DUAL_PIP) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(Color(0xFFEA4335).copy(alpha = 0.85f))
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    controller.toggleVideoRecording()
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.Videocam,
                                contentDescription = "Record Dual PiP Video",
                                tint = Color.White,
                                modifier = Modifier.rotate(iconRotation)
                            )
                        }
                    }

                    // Swap cameras live (works mid-recording in dual mode!) or flip single lens
                    if (state.dualActive || !state.isRecording) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.14f))
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    controller.toggleSingleCameraLens(lifecycleOwner)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                if (state.dualActive) Icons.Default.SwapVert else Icons.Default.Cameraswitch,
                                contentDescription = "Swap Camera",
                                tint = Color.White,
                                modifier = Modifier.rotate(iconRotation)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun IndependentZoomBar(controller: DualCameraController) {
    val state by controller.state.collectAsState()
    val isPrimary = state.activeZoomTarget == ActiveZoomTarget.PRIMARY
    val activeZoom = if (isPrimary) state.primaryZoom else state.secondaryZoom
    val minZoom = if (isPrimary) state.primaryMinZoom else state.secondaryMinZoom
    val maxZoom = if (isPrimary) state.primaryMaxZoom else state.secondaryMaxZoom

    val presets = remember(minZoom, maxZoom) {
        buildList {
            if (minZoom <= 0.72f) add(minZoom)
            add(1.0f)
            if (maxZoom >= 2.0f) add(2.0f)
            if (maxZoom >= 5.0f) add(5.0f) else if (maxZoom >= 3.0f) add(3.0f)
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (state.dualActive) {
                ActiveZoomTarget.entries.forEach { target ->
                    val isSelected = state.activeZoomTarget == target
                    val zVal = if (target == ActiveZoomTarget.PRIMARY) state.primaryZoom else state.secondaryZoom
                    Text(
                        text = "${target.label} %.1fx".format(zVal),
                        color = if (isSelected) Color.Black else Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .padding(horizontal = 4.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(
                                if (isSelected) Color(0xFFA8C7FA) else Color.White.copy(alpha = 0.15f)
                            )
                            .clickable { controller.setActiveZoomTarget(target) }
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
            }

            // One-tap zoom chips (0.5x ultrawide when supported, 1x, 2x, 5x)
            presets.forEach { preset ->
                val isClose = abs(activeZoom - preset) < 0.12f
                val label = if (preset < 1f) "%.1fx".format(preset) else "${preset.toInt()}x"
                Text(
                    text = label,
                    color = if (isClose) Color.Black else Color.White.copy(alpha = 0.85f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .padding(horizontal = 3.dp)
                        .clip(CircleShape)
                        .background(
                            if (isClose) Color.White else Color.White.copy(alpha = 0.14f)
                        )
                        .clickable { controller.setZoom(state.activeZoomTarget, preset) }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "%.1fx".format(activeZoom),
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.width(40.dp)
            )
            Slider(
                value = activeZoom.coerceIn(minZoom, maxZoom.coerceAtLeast(minZoom + 0.1f)),
                onValueChange = { controller.setZoom(state.activeZoomTarget, it) },
                valueRange = minZoom..maxZoom.coerceAtLeast(minZoom + 0.1f),
                colors = SliderDefaults.colors(
                    thumbColor = Color(0xFFA8C7FA),
                    activeTrackColor = Color(0xFFA8C7FA),
                    inactiveTrackColor = Color.White.copy(alpha = 0.25f)
                ),
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun PipCustomizationPanel(controller: DualCameraController) {
    val state by controller.state.collectAsState()
    val cfg = state.pipConfig

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF161920).copy(alpha = 0.94f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Shape Picker (all 6 layouts including Top/Bot & Side-by-Side split)
        if (state.dualActive) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PipShape.entries.forEach { shape ->
                    val selected = cfg.shape == shape
                    Text(
                        text = shape.label,
                        color = if (selected) Color.Black else Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (selected) Color(0xFFC5F82A) else Color.White.copy(alpha = 0.12f)
                            )
                            .clickable {
                                controller.updatePipConfig { it.copy(shape = shape) }
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }
        }

        // Outline Color Swatches + Mirror Selfie Toggle
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (state.dualActive) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DefaultOutlinePresets.forEachIndexed { idx, preset ->
                        val selected = cfg.outlinePresetIndex == idx
                        Box(
                            modifier = Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(preset.color)
                                .border(
                                    width = if (selected) 2.5.dp else 1.dp,
                                    color = if (selected) Color(0xFFA8C7FA) else Color.White.copy(alpha = 0.4f),
                                    shape = CircleShape
                                )
                                .clickable {
                                    controller.updatePipConfig { it.copy(outlinePresetIndex = idx) }
                                }
                        )
                    }
                }
            } else {
                Text(
                    text = "Selfie Preview",
                    color = Color.White.copy(alpha = 0.8f),
                    fontSize = 11.sp
                )
            }

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (cfg.mirrorSelfie) Color(0xFFA8C7FA).copy(alpha = 0.24f)
                        else Color.White.copy(alpha = 0.10f)
                    )
                    .clickable { controller.toggleMirrorSelfie() }
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    Icons.Default.Flip,
                    contentDescription = "Mirror Selfie",
                    tint = if (cfg.mirrorSelfie) Color(0xFFA8C7FA) else Color.White.copy(alpha = 0.7f),
                    modifier = Modifier.size(14.dp)
                )
                Text(
                    text = if (cfg.mirrorSelfie) "Mirrored" else "True View",
                    color = if (cfg.mirrorSelfie) Color(0xFFA8C7FA) else Color.White.copy(alpha = 0.8f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        // PiP Window Size Slider (hidden for split-screen modes)
        if (state.dualActive && !cfg.shape.isSplit) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("PiP Size", color = Color.White.copy(alpha = 0.8f), fontSize = 11.sp, modifier = Modifier.width(58.dp))
                Slider(
                    value = cfg.scale,
                    onValueChange = { v -> controller.updatePipConfig { it.copy(scale = v) } },
                    valueRange = 0.18f..0.50f,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Outline / Divider Thickness Slider
        if (state.dualActive) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (cfg.shape.isSplit) "Divider" else "Border",
                    color = Color.White.copy(alpha = 0.8f),
                    fontSize = 11.sp,
                    modifier = Modifier.width(58.dp)
                )
                Slider(
                    value = cfg.borderWidth,
                    onValueChange = { v -> controller.updatePipConfig { it.copy(borderWidth = v) } },
                    valueRange = 0.0f..0.024f,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Exposure Compensation Slider
        if (state.exposureMax > state.exposureMin) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "EV %+d".format(state.exposureIndex),
                    color = Color.White.copy(alpha = 0.8f),
                    fontSize = 11.sp,
                    modifier = Modifier.width(58.dp)
                )
                Slider(
                    value = state.exposureIndex.toFloat(),
                    onValueChange = { controller.setExposure(it.toInt()) },
                    valueRange = state.exposureMin.toFloat()..state.exposureMax.toFloat(),
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

private fun isPointInFloatingPip(
    normX: Float,
    normY: Float,
    aspectRatioHOverW: Float,
    cfg: PipConfig,
    hitPadding: Float = 0f
): Boolean {
    if (cfg.shape.isSplit) return false
    val dx = normX - cfg.centerX
    val dy = (normY - cfg.centerY) * aspectRatioHOverW
    val radius = cfg.scale * 0.5f
    return if (cfg.shape == PipShape.CIRCLE) {
        hypot(dx, dy) <= radius + cfg.borderWidth + hitPadding
    } else {
        val (mx, my) = cfg.shape.halfSizeMultipliers()
        abs(dx) <= radius * mx + cfg.borderWidth + hitPadding &&
            abs(dy) <= radius * my + cfg.borderWidth + hitPadding
    }
}

private fun isPointInSecondaryView(
    normX: Float,
    normY: Float,
    aspectRatioHOverW: Float,
    cfg: PipConfig
): Boolean = when (cfg.shape) {
    PipShape.SPLIT_VERTICAL -> normY < 0.5f // Top half in Compose top-left Y coordinates
    PipShape.SPLIT_HORIZONTAL -> normX >= 0.5f // Right half
    else -> isPointInFloatingPip(normX, normY, aspectRatioHOverW, cfg)
}

private data class PipBounds(val minX: Float, val maxX: Float, val minY: Float, val maxY: Float)

private fun computePipBounds(cfg: PipConfig, aspectRatioHOverW: Float): PipBounds {
    val radius = cfg.scale * 0.5f
    val (mx, my) = cfg.shape.halfSizeMultipliers()
    val margin = 0.025f
    val halfW = (radius * mx + cfg.borderWidth + margin).coerceIn(0.08f, 0.45f)
    val halfH = ((radius * my + cfg.borderWidth) / aspectRatioHOverW.coerceAtLeast(0.5f) + margin)
        .coerceIn(0.08f, 0.45f)
    return PipBounds(
        minX = halfW,
        maxX = 1f - halfW,
        minY = halfH,
        maxY = 1f - halfH
    )
}

private fun loadThumbnailSafely(context: Context, uri: Uri): Bitmap? {
    return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.contentResolver.loadThumbnail(uri, Size(160, 160), null)
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }
}

private fun formatDuration(seconds: Long): String {
    val mins = seconds / 60
    val secs = seconds % 60
    return "%02d:%02d".format(mins, secs)
}

private fun openInGooglePhotos(context: Context, uri: Uri?) {
    val intent = if (uri != null) {
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, context.contentResolver.getType(uri) ?: "image/*")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            setPackage("com.google.android.apps.photos")
        }
    } else {
        context.packageManager.getLaunchIntentForPackage("com.google.android.apps.photos")
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("content://media/internal/images/media"))
    }
    try {
        context.startActivity(intent)
    } catch (_: Exception) {
        val fallback = Intent(Intent.ACTION_VIEW).apply {
            if (uri != null) {
                setDataAndType(uri, context.contentResolver.getType(uri) ?: "image/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        runCatching { context.startActivity(fallback) }
    }
}
