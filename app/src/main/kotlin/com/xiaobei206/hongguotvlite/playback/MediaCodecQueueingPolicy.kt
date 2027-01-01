package com.xiaobei206.hongguotvlite.playback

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
