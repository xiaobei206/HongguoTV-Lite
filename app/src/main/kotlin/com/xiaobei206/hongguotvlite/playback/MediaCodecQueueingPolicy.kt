package com.xiaobei206.hongguotvlite.playback

import kotlin.math.abs

enum class VideoSurfaceMode(
    val id: String,
    val title: String,
) {
    AUTO("auto", "自动（默认 100% 优先 SurfaceView）"),
    FORCE_TEXTURE("texture", "强制 TextureView（兼容旧固件）");

    companion object {
        fun fromId(id: String?): VideoSurfaceMode =
            values().firstOrNull { it.id == id } ?: AUTO
    }
}

enum class VideoAspectMode(
    val id: String,
    val buttonLabel: String,
    val targetRatio: Float?,
) {
    AUTO("auto", "比例:自动", null),
    PORTRAIT_9_16("9_16", "比例:9:16", 9f / 16f),
    LANDSCAPE_16_9("16_9", "比例:16:9", 16f / 9f),
    STANDARD_4_3("4_3", "比例:4:3", 4f / 3f),
    SQUARE_1_1("1_1", "比例:1:1", 1f);

    fun next(): VideoAspectMode {
        val all = values()
        return all[(ordinal + 1) % all.size]
    }

    companion object {
        fun fromId(id: String?): VideoAspectMode =
            values().firstOrNull { it.id == id } ?: AUTO
    }
}



/** Pixel size of the centered video viewport, constrained to an optional width/height ratio. */
internal data class VideoViewportSize(val width: Int, val height: Int)

internal fun calculateVideoViewportSize(
    containerWidth: Int,
    containerHeight: Int,
    targetRatio: Float?,
): VideoViewportSize {
    val width = containerWidth.coerceAtLeast(0)
    val height = containerHeight.coerceAtLeast(0)
    if (width == 0 || height == 0 || targetRatio == null || !targetRatio.isFinite() || targetRatio <= 0f) {
        return VideoViewportSize(width, height)
    }
    val containerRatio = width.toFloat() / height.toFloat()
    return if (containerRatio > targetRatio) {
        VideoViewportSize((height * targetRatio).toInt().coerceIn(1, width), height)
    } else {
        VideoViewportSize(width, (width / targetRatio).toInt().coerceIn(1, height))
    }
}


/**
 * Selects a trustworthy display ratio for AUTO mode. Older TV decoders can report clamped
 * output dimensions or a broken pixel-aspect ratio; the input container format and stream
 * metadata are more useful than blindly trusting the decoder's VideoSize.
 */
internal fun resolveAutoVideoAspectRatio(
    sourceWidth: Int, sourceHeight: Int,
    inputWidth: Int, inputHeight: Int, inputPixelWidthHeightRatio: Float, inputRotationDegrees: Int,
    outputWidth: Int, outputHeight: Int, outputPixelWidthHeightRatio: Float,
    outputUnappliedRotationDegrees: Int, surfaceCanRotate: Boolean,
): Float? {
    fun validRatio(width: Float, height: Float): Float? {
        if (!width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f) return null
        val ratio = width / height
        return ratio.takeIf { it.isFinite() && it in 0.1f..10f }
    }
    fun normalizedRotation(degrees: Int): Int = ((degrees % 360) + 360) % 360
    val sourceRatio = if (sourceWidth > 0 && sourceHeight > 0)
        validRatio(sourceWidth.toFloat(), sourceHeight.toFloat()) else null

    if (inputWidth > 0 && inputHeight > 0) {
        val rotation = normalizedRotation(inputRotationDegrees)
        val rotated = rotation == 90 || rotation == 270
        val par = inputPixelWidthHeightRatio.takeIf { it.isFinite() && it > 0f } ?: 1f
        val rawWidth = if (rotated) inputHeight.toFloat() else inputWidth.toFloat()
        val rawHeight = if (rotated) inputWidth.toFloat() else inputHeight.toFloat()
        val rawRatio = validRatio(rawWidth, rawHeight)
        val displayWidth = if (rotated) inputHeight.toFloat() else inputWidth.toFloat() * par
        val displayHeight = if (rotated) inputWidth.toFloat() * par else inputHeight.toFloat()
        val displayRatio = validRatio(displayWidth, displayHeight)
        if (sourceRatio != null && rawRatio != null && displayRatio != null) {
            val rawDifference = abs(rawRatio - sourceRatio) / sourceRatio
            val parDifference = abs(displayRatio - sourceRatio) / sourceRatio
            // If API and unscaled container dimensions agree but PAR does not, ignore the corrupt PAR.
            if (rawDifference <= 0.05f && parDifference > 0.10f) return rawRatio
        }
        return displayRatio ?: rawRatio ?: sourceRatio
    }
    if (sourceRatio != null) return sourceRatio
    if (outputWidth > 0 && outputHeight > 0) {
        val par = outputPixelWidthHeightRatio.takeIf { it.isFinite() && it > 0f } ?: 1f
        val rotation = normalizedRotation(outputUnappliedRotationDegrees)
        val rotated = surfaceCanRotate && (rotation == 90 || rotation == 270)
        val displayWidth = if (rotated) outputHeight.toFloat() else outputWidth.toFloat() * par
        val displayHeight = if (rotated) outputWidth.toFloat() * par else outputHeight.toFloat()
        return validRatio(displayWidth, displayHeight)
    }
    return null
}

/**
 * Device-scoped decoder compatibility policy and user-overridable video surface choice.
 * SurfaceView is the default when the unscaled video can use hardware overlay composition;
 * TextureView remains available for devices/firmwares that need it.
 */
internal object MediaCodecQueueingPolicy {
    fun shouldForceSynchronousQueueing(
        manufacturer: String,
        model: String,
        device: String,
        hardware: String,
        apiLevel: Int,
    ): Boolean = isTargetHuaweiNovatekTv(manufacturer, model, device, hardware, apiLevel)

    fun shouldUseSurfaceView(
        manufacturer: String,
        model: String,
        device: String,
        hardware: String,
        apiLevel: Int,
        videoCalibrationIsDefault: Boolean = true,
        surfaceMode: VideoSurfaceMode = VideoSurfaceMode.AUTO,
    ): Boolean = when (surfaceMode) {
        VideoSurfaceMode.FORCE_TEXTURE -> false
        VideoSurfaceMode.AUTO ->
            videoCalibrationIsDefault || isTargetHuaweiNovatekTv(manufacturer, model, device, hardware, apiLevel)
    }

    private fun isTargetHuaweiNovatekTv(
        manufacturer: String,
        model: String,
        device: String,
        hardware: String,
        apiLevel: Int,
    ): Boolean {
        if (apiLevel < 31) return false

        val isHuawei = manufacturer.trim().equals("HUAWEI", ignoreCase = true)
        val isTargetModel =
            model.trim().equals("NYHS-360A", ignoreCase = true) ||
                device.trim().equals("HWNYHS-360A", ignoreCase = true)
        val isNovatekN82002 = hardware.trim().equals("n82002", ignoreCase = true)

        return isHuawei && isTargetModel && isNovatekN82002
    }
}
