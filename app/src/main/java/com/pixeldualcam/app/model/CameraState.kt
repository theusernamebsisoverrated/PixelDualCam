package com.pixeldualcam.app.model

import android.net.Uri
import androidx.compose.ui.graphics.Color

enum class CaptureMode(val label: String) {
    PHOTO("PHOTO"),
    VIDEO("VIDEO"),
    DUAL_PIP("DUAL PIP")
}

enum class AspectRatioOption(val label: String, val ratioPortrait: Float?) {
    RATIO_4_3("3:4", 3f / 4f),
    RATIO_16_9("9:16", 9f / 16f),
    FULL("FULL", null)
}

enum class PipShape(val id: Int, val label: String) {
    CIRCLE(0, "Circle"),
    ROUNDED_RECT(1, "Card"),
    PILL(2, "Pill"),
    SQUARE(3, "Square"),
    SPLIT_VERTICAL(4, "Top/Bot"),
    SPLIT_HORIZONTAL(5, "Side");

    val isSplit: Boolean
        get() = this == SPLIT_VERTICAL || this == SPLIT_HORIZONTAL

    /**
     * Half-dimensions (hx, hy) in isotropic shader space (normalized by viewport width)
     * for floating PiP shapes. Returns (hx/scale, hy/scale) multipliers relative to radius = scale * 0.5.
     */
    fun halfSizeMultipliers(): Pair<Float, Float> = when (this) {
        CIRCLE -> 1.0f to 1.0f
        ROUNDED_RECT -> 0.78f to 1.04f // Exact 3:4 portrait card
        PILL -> 0.68f to 1.15f         // Sleek capsule
        SQUARE -> 0.95f to 0.95f       // Slightly rounded square
        SPLIT_VERTICAL, SPLIT_HORIZONTAL -> 1.0f to 1.0f
    }
}

enum class FlashOption(val label: String) {
    OFF("Off"),
    AUTO("Auto"),
    ON("On"),
    TORCH("Torch")
}

enum class TimerOption(val seconds: Int, val label: String) {
    OFF(0, "Off"),
    THREE(3, "3s"),
    TEN(10, "10s")
}

enum class ActiveZoomTarget(val label: String) {
    PRIMARY("Main Lens"),
    SECONDARY("Selfie PiP")
}

data class OutlineColorPreset(
    val name: String,
    val color: Color,
    val r: Float,
    val g: Float,
    val b: Float
)

val DefaultOutlinePresets = listOf(
    OutlineColorPreset("White", Color(0xFFFFFFFF), 1.0f, 1.0f, 1.0f),
    OutlineColorPreset("Pixel Blue", Color(0xFFA8C7FA), 0.659f, 0.780f, 0.980f),
    OutlineColorPreset("Lime", Color(0xFFC5F82A), 0.773f, 0.973f, 0.165f),
    OutlineColorPreset("Coral", Color(0xFFFF6B6B), 1.0f, 0.420f, 0.420f),
    OutlineColorPreset("Amber", Color(0xFFFFD166), 1.0f, 0.820f, 0.400f),
    OutlineColorPreset("Obsidian", Color(0xFF141414), 0.08f, 0.08f, 0.08f)
)

data class PipConfig(
    val centerX: Float = 0.76f,
    val centerY: Float = 0.24f,
    val scale: Float = 0.30f,
    val shape: PipShape = PipShape.ROUNDED_RECT,
    val borderWidth: Float = 0.010f,
    val outlinePresetIndex: Int = 0,
    val swapCameras: Boolean = false,
    val mirrorSelfie: Boolean = true
) {
    val outlinePreset: OutlineColorPreset
        get() = DefaultOutlinePresets.getOrElse(outlinePresetIndex) { DefaultOutlinePresets.first() }
}

data class CameraUiState(
    val mode: CaptureMode = CaptureMode.DUAL_PIP,
    val aspectRatio: AspectRatioOption = AspectRatioOption.RATIO_16_9,
    val concurrentSupported: Boolean = true,
    val dualActive: Boolean = false,
    val isRecording: Boolean = false,
    val isRecordingPaused: Boolean = false,
    val recordingSeconds: Long = 0L,
    val muteAudio: Boolean = false,
    val isFrontPrimarySingle: Boolean = false,
    val primaryMinZoom: Float = 1.0f,
    val primaryZoom: Float = 1.0f,
    val primaryMaxZoom: Float = 8.0f,
    val secondaryMinZoom: Float = 1.0f,
    val secondaryZoom: Float = 1.0f,
    val secondaryMaxZoom: Float = 4.0f,
    val activeZoomTarget: ActiveZoomTarget = ActiveZoomTarget.PRIMARY,
    val exposureIndex: Int = 0,
    val exposureMin: Int = -6,
    val exposureMax: Int = 6,
    val flashOption: FlashOption = FlashOption.OFF,
    val timerOption: TimerOption = TimerOption.OFF,
    val timerCountdown: Int = 0,
    val showGrid: Boolean = true,
    val showPipDrawer: Boolean = false,
    val deviceOrientationDegrees: Int = 0, // 0, 90, 180, 270
    val pipConfig: PipConfig = PipConfig(),
    val lastCapturedUri: Uri? = null,
    val statusBanner: String? = null
)
