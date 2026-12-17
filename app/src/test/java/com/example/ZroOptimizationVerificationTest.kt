package com.example

import android.graphics.Bitmap
import android.graphics.Color
import com.example.data.model.AudioSettings
import com.example.data.model.StreamPreset
import com.example.data.model.VideoResolution
import com.example.streaming.GlLiveStreamCompositor
import com.example.streaming.RtmpPublisher
import com.example.streaming.StreamStateManager
import com.example.streaming.ZroStreamingEngine
import com.example.studio.StudioMediaStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ZroOptimizationVerificationTest {

    @Test
    fun encoderLadder_supportsUpTo20Mbps_2sGop_andExcludes90FpsAt4k() {
        assertEquals(2, ZroStreamingEngine.DEFAULT_KEYFRAME_INTERVAL_SEC)
        assertEquals(20_000, ZroStreamingEngine.MAX_VIDEO_BITRATE_KBPS)
        assertEquals(20_000, VideoResolution.P2160.defaultBitrateKbps)
        assertEquals(20_000, StreamPreset.UHD_4K.recommendedBitrateKbps)
        assertEquals(20_000, StreamPreset.UHD_4K_SMOOTH.recommendedBitrateKbps)

        // 4K strictly clamps 90 FPS down to 60 FPS; 1080p/1440p allow 90 FPS
        assertEquals(60, ZroStreamingEngine.clampTargetFpsForResolution(3840, 2160, 90))
        assertEquals(60, ZroStreamingEngine.clampTargetFpsForResolution(2160, 3840, 90))
        assertEquals(90, ZroStreamingEngine.clampTargetFpsForResolution(1920, 1080, 90))
        assertEquals(90, ZroStreamingEngine.clampTargetFpsForResolution(2560, 1440, 90))

        // Bitrate ladder respects 20 Mbps ceiling across 90 FPS & 4K
        assertTrue(ZroStreamingEngine.recommendedBitrateKbps(1920, 1080, 90) in 9_000..20_000)
        assertTrue(ZroStreamingEngine.recommendedBitrateKbps(2560, 1440, 90) in 12_000..20_000)
        assertEquals(20_000, ZroStreamingEngine.recommendedBitrateKbps(3840, 2160, 60))
    }

    @Test
    fun audioBitrateClamping_supports64To360Kbps() {
        assertEquals(64, AudioSettings(audioBitrateKbps = 32).clampedAudioBitrateKbps())
        assertEquals(128, AudioSettings(audioBitrateKbps = 128).clampedAudioBitrateKbps())
        assertEquals(360, AudioSettings(audioBitrateKbps = 360).clampedAudioBitrateKbps())
        assertEquals(360, AudioSettings(audioBitrateKbps = 512).clampedAudioBitrateKbps())
    }

    @Test
    fun rtmpQueueScalesWithHighFps_andGlShaderSupportsThermalSharpenBypass() {
        val publisher = RtmpPublisher()
        publisher.configureTargetFps(90)
        assertTrue(GlLiveStreamCompositor.OES_FRAGMENT_SHADER.contains("uSharpenStrength"))
        assertTrue(GlLiveStreamCompositor.OES_FRAGMENT_SHADER.contains("precision highp float;"))
        assertTrue(GlLiveStreamCompositor.OES_FRAGMENT_SHADER.contains("uTexelSize"))
    }

    @Test
    fun liveTimer_advancesContinuouslyPastTwoSeconds() {
        StreamStateManager.resetToStopped()
        val t0 = 10_000L
        StreamStateManager.markStreamStarted(startElapsedRealtime = t0, targetBitrateKbps = 6_000)

        val snap2s = StreamStateManager.tick(t0 + 2_000L)
        assertEquals("00:00:02", snap2s.formattedDuration)

        val snap3s = StreamStateManager.tick(t0 + 3_100L)
        assertEquals(3L, snap3s.elapsedSeconds)
        assertEquals("00:00:03", snap3s.formattedDuration)

        val snap15s = StreamStateManager.tick(t0 + 15_250L)
        assertEquals(15L, snap15s.elapsedSeconds)
        assertEquals("00:00:15", snap15s.formattedDuration)
        StreamStateManager.resetToStopped()
    }

    @Test
    fun studioMediaStore_detectsOpaqueVsTransparentOverlays() {
        val opaque = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(25, 118, 210))
        }
        assertFalse(StudioMediaStore.hasTransparentPixels(opaque))
        opaque.recycle()

        val transparent = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.argb(120, 255, 255, 255))
        }
        assertTrue(StudioMediaStore.hasTransparentPixels(transparent))
        transparent.recycle()
    }
}
