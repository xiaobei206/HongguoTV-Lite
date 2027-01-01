package com.xiaobei206.hongguotvlite.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class VideoAspectModeTest {
    @Test
    fun automaticModePreservesTheFullViewportAndSourceSizing() {
        assertNull(VideoAspectMode.AUTO.targetRatio)
        assertEquals(VideoViewportSize(1920, 1080), calculateVideoViewportSize(1920, 1080, null))
    }

    @Test
    fun portraitViewportFitsInsideLandscapeTelevision() {
        val size = calculateVideoViewportSize(1920, 1080, VideoAspectMode.PORTRAIT_9_16.targetRatio)
        assertEquals(607, size.width)
        assertEquals(1080, size.height)
        assertTrue(size.width <= 1920 && size.height <= 1080)
        assertTrue(abs(size.width.toFloat() / size.height - 9f / 16f) < 0.001f)
    }

    @Test
    fun classicAndSquareRatiosStayWithinScreenBounds() {
        assertEquals(VideoViewportSize(1440, 1080), calculateVideoViewportSize(1920, 1080, 4f / 3f))
        assertEquals(VideoViewportSize(1080, 1080), calculateVideoViewportSize(1920, 1080, 1f))
        assertEquals(VideoViewportSize(1920, 1080), calculateVideoViewportSize(1920, 1080, 16f / 9f))
    }

    @Test
    fun aspectModesCycleAndPersistByStableId() {
        assertEquals(VideoAspectMode.PORTRAIT_9_16, VideoAspectMode.AUTO.next())
        assertEquals(VideoAspectMode.LANDSCAPE_16_9, VideoAspectMode.PORTRAIT_9_16.next())
        assertEquals(VideoAspectMode.STANDARD_4_3, VideoAspectMode.LANDSCAPE_16_9.next())
        assertEquals(VideoAspectMode.SQUARE_1_1, VideoAspectMode.STANDARD_4_3.next())
        assertEquals(VideoAspectMode.AUTO, VideoAspectMode.SQUARE_1_1.next())
        VideoAspectMode.values().forEach { mode ->
            assertEquals(mode, VideoAspectMode.fromId(mode.id))
        }
        assertEquals(VideoAspectMode.AUTO, VideoAspectMode.fromId("unknown"))
        assertEquals(VideoAspectMode.AUTO, VideoAspectMode.fromId(null))
    }

    @Test
    fun invalidAndNotYetMeasuredContainersRemainSafe() {
        assertEquals(VideoViewportSize(0, 0), calculateVideoViewportSize(0, 0, 9f / 16f))
        assertEquals(VideoViewportSize(1920, 1080), calculateVideoViewportSize(1920, 1080, Float.NaN))
        assertEquals(VideoViewportSize(1920, 1080), calculateVideoViewportSize(1920, 1080, 0f))
    }

    @Test
    fun autoAspectIgnoresClampedSquareDecoderOutput() {
        val ratio = resolveAutoVideoAspectRatio(
            sourceWidth = 1080, sourceHeight = 1920,
            inputWidth = 1080, inputHeight = 1920, inputPixelWidthHeightRatio = 1f, inputRotationDegrees = 0,
            outputWidth = 1080, outputHeight = 1080, outputPixelWidthHeightRatio = 1f,
            outputUnappliedRotationDegrees = 0, surfaceCanRotate = false,
        )
        assertEquals(9f / 16f, ratio!!, 0.001f)
    }

    @Test
    fun autoAspectIgnoresBogusParWhenRawDimensionsMatchSource() {
        val ratio = resolveAutoVideoAspectRatio(
            sourceWidth = 720, sourceHeight = 1280,
            inputWidth = 720, inputHeight = 1280, inputPixelWidthHeightRatio = 16f / 9f, inputRotationDegrees = 0,
            outputWidth = 720, outputHeight = 1280, outputPixelWidthHeightRatio = 16f / 9f,
            outputUnappliedRotationDegrees = 0, surfaceCanRotate = false,
        )
        assertEquals(9f / 16f, ratio!!, 0.001f)
    }

    @Test
    fun autoAspectHandlesRotationAndSourceOnlyFallback() {
        val rotated = resolveAutoVideoAspectRatio(
            sourceWidth = 0, sourceHeight = 0,
            inputWidth = 1920, inputHeight = 1080, inputPixelWidthHeightRatio = 1f, inputRotationDegrees = 90,
            outputWidth = 1920, outputHeight = 1080, outputPixelWidthHeightRatio = 1f,
            outputUnappliedRotationDegrees = 90, surfaceCanRotate = true,
        )
        assertEquals(9f / 16f, rotated!!, 0.001f)
        val sourceOnly = resolveAutoVideoAspectRatio(
            sourceWidth = 720, sourceHeight = 1280,
            inputWidth = 0, inputHeight = 0, inputPixelWidthHeightRatio = 1f, inputRotationDegrees = 0,
            outputWidth = 0, outputHeight = 0, outputPixelWidthHeightRatio = 1f,
            outputUnappliedRotationDegrees = 0, surfaceCanRotate = false,
        )
        assertEquals(9f / 16f, sourceOnly!!, 0.001f)
        assertNull(resolveAutoVideoAspectRatio(0, 0, 0, 0, 1f, 0, 0, 0, 1f, 0, false))
    }

}
