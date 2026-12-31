package com.pixeldualcam.app.ui

import android.content.Intent
import android.graphics.SurfaceTexture
import android.net.Uri
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.FlashAuto
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.FlashlightOn
import androidx.compose.material.icons.filled.GridOff
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PictureInPictureAlt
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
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
import com.pixeldualcam.app.model.PipShape
import kotlin.math.hypot

@Composable
fun CameraScreen(controller: DualCameraController) {
    val state by controller.state.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current

    var viewportSize by remember { mutableStateOf(IntSize(1080, 1920)) }
    var focusIndicator by remember { mutableStateOf<Offset?>(null) }
    var shutterFlashAlpha by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        controller.bind(lifecycleOwner)
        onDispose { }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { viewportSize = it }
    ) {
        // 1. Live OpenGL Dual-Camera Viewfinder
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(state.dualActive, state.pipConfig) {
                    detectTapGestures { offset ->
                        val nx = (offset.x / viewportSize.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        val ny = (offset.y / viewportSize.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                        focusIndicator = offset
                        controller.tapToFocus(nx, ny)
                    }
                }
                .pointerInput(state.dualActive, state.pipConfig) {
                    detectDragGestures { change, dragAmount ->
                        if (!state.dualActive || state.pipConfig.shape == PipShape.SPLIT_VERTICAL) {
                            return@detectDragGestures
                        }
                        val w = viewportSize.width.coerceAtLeast(1).toFloat()
                        val h = viewportSize.height.coerceAtLeast(1).toFloat()
                        val touchX = change.position.x / w
                        val touchY = change.position.y / h
                        val dist = hypot(
                            (touchX - state.pipConfig.centerX),
                            (touchY - state.pipConfig.centerY) * (h / w)
                        )
                        if (dist <= state.pipConfig.scale * 0.75f) {
                            change.consume()
                            val newX = (state.pipConfig.centerX + dragAmount.x / w).coerceIn(0.14f, 0.86f)
                            val newY = (state.pipConfig.centerY + dragAmount.y / h).coerceIn(0.12f, 0.82f)
                            controller.updatePipConfig { it.copy(centerX = newX, centerY = newY) }
                        }
                    }
                }
                .pointerInput(state.activeZoomTarget, state.primaryZoom, state.secondaryZoom) {
                    detectTransformGestures { _, _, zoom, _ ->
                        if (zoom != 1f) {
                            val currentZoom = if (state.activeZoomTarget == ActiveZoomTarget.PRIMARY) {
                                state.primaryZoom
                            } else {
                                state.secondaryZoom
                            }
                            controller.setZoom(state.activeZoomTarget, currentZoom * zoom)
                        }
                    }
                },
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
                            surface?.release()
                            surface = Surface(st)
                            controller.renderer.setDisplaySurface(surface, width, height)
                        }

                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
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

        // 2. Rule-of-Thirds Composition Grid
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
        focusIndicator?.let { pt ->
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawCircle(
                    color = Color(0xFFA8C7FA),
                    radius = 28.dp.toPx(),
                    center = pt,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx())
                )
            }
        }

        // 4. Countdown Overlay
        if (state.timerCountdown > 0) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = state.timerCountdown.toString(),
                    color = Color.White,
                    fontSize = 84.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        // 5. Top Floating Control Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 8.dp, vertical = 4.dp),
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
                Icon(icon, contentDescription = "Flash", tint = Color.White)
            }

            IconButton(onClick = { controller.cycleTimer() }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Timer, contentDescription = "Timer", tint = Color.White)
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

            if (state.isRecording) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFFD93025))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = formatDuration(state.recordingSeconds),
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            } else {
                Text(
                    text = if (state.dualActive) "DUAL LIVE" else "SINGLE",
                    color = if (state.dualActive) Color(0xFFC5F82A) else Color.White.copy(alpha = 0.7f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.sp
                )
            }

            IconButton(onClick = { controller.toggleGrid() }) {
                Icon(
                    if (state.showGrid) Icons.Default.GridOn else Icons.Default.GridOff,
                    contentDescription = "Grid",
                    tint = Color.White
                )
            }

            IconButton(onClick = { controller.togglePipDrawer() }) {
                Icon(
                    Icons.Default.Tune,
                    contentDescription = "PiP Customize",
                    tint = if (state.showPipDrawer) Color(0xFFA8C7FA) else Color.White
                )
            }
        }

        // 6. Status / Google Photos Auto-Sync Banner
        state.statusBanner?.let { msg ->
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 64.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.Black.copy(alpha = 0.65f))
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Text(text = msg, color = Color.White, fontSize = 12.sp)
            }
        }

        // 7. Bottom Controls Stack
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(top = 10.dp, bottom = 14.dp, start = 16.dp, end = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Collapsible PiP Shape, Outline, Size & Exposure Studio Drawer
            AnimatedVisibility(visible = state.showPipDrawer, enter = fadeIn(), exit = fadeOut()) {
                PipCustomizationPanel(controller = controller)
            }

            // Independent Front/Back Zoom Control Bar
            IndependentZoomBar(controller = controller)

            Spacer(modifier = Modifier.height(10.dp))

            // Mode Switcher Pills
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

            Spacer(modifier = Modifier.height(14.dp))

            // Primary Shutter Row (Gallery | Shutter | Video / Swap)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Open Last Capture in Google Photos
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.14f))
                        .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape)
                        .clickable {
                            openInGooglePhotos(context, state.lastCapturedUri)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Default.PhotoLibrary,
                        contentDescription = "Google Photos",
                        tint = Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                }

                // Main Shutter Button (Photo or Video depending on mode)
                Box(
                    modifier = Modifier
                        .size(76.dp)
                        .clip(CircleShape)
                        .border(4.dp, Color.White, CircleShape)
                        .padding(6.dp)
                        .clip(if (state.isRecording) RoundedCornerShape(12.dp) else CircleShape)
                        .background(
                            when {
                                state.isRecording -> Color(0xFFD93025)
                                state.mode == CaptureMode.VIDEO -> Color(0xFFEA4335)
                                else -> Color.White
                            }
                        )
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            if (state.mode == CaptureMode.VIDEO) {
                                controller.toggleVideoRecording()
                            } else {
                                shutterFlashAlpha = true
                                controller.triggerPhotoCapture { shutterFlashAlpha = false }
                            }
                        }
                )

                // In Dual PiP mode: quick Dual Video record button; otherwise Swap Lens
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (state.mode == CaptureMode.DUAL_PIP) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(
                                    if (state.isRecording) Color(0xFFD93025)
                                    else Color.White.copy(alpha = 0.16f)
                                )
                                .clickable {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    controller.toggleVideoRecording()
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.Videocam,
                                contentDescription = "Record Dual PiP Video",
                                tint = Color.White
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.14f))
                            .clickable {
                                controller.toggleSingleCameraLens(lifecycleOwner)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            if (state.dualActive) Icons.Default.SwapVert else Icons.Default.Cameraswitch,
                            contentDescription = "Swap Camera",
                            tint = Color.White
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun IndependentZoomBar(controller: DualCameraController) {
    val state by controller.state.collectAsState()
    val activeZoom = if (state.activeZoomTarget == ActiveZoomTarget.PRIMARY) {
        state.primaryZoom
    } else {
        state.secondaryZoom
    }
    val maxZoom = if (state.activeZoomTarget == ActiveZoomTarget.PRIMARY) {
        state.primaryMaxZoom
    } else {
        state.secondaryMaxZoom
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        if (state.dualActive) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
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
                            .padding(horizontal = 12.dp, vertical = 5.dp)
                    )
                }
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
                modifier = Modifier.width(38.dp)
            )
            Slider(
                value = activeZoom,
                onValueChange = { controller.setZoom(state.activeZoomTarget, it) },
                valueRange = 1.0f..maxZoom.coerceAtLeast(1.1f),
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
            .padding(bottom = 10.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF161920).copy(alpha = 0.92f))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Shape Picker
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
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
                        .padding(horizontal = 9.dp, vertical = 5.dp)
                )
            }
        }

        // Outline Color Swatches
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text = "Outline", color = Color.White.copy(alpha = 0.8f), fontSize = 11.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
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
        }

        // PiP Window Size Slider
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("PiP Size", color = Color.White.copy(alpha = 0.8f), fontSize = 11.sp, modifier = Modifier.width(62.dp))
            Slider(
                value = cfg.scale,
                onValueChange = { v -> controller.updatePipConfig { it.copy(scale = v) } },
                valueRange = 0.18f..0.48f,
                modifier = Modifier.weight(1f)
            )
        }

        // Outline Thickness Slider
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Border", color = Color.White.copy(alpha = 0.8f), fontSize = 11.sp, modifier = Modifier.width(62.dp))
            Slider(
                value = cfg.borderWidth,
                onValueChange = { v -> controller.updatePipConfig { it.copy(borderWidth = v) } },
                valueRange = 0.0f..0.025f,
                modifier = Modifier.weight(1f)
            )
        }

        // Exposure Compensation Slider
        if (state.exposureMax > state.exposureMin) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "EV ${state.exposureIndex}",
                    color = Color.White.copy(alpha = 0.8f),
                    fontSize = 11.sp,
                    modifier = Modifier.width(62.dp)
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

private fun formatDuration(seconds: Long): String {
    val mins = seconds / 60
    val secs = seconds % 60
    return "%02d:%02d".format(mins, secs)
}

private fun openInGooglePhotos(context: android.content.Context, uri: Uri?) {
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
