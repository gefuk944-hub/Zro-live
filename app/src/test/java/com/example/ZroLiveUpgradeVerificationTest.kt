package com.example

import android.content.Context
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import com.example.audio.BackgroundMusicEngine
import com.example.audio.VoiceDspProcessor
import com.example.audio.ZroAudioEngine
import com.example.chat.YouTubeLiveChatAutoResolver
import com.example.data.model.AudioSettings
import com.example.data.model.DeviceTelemetry
import com.example.data.model.PerformanceProfile
import com.example.data.model.VideoResolution
import com.example.overlay.FloatingOverlayService
import android.graphics.Bitmap
import android.graphics.Color
import com.example.streaming.DisplayRefreshRateSync
import com.example.streaming.GlChromaShaderSpec
import com.example.streaming.GlLiveStreamCompositor
import com.example.streaming.StreamingForegroundService
import com.example.streaming.ZroStreamingEngine
import com.example.studio.ChromaKeyPreset
import com.example.studio.ChromaKeyProcessor
import com.example.studio.LayerChromaKeySettings
import com.example.studio.LayerScaleMode
import com.example.studio.LayerSourceType
import com.example.studio.RemoteControlTileId
import com.example.studio.SceneLayer
import com.example.studio.SceneSlot
import com.example.studio.StudioMediaStore
import com.example.studio.StudioPersistence
import com.example.studio.StudioScene
import com.example.studio.StudioWorkspaceReducer
import com.example.studio.StudioWorkspaceState
import com.example.studio.WebLayerManager
import com.example.telemetry.DeviceTelemetryMonitor
import com.example.telemetry.SavedLiveConfigProfile
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.io.File
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.flow.first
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
            YouTubeLiveChatAutoResolver.extractOwnBroadcastVideoId(
                pageUrl = "https://studio.youtube.com/channel/UC123/livestreaming",
                payload = """{"broadcastId":"9bZkp7q19f0"}"""
            )
        )
        // Generic YouTube home/search/live hub feeds MUST be rejected so wrong streams never load
        assertNull(
            YouTubeLiveChatAutoResolver.extractOwnBroadcastVideoId(
                pageUrl = "https://www.youtube.com/live",
                payload = """{"videoId":"9bZkp7q19f0"}"""
            )
        )
        assertNull(
            YouTubeLiveChatAutoResolver.extractOwnBroadcastVideoId(
                pageUrl = "https://www.youtube.com/results?search_query=bgmi",
                payload = """{"videoId":"9bZkp7q19f0"}"""
            )
        )
        assertEquals(
            "https://www.youtube.com/live_chat?is_popout=1&v=AbCdEf12345&dark_theme=1",
            YouTubeLiveChatAutoResolver.buildPopoutLiveChatUrl("https://www.youtube.com/live/AbCdEf12345")
        )
        assertNull(YouTubeLiveChatAutoResolver.buildPopoutLiveChatUrl("https://www.youtube.com/live"))
        assertFalse(
            YouTubeLiveChatAutoResolver.sanitizeWebViewUserAgent(
                "Mozilla/5.0 (Linux; Android 14; Pixel 8; wv) AppleWebKit/537.36 Version/4.0 Chrome/126.0 Mobile Safari/537.36"
            ).contains("; wv")
        )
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

    // --- 7. Real YouTube Watching & Likes Parser (Zero Fake Counts) ---

    @Test
    fun realYouTubeLiveStatsParser_extractsRealCountsAndDefaultsToZeroWhenOffline() {
        val liveHtml = """
            <html><script>
            var ytInitialPlayerResponse = {"videoDetails":{"isLive":true,"videoId":"AbCdEf12345"}};
            var ytInitialData = {"concurrentViewers":"1482","likeCount":356};
            </script></html>
        """.trimIndent()
        val parsed = YouTubeLiveChatAutoResolver.parseRealLiveStatsFromHtml("AbCdEf12345", liveHtml)
        assertTrue(parsed.isLive)
        assertEquals(1482L, parsed.watchingCount)
        assertEquals(356L, parsed.likeCount)
        assertEquals("1.5K", YouTubeLiveChatAutoResolver.formatCompactCount(1482L))
        assertEquals("0", YouTubeLiveChatAutoResolver.formatCompactCount(0L))

        // Offline / empty HTML MUST return 0 watching & 0 likes (never fabricated)
        val offline = YouTubeLiveChatAutoResolver.parseRealLiveStatsFromHtml("AbCdEf12345", "<html><body>Offline</body></html>")
        assertEquals(0L, offline.watchingCount)
        assertEquals(0L, offline.likeCount)
    }

    // --- 8. Unlocked 20 Mbps Bitrate & 60/90 FPS Policy (Disable 90 FPS Only on 4K) ---

    @Test
    fun bitrateUnlockedTo20Mbps_andFpsPolicyDisables90OnlyOn4K() {
        val lowReportedLinkTelemetry = DeviceTelemetry(
            networkConnected = true,
            upstreamBandwidthKbps = 1_500, // Android often under-reports uplink; must NOT cap at 2.5 Mbps!
            maxEncoderBitrateKbps = 15_000,
            isLowRamDevice = true
        )
        val maxBitrate = DeviceTelemetryMonitor.maxAllowedBitrateKbps(
            telemetry = lowReportedLinkTelemetry,
            profile = PerformanceProfile.BATTERY_SAVER,
            lowRamMode = true,
            lowDataMode = true
        )
        assertTrue("Bitrate ceiling must allow at least 20 Mbps (20000 kbps), got $maxBitrate", maxBitrate >= 20_000)

        // 720p, 1080p, 1440p (2K): 30, 60, and 90 FPS ALL enabled
        for (res in listOf(VideoResolution.P720, VideoResolution.P1080, VideoResolution.P1440)) {
            assertTrue("$res 30 FPS should be enabled", DeviceTelemetryMonitor.supportsResolutionAndFps(lowReportedLinkTelemetry, res, 30))
            assertTrue("$res 60 FPS should be enabled", DeviceTelemetryMonitor.supportsResolutionAndFps(lowReportedLinkTelemetry, res, 60))
            assertTrue("$res 90 FPS should be enabled", DeviceTelemetryMonitor.supportsResolutionAndFps(lowReportedLinkTelemetry, res, 90))
        }

        // 4K (2160p): 30 and 60 FPS enabled, ONLY 90 FPS disabled
        assertTrue(DeviceTelemetryMonitor.supportsResolutionAndFps(lowReportedLinkTelemetry, VideoResolution.P2160, 30))
        assertTrue(DeviceTelemetryMonitor.supportsResolutionAndFps(lowReportedLinkTelemetry, VideoResolution.P2160, 60))
        assertFalse(DeviceTelemetryMonitor.supportsResolutionAndFps(lowReportedLinkTelemetry, VideoResolution.P2160, 90))
    }

    // --- 9. Floating Controls Team Mute Label & 48kHz Broadcast Voice DSP ---

    @Test
    fun floatingControlsTeamMuteLabel_andBroadcastVoiceDspAt48kHz() {
        assertEquals("Team Mute", FloatingOverlayService.formatTeamButtonLabel(teamVoiceUnmuted = false))
        assertEquals("Team Unmute", FloatingOverlayService.formatTeamButtonLabel(teamVoiceUnmuted = true))
        assertEquals("Music OFF", FloatingOverlayService.formatMusicButtonLabel(musicEnabled = false))
        assertEquals("Music ON", FloatingOverlayService.formatMusicButtonLabel(musicEnabled = true))

        // 80 Hz HPF rumble cut must noticeably attenuate 30 Hz low-frequency rumble at 48 kHz
        val dsp = VoiceDspProcessor(sampleRate = 48_000)
        val settings = AudioSettings(
            micEnabled = true,
            noiseGateEnabled = false,
            windNoiseReduction = false,
            voiceClarityEnhancement = true,
            micVolume = 1.0f,
            micSensitivity = 1.0f
        )
        val count = 1920
        val rumble = ShortArray(count) { i ->
            (sin(2.0 * PI * 25.0 * i / 48_000.0) * 16_000.0).toInt().toShort()
        }
        val (inNorm, _) = VoiceDspProcessor.computeRmsNormalized(rumble, count)
        dsp.processInPlace(rumble, count, settings)
        val (outNorm, _) = VoiceDspProcessor.computeRmsNormalized(rumble, count)
        assertTrue("80Hz HPF rumble cut should attenuate 25Hz rumble (in=$inNorm, out=$outNorm)", outNorm < inNorm)
    }

    // --- 10. Storage Bloat Fix: Immediate Media Deletion & Orphan GC ---

    @Test
    fun studioMediaStore_deletesOrphanedFilesWhilePreservingReferencedMedia() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val mediaDir = File(ctx.filesDir, "studio_media").apply { mkdirs() }
        val keptFile = File(mediaDir, "kept_overlay.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val orphanFile1 = File(mediaDir, "deleted_banner.png").apply { writeBytes(byteArrayOf(5, 6, 7, 8)) }
        val orphanFile2 = File(mediaDir, "replaced_video.mp4").apply { writeBytes(byteArrayOf(9, 10, 11, 12)) }

        val deletedCount = StudioMediaStore.cleanupOrphanedMediaFiles(
            context = ctx,
            referencedUris = setOf("file://${keptFile.absolutePath}")
        )
        assertTrue("Expected at least 2 orphan files deleted, got $deletedCount", deletedCount >= 2)
        assertTrue("Referenced media file must remain on disk", keptFile.exists())
        assertFalse("Orphan file 1 must be deleted", orphanFile1.exists())
        assertFalse("Orphan file 2 must be deleted", orphanFile2.exists())

        // Direct deletion of app-managed file succeeds immediately
        assertTrue(StudioMediaStore.deleteIfAppManaged(ctx, "file://${keptFile.absolutePath}"))
        assertFalse(keptFile.exists())
    }

    // --- 11. Floating Pill Visibility (Hidden When Collapsed, Shown Only When Expanded) ---

    @Test
    fun floatingMiniStatusPill_hiddenWhenCollapsedAndShownOnlyWhenExpanded() {
        assertFalse(FloatingOverlayService.shouldShowMiniStatusPill(isExpanded = false, showTimer = true, showTemp = true))
        assertFalse(FloatingOverlayService.shouldShowMiniStatusPill(isExpanded = false, showTimer = true, showTemp = false))
        assertFalse(FloatingOverlayService.shouldShowMiniStatusPill(isExpanded = true, showTimer = false, showTemp = false))
        assertTrue(FloatingOverlayService.shouldShowMiniStatusPill(isExpanded = true, showTimer = true, showTemp = false))
        assertTrue(FloatingOverlayService.shouldShowMiniStatusPill(isExpanded = true, showTimer = false, showTemp = true))
        assertTrue(FloatingOverlayService.shouldShowMiniStatusPill(isExpanded = true, showTimer = true, showTemp = true))
    }

    // --- 12. Clean Own-Channel-Only Live Chat Resolver ---

    @Test
    fun ownChannelLiveChatResolver_resolvesOnlyOwnActiveStreamAndBlocksBrowsePages() {
        assertEquals(
            "https://www.youtube.com/@ShubhamGamingSR/live",
            YouTubeLiveChatAutoResolver.buildOwnChannelLiveUrl(null)
        )
        assertEquals(
            "https://www.youtube.com/@CustomGamer/live",
            YouTubeLiveChatAutoResolver.buildOwnChannelLiveUrl("CustomGamer")
        )
        assertTrue(YouTubeLiveChatAutoResolver.isAllowedPopoutChatUrl("https://www.youtube.com/live_chat?is_popout=1&v=AbCdEf12345&dark_theme=1"))
        assertFalse(YouTubeLiveChatAutoResolver.isAllowedPopoutChatUrl("https://www.youtube.com/"))
        assertFalse(YouTubeLiveChatAutoResolver.isAllowedPopoutChatUrl("https://www.youtube.com/results?search_query=live"))
        assertFalse(YouTubeLiveChatAutoResolver.isAllowedPopoutChatUrl("https://accounts.google.com/ServiceLogin"))

        val ownLiveHtml = """
            <html><head><link rel="canonical" href="https://www.youtube.com/watch?v=XyZ12345678"></head>
            <body><script>var p={"videoDetails":{"videoId":"XyZ12345678","isLive":true}};</script></body></html>
        """.trimIndent()
        assertEquals("XyZ12345678", YouTubeLiveChatAutoResolver.parseOwnChannelLiveVideoIdFromHtml(ownLiveHtml))

        val offlineChannelHtml = """
            <html><head><link rel="canonical" href="https://www.youtube.com/@ShubhamGamingSR"></head>
            <body><script>var p={"videoDetails":{"videoId":"OldVod12345","isLive":false}};</script></body></html>
        """.trimIndent()
        assertNull(YouTubeLiveChatAutoResolver.parseOwnChannelLiveVideoIdFromHtml(offlineChannelHtml))
        assertTrue(YouTubeLiveChatAutoResolver.HIDE_LIVE_CHAT_SIGNIN_CSS_JS.contains("yt-live-chat-restricted-participation-renderer"))
    }

    // --- 13. Browser Source Normalization, Sub-Resource Error Filtering & User-Agent ---

    @Test
    fun browserSourceManager_normalizesUrlsStripsWvAndIgnoresSubResourceErrors() {
        assertEquals("https://socialcounts.org/youtube-live-subscriber-count", WebLayerManager.normalizeUrl("  socialcounts.org/youtube-live-subscriber-count  "))
        assertNull(WebLayerManager.normalizeUrl("javascript:alert(1)"))
        assertFalse(WebLayerManager.sanitizeUserAgent("Mozilla/5.0 (Linux; Android 14; wv) Version/4.0 Chrome/126.0").contains("; wv"))
        assertTrue(WebLayerManager.shouldIgnoreWebError(isForMainFrame = false, errorCode = -2, description = "net::ERR_NAME_NOT_RESOLVED"))
        assertTrue(WebLayerManager.shouldIgnoreWebError(isForMainFrame = true, errorCode = -1, description = "net::ERR_ABORTED"))
        assertFalse(WebLayerManager.shouldIgnoreWebError(isForMainFrame = true, errorCode = -2, description = "net::ERR_NAME_NOT_RESOLVED"))
    }

    // --- 14. Strict Layer Lock Pass-Through & Smooth Free-Control Layer Movement ---

    @Test
    fun strictLayerLockPassThrough_andSmoothFreeControlMovementWithoutSnappingOrBounceBack() {
        val bottomUnlocked = SceneLayer(
            id = "bottom_unlocked",
            name = "Gameplay",
            type = LayerSourceType.GAMEPLAY_SCREEN,
            x = 0f,
            y = 0f,
            width = 1f,
            height = 1f,
            zIndex = 0,
            locked = false,
            visible = true
        )
        val topLocked = SceneLayer(
            id = "top_locked",
            name = "Locked Banner",
            type = LayerSourceType.IMAGE,
            x = 0.2f,
            y = 0.2f,
            width = 0.5f,
            height = 0.5f,
            zIndex = 1,
            locked = true,
            visible = true
        )
        val scene = StudioScene(slot = SceneSlot.GAMEPLAY_LIVE, name = "Live", layers = listOf(bottomUnlocked, topLocked))
        // Touching directly over topLocked MUST skip it and hit bottomUnlocked underneath
        val hit = StudioWorkspaceReducer.hitTestUnlockedLayer(scene, normX = 0.35f, normY = 0.35f)
        assertEquals("bottom_unlocked", hit?.id)

        // Smooth free movement: no forced snap pulling even if showSnapGuides == true, and no rigid edge bounce-back
        val movable = SceneLayer(
            id = "free_overlay",
            name = "Overlay",
            type = LayerSourceType.IMAGE,
            x = 0.20f,
            y = 0.20f,
            width = 0.40f,
            height = 0.30f,
            zIndex = 2,
            locked = false
        )
        var ws = StudioWorkspaceState(
            scenes = mapOf(SceneSlot.GAMEPLAY_LIVE to scene.copy(layers = listOf(bottomUnlocked, topLocked, movable))),
            activeSceneSlot = SceneSlot.GAMEPLAY_LIVE,
            showSnapGuides = true
        )
        // Near center (0.305f -> center at 0.505f): must stay exact 0.305f without snapping to 0.300f!
        ws = StudioWorkspaceReducer.moveLayerTo(ws, "free_overlay", 0.305f, 0.355f)
        val moved = ws.activeScene.layers.first { it.id == "free_overlay" }
        assertEquals(0.305f, moved.x, 0.0001f)
        assertEquals(0.355f, moved.y, 0.0001f)

        // Partially past right/left edges: moves smoothly without bouncing back to 0..1-w
        ws = StudioWorkspaceReducer.moveLayerTo(ws, "free_overlay", -0.15f, 0.85f)
        val edgeMoved = ws.activeScene.layers.first { it.id == "free_overlay" }
        assertEquals(-0.15f, edgeMoved.x, 0.0001f)
        assertEquals(0.85f, edgeMoved.y, 0.0001f)
    }

    // --- 15. Clean Edge-Free Chroma Key Shader & Processor ---

    @Test
    fun chromaKeyShaderAndProcessor_outputExactZeroBackgroundAlphaAndCleanDespill() {
        val shader = GlChromaShaderSpec.FRAGMENT_SHADER_2D
        assertTrue(shader.contains("rgbToCbCr"))
        assertTrue(shader.contains("normRgb"))
        assertTrue(shader.contains("smoothstep"))
        assertTrue(shader.contains("discard"))
        assertTrue(shader.contains("edgeSpill"))

        // 4x2 bitmap: left half pure green screen (#00FF00), right half opaque crimson foreground (#DC2626)
        val src = Bitmap.createBitmap(4, 2, Bitmap.Config.ARGB_8888)
        for (y in 0 until 2) {
            src.setPixel(0, y, Color.rgb(0, 255, 0))
            src.setPixel(1, y, Color.rgb(0, 255, 0))
            src.setPixel(2, y, Color.rgb(220, 38, 38))
            src.setPixel(3, y, Color.rgb(220, 38, 38))
        }
        val keyed = ChromaKeyProcessor.applyChromaKey(
            source = src,
            rawSettings = LayerChromaKeySettings(
                enabled = true,
                preset = ChromaKeyPreset.GREEN_SCREEN,
                keyColorHex = 0xFF00FF00L,
                similarity = 0.38f,
                smoothness = 0.08f,
                spillReduction = 0.45f,
                edgeCleanup = 0.15f
            )
        )
        // Green background pixels MUST have exact 0 alpha (zero haze/opacity)
        assertEquals(0, Color.alpha(keyed.getPixel(0, 0)))
        assertEquals(0, Color.alpha(keyed.getPixel(1, 1)))
        // Foreground crimson pixel MUST remain fully opaque
        assertEquals(255, Color.alpha(keyed.getPixel(3, 0)))
        src.recycle()
        keyed.recycle()
    }

    // --- 16. Free Custom Bitrate Control up to 20 Mbps (No Lock / No Auto-Reset) ---

    @Test
    fun customBitrateUpTo20Mbps_parsesEncodesExactAndSurvivesResolutionSwitch() {
        // Exact user bitrate bps from 1.0 Mbps to 20.0 Mbps (never capped at 2.5 Mbps or 12 Mbps)
        assertEquals(1_000_000, ZroStreamingEngine.resolveUserVideoBitrateBps(1000))
        assertEquals(8_500_000, ZroStreamingEngine.resolveUserVideoBitrateBps(8500))
        assertEquals(16_500_000, ZroStreamingEngine.resolveUserVideoBitrateBps(16500))
        assertEquals(20_000_000, ZroStreamingEngine.resolveUserVideoBitrateBps(20000))
        assertEquals(20_000_000, ZroStreamingEngine.resolveUserVideoBitrateBps(25000))

        // Custom bitrate input parses both Mbps ("8.5", "20") and kbps ("14500")
        assertEquals(8500, ZroStreamingEngine.parseCustomBitrateInputKbps("8.5"))
        assertEquals(20000, ZroStreamingEngine.parseCustomBitrateInputKbps("20"))
        assertEquals(14500, ZroStreamingEngine.parseCustomBitrateInputKbps("14500"))
        assertEquals(1000, ZroStreamingEngine.parseCustomBitrateInputKbps("0.5"))
        assertNull(ZroStreamingEngine.parseCustomBitrateInputKbps("abc"))

        // Switching resolution across 720p -> 1080p -> 1440p -> 4K NEVER resets user's chosen bitrate
        var cfg = com.example.data.model.StreamSettings(
            resolution = VideoResolution.P1080,
            fps = 60,
            bitrateKbps = 16500
        ).withSyncedActiveModePreset()
        for (res in listOf(VideoResolution.P720, VideoResolution.P1440, VideoResolution.P2160, VideoResolution.P1080)) {
            cfg = cfg.copy(resolution = res).withSyncedActiveModePreset()
            assertEquals("Bitrate must never auto-reset on $res", 16500, cfg.bitrateKbps)
        }
    }

    // --- 17. Facecam Layer Drag / Move & Non-Intercepting Preview Surface ---

    @Test
    fun facecamLayer_movesFreelyAndPreviewContainerNeverInterceptsTouch() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val container = com.example.ui.components.NonTouchInterceptingPreviewContainer(context)
        val innerChild = android.view.View(context).apply {
            isClickable = true
            isFocusable = true
        }
        container.addView(innerChild)

        // Container and added camera child surface must NEVER intercept or consume touch events
        val down = android.view.MotionEvent.obtain(0L, 0L, android.view.MotionEvent.ACTION_DOWN, 40f, 40f, 0)
        val move = android.view.MotionEvent.obtain(0L, 16L, android.view.MotionEvent.ACTION_MOVE, 95f, 80f, 0)
        assertFalse(container.dispatchTouchEvent(down))
        assertFalse(container.onInterceptTouchEvent(down))
        assertFalse(container.onTouchEvent(move))
        assertFalse(innerChild.isClickable)
        assertFalse(innerChild.isFocusable)
        down.recycle()
        move.recycle()

        // Facecam layer (LayerSourceType.WEBCAM) drags smoothly anywhere on canvas just like Image/Browser
        val facecam = SceneLayer(
            id = "facecam_1",
            name = "Facecam",
            type = LayerSourceType.WEBCAM,
            x = 0.70f,
            y = 0.65f,
            width = 0.24f,
            height = 0.28f,
            zIndex = 3,
            locked = false
        )
        val scene = StudioScene(slot = SceneSlot.GAMEPLAY_LIVE, name = "Live", layers = listOf(facecam))
        val ws = StudioWorkspaceState(
            scenes = mapOf(SceneSlot.GAMEPLAY_LIVE to scene),
            activeSceneSlot = SceneSlot.GAMEPLAY_LIVE
        )
        val movedWs = StudioWorkspaceReducer.moveLayerTo(ws, "facecam_1", 0.12f, 0.18f)
        val movedCam = movedWs.activeScene.layers.first { it.id == "facecam_1" }
        assertEquals(0.12f, movedCam.x, 0.0001f)
        assertEquals(0.18f, movedCam.y, 0.0001f)
    }

    // --- 18. Smart Floating Icon Opacity (Collapsed User Opacity vs Expanded 100%) ---

    @Test
    fun floatingOverlayOpacity_usesSavedOpacityWhenCollapsedAndFullSolidWhenExpanded() {
        // Collapsed floating Z icon respects user's saved opacity (e.g. 48% or 30%)
        assertEquals(
            0.48f,
            FloatingOverlayService.resolveOverlayContainerAlpha(
                isExpanded = false,
                isEdgeHidden = false,
                userSavedOpacity = 0.48f
            ),
            0.0001f
        )
        assertEquals(
            0.30f,
            FloatingOverlayService.resolveOverlayContainerAlpha(
                isExpanded = false,
                isEdgeHidden = false,
                userSavedOpacity = 0.30f
            ),
            0.0001f
        )
        // Expanded floating panel (Preview, Live Chat, Controls) ALWAYS switches to 100% solid
        assertEquals(
            1.0f,
            FloatingOverlayService.resolveOverlayContainerAlpha(
                isExpanded = true,
                isEdgeHidden = false,
                userSavedOpacity = 0.48f
            ),
            0.0001f
        )
        // Edge-hidden icon uses clean 0.72f peek alpha
        assertEquals(
            0.72f,
            FloatingOverlayService.resolveOverlayContainerAlpha(
                isExpanded = false,
                isEdgeHidden = true,
                userSavedOpacity = 0.48f
            ),
            0.0001f
        )
    }

    // --- 19. 120Hz Native Refresh Rate Selection ---

    @Test
    fun displayRefreshRateSync_selectsHighest120HzAtNativeResolution() {
        val modes = listOf(
            com.example.streaming.DisplayRefreshRateSync.DisplayModeCandidate(1, 1080, 2400, 60f),
            com.example.streaming.DisplayRefreshRateSync.DisplayModeCandidate(2, 1080, 2400, 90f),
            com.example.streaming.DisplayRefreshRateSync.DisplayModeCandidate(3, 1080, 2400, 120f),
            com.example.streaming.DisplayRefreshRateSync.DisplayModeCandidate(4, 720, 1600, 144f)
        )
        val selected = com.example.streaming.DisplayRefreshRateSync.selectHighestRefreshRateMode(
            modes = modes,
            currentWidth = 1080,
            currentHeight = 2400
        )
        assertEquals(3, selected?.modeId)
        assertEquals(120f, selected?.refreshRateHz ?: 0f, 0.01f)
    }

    // --- 20. Remote Control Broadcast Deck MUSIC_TOGGLE & Team Mute/Unmute Sync ---

    @Test
    fun remoteBroadcastDeck_replacesTopMiddlePauseWithMusicToggleAndMigratesLegacyOrder() {
        val defaultOrder = RemoteControlTileId.DEFAULT_ORDER
        assertEquals(RemoteControlTileId.START_LIVE, defaultOrder[0])
        assertEquals(RemoteControlTileId.MUSIC_TOGGLE, defaultOrder[1])
        assertEquals(RemoteControlTileId.STOP_LIVE, defaultOrder[2])
        assertFalse(defaultOrder.contains(RemoteControlTileId.PAUSE_RESUME))

        // Legacy saved layouts containing "PAUSE_RESUME" seamlessly migrate to MUSIC_TOGGLE
        assertEquals(RemoteControlTileId.MUSIC_TOGGLE, RemoteControlTileId.fromName("PAUSE_RESUME"))
        assertEquals(RemoteControlTileId.MUSIC_TOGGLE, RemoteControlTileId.fromName("MUSIC_TOGGLE"))
    }

    // --- 21. Per-Screen Exclusive Infinite-Loop Background Music & 48kHz Stereo RTMP Mix ---

    @Test
    fun perScreenBackgroundMusic_persistsAll4ScreensAndPlaysOnlyActiveScene() {
        var ws = StudioWorkspaceState()
        ws = StudioWorkspaceReducer.setSceneBackgroundMusic(ws, SceneSlot.GAMEPLAY_LIVE, "content://audio/s1.mp3", "BGMI Lobby.mp3")
        ws = StudioWorkspaceReducer.setSceneBackgroundMusic(ws, SceneSlot.SHORTS_VERTICAL, "content://audio/s2.m4a", "Intro Beat.m4a")
        ws = StudioWorkspaceReducer.setSceneBackgroundMusic(ws, SceneSlot.BRB_BREAK, "content://audio/s3.wav", "Chill BRB.wav")
        ws = StudioWorkspaceReducer.setSceneBackgroundMusic(ws, SceneSlot.ENDING_THANKS, "content://audio/s4.ogg", "Outro Theme.ogg")

        // Round-trip persistence preserves all 4 screen tracks
        val json = StudioPersistence.serializeWorkspace(ws)
        val restored = StudioPersistence.deserializeWorkspace(json)
        assertEquals("content://audio/s1.mp3", restored.scenes[SceneSlot.GAMEPLAY_LIVE]?.backgroundMusicUri)
        assertEquals("BGMI Lobby.mp3", restored.scenes[SceneSlot.GAMEPLAY_LIVE]?.backgroundMusicName)
        assertEquals("content://audio/s2.m4a", restored.scenes[SceneSlot.SHORTS_VERTICAL]?.backgroundMusicUri)
        assertEquals("content://audio/s3.wav", restored.scenes[SceneSlot.BRB_BREAK]?.backgroundMusicUri)
        assertEquals("content://audio/s4.ogg", restored.scenes[SceneSlot.ENDING_THANKS]?.backgroundMusicUri)

        // When Music OFF -> nothing plays on any screen
        assertNull(BackgroundMusicEngine.resolveExclusiveActiveTrack(restored, musicEnabled = false))

        // When Music ON -> ONLY active screen's track plays; switching screens switches exclusively
        val s1Track = BackgroundMusicEngine.resolveExclusiveActiveTrack(
            restored.copy(activeSceneSlot = SceneSlot.GAMEPLAY_LIVE),
            musicEnabled = true
        )
        assertEquals(Triple(SceneSlot.GAMEPLAY_LIVE, "content://audio/s1.mp3", "BGMI Lobby.mp3"), s1Track)

        val s3Track = BackgroundMusicEngine.resolveExclusiveActiveTrack(
            restored.copy(activeSceneSlot = SceneSlot.BRB_BREAK),
            musicEnabled = true
        )
        assertEquals(Triple(SceneSlot.BRB_BREAK, "content://audio/s3.wav", "Chill BRB.wav"), s3Track)

        // Clearing Screen 3's track immediately yields null when Screen 3 is active
        val clearedS3 = StudioWorkspaceReducer.setSceneBackgroundMusic(
            restored.copy(activeSceneSlot = SceneSlot.BRB_BREAK),
            SceneSlot.BRB_BREAK,
            null,
            null
        )
        assertNull(BackgroundMusicEngine.resolveExclusiveActiveTrack(clearedS3, musicEnabled = true))

        // Resampling mono 24 kHz PCM produces exact 48 kHz Stereo interleaved PCM (2x frames, 2 channels)
        val mono24k = ShortArray(240) { i -> (i * 50).toShort() }
        val stereo48k = BackgroundMusicEngine.resampleTo48kStereo(
            srcPcm = mono24k,
            srcShortCount = mono24k.size,
            srcSampleRate = 24_000,
            srcChannels = 1
        )
        assertEquals(480 * 2, stereo48k.size)

        // RTMP broadcast mixer cleanly mixes musicNormalized scaled by musicVolume (0% vs 100%) and musicEnabled flag
        val disabledMusic = ZroAudioEngine.mixLiveBroadcastSample(
            micNormalized = 0f,
            gameNormalized = 0f,
            teamNormalized = 0f,
            settings = AudioSettings(musicEnabled = false, musicVolume = 1.0f, masterVolume = 1.0f),
            musicNormalized = 0.5f
        )
        val mutedMusic = ZroAudioEngine.mixLiveBroadcastSample(
            micNormalized = 0f,
            gameNormalized = 0f,
            teamNormalized = 0f,
            settings = AudioSettings(musicEnabled = true, musicVolume = 0.0f, masterVolume = 1.0f),
            musicNormalized = 0.5f
        )
        val fullMusic = ZroAudioEngine.mixLiveBroadcastSample(
            micNormalized = 0f,
            gameNormalized = 0f,
            teamNormalized = 0f,
            settings = AudioSettings(musicEnabled = true, musicVolume = 1.0f, masterVolume = 1.0f),
            musicNormalized = 0.5f
        )
        assertEquals(0, disabledMusic.toInt())
        assertEquals(0, mutedMusic.toInt())
        assertTrue("Active music must mix directly into 48kHz RTMP PCM bus", fullMusic > 10_000)
    }

    // --- 22. Permanent Non-Deletable Screen Capture Layer on ALL 4 Scenes (Scenes 1, 2, 3 & 4) ---

    @Test
    fun allFourScenes_containPermanentNonDeletableScreenCaptureBaseLayerAtZIndexZero() {
        val ws = StudioWorkspaceState()
        for (slot in SceneSlot.entries) {
            val scene = ws.scenes[slot]
            assertNotNull("Scene $slot must exist", scene)
            val baseLayer = scene!!.layers.firstOrNull { it.type == LayerSourceType.GAMEPLAY_SCREEN }
            assertNotNull("Scene $slot must include a Screen Capture base layer", baseLayer)
            assertEquals("Scene $slot Screen Capture must sit at zIndex = 0", 0, baseLayer!!.zIndex)
            assertTrue("Scene $slot Screen Capture must be protected", baseLayer.isProtectedScreenCapture)

            // Attempting to delete Screen Capture on ANY of the 4 scenes MUST be ignored
            val activeWs = ws.copy(activeSceneSlot = slot)
            val afterDelete = StudioWorkspaceReducer.deleteLayer(activeWs, baseLayer.id)
            assertTrue(
                "Scene $slot Screen Capture layer must never be deleted",
                afterDelete.activeScene.layers.any { it.id == baseLayer.id }
            )

            // Auto-recreate safeguard restores missing Screen Capture at zIndex = 0 for every scene slot
            val strippedScene = scene.copy(layers = scene.layers.filterNot { it.type == LayerSourceType.GAMEPLAY_SCREEN })
            val restoredScene = StudioWorkspaceReducer.ensureProtectedScreenCaptureLayer(strippedScene)
            val restoredBase = restoredScene.layers.firstOrNull { it.type == LayerSourceType.GAMEPLAY_SCREEN }
            assertNotNull("Safeguard must recreate Screen Capture for $slot", restoredBase)
            assertEquals(0, restoredBase!!.zIndex)
            assertTrue(restoredBase.visible)
        }
    }

    // --- 23. Low-End Anti-Heating Thermal FPS Throttling & Zero-Copy 30fps Preview Cap ---

    @Test
    fun thermalAdaptiveFpsScaling_andZeroCopyPreviewThrottle() {
        // Normal / Light thermal status keeps full requested FPS
        assertEquals(60, ZroStreamingEngine.computeThermalTargetFps(baseFps = 60, thermalStatus = 0))
        assertEquals(60, ZroStreamingEngine.computeThermalTargetFps(baseFps = 60, thermalStatus = 1))
        // Moderate thermal status gently caps 60fps -> 45fps while keeping 30fps intact
        assertEquals(45, ZroStreamingEngine.computeThermalTargetFps(baseFps = 60, thermalStatus = 2))
        assertEquals(30, ZroStreamingEngine.computeThermalTargetFps(baseFps = 30, thermalStatus = 2))
        // Severe thermal status smoothly caps to 30fps; Critical caps to 24fps
        assertEquals(30, ZroStreamingEngine.computeThermalTargetFps(baseFps = 60, thermalStatus = 3))
        assertEquals(24, ZroStreamingEngine.computeThermalTargetFps(baseFps = 60, thermalStatus = 4))

        // Shared zero-copy GL in-app preview strictly throttled to 30fps (~33ms)
        assertEquals(30, com.example.streaming.GlLiveStreamCompositor.IN_APP_PREVIEW_MAX_FPS)
        assertTrue(com.example.streaming.GlLiveStreamCompositor.IN_APP_PREVIEW_MIN_INTERVAL_MS >= 33L)
    }

    // --- 24. Gallery-Safe Lossless WebP Storage in filesDir/overlays/ & SHA-256 Deduplication ---

    @Test
    fun studioMediaStore_deduplicatesIdenticalAssetsAndSavesLosslessWebpInOverlays(): Unit = kotlinx.coroutines.runBlocking {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val overlaysDir = java.io.File(ctx.filesDir, com.example.studio.StudioMediaStore.OVERLAYS_DIR_NAME)
        overlaysDir.deleteRecursively()

        // Create a temporary source PNG file with alpha transparency and import it TWICE
        val srcFile = java.io.File(ctx.cacheDir, "dedupe_test_source.png")
        val smallBmp = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        smallBmp.eraseColor(Color.argb(180, 30, 120, 255))
        java.io.FileOutputStream(srcFile).use { fos ->
            smallBmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
        }
        smallBmp.recycle()

        val first = com.example.studio.StudioMediaStore.importMediaToAppStorage(
            context = ctx,
            sourceUri = android.net.Uri.fromFile(srcFile),
            isVideoHint = false
        ).getOrThrow()
        val second = com.example.studio.StudioMediaStore.importMediaToAppStorage(
            context = ctx,
            sourceUri = android.net.Uri.fromFile(srcFile),
            isVideoHint = false
        ).getOrThrow()

        // Same content MUST produce the exact same SHA-256 path in filesDir/overlays/ with ZERO duplicates
        assertEquals(first.persistentUri, second.persistentUri)
        assertTrue(
            "Expected /overlays/overlay_ path, got: ${first.persistentUri}",
            first.persistentUri.contains("/overlays/overlay_")
        )
        assertTrue(
            "Imported static image overlay should be saved as lossless WebP (.webp) when supported",
            first.persistentUri.endsWith(".webp") || first.persistentUri.endsWith(".png")
        )
        val storedFiles = overlaysDir.listFiles()?.filter { it.isFile && !it.name.startsWith("tmp_") }.orEmpty()
        assertEquals("Identical image added twice must store only ONE copy", 1, storedFiles.size)

        // Deleting original source file (simulating Gallery delete) must NOT break app-private overlay
        srcFile.delete()
        val storedOverlayPath = android.net.Uri.parse(first.persistentUri).path!!
        assertTrue("Overlay must survive after Gallery source is deleted", java.io.File(storedOverlayPath).exists())

        // Instant delete cleanup removes file immediately from filesDir/overlays/
        assertTrue(com.example.studio.StudioMediaStore.deleteIfAppManaged(ctx, first.persistentUri))
        assertFalse("Overlay must be deleted immediately on deleteIfAppManaged", java.io.File(storedOverlayPath).exists())

        // Audio import deduplication inside overlays/
        val srcAudio = java.io.File(ctx.cacheDir, "bg_track_sample.mp3")
        srcAudio.writeBytes(ByteArray(4096) { (it % 127).toByte() })
        val audio1 = com.example.studio.StudioMediaStore.importAudioToAppStorage(
            context = ctx,
            sourceUri = android.net.Uri.fromFile(srcAudio),
            preferredName = "BGMI Intro.mp3"
        ).getOrThrow()
        val audio2 = com.example.studio.StudioMediaStore.importAudioToAppStorage(
            context = ctx,
            sourceUri = android.net.Uri.fromFile(srcAudio),
            preferredName = "BGMI Intro.mp3"
        ).getOrThrow()
        assertEquals(audio1.persistentUri, audio2.persistentUri)
        assertTrue(audio1.persistentUri.contains("/overlays/audio_"))

        // Clean up temp test files
        srcAudio.delete()
        overlaysDir.deleteRecursively()
        Unit
    }

    // --- 25. AutoStorageCleaner: Deletes Orphans & Caps WebView Cache While Protecting Cookies & Active Scenes ---

    @Test
    fun autoStorageCleaner_deletesOrphansAndCapsWebViewCacheWhilePreservingCookiesAndScenes(): Unit = kotlinx.coroutines.runBlocking {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val overlaysDir = java.io.File(ctx.filesDir, com.example.studio.AutoStorageCleaner.OVERLAYS_DIR).apply { mkdirs() }
        val activeDir = java.io.File(ctx.filesDir, com.example.studio.AutoStorageCleaner.ACTIVE_ASSETS_DIR).apply { mkdirs() }
        val legacyDir = java.io.File(ctx.filesDir, com.example.studio.AutoStorageCleaner.LEGACY_MEDIA_DIR).apply { mkdirs() }

        val activeLayerFile = java.io.File(overlaysDir, "overlay_keep_layer.webp").apply { writeBytes(ByteArray(1024) { 1 }) }
        val activeMusicFile = java.io.File(overlaysDir, "audio_keep_music.mp3").apply { writeBytes(ByteArray(2048) { 2 }) }
        val orphanOverlayFile = java.io.File(overlaysDir, "overlay_orphan_deleted.webp").apply { writeBytes(ByteArray(4096) { 6 }) }
        val orphanActiveFile = java.io.File(activeDir, "asset_orphan_deleted.png").apply { writeBytes(ByteArray(4096) { 3 }) }
        val orphanLegacyFile = java.io.File(legacyDir, "media_old_unused.jpg").apply { writeBytes(ByteArray(4096) { 4 }) }
        val staleTempCacheFile = java.io.File(ctx.cacheDir, "stale_temp_upload.tmp").apply { writeBytes(ByteArray(2048) { 5 }) }

        // Simulate a WebView directory with Cookies (MUST PROTECT) + oversized HTTP cache (MUST PRUNE)
        val webViewCacheDir = java.io.File(ctx.cacheDir, "WebView_Test").apply { mkdirs() }
        val cookiesFile = java.io.File(webViewCacheDir, "Cookies").apply { writeText("SID=keep_me_logged_in") }
        val bigCache1 = java.io.File(webViewCacheDir, "f_000001").apply {
            writeBytes(ByteArray(8192) { 9 })
            setLastModified(1000L)
        }
        val bigCache2 = java.io.File(webViewCacheDir, "f_000002").apply {
            writeBytes(ByteArray(8192) { 8 })
            setLastModified(2000L)
        }

        val activeLayerUri = android.net.Uri.fromFile(activeLayerFile).toString()
        val activeMusicUri = android.net.Uri.fromFile(activeMusicFile).toString()

        val ws = StudioWorkspaceState(
            scenes = mapOf(
                SceneSlot.GAMEPLAY_LIVE to StudioScene(
                    slot = SceneSlot.GAMEPLAY_LIVE,
                    name = "Gameplay",
                    layers = listOf(
                        SceneLayer(
                            id = "overlay_keep",
                            name = "Banner",
                            type = LayerSourceType.IMAGE,
                            mediaUri = activeLayerUri
                        )
                    ),
                    backgroundMusicUri = activeMusicUri,
                    backgroundMusicName = "Keep Song.mp3"
                )
            )
        )
        val referenced = com.example.studio.AutoStorageCleaner.collectReferencedUris(listOf(ws))
        assertTrue(activeLayerUri in referenced)
        assertTrue(activeMusicUri in referenced)

        val report = com.example.studio.AutoStorageCleaner.runCleanup(
            context = ctx,
            referencedUris = referenced,
            pruneWebViewCache = true,
            maxWebViewCacheBytes = 4096L
        )

        // Referenced layer & music files MUST survive
        assertTrue("Active layer image must remain untouched", activeLayerFile.exists())
        assertTrue("Active scene music must remain untouched", activeMusicFile.exists())
        // Orphaned files in overlays, active_assets, legacy studio_media, and stale temp cache MUST be deleted
        assertFalse("Orphaned file in overlays must be deleted", orphanOverlayFile.exists())
        assertFalse("Orphaned file in active_assets must be deleted", orphanActiveFile.exists())
        assertFalse("Orphaned file in legacy studio_media must be deleted", orphanLegacyFile.exists())
        assertFalse("Stale temp file in cacheDir must be deleted", staleTempCacheFile.exists())
        assertTrue("Cleanup report must reflect deleted assets", report.deletedAssetFiles >= 3)
        // WebView Cookies MUST stay 100% intact while oversized cache files get pruned
        assertTrue("Login Cookies must NEVER be deleted by AutoStorageCleaner", cookiesFile.exists())
        assertFalse("Oldest WebView cache blob exceeding budget must be pruned", bigCache1.exists())

        // Clean up test fixtures
        overlaysDir.deleteRecursively()
        activeDir.deleteRecursively()
        legacyDir.deleteRecursively()
        webViewCacheDir.deleteRecursively()
        bigCache2.delete()
        Unit
    }

    // --- 26. Native 120Hz Refresh Rate Lock & Zero-Lag Scroll Preview Pause ---

    @Test
    fun displayRefreshRateAndScrollPauseFlag_lock120HzAndToggleCleanly() {
        val modes = listOf(
            com.example.streaming.DisplayRefreshRateSync.DisplayModeCandidate(1, 1080, 2400, 60f),
            com.example.streaming.DisplayRefreshRateSync.DisplayModeCandidate(2, 1080, 2400, 90f),
            com.example.streaming.DisplayRefreshRateSync.DisplayModeCandidate(3, 1080, 2400, 120f)
        )
        val best = com.example.streaming.DisplayRefreshRateSync.selectHighestRefreshRateMode(modes, 1080, 2400)
        assertNotNull(best)
        assertEquals(3, best!!.modeId)
        assertEquals(120f, best.refreshRateHz, 0.01f)

        // Scroll pause flag starts false, flips to true during fling, and resets to false
        com.example.streaming.ZroStreamCoordinator.setUiScrollInProgress(false)
        assertFalse(com.example.streaming.ZroStreamCoordinator.uiScrollInProgress.get())
        com.example.streaming.ZroStreamCoordinator.setUiScrollInProgress(true)
        assertTrue(com.example.streaming.ZroStreamCoordinator.uiScrollInProgress.get())
        com.example.streaming.ZroStreamCoordinator.setUiScrollInProgress(false)
        assertFalse(com.example.streaming.ZroStreamCoordinator.uiScrollInProgress.get())
    }

    // --- 27. Zero-Copy Persistable Video Overlay Import (No Compression / No File Duplication) ---

    @Test
    fun studioMediaStore_neverCopiesOrCompressesVideoOverlays_andPersistsUriDirectly(): Unit = kotlinx.coroutines.runBlocking {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val overlaysDir = File(ctx.filesDir, StudioMediaStore.OVERLAYS_DIR_NAME)
        overlaysDir.deleteRecursively()

        val fakeGalleryVideo = File(ctx.cacheDir, "sample_4k_gameplay_intro.mp4").apply {
            writeBytes(ByteArray(4096) { (it % 97).toByte() })
        }
        val sourceUri = android.net.Uri.fromFile(fakeGalleryVideo)

        val res = StudioMediaStore.importMediaToAppStorage(
            context = ctx,
            sourceUri = sourceUri,
            isVideoHint = true
        ).getOrThrow()

        assertTrue("Expected isVideo = true", res.isVideo)
        assertEquals(
            "Video overlay must store original URI directly without copying or transcoding",
            sourceUri.toString(),
            res.persistentUri
        )
        val copiedFiles = overlaysDir.listFiles()?.filter { it.isFile }.orEmpty()
        assertTrue(
            "Zero files should be copied or transcoded into filesDir/overlays/ for video overlays",
            copiedFiles.isEmpty()
        )
        fakeGalleryVideo.delete()
        overlaysDir.deleteRecursively()
        Unit
    }

    // --- 28. Ultra-Sharp Zero-Downscale H.264 Encoder & Highp Crisp GL OES Shader ---

    @Test
    fun glCompositorAndStreamingEngine_preserveSharpNativeQualityAndUnlockedBitrate() {
        // OES gameplay shader uses precision highp float & texel detail preservation
        val shader = com.example.streaming.GlLiveStreamCompositor.OES_FRAGMENT_SHADER
        assertTrue("OES shader must use precision highp float", shader.contains("precision highp float;"))
        assertTrue("OES shader must use uTexelSize for crisp detail sampling", shader.contains("uTexelSize"))

        // Zero-downscale native resolutions (720p, 1080p, 2K, 4K) preserved verbatim
        assertEquals(1280 to 720, ZroStreamingEngine.resolveSharpNativeDimensions(1280, 720))
        assertEquals(1920 to 1080, ZroStreamingEngine.resolveSharpNativeDimensions(1920, 1080))
        assertEquals(2560 to 1440, ZroStreamingEngine.resolveSharpNativeDimensions(2560, 1440))
        assertEquals(3840 to 2160, ZroStreamingEngine.resolveSharpNativeDimensions(3840, 2160))

        // Exact user bitrate (1.0 - 20.0 Mbps) honored without 2.5 Mbps cap
        assertEquals(1_000_000, ZroStreamingEngine.resolveUserVideoBitrateBps(1000))
        assertEquals(12_500_000, ZroStreamingEngine.resolveUserVideoBitrateBps(12500))
        assertEquals(20_000_000, ZroStreamingEngine.resolveUserVideoBitrateBps(20000))
        assertEquals(1, ZroStreamingEngine.DEFAULT_KEYFRAME_INTERVAL_SEC)
    }

    // --- 29. Floating Chat Font Size Preference & Preview Frame Sequence Watchdog ---

    @Test
    fun overlayChatFontSize_andPreviewSequenceTrackCleanly(): Unit = kotlinx.coroutines.runBlocking {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val store = com.example.data.SettingsStore(ctx)
        val initialOverlay = com.example.data.model.OverlaySettings(
            chatFontSize = com.example.data.model.OverlayChatFontSize.LARGE
        )
        store.saveOverlaySettings(initialOverlay)
        val loaded = store.settingsFlow.first()
        assertEquals(com.example.data.model.OverlayChatFontSize.LARGE, loaded.overlay.chatFontSize)
        assertEquals(19, loaded.overlay.chatFontSize.spValue)

        // Frame sequence increments monotonically on every captured preview frame
        val seqBefore = com.example.streaming.ZroStreamCoordinator.localCapturedFrameSeq.value
        val bmp = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888)
        com.example.streaming.ZroStreamCoordinator.updateLocalCapturedFrame(bmp)
        val seqAfter = com.example.streaming.ZroStreamCoordinator.localCapturedFrameSeq.value
        assertTrue("Captured frame sequence must increment monotonically", seqAfter > seqBefore)
        com.example.streaming.ZroStreamCoordinator.updateLocalCapturedFrame(null)
        Unit
    }

    // --- 30. Orphaned Leftover Video Blob Cleanup Without Touching Referenced Assets ---

    @Test
    fun autoStorageCleaner_sweepsLeftoverVideoCopiesAndPreservesReferencedAssets() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val overlaysDir = File(ctx.filesDir, com.example.studio.AutoStorageCleaner.OVERLAYS_DIR).apply { mkdirs() }
        val leftoverTranscode = File(overlaysDir, "tmp_1080p_deadbeef.mp4").apply { writeText("leftover_video") }
        val orphanVideo = File(overlaysDir, "old_copy.mp4").apply { writeText("orphan_video") }
        val activeOverlay = File(overlaysDir, "overlay_keep.webp").apply { writeText("active_webp") }

        val referenced = setOf(android.net.Uri.fromFile(activeOverlay).toString())
        val (deleted, _) = com.example.studio.AutoStorageCleaner.cleanupAssetDirectories(ctx, referenced)

        assertTrue("Expected leftover video blobs deleted (deleted=$deleted)", deleted >= 2)
        assertFalse("Leftover transcoded video must be deleted", leftoverTranscode.exists())
        assertFalse("Unreferenced copied video must be deleted", orphanVideo.exists())
        assertTrue("Referenced overlay WebP must remain intact", activeOverlay.exists())

        overlaysDir.deleteRecursively()
    }

    // --- 31. YouTube liveBroadcasts.transition(complete) URL, Error Parsing & Active Broadcast Persistence ---

    @Test
    fun youTubeLiveTransitionApi_buildsExactCompleteUrlAndPersistsBroadcastIdUntilCompleted(): Unit = kotlinx.coroutines.runBlocking {
        val url = com.example.youtube.YouTubeLiveApiClient.buildTransitionBroadcastUrl(
            broadcastId = "yt_bc_12345",
            broadcastStatus = "complete"
        )
        assertTrue(url.contains("/youtube/v3/liveBroadcasts/transition?"))
        assertTrue(url.contains("broadcastStatus=complete"))
        assertTrue(url.contains("id=yt_bc_12345"))
        assertTrue(url.contains("part=status"))

        assertEquals(
            "complete",
            com.example.youtube.YouTubeLiveApiClient.parseTransitionLifeCycleStatus(
                """{"id":"yt_bc_12345","status":{"lifeCycleStatus":"complete"}}"""
            )
        )
        assertTrue(
            com.example.youtube.YouTubeLiveApiClient.isAlreadyCompleteError(
                statusCode = 403,
                errorReason = "redundantTransition",
                errorMessage = "Redundant transition"
            )
        )

        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val store = com.example.data.SettingsStore(ctx)
        store.saveActiveYouTubeBroadcast("yt_bc_12345", "UC_channel_1")
        assertEquals("yt_bc_12345" to "UC_channel_1", store.getActiveYouTubeBroadcast())
        store.clearActiveYouTubeBroadcast()
        assertEquals("" to "", store.getActiveYouTubeBroadcast())
    }

    // --- 32. Shared Stop Handler Transitions YouTube, Retries Once on Blip, and Skips Manual RTMP ---

    @Test
    fun sharedStopHandler_transitionsYouTubeRetriesOnceAndPreservesIdOnDoubleFailure(): Unit = kotlinx.coroutines.runBlocking {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val store = com.example.data.SettingsStore(ctx)

        // Case A: Momentary network blip on attempt 1 -> retries once automatically -> succeeds & clears broadcastId
        com.example.streaming.ZroStreamCoordinator.setActiveYouTubeBroadcast("bc_blip_99", "chan_99")
        store.saveActiveYouTubeBroadcast("bc_blip_99", "chan_99")
        var attempts = 0
        var errorFeedbackCount = 0
        val recovered = com.example.streaming.ZroStreamCoordinator.completeActiveYouTubeBroadcastInternal(
            context = ctx,
            retryDelayMs = 0L,
            transitionRunner = { _, bid ->
                attempts++
                assertEquals("bc_blip_99", bid)
                if (attempts == 1) Result.failure(java.io.IOException("Temporary timeout"))
                else Result.success("complete")
            },
            tokenProvider = { _, _ -> "ya29.valid_token_sample" },
            onErrorUiFeedback = { errorFeedbackCount++ }
        )
        assertTrue("Expected retry attempt 2 to succeed", recovered)
        assertEquals("Expected exact 2 attempts (initial + 1 automatic retry)", 2, attempts)
        assertEquals("No error toast should appear after retry succeeds", 0, errorFeedbackCount)
        assertFalse(com.example.streaming.ZroStreamCoordinator.hasPendingActiveYouTubeBroadcast())
        assertEquals("" to "", store.getActiveYouTubeBroadcast())

        // Case B: Double failure keeps broadcastId saved and notifies user once
        com.example.streaming.ZroStreamCoordinator.setActiveYouTubeBroadcast("bc_fail_77", "chan_77")
        store.saveActiveYouTubeBroadcast("bc_fail_77", "chan_77")
        var failAttempts = 0
        var lastErrorMsg = ""
        val failedBoth = com.example.streaming.ZroStreamCoordinator.completeActiveYouTubeBroadcastInternal(
            context = ctx,
            retryDelayMs = 0L,
            transitionRunner = { _, _ ->
                failAttempts++
                Result.failure(java.io.IOException("Offline"))
            },
            tokenProvider = { _, _ -> "ya29.valid_token_sample" },
            onErrorUiFeedback = { lastErrorMsg = it }
        )
        assertFalse("Expected false when both attempts fail", failedBoth)
        assertEquals(2, failAttempts)
        assertTrue("Failure feedback should be surfaced", lastErrorMsg.contains("failed to end broadcast", ignoreCase = true))
        assertEquals("yt broadcastId must stay saved if complete fails", "bc_fail_77", com.example.streaming.ZroStreamCoordinator.activeYouTubeBroadcastId)
        assertEquals("bc_fail_77" to "chan_77", store.getActiveYouTubeBroadcast())

        // Clean up state for Case C: Manual RTMP-only mode skips YouTube transition API completely
        com.example.streaming.ZroStreamCoordinator.clearActiveYouTubeBroadcastState()
        store.clearActiveYouTubeBroadcast()
        var rtmpModeCalls = 0
        val manualOk = com.example.streaming.ZroStreamCoordinator.completeActiveYouTubeBroadcastInternal(
            context = ctx,
            retryDelayMs = 0L,
            transitionRunner = { _, _ ->
                rtmpModeCalls++
                Result.success("complete")
            },
            tokenProvider = { _, _ -> "ya29.valid_token_sample" }
        )
        assertTrue(manualOk)
        assertEquals("Manual RTMP-only mode must never call YouTube transition API", 0, rtmpModeCalls)
    }

    @Test
    fun oesFragmentShader_forcesOpaqueAlphaForVirtualDisplayRgbxBuffers() {
        val shader = com.example.streaming.GlLiveStreamCompositor.OES_FRAGMENT_SHADER
        assertTrue("OES shader must clamp uAlpha directly instead of multiplying by center.a", shader.contains("float outAlpha = clamp(uAlpha, 0.0, 1.0);"))
        assertFalse("OES shader must never multiply gameplay alpha by center.a", shader.contains("center.a * uAlpha"))
    }

    @Test
    fun teamMuteSeparation_gatesOnlyTeamAndExternalVoiceWithoutTouchingGameOrMic() {
        val mutedTeam = AudioSettings(
            micEnabled = true,
            gameAudioEnabled = true,
            teamVoiceEnabled = false,
            teamVoiceToLive = true,
            teamVolume = 1.0f,
            masterVolume = 1.0f
        )
        assertEquals(0f, ZroAudioEngine.computeTeamVoiceGain(mutedTeam), 0.0001f)

        val mutedTeamToLive = mutedTeam.copy(teamVoiceEnabled = true, teamVoiceToLive = false)
        assertEquals(0f, ZroAudioEngine.computeTeamVoiceGain(mutedTeamToLive), 0.0001f)

        val unmutedTeam = mutedTeam.copy(teamVoiceEnabled = true, teamVoiceToLive = true, teamVolume = 0.85f)
        assertEquals(0.85f, ZroAudioEngine.computeTeamVoiceGain(unmutedTeam), 0.0001f)

        val gameAndMicOnly = ZroAudioEngine.mixLiveBroadcastSample(
            micNormalized = 0.25f,
            gameNormalized = 0.30f,
            teamNormalized = 0.40f,
            settings = mutedTeam
        )
        val gameAndMicBaseline = ZroAudioEngine.mixLiveBroadcastSample(
            micNormalized = 0.25f,
            gameNormalized = 0.30f,
            teamNormalized = 0.0f,
            settings = mutedTeam
        )
        assertEquals("Team Mute must exclude team/voice-comm audio while preserving Game + Mic", gameAndMicBaseline, gameAndMicOnly)

        val withTeam = ZroAudioEngine.mixLiveBroadcastSample(
            micNormalized = 0.0f,
            gameNormalized = 0.0f,
            teamNormalized = 0.40f,
            settings = unmutedTeam
        )
        assertTrue("Unmuted team audio must be present on the live mix", withTeam > 0)
    }

    @Test
    fun subscriberGoalRemoved_andChatTextLayersDefaultToTransparent() {
        val landscape = StudioWorkspaceState.defaultSceneFor(SceneSlot.GAMEPLAY_LIVE, verticalDefault = false)
        assertFalse(landscape.layers.any { it.type == LayerSourceType.SUBSCRIBER_COUNTER })

        val chat = landscape.layers.first { it.type == LayerSourceType.CHAT_OVERLAY }
        assertTrue(chat.transparentBackground)
        assertEquals(0x00000000L, chat.backgroundColorHex)

        val branding = landscape.layers.first { it.id == "s1_branding" }
        assertTrue(branding.transparentBackground)
        assertEquals(0x00000000L, branding.backgroundColorHex)

        val vertical = StudioWorkspaceState.defaultSceneFor(SceneSlot.GAMEPLAY_LIVE, verticalDefault = true)
        assertFalse(vertical.layers.any { it.type == LayerSourceType.SUBSCRIBER_COUNTER })
        assertTrue(vertical.layers.first { it.type == LayerSourceType.CHAT_OVERLAY }.transparentBackground)

        // Legacy persisted JSON containing SUBSCRIBER_COUNTER and dark CHAT_OVERLAY is cleaned on load
        val legacyJson = JSONObject().apply {
            put("slot", SceneSlot.GAMEPLAY_LIVE.name)
            put("name", "Gameplay")
            put("isVertical", false)
            put("layers", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "s1_sub")
                    put("name", "Subscriber Goal")
                    put("type", LayerSourceType.SUBSCRIBER_COUNTER.name)
                    put("zIndex", 4)
                })
                put(JSONObject().apply {
                    put("id", "s1_chat")
                    put("name", "Live Widget")
                    put("type", LayerSourceType.CHAT_OVERLAY.name)
                    put("backgroundColorHex", 0xAA0C0E12L)
                    put("transparentBackground", false)
                    put("zIndex", 2)
                })
            })
        }
        val loaded = StudioPersistence.deserializeScene(legacyJson)
        assertFalse(loaded.layers.any { it.type == LayerSourceType.SUBSCRIBER_COUNTER })
        val loadedChat = loaded.layers.first { it.type == LayerSourceType.CHAT_OVERLAY }
        assertTrue(loadedChat.transparentBackground)
        assertEquals(0x00000000L, loadedChat.backgroundColorHex)
    }

    @Test
    fun rebuiltCapturePipeline_singleVirtualDisplay_andQueueHeadroom_andPreviewLock() {
        assertTrue(
            "RTMP send queue headroom should be at least 60 frames",
            com.example.streaming.RtmpPublisher.MAX_SEND_QUEUE_FRAMES >= 60
        )

        val st = android.graphics.SurfaceTexture(1)
        val surf = android.view.Surface(st)
        try {
            com.example.streaming.ZroStreamCoordinator.setLiveStudioPreviewSurface(
                surface = surf,
                width = 1280,
                height = 720,
                includeOverlays = true
            )
            val target = com.example.streaming.ZroStreamCoordinator.liveStudioPreviewTarget.get()
            assertNotNull(target)
            assertEquals(true, target?.includeOverlays)
            assertEquals(1280, target?.width)
            assertEquals(720, target?.height)

            com.example.streaming.ZroStreamCoordinator.clearLiveStudioPreviewSurfaceIfMatches(surf, releaseAfterClear = false)
            assertNull(com.example.streaming.ZroStreamCoordinator.liveStudioPreviewTarget.get())
        } finally {
            surf.release()
            st.release()
        }

        // Source-level contract checks (runs from app module dir in Gradle unit tests)
        val candidates = listOf(File("src/main/java/com/example"), File("app/src/main/java/com/example"))
        val srcRoot = candidates.firstOrNull { it.exists() } ?: return

        val svcSrc = File(srcRoot, "streaming/StreamingForegroundService.kt").readText()
        assertFalse("Duplicate localCaptureVirtualDisplay must not exist", svcSrc.contains("localCaptureVirtualDisplay"))
        assertFalse("Duplicate mirrorVirtualDisplay must not exist", svcSrc.contains("mirrorVirtualDisplay"))
        assertTrue("Service must track projectionStopped state", svcSrc.contains("projectionStopped"))
        assertTrue("Service must keep GL preview/drain running when congested or offline", svcSrc.contains("submitNow = liveNow && !congested && compositor.hasEncoderSurface") && svcSrc.contains("submitToEncoder = submitNow"))

        val glSrc = File(srcRoot, "streaming/GlLiveStreamCompositor.kt").readText()
        assertTrue("Compositor must unify rendering via renderSceneContent", glSrc.contains("private fun renderSceneContent("))
        assertTrue("Compositor must expose oesFramesReceived counter", glSrc.contains("val oesFramesReceived: Long"))
        assertTrue("Compositor must support hot encoder attach for Test+Live unification", glSrc.contains("fun attachEncoderSurface(") && glSrc.contains("val hasEncoderSurface: Boolean"))

        val manifestCandidates = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml"))
        val manifestFile = manifestCandidates.firstOrNull { it.exists() }
        if (manifestFile != null) {
            val manifestSrc = manifestFile.readText()
            assertTrue("Manifest must declare CHANGE_NETWORK_STATE for P2P routing", manifestSrc.contains("android.permission.CHANGE_NETWORK_STATE"))
        }

        val dualEngineSrc = File(srcRoot, "dualphone/DualPhoneEngine.kt").readText()
        assertTrue("DualPhoneEngine must bind listener explicitly to 0.0.0.0", dualEngineSrc.contains("InetSocketAddress(\"0.0.0.0\", preferredPort)"))
        assertTrue("DualPhoneEngine must bind client socket via Network.bindSocket", dualEngineSrc.contains(".bindSocket("))
        assertEquals(512 * 1024, com.example.dualphone.DualMirrorCodecConfig.SOCKET_BUFFER_BYTES)

        val settingsSrc = File(srcRoot, "ui/screens/SettingsScreen.kt").readText()
        assertFalse("Web Client ID UI card must be removed from Settings -> Streaming", settingsSrc.contains("settings_streaming_oauth_client"))
        assertFalse("Web Client ID text field must be removed from Settings -> Streaming", settingsSrc.contains("settings_web_client_id_input"))

        val liveStudioSrc = File(srcRoot, "ui/screens/LiveStudioScreen.kt").readText()
        assertTrue("Broadcast tab must be declared", liveStudioSrc.contains("BROADCAST(\"Broadcast\")"))
        assertTrue("Broadcast tab must use accessible 48dp min height", liveStudioSrc.contains(".heightIn(min = 48.dp)"))
    }

    @Test
    fun sharedGlCompositor_aspectFit_matrixGuard_virtualDisplaySync_andFloatingSurface() {
        // 1. Portrait 9:16 (720x1280) inside 16:9 (1280x720) with FIT stays centered at full height
        val m = FloatArray(16)
        GlLiveStreamCompositor.computeAspectLockMatrix(
            srcWidth = 720,
            srcHeight = 1280,
            dstWidth = 1280,
            dstHeight = 720,
            fillMode = false,
            outMatrix = m
        )
        val expectedScaleX = (720f / 1280f) / (1280f / 720f)
        assertEquals(expectedScaleX, m[0], 0.002f)
        assertEquals(1.0f, m[5], 0.002f)
        assertEquals(0.0f, m[12], 0.001f)
        assertEquals(0.0f, m[13], 0.001f)

        // 2. Opposite orientations ALWAYS force aspect-FIT even for legacy STRETCH layers
        assertTrue(
            GlLiveStreamCompositor.shouldUseAspectFitForGameplay(
                srcWidth = 720,
                srcHeight = 1280,
                dstWidth = 1280,
                dstHeight = 720,
                scaleMode = LayerScaleMode.STRETCH
            )
        )
        assertFalse(
            GlLiveStreamCompositor.shouldUseAspectFitForGameplay(
                srcWidth = 1280,
                srcHeight = 720,
                dstWidth = 1280,
                dstHeight = 720,
                scaleMode = LayerScaleMode.STRETCH
            )
        )

        // 3. Transform matrix guard rejects all-zero matrix and accepts identity/90-deg rotation
        assertFalse(GlLiveStreamCompositor.isValidTransformMatrix(FloatArray(16)))
        val identity = FloatArray(16).apply { this[0] = 1f; this[5] = 1f; this[10] = 1f; this[15] = 1f }
        assertTrue(GlLiveStreamCompositor.isValidTransformMatrix(identity))
        val rot90 = FloatArray(16).apply { this[1] = 1f; this[4] = -1f; this[10] = 1f; this[15] = 1f }
        assertTrue(GlLiveStreamCompositor.isValidTransformMatrix(rot90))

        // 4. Exact full-resolution VirtualDisplay sizing (no 864p/576p downscaling) + real device DPI
        val (pCap720W, pCap720H) = com.example.streaming.StreamingForegroundService.computeCaptureVirtualDisplaySize(
            displayW = 1080,
            displayH = 2400,
            outputW = 1280,
            outputH = 720
        )
        assertEquals(720, pCap720W)
        assertEquals(1600, pCap720H)

        val (pCap1080W, pCap1080H) = com.example.streaming.StreamingForegroundService.computeCaptureVirtualDisplaySize(
            displayW = 1080,
            displayH = 2400,
            outputW = 1920,
            outputH = 1080
        )
        assertEquals(1080, pCap1080W)
        assertEquals(2400, pCap1080H)

        val (lCap720W, lCap720H) = com.example.streaming.StreamingForegroundService.computeCaptureVirtualDisplaySize(
            displayW = 2400,
            displayH = 1080,
            outputW = 1280,
            outputH = 720
        )
        assertEquals(1280, lCap720W)
        assertEquals(720, lCap720H)

        val (lCap1080W, lCap1080H) = com.example.streaming.StreamingForegroundService.computeCaptureVirtualDisplaySize(
            displayW = 2400,
            displayH = 1080,
            outputW = 1920,
            outputH = 1080
        )
        assertEquals(1920, lCap1080W)
        assertEquals(1080, lCap1080H)

        assertEquals(420, ZroStreamingEngine.resolveVirtualDisplayDpi(1280, 720, deviceDensityDpi = 420))
        assertEquals(480, ZroStreamingEngine.resolveVirtualDisplayDpi(1920, 1080, deviceDensityDpi = 480))
        assertEquals(240, ZroStreamingEngine.resolveVirtualDisplayDpi(1280, 720, deviceDensityDpi = 0))


        // 5. Floating preview surface lifecycle attaches/detaches cleanly
        val st = android.graphics.SurfaceTexture(2)
        val surf = android.view.Surface(st)
        try {
            com.example.streaming.ZroStreamCoordinator.setFloatingPreviewSurface(surf, 640, 360)
            val target = com.example.streaming.ZroStreamCoordinator.floatingPreviewTarget.get()
            assertNotNull(target)
            assertEquals(640, target?.width)
            assertEquals(360, target?.height)
            com.example.streaming.ZroStreamCoordinator.clearFloatingPreviewSurfaceIfMatches(surf, releaseAfterClear = false)
            assertNull(com.example.streaming.ZroStreamCoordinator.floatingPreviewTarget.get())
        } finally {
            surf.release()
            st.release()
        }

        // 6. Default Scene 1 gameplay layer uses LayerScaleMode.FIT in both orientations
        val landScene = StudioWorkspaceState.defaultSceneFor(SceneSlot.GAMEPLAY_LIVE, verticalDefault = false)
        assertEquals(LayerScaleMode.FIT, landScene.layers.first { it.type == LayerSourceType.GAMEPLAY_SCREEN }.scaleMode)
        val portScene = StudioWorkspaceState.defaultSceneFor(SceneSlot.GAMEPLAY_LIVE, verticalDefault = true)
        assertEquals(LayerScaleMode.FIT, portScene.layers.first { it.type == LayerSourceType.GAMEPLAY_SCREEN }.scaleMode)

        // 7. Source-level contracts for single shared GL FBO compositor and floating preview TextureView
        val candidates = listOf(File("src/main/java/com/example"), File("app/src/main/java/com/example"))
        val srcRoot = candidates.firstOrNull { it.exists() } ?: return

        val glSrc = File(srcRoot, "streaming/GlLiveStreamCompositor.kt").readText()
        assertTrue(glSrc.contains("composedFboId"))
        assertTrue(glSrc.contains("blitProgram"))
        assertTrue(glSrc.contains("eglQuerySurface"))
        assertTrue(glSrc.contains("floatingEglSurface"))
        assertTrue(glSrc.contains("previewEglSurface"))
        assertTrue(glSrc.contains("shouldUseAspectFitForGameplay"))
        assertTrue(glSrc.contains("isValidTransformMatrix"))

        val overlaySrc = File(srcRoot, "overlay/FloatingOverlayService.kt").readText()
        assertTrue(overlaySrc.contains("setFloatingPreviewSurface"))
        assertTrue(overlaySrc.contains("FLAG_HARDWARE_ACCELERATED"))
        assertTrue(overlaySrc.contains("FLAG_NOT_FOCUSABLE"))
        assertTrue(overlaySrc.contains("FLAG_NOT_TOUCH_MODAL"))

        val remoteSrc = File(srcRoot, "ui/screens/DualPhoneStudioScreen.kt").readText()
        assertTrue(remoteSrc.contains("var editLayersInRemote by remember { mutableStateOf(false) }"))
    }

    @Test
    fun youtubeLiveStreamCdnPayloads_matchAllResolutionsAndFps() {
        val cases = listOf(
            Triple(VideoResolution.P1080, 60, "1080p" to "60fps"),
            Triple(VideoResolution.P720, 30, "720p" to "30fps"),
            Triple(VideoResolution.P1440, 60, "1440p" to "60fps"),
            Triple(VideoResolution.P2160, 60, "2160p" to "60fps"),
            Triple(VideoResolution.P1080, 30, "1080p" to "30fps")
        )
        for ((res, fps, expected) in cases) {
            val (_, insertStream) = com.example.youtube.YouTubeLiveApiClient.buildAutoSetupPayloadsJson(
                title = "Zro Test Stream",
                description = "Resolution sync check",
                visibility = com.example.data.model.StreamVisibility.UNLISTED,
                resolution = res,
                fps = fps
            )
            val insertCdn = insertStream.getJSONObject("cdn")
            assertEquals("rtmp", insertCdn.getString("ingestionType"))
            assertEquals(expected.first, insertCdn.getString("resolution"))
            assertEquals(expected.second, insertCdn.getString("frameRate"))

            val updateStream = com.example.youtube.YouTubeLiveApiClient.buildUpdateStreamPayloadJson(
                streamId = "stream_123",
                title = "Zro Test Stream",
                resolution = res,
                fps = fps
            )
            assertEquals("stream_123", updateStream.getString("id"))
            val updateCdn = updateStream.getJSONObject("cdn")
            assertEquals("rtmp", updateCdn.getString("ingestionType"))
            assertEquals(expected.first, updateCdn.getString("resolution"))
            assertEquals(expected.second, updateCdn.getString("frameRate"))
        }
    }

    @Test
    fun computeSanitizedStreamStats_preventsSpikesAndClampsCorruptedDeltas() {
        // 1. Normal 1000ms window: 937_500 bytes * 8 / 1000 = 7500 kbps, 60 fps
        val normal = StreamingForegroundService.computeSanitizedStreamStats(
            bytesSent = 937_500L,
            framesSent = 60,
            elapsedMs = 1_000L,
            targetFps = 60,
            targetBitrateKbps = 7_500
        )
        assertEquals(7_500 to 60, normal)

        // 2. Near-zero / < 1000ms window must return null (never divide by tiny elapsedMs!)
        assertNull(
            StreamingForegroundService.computeSanitizedStreamStats(
                bytesSent = 937_500L,
                framesSent = 60,
                elapsedMs = 0L,
                targetFps = 60,
                targetBitrateKbps = 7_500
            )
        )
        assertNull(
            StreamingForegroundService.computeSanitizedStreamStats(
                bytesSent = 937_500L,
                framesSent = 60,
                elapsedMs = 1L,
                targetFps = 60,
                targetBitrateKbps = 7_500
            )
        )
        assertNull(
            StreamingForegroundService.computeSanitizedStreamStats(
                bytesSent = 500_000L,
                framesSent = 30,
                elapsedMs = 500L,
                targetFps = 60,
                targetBitrateKbps = 7_500
            )
        )

        // 3. Stalled 176s window (like the reported 10577 frames / 121 MB bug) yields normal ~5.5 Mbps & 60 fps
        val stalled = StreamingForegroundService.computeSanitizedStreamStats(
            bytesSent = 121_000_000L,
            framesSent = 10_577,
            elapsedMs = 176_000L,
            targetFps = 60,
            targetBitrateKbps = 7_500
        )
        assertNotNull(stalled)
        assertEquals(5_500, stalled!!.first)
        assertEquals(60, stalled.second)

        // 4. Extreme corrupted burst within 1000ms is clamped cleanly (never 975.8M or 10577/60)
        val corrupted = StreamingForegroundService.computeSanitizedStreamStats(
            bytesSent = 250_000_000L,
            framesSent = 10_577,
            elapsedMs = 1_000L,
            targetFps = 60,
            targetBitrateKbps = 7_500
        )
        assertNotNull(corrupted)
        assertEquals(60_000, corrupted!!.first)
        assertEquals(75, corrupted.second)
    }

    @Test
    fun overlayWindowFlags_toggleFlagSecureAndKeepTouchModal() {
        val flagSecure = android.view.WindowManager.LayoutParams.FLAG_SECURE
        val flagNotFocusable = android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        val flagNotTouchModal = android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL

        // Unverified isolation MUST never apply FLAG_SECURE (prevents black boxes on OEM ROMs & self-preview)
        val hiddenDefault = FloatingOverlayService.computeOverlayWindowFlags(hideFromStream = true, focusable = false)
        assertEquals(0, hiddenDefault and flagSecure)
        assertTrue((hiddenDefault and flagNotFocusable) != 0)
        assertTrue((hiddenDefault and flagNotTouchModal) != 0)

        val visibleFocus = FloatingOverlayService.computeOverlayWindowFlags(hideFromStream = false, focusable = true)
        assertEquals(0, visibleFocus and flagSecure)
        assertEquals(0, visibleFocus and flagNotFocusable)
        assertTrue((visibleFocus and flagNotTouchModal) != 0)

        // Full Screen mode MUST strip FLAG_SECURE even when user preference hideFromStream = true (no black box)
        assertFalse(
            FloatingOverlayService.resolveEffectiveHideFromStream(
                hideFromStreamRequested = true,
                captureMode = com.example.data.model.CaptureMode.FULL_SCREEN,
                verifiedSingleAppIsolation = true
            )
        )
        val fullScreenFlags = FloatingOverlayService.computeOverlayWindowFlags(
            hideFromStream = true,
            focusable = false,
            captureMode = com.example.data.model.CaptureMode.FULL_SCREEN,
            verifiedSingleAppIsolation = true
        )
        assertEquals(0, fullScreenFlags and flagSecure)
        assertTrue((fullScreenFlags and flagNotFocusable) != 0)

        // Game Only mode only applies FLAG_SECURE when single-app isolation is explicitly verified
        assertFalse(
            FloatingOverlayService.resolveEffectiveHideFromStream(
                hideFromStreamRequested = true,
                captureMode = com.example.data.model.CaptureMode.GAME_APP_ONLY,
                verifiedSingleAppIsolation = false
            )
        )
        assertTrue(
            FloatingOverlayService.resolveEffectiveHideFromStream(
                hideFromStreamRequested = true,
                captureMode = com.example.data.model.CaptureMode.GAME_APP_ONLY,
                verifiedSingleAppIsolation = true
            )
        )
        val verifiedGameOnlyFlags = FloatingOverlayService.computeOverlayWindowFlags(
            hideFromStream = true,
            focusable = false,
            captureMode = com.example.data.model.CaptureMode.GAME_APP_ONLY,
            verifiedSingleAppIsolation = true
        )
        assertTrue((verifiedGameOnlyFlags and flagSecure) != 0)
    }

    @Test
    fun pcmShortRingBuffer_handlesPartialReadsAndCapsExcessLatency() {
        val ring = ZroAudioEngine.PcmShortRingBuffer(capacity = 16, maxLatencySamples = 6)
        // Write 10 samples (0..9); ring must drop oldest 4 so only the newest 6 remain (4..9)
        val input = ShortArray(10) { it.toShort() }
        ring.write(input, input.size)
        assertEquals(6, ring.availableSamples)

        val firstRead = ShortArray(4)
        assertEquals(4, ring.read(firstRead, 4))
        assertEquals(listOf<Short>(4, 5, 6, 7), firstRead.toList())
        assertEquals(2, ring.availableSamples)

        // Request 4 when only 2 remain -> partial read of 2 with smooth linear fade-out (no harsh cliff click)
        val tailRead = ShortArray(4)
        assertEquals(2, ring.read(tailRead, 4))
        assertEquals(listOf<Short>(8, 9), tailRead.take(2))
        assertTrue("Underrun tail should fade smoothly toward zero", tailRead[2] in 1..8)
        assertEquals(0.toShort(), tailRead[3])
        assertEquals(0, ring.availableSamples)
    }

    @Test
    fun youtubeBroadcastInsert_enablesAutoStop() {
        val (insertBroadcast, _) = com.example.youtube.YouTubeLiveApiClient.buildAutoSetupPayloadsJson(
            title = "Zro AutoStop Check",
            description = "Ensure YouTube ends stream automatically on disconnect",
            visibility = com.example.data.model.StreamVisibility.UNLISTED,
            resolution = VideoResolution.P1080,
            fps = 60
        )
        assertTrue(insertBroadcast.getJSONObject("contentDetails").getBoolean("enableAutoStop"))
    }

    @Test
    fun activeLiveSessionSnapshot_preserves1080p90fps20MbpsAndDerivesLabel() {
        val explicit = JSONObject().apply {
            put("sessionId", "s_1080")
            put("title", "BGMI 1080p Live")
            put("resolutionName", VideoResolution.P1080.name)
            put("resolutionLabel", "1080p")
            put("fps", 90)
            put("bitrateKbps", 20_000)
        }
        val parsedExplicit = com.example.telemetry.ActiveLiveSessionSnapshot.fromJson(explicit.toString())
        assertNotNull(parsedExplicit)
        assertEquals("1080p", parsedExplicit!!.resolutionLabel)
        assertEquals(90, parsedExplicit.fps)
        assertEquals(20_000, parsedExplicit.bitrateKbps)

        val blankLabel = JSONObject().apply {
            put("sessionId", "s_1440")
            put("title", "BGMI 1440p Live")
            put("resolutionName", VideoResolution.P1440.name)
            put("resolutionLabel", "")
            put("fps", 60)
            put("bitrateKbps", 14_000)
        }
        val parsedDerived = com.example.telemetry.ActiveLiveSessionSnapshot.fromJson(blankLabel.toString())
        assertNotNull(parsedDerived)
        assertEquals("1440p", parsedDerived!!.resolutionLabel)
    }

    @Test
    fun disconnectWatchdogTimeout_triggersAt105Seconds() {
        assertEquals(105_000L, StreamingForegroundService.DISCONNECT_WATCHDOG_TIMEOUT_MS)
        assertFalse(StreamingForegroundService.shouldStopAfterDisconnectTimeout(0L))
        assertFalse(StreamingForegroundService.shouldStopAfterDisconnectTimeout(90_000L))
        assertFalse(StreamingForegroundService.shouldStopAfterDisconnectTimeout(104_999L))
        assertTrue(StreamingForegroundService.shouldStopAfterDisconnectTimeout(105_000L))
        assertTrue(StreamingForegroundService.shouldStopAfterDisconnectTimeout(120_000L))
    }
}


