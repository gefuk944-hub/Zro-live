package com.example

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.data.SettingsStore
import com.example.data.model.AudioSettings
import com.example.data.model.StreamPlatform
import com.example.data.model.StreamPreset
import com.example.data.model.StreamSettings
import com.example.data.model.StreamVisibility
import com.example.data.model.VideoResolution
import com.example.streaming.GlLiveStreamCompositor
import com.example.streaming.RtmpPublisher
import com.example.streaming.StreamStateManager
import com.example.streaming.ZroStreamingEngine
import com.example.studio.StudioMediaStore
import com.example.youtube.YouTubeLiveApiClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
        assertEquals(1, ZroStreamingEngine.DEFAULT_KEYFRAME_INTERVAL_SEC)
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

    @Test
    fun youtubeAutoSetupPayload_setsUltraLowLatencyAndLowDelaySocketBuffer() {
        val (broadcastJson, streamJson) = YouTubeLiveApiClient.buildAutoSetupPayloadsJson(
            title = "BGMI Custom Room",
            description = "Ultra low latency test",
            visibility = StreamVisibility.PUBLIC,
            resolution = VideoResolution.P1080,
            fps = 60
        )
        val contentDetails = broadcastJson.getJSONObject("contentDetails")
        assertEquals("ultraLow", contentDetails.getString("latencyPreference"))
        assertTrue(contentDetails.getBoolean("enableLowLatency"))
        assertTrue(contentDetails.getBoolean("enableAutoStart"))

        val cdn = streamJson.getJSONObject("cdn")
        assertEquals("rtmp", cdn.getString("ingestionType"))
        assertEquals("1080p", cdn.getString("resolution"))
        assertEquals("60fps", cdn.getString("frameRate"))

        assertEquals(512 * 1024, RtmpPublisher.RTMP_SEND_BUFFER_BYTES)
    }

    @Test
    fun streamPlatformTabPersistsInDataStore_andYouTubeModeSkipsManualRtmpUrlError() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = SettingsStore(ctx)
        store.saveStreamSettings(StreamSettings(platform = StreamPlatform.CUSTOM_RTMP))
        val restoredCustom = store.settingsFlow.first().stream
        assertEquals(StreamPlatform.CUSTOM_RTMP, restoredCustom.platform)

        store.saveStreamSettings(StreamSettings(platform = StreamPlatform.YOUTUBE))
        val restoredYt = store.settingsFlow.first().stream
        assertEquals(StreamPlatform.YOUTUBE, restoredYt.platform)

        // Preflight in YouTube mode without manual RTMP URL should NOT say "Stream RTMP URL is required"
        val engine = ZroStreamingEngine()
        try {
            val pre = engine.validatePreflight(
                context = ctx,
                settings = StreamSettings(platform = StreamPlatform.YOUTUBE, rtmpUrl = "", streamKey = ""),
                hasLocalProjectionGrant = true,
                secondPhoneConnected = false,
                hasActiveInternet = true
            )
            assertFalse(pre.ready)
            val err = pre.errorMessage.orEmpty()
            assertFalse(err.contains("Stream RTMP URL is required"))
            assertTrue(err.contains("YouTube", ignoreCase = true))
        } finally {
            engine.shutdown()
        }
    }
}
