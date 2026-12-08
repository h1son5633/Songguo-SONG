package com.songguomusic.app.ui.motion

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertTrue
import org.junit.Test

class SurfaceFrameCrashRegressionTest {
    @Test
    fun surfaceFrameDoesNotThrowOnZeroSizeOrInvertedSourceBounds() {
        val invertedSource = SurfaceAnchor(Rect(48f, 100f, -48f, 260f), 24f)
        val zeroDestination = Rect(0f, 0f, 0f, 0f)
        val frame = surfaceFrame(invertedSource, zeroDestination, progress = 0f, radius = 30f)
        assertTrue(frame.bounds.width >= 0f)
        assertTrue(frame.bounds.height >= 0f)
        assertTrue(frame.scale.isFinite() && frame.scale > 0f)
        assertTrue(frame.localRadius.isFinite() && frame.localRadius >= 0f)
    }

    @Test
    fun surfaceFramePreservesNormalPositiveInterpolation() {
        val source = SurfaceAnchor(Rect(48f, 400f, 1392f, 580f), 24f)
        val destination = Rect(0f, 0f, 1440f, 2000f)
        val mid = surfaceFrame(source, destination, progress = 0.5f, radius = 30f)
        assertTrue(mid.bounds.width > 0f)
        assertTrue(mid.bounds.height > 0f)
        assertTrue(mid.localRadius > 0f)
    }
}
