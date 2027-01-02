package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.audio.ZroAudioEngine
import com.example.data.SettingsStore
import com.example.data.ZroFirestoreRepository
import com.example.data.model.ChannelSavedConfig
import com.example.data.model.SecretProfileIdUtils
import com.example.data.model.StreamSettings
import com.example.data.model.StreamVisibility
import com.example.data.model.VideoResolution
import com.example.data.model.YouTubeChannelProfile
import com.example.studio.StudioMediaStore
import com.example.youtube.YouTubeLiveApiClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.example.data.model.ProfileUiState
import com.example.ui.screens.ProfileScreen
import com.example.ui.theme.ZroLiveTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ZroProductionUpgradesTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun `secret profile ID generator produces 7-char alphanumeric code with zero hyphens and 7-dot mask`(): Unit = runBlocking {
        val id1 = SecretProfileIdUtils.generatePermanentId()
        val id2 = SecretProfileIdUtils.generatePermanentId()
        assertNotEquals(id1, id2)
        assertEquals(7, id1.length)
        assertTrue(SecretProfileIdUtils.isValidSecretProfileId(id1))
        assertTrue(id1.matches(Regex("^[A-Z0-9]{7}$")))
        assertTrue(id1.any { it in 'A'..'Z' })
        assertTrue(id1.any { it in '0'..'9' })
        assertFalse(id1.contains("-"))
        assertFalse(id1.startsWith("ZRO"))

        val masked = SecretProfileIdUtils.maskId(id1)
        assertEquals("•••••••", masked)

        assertTrue(SecretProfileIdUtils.isValidSecretProfileId("A7K9P2M"))
        assertTrue(SecretProfileIdUtils.isValidSecretProfileId("9X4B2Q8"))
        assertFalse(SecretProfileIdUtils.isValidSecretProfileId("ZRO-A1B2-C3D4-E5F6"))
        assertFalse(SecretProfileIdUtils.isValidSecretProfileId("bad"))
        assertFalse(SecretProfileIdUtils.isValidSecretProfileId("a7k9p2m"))
    }

    @Test
    fun `settings store cloud backup round-trips multi-channel configs without leaking channel emails`(): Unit = runBlocking {
        val store = SettingsStore(context)

        val ch1 = YouTubeChannelProfile(
            channelId = "UC_GAMING_MAIN",
            channelTitle = "Zro Esports",
            channelHandle = "@zroesports",
            thumbnailUrl = "https://example.com/a.jpg",
            subscriberCountText = "125.0K subs",
            connectedEpochMs = 1700000000000L
        )
        val ch2 = YouTubeChannelProfile(
            channelId = "UC_VLOG_ALT",
            channelTitle = "Zro Shorts",
            channelHandle = "@zroshorts",
            thumbnailUrl = "https://example.com/b.jpg",
            subscriberCountText = "42.5K subs",
            connectedEpochMs = 1700000005000L
        )
        store.saveYouTubeChannels(listOf(ch1, ch2))
        store.saveActiveYouTubeChannelId(ch2.channelId)
        store.saveChannelConfig(
            ChannelSavedConfig(
                channelId = ch2.channelId,
                rtmpUrl = "rtmp://a.rtmp.youtube.com/live2",
                streamKey = "ab12-cd34-ef56-gh78",
                streamTitle = "Ranked Push 4K",
                visibility = StreamVisibility.UNLISTED,
                resolution = VideoResolution.P1440,
                fps = 60,
                bitrateKbps = 12000,
                youtubeVideoId = "vid_999"
            )
        )
        store.saveStreamSettings(
            StreamSettings(
                streamTitle = "Ranked Push 4K",
                rtmpUrl = "rtmp://a.rtmp.youtube.com/live2",
                streamKey = "ab12-cd34-ef56-gh78",
                resolution = VideoResolution.P1440,
                fps = 60,
                bitrateKbps = 12000
            )
        )

        val backupJson = store.exportBackupPayloadJson()
        assertFalse("Backup payload must never store email PII fields", backupJson.contains("@gmail.com"))

        // Wipe channels and mutate stream settings to simulate fresh install
        store.removeYouTubeChannel(ch1.channelId)
        store.removeYouTubeChannel(ch2.channelId)
        store.saveStreamSettings(StreamSettings(streamTitle = "Reset", streamKey = ""))
        assertTrue(store.youTubeChannelsFlow.first().isEmpty())

        // Restore from backup payload
        val ok = store.importBackupPayloadJson(backupJson)
        assertTrue(ok)

        val restoredChannels = store.youTubeChannelsFlow.first()
        assertEquals(2, restoredChannels.size)
        assertEquals(ch2.channelId, store.activeYouTubeChannelIdFlow.first())

        val restoredCfg = store.channelConfigsFlow.first()[ch2.channelId]
        assertEquals("ab12-cd34-ef56-gh78", restoredCfg?.streamKey)
        assertEquals(12000, restoredCfg?.bitrateKbps)
        assertEquals(VideoResolution.P1440, restoredCfg?.resolution)

        val restoredSettings = store.settingsFlow.first()
        assertEquals("Ranked Push 4K", restoredSettings.stream.streamTitle)
        assertEquals(12000, restoredSettings.stream.bitrateKbps)
    }

    @Test
    fun `youtube live api parsers extract channel and rtmp ingestion accurately`(): Unit {
        val channelJson = """
            {
              "items": [
                {
                  "id": "UC_XYZ123",
                  "snippet": {
                    "title": "BGMI Pro Channel",
                    "customUrl": "@bgmipro",
                    "thumbnails": {
                      "medium": { "url": "https://img.example.com/ch.png" }
                    }
                  },
                  "statistics": {
                    "subscriberCount": "254000"
                  }
                }
              ]
            }
        """.trimIndent()

        val profile = YouTubeLiveApiClient.parseChannelJson(channelJson)
        assertEquals("UC_XYZ123", profile.channelId)
        assertEquals("BGMI Pro Channel", profile.channelTitle)
        assertEquals("@bgmipro", profile.channelHandle)
        assertEquals("254.0K subs", profile.subscriberCountText)

        val broadcastId = YouTubeLiveApiClient.parseBroadcastId("""{"id":"bc_live_777"}""")
        assertEquals("bc_live_777", broadcastId)

        val streamJson = """
            {
              "id": "ls_stream_555",
              "cdn": {
                "ingestionInfo": {
                  "ingestionAddress": "rtmp://a.rtmp.youtube.com/live2",
                  "streamName": "key-1111-2222-3333"
                }
              }
            }
        """.trimIndent()
        val (streamId, rtmpUrl, streamKey) = YouTubeLiveApiClient.parseLiveStreamIngestion(streamJson)
        assertEquals("ls_stream_555", streamId)
        assertEquals("rtmp://a.rtmp.youtube.com/live2", rtmpUrl)
        assertEquals("key-1111-2222-3333", streamKey)
    }

    @Test
    fun `secure room code generator produces cryptographically random ZRO-XXXXXX codes`(): Unit {
        val seen = HashSet<String>()
        repeat(40) {
            val code = ZroFirestoreRepository.generateSecureRoomCode()
            assertTrue(code.matches(Regex("^ZRO-[2-9A-HJ-NP-Z]{6}$")))
            seen.add(code)
        }
        assertTrue(seen.size >= 38)
    }

    @Test
    fun `audio engine updates local sender identity cleanly`(): Unit {
        ZroAudioEngine.setLocalIdentity("user_uid_abc123")
        assertEquals("user_uid_abc123", ZroAudioEngine.currentLocalIdentity())
        ZroAudioEngine.setLocalIdentity("   ")
        assertEquals("user_uid_abc123", ZroAudioEngine.currentLocalIdentity())
    }

    @Test
    fun `studio media store computes memory-safe power-of-two sample sizes for 4k and 8k images`(): Unit {
        assertEquals(1, StudioMediaStore.calculatePowerOfTwoSampleSize(1920, 1080, 2048))
        assertEquals(2, StudioMediaStore.calculatePowerOfTwoSampleSize(3840, 2160, 2048))
        assertEquals(2, StudioMediaStore.calculatePowerOfTwoSampleSize(4096, 2160, 2048))
        assertEquals(4, StudioMediaStore.calculatePowerOfTwoSampleSize(8192, 4320, 2048))
        assertFalse(
            StudioMediaStore.releasePersistableReadGrantIfUnused(
                context,
                "content://media/external/images/media/42",
                setOf("content://media/external/images/media/42")
            )
        )
    }

    @Test
    fun `profile screen shows 7-dot masked 7-char profile ID with eye toggle and no device ID box`(): Unit {
        val sampleId = "A7K9P2M"
        composeRule.setContent {
            ZroLiveTheme {
                ProfileScreen(
                    profileState = ProfileUiState(
                        isSignedIn = false,
                        displayName = "Guest Streamer",
                        secretProfileId = sampleId,
                        maskedProfileId = SecretProfileIdUtils.maskId(sampleId),
                        deviceInstallationId = "dev_hidden_internal_123"
                    ),
                    connectedChannels = emptyList(),
                    activeChannelId = "",
                    onSignInWithGoogle = {},
                    onSignOut = {},
                    onBackupNow = {},
                    onRestoreBackup = {},
                    onNotifyCopied = {},
                    onOpenLiveSetup = {},
                    onBack = {}
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("profile_secret_id_value").assertIsDisplayed()
        composeRule.onNodeWithTag("profile_secret_id_value").assertTextEquals("•••••••")
        composeRule.onNodeWithTag("profile_secret_id_copy_btn").assertIsDisplayed()
        composeRule.onNodeWithTag("profile_google_signin_btn").assertIsDisplayed()

        // Device ID box and binding button must not exist anywhere in UI
        composeRule.onNodeWithText("Session Bound to This Phone", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Device ID:", substring = true).assertDoesNotExist()
        composeRule.onNodeWithTag("profile_rebind_device_btn").assertDoesNotExist()

        // Eye toggle reveals the 7-character alphanumeric ID, then masks again
        composeRule.onNodeWithTag("profile_secret_id_toggle_btn").performClick()
        composeRule.onNodeWithTag("profile_secret_id_value").assertTextEquals(sampleId)
        composeRule.onNodeWithTag("profile_secret_id_toggle_btn").performClick()
        composeRule.onNodeWithTag("profile_secret_id_value").assertTextEquals("•••••••")
    }

    @Test
    fun `web client id resolver uses verified web client id, rejects android id, and sanitizes stale overrides`(): Unit = runBlocking {
        val defaultRes = com.example.auth.ZroGoogleAuthManager.resolveWebClientId(context, "")
        assertTrue(defaultRes.isSuccess)
        assertEquals(
            "136937306025-kr0b9is6cb71ltft9ji94ohlemt0tbbb.apps.googleusercontent.com",
            defaultRes.getOrNull()
        )

        val androidIdErr = com.example.auth.ZroGoogleAuthManager.resolveWebClientId(
            context,
            "136937306025-anbm827f2m1amor58uqjkhkkodp819bk.apps.googleusercontent.com"
        )
        assertTrue(androidIdErr.isFailure)
        assertTrue(androidIdErr.exceptionOrNull()?.message.orEmpty().contains("Android Client ID"))

        assertEquals(
            "",
            com.example.auth.ZroGoogleAuthManager.sanitizeCustomWebClientId(
                "74001634963-f0q8im43p5a5m111qk1b7i792850q1i0.apps.googleusercontent.com"
            )
        )
        assertEquals(
            "",
            com.example.auth.ZroGoogleAuthManager.sanitizeCustomWebClientId(
                "136937306025-anbm827f2m1amor58uqjkhkkodp819bk.apps.googleusercontent.com"
            )
        )

        val customWeb = "1234567890-customwebclient.apps.googleusercontent.com"
        val customRes = com.example.auth.ZroGoogleAuthManager.resolveWebClientId(context, customWeb)
        assertTrue(customRes.isSuccess)
        assertEquals(customWeb, customRes.getOrNull())

        val invalidRes = com.example.auth.ZroGoogleAuthManager.resolveWebClientId(
            context,
            "not-a-valid-client-id"
        )
        assertTrue(invalidRes.isFailure)
        assertTrue(invalidRes.exceptionOrNull()?.message.orEmpty().contains("Invalid Google Web Client ID format"))
    }

    @Test
    fun `youtube api parser preserves brand accounts and secondary channels without filtering`(): Unit {
        val multiJson = """
            {
              "items": [
                {
                  "id": "UC_MAIN_PERSONAL",
                  "snippet": {
                    "title": "Personal Main",
                    "customUrl": "@personalmain",
                    "thumbnails": { "medium": { "url": "https://img.example.com/1.png" } }
                  },
                  "statistics": { "subscriberCount": "1200" }
                },
                {
                  "id": "UC_BRAND_ESPORTS",
                  "snippet": {
                    "title": "Zro Brand Esports",
                    "customUrl": "@zrobrand",
                    "thumbnails": { "high": { "url": "https://img.example.com/2.png" } }
                  },
                  "statistics": { "subscriberCount": "850000" }
                }
              ]
            }
        """.trimIndent()

        val channels = YouTubeLiveApiClient.parseChannelsJson(multiJson)
        assertEquals(2, channels.size)
        assertEquals("UC_MAIN_PERSONAL", channels[0].channelId)
        assertEquals("UC_BRAND_ESPORTS", channels[1].channelId)
        assertEquals("https://img.example.com/2.png", channels[1].thumbnailUrl)
        assertEquals("850.0K subs", channels[1].subscriberCountText)
    }

    @Test
    fun `youtube scopes, api exception formatting, and local-only token persistence behave properly`(): Unit = runBlocking {
        assertTrue(
            com.example.youtube.YouTubeAccountManager.OAUTH2_YOUTUBE_SCOPES
                .contains("https://www.googleapis.com/auth/youtube")
        )
        assertTrue(
            com.example.youtube.YouTubeAccountManager.OAUTH2_YOUTUBE_SCOPES
                .contains("https://www.googleapis.com/auth/youtube.force-ssl")
        )

        val devErr = com.google.android.gms.common.api.ApiException(
            com.google.android.gms.common.api.Status(10)
        )
        val formatted = com.example.youtube.YouTubeAccountManager.formatApiExceptionMessage("Sign-In failed", devErr)
        assertTrue(formatted.contains("10"))
        assertTrue(formatted.contains("DEVELOPER_ERROR"))

        val cancelledErr = com.google.android.gms.common.api.ApiException(
            com.google.android.gms.common.api.Status(12501)
        )
        val formattedCancel = com.example.youtube.YouTubeAccountManager.formatApiExceptionMessage("Sign-In cancelled", cancelledErr)
        assertTrue(formattedCancel.contains("12501"))
        assertTrue(formattedCancel.contains("SIGN_IN_CANCELLED"))

        val store = SettingsStore(context)
        store.saveYouTubeChannelToken("UC_BRAND_1", "ya29.local_secret_token_abc")
        assertEquals("ya29.local_secret_token_abc", store.getYouTubeChannelToken("UC_BRAND_1"))

        val backupJson = store.exportBackupPayloadJson()
        assertFalse("Cloud backup must never export OAuth access tokens", backupJson.contains("ya29.local_secret_token_abc"))
    }

    @Test
    fun `canvas gesture hit-testing prioritizes Facecam over Gameplay, skips locked or hidden layers, keeps selected overlay sticky, and preserves draggable body`() {
        val canvasW = 1000f
        val canvasH = 562.5f
        val gameplay = com.example.studio.SceneLayer(
            id = "s1_gameplay",
            name = "Gameplay Capture",
            type = com.example.studio.LayerSourceType.GAMEPLAY_SCREEN,
            visible = true,
            locked = false,
            zIndex = 0,
            x = 0f,
            y = 0f,
            width = 1f,
            height = 1f
        )
        val branding = com.example.studio.SceneLayer(
            id = "s1_branding",
            name = "Sponsor / Branding Bar",
            type = com.example.studio.LayerSourceType.TEXT,
            visible = true,
            locked = false,
            zIndex = 0, // equal zIndex tie-break test!
            x = 0.02f,
            y = 0.63f,
            width = 0.50f,
            height = 0.34f
        )
        val liveChat = com.example.studio.SceneLayer(
            id = "s1_chat",
            name = "Live Chat",
            type = com.example.studio.LayerSourceType.CHAT_OVERLAY,
            visible = true,
            locked = false,
            zIndex = 0, // equal zIndex tie-break test!
            x = 0.02f,
            y = 0.63f,
            width = 0.30f,
            height = 0.34f
        )
        val facecam = com.example.studio.SceneLayer(
            id = "s1_webcam",
            name = "Facecam",
            type = com.example.studio.LayerSourceType.WEBCAM,
            visible = true,
            locked = false,
            zIndex = 0, // even if zIndex ties with Gameplay/Chat/Branding, Facecam must win!
            x = 0.02f,
            y = 0.63f,
            width = 0.21f,
            height = 0.34f
        )
        val layers = listOf(gameplay, branding, liveChat, facecam)
        val facecamCenterX = (facecam.x + facecam.width * 0.5f) * canvasW
        val facecamCenterY = (facecam.y + facecam.height * 0.5f) * canvasH
        val baseWorkspace = com.example.studio.StudioWorkspaceState(
            cameraEnabled = true,
            chatOverlayEnabled = true,
            overlaysGlobalVisible = true,
            brbActive = false
        )

        // 1. Strict reverse order & priority tie-break: Facecam beats Live Chat, Branding, and Gameplay Capture
        val hit1 = com.example.ui.components.CanvasGestureMath.resolveHitLayer(
            px = facecamCenterX,
            py = facecamCenterY,
            layers = layers,
            selectedLayerId = null,
            canvasWidthPx = canvasW,
            canvasHeightPx = canvasH,
            isInteractive = { com.example.ui.components.CanvasGestureMath.isLayerInteractive(it, baseWorkspace) }
        )
        assertEquals("s1_webcam", hit1?.id)

        // 2. When Gameplay Capture is selected, tapping Facecam selects Facecam (never trapped on background)
        val hitOverGameplay = com.example.ui.components.CanvasGestureMath.resolveHitLayer(
            px = facecamCenterX,
            py = facecamCenterY,
            layers = layers,
            selectedLayerId = "s1_gameplay",
            canvasWidthPx = canvasW,
            canvasHeightPx = canvasH,
            isInteractive = { com.example.ui.components.CanvasGestureMath.isLayerInteractive(it, baseWorkspace) }
        )
        assertEquals("s1_webcam", hitOverGameplay?.id)

        // 3. When an overlay (Sponsor/Branding Bar) is already selected, touching inside its bounds keeps it sticky
        val hitSticky = com.example.ui.components.CanvasGestureMath.resolveHitLayer(
            px = facecamCenterX,
            py = facecamCenterY,
            layers = listOf(gameplay, branding, facecam.copy(zIndex = 3)),
            selectedLayerId = "s1_branding",
            canvasWidthPx = canvasW,
            canvasHeightPx = canvasH,
            isInteractive = { com.example.ui.components.CanvasGestureMath.isLayerInteractive(it, baseWorkspace) }
        )
        assertEquals("s1_branding", hitSticky?.id)

        // 4. Locked Facecam is skipped so touch falls through cleanly to Live Chat
        val hitAfterLock = com.example.ui.components.CanvasGestureMath.resolveHitLayer(
            px = facecamCenterX,
            py = facecamCenterY,
            layers = listOf(gameplay, branding, liveChat, facecam.copy(locked = true)),
            selectedLayerId = null,
            canvasWidthPx = canvasW,
            canvasHeightPx = canvasH,
            isInteractive = { com.example.ui.components.CanvasGestureMath.isLayerInteractive(it, baseWorkspace) }
        )
        assertEquals("s1_chat", hitAfterLock?.id)

        // 5. Hidden Facecam (visible = false or camera off) is skipped cleanly
        val hitAfterHide = com.example.ui.components.CanvasGestureMath.resolveHitLayer(
            px = facecamCenterX,
            py = facecamCenterY,
            layers = listOf(gameplay, branding, liveChat.copy(visible = false), facecam),
            selectedLayerId = null,
            canvasWidthPx = canvasW,
            canvasHeightPx = canvasH,
            isInteractive = {
                com.example.ui.components.CanvasGestureMath.isLayerInteractive(
                    it,
                    baseWorkspace.copy(cameraEnabled = false)
                )
            }
        )
        assertEquals("s1_branding", hitAfterHide?.id)

        // 6. Compact Facecam interior is NOT swallowed by the 8 resize handles
        val radiusPx = com.example.ui.components.CanvasGestureMath.effectiveHandleRadiusPx(
            layer = facecam,
            canvasWidthPx = 360f,
            canvasHeightPx = 202.5f,
            baseRadiusPx = 14f * 2.5f
        )
        val centerOnHandle = com.example.ui.components.CanvasGestureMath.isOnLayerHandle(
            px = (facecam.x + facecam.width * 0.5f) * 360f,
            py = (facecam.y + facecam.height * 0.5f) * 202.5f,
            layer = facecam,
            canvasWidthPx = 360f,
            canvasHeightPx = 202.5f,
            handleRadiusPx = radiusPx
        )
        assertFalse("Facecam center must remain freely draggable instead of captured by handles", centerOnHandle)
    }
}

