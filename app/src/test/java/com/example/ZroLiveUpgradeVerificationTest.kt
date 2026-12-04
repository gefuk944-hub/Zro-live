package com.example

import com.example.audio.ZroAudioEngine
import com.example.chat.YouTubeLiveChatAutoResolver
import com.example.data.model.AudioSettings
import com.example.overlay.FloatingOverlayService
import com.example.streaming.DisplayRefreshRateSync
import com.example.streaming.StreamingForegroundService
import com.example.streaming.ZroStreamingEngine
import com.example.studio.LayerSourceType
import com.example.studio.SceneLayer
import com.example.studio.SceneSlot
import com.example.studio.StudioPersistence
import com.example.studio.StudioScene
import com.example.studio.StudioWorkspaceReducer
import com.example.studio.StudioWorkspaceState
import com.example.telemetry.SavedLiveConfigProfile
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies all 6 Zro live broadcast & studio upgrades:
 * 1. Permanent non-deletable Screen Capture / Gameplay Capture layer & auto-restore on scene load
 * 2. Floating overlay bottom-center Cancel (X) drop target hit-test geometry
 * 3. Zero-Client-ID YouTube Live Chat auto-resolver (videoId extraction & dark popout URL)
 * 4. Custom Audio Bitrate (64–360 kbps) at 48 kHz + SavedLiveConfigProfile persistence
 * 5. Instant Go-Live (1s GOP, 150ms IDR booster), sharp native resolution, thermal ABR scaling
 * 6. Automatic highest display refresh rate mode selection (120Hz / 90Hz / 60Hz)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ZroLiveUpgradeVerificationTest {

    // --- 1. Permanent Screen Capture Layer ---

    @Test
    fun screenCaptureLayer_cannotBeDeletedByReducer() {
        val initial = StudioWorkspaceState()
        val gameplayLayer = initial.activeScene.layers.first { it.type == LayerSourceType.GAMEPLAY_SCREEN }
        assertTrue(gameplayLayer.isProtectedScreenCapture)

        val afterDeleteAttempt = StudioWorkspaceReducer.deleteLayer(initial, gameplayLayer.id)
        assertTrue(
            "GAMEPLAY_SCREEN layer must remain after deleteLayer attempt",
            afterDeleteAttempt.activeScene.layers.any { it.id == gameplayLayer.id }
        )

        // Non-protected layers can still be deleted normally
        val removableLayer = initial.activeScene.layers.first { !it.isProtectedScreenCapture && !it.locked }
        val afterValidDelete = StudioWorkspaceReducer.deleteLayer(initial, removableLayer.id)
        assertFalse(afterValidDelete.activeScene.layers.any { it.id == removableLayer.id })
    }

    @Test
    fun sceneLoadSafeguard_autoRecreatesMissingScreenCaptureAtZIndexZero() {
        val rawScene = JSONObject().apply {
            put("slot", SceneSlot.GAMEPLAY_LIVE.name)
            put("name", "Custom Scene Without Gameplay")
            put("isVertical", false)
            put("layers", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "banner_1")
                    put("name", "Top Banner")
                    put("type", LayerSourceType.TEXT.name)
                    put("visible", true)
                    put("zIndex", 0)
                })
            })
        }

        val deserialized = StudioPersistence.deserializeScene(rawScene)
        val sorted = deserialized.layers.sortedBy { it.zIndex }
        assertEquals(2, sorted.size)
        assertEquals(LayerSourceType.GAMEPLAY_SCREEN, sorted[0].type)
        assertEquals(0, sorted[0].zIndex)
        assertTrue(sorted[0].isProtectedScreenCapture)
        assertEquals("banner_1", sorted[1].id)
        assertEquals(1, sorted[1].zIndex)
    }

    // --- 2. Floating Icon Cancel (X) Drop Target ---

    @Test
    fun floatingCancelDropTarget_detectsBottomCenterHitAndRejectsCorners() {
        val screenW = 1080
        val screenH = 2400
        val density = 3.0f

        // Center of the bottom cancel circle: x = 540, y = 2400 - (48 + 32)*3 = 2160
        assertTrue(
            FloatingOverlayService.isWithinCancelDropTarget(
                touchRawX = 540f,
                touchRawY = 2160f,
                screenWidthPx = screenW,
                screenHeightPx = screenH,
                density = density
            )
        )
        // Top-right corner must NOT trigger cancel
        assertFalse(
            FloatingOverlayService.isWithinCancelDropTarget(
                touchRawX = 980f,
                touchRawY = 240f,
                screenWidthPx = screenW,
                screenHeightPx = screenH,
                density = density
            )
        )
        // Bottom-left edge far from center must NOT trigger cancel
        assertFalse(
            FloatingOverlayService.isWithinCancelDropTarget(
                touchRawX = 80f,
                touchRawY = 2160f,
                screenWidthPx = screenW,
                screenHeightPx = screenH,
                density = density
            )
        )
    }

    // --- 3. Auto YouTube Live Chat (Zero Client ID) ---

    @Test
    fun youtubeLiveChatAutoResolver_extractsVideoIdAndBuildsDarkPopoutUrl() {
        assertEquals(
            "dQw4w9WgXcQ",
            YouTubeLiveChatAutoResolver.extractVideoIdFromUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ&feature=youtu.be")
        )
        assertEquals(
            "AbCdEf12345",
            YouTubeLiveChatAutoResolver.extractVideoIdFromUrl("https://www.youtube.com/live/AbCdEf12345?si=xyz")
        )
        assertEquals(
            "ZyXwVu98765",
            YouTubeLiveChatAutoResolver.extractVideoIdFromUrl("https://studio.youtube.com/video/ZyXwVu98765/livestreaming")
        )
        assertEquals(
            "9bZkp7q19f0",
            YouTubeLiveChatAutoResolver.extractVideoIdFromWebPayload("""{"currentVideoEndpoint":{"watchEndpoint":{"videoId":"9bZkp7q19f0"}}}""")
        )
        assertEquals(
            "https://www.youtube.com/live_chat?is_popout=1&v=AbCdEf12345&dark_theme=1",
            YouTubeLiveChatAutoResolver.buildPopoutLiveChatUrl("https://www.youtube.com/live/AbCdEf12345")
        )
        assertNull(YouTubeLiveChatAutoResolver.buildPopoutLiveChatUrl("https://www.youtube.com/live"))
    }

    // --- 4. Custom Audio Bitrate (64-360 kbps) at 48 kHz ---

    @Test
    fun customAudioBitrate_clampsRangePersistsInProfilesAndUses48kHz() {
        assertEquals(48_000, ZroAudioEngine.SAMPLE_RATE)
        assertEquals(listOf(64, 96, 128, 160, 192, 256, 320, 360), AudioSettings.AUDIO_BITRATE_PRESETS)
        assertEquals(64, AudioSettings.clampAudioBitrateKbps(32))
        assertEquals(360, AudioSettings.clampAudioBitrateKbps(512))
        assertEquals(256, AudioSettings(audioBitrateKbps = 256).clampedAudioBitrateKbps())

        val profile = SavedLiveConfigProfile(
            id = "p_audio_test",
            name = "BGMI Pro Channel",
            title = "BGMI Ranked Live",
            rtmpUrl = "rtmp://a.rtmp.youtube.com/live2",
            bitrateKbps = 7000,
            audioBitrateKbps = 320
        )
        val serialized = SavedLiveConfigProfile.serializeList(listOf(profile))
        val parsed = SavedLiveConfigProfile.parseList(serialized)
        assertEquals(1, parsed.size)
        assertEquals(320, parsed[0].audioBitrateKbps)
    }

    // --- 5. Instant Go-Live, Sharp Native Resolution & Thermal Scaling ---

    @Test
    fun instantGoLiveAndSharpNativeResolution_verifiedWithoutDownscaling() {
        assertEquals(1, ZroStreamingEngine.DEFAULT_KEYFRAME_INTERVAL_SEC)
        assertTrue(ZroStreamingEngine.INSTANT_GO_LIVE_IDR_DELAY_MS <= 200L)

        // Exact native resolutions preserved without 1080->1088 blur
        assertEquals(1920 to 1080, StreamingForegroundService.resolveAlignedDimensions(1920, 1080, portrait = false))
        assertEquals(2560 to 1440, StreamingForegroundService.resolveAlignedDimensions(2560, 1440, portrait = false))
        assertEquals(3840 to 2160, StreamingForegroundService.resolveAlignedDimensions(3840, 2160, portrait = false))
        assertEquals(1280 to 720, StreamingForegroundService.resolveAlignedDimensions(1280, 720, portrait = false))
        assertEquals(1080 to 1920, StreamingForegroundService.resolveAlignedDimensions(1920, 1080, portrait = true))

        // Thermal scaling gently lowers bitrate on MODERATE (2) & SEVERE (3), restores on NONE (0)
        val moderateCap = ZroStreamingEngine.computeThermalScaledBitrateKbps(
            currentBitrateKbps = 7000,
            targetBitrateKbps = 7000,
            thermalStatus = 2,
            width = 1920,
            height = 1080
        )
        assertEquals(5950, moderateCap)

        val severeCap = ZroStreamingEngine.computeThermalScaledBitrateKbps(
            currentBitrateKbps = 5950,
            targetBitrateKbps = 7000,
            thermalStatus = 3,
            width = 1920,
            height = 1080
        )
        assertEquals(4900, severeCap)

        val restored = ZroStreamingEngine.computeThermalScaledBitrateKbps(
            currentBitrateKbps = 4900,
            targetBitrateKbps = 7000,
            thermalStatus = 0,
            width = 1920,
            height = 1080
        )
        assertEquals(7000, restored)
    }

    // --- 6. Automatic 120Hz Display Refresh Rate Sync ---

    @Test
    fun displayRefreshRateSync_picks120HzMatchingNativeResolution() {
        val modes = listOf(
            DisplayRefreshRateSync.DisplayModeCandidate(modeId = 1, physicalWidth = 1080, physicalHeight = 2400, refreshRateHz = 60f),
            DisplayRefreshRateSync.DisplayModeCandidate(modeId = 2, physicalWidth = 1080, physicalHeight = 2400, refreshRateHz = 90f),
            DisplayRefreshRateSync.DisplayModeCandidate(modeId = 3, physicalWidth = 1080, physicalHeight = 2400, refreshRateHz = 120f),
            DisplayRefreshRateSync.DisplayModeCandidate(modeId = 4, physicalWidth = 720, physicalHeight = 1600, refreshRateHz = 144f)
        )
        val best = DisplayRefreshRateSync.selectHighestRefreshRateMode(
            modes = modes,
            currentWidth = 1080,
            currentHeight = 2400
        )
        assertNotNull(best)
        assertEquals(3, best?.modeId)
        assertEquals(120f, best?.refreshRateHz ?: 0f, 0.01f)
    }
}
