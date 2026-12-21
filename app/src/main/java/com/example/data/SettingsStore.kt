package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import java.util.WeakHashMap
import com.example.data.model.AudioOutputRoute
import com.example.data.model.AudioSettings
import com.example.data.model.CaptureMode
import com.example.data.model.ChannelSavedConfig
import com.example.data.model.EncoderPreference
import com.example.data.model.GeneralSettings
import com.example.data.model.LiveBroadcastMode
import com.example.data.model.ModeStreamPreset
import com.example.data.model.NoiseCancellationLevel
import com.example.data.model.NotificationSettings
import com.example.data.model.OverlayChatFontSize
import com.example.data.model.OverlayCorner
import com.example.data.model.OverlayIconShape
import com.example.data.model.OverlayIconSize
import com.example.data.model.OverlaySettings
import com.example.data.model.PerformanceProfile
import com.example.data.model.PerformanceSettings
import com.example.data.model.SecretProfileIdUtils
import com.example.data.model.StreamOrientation
import com.example.data.model.StreamPlatform
import com.example.data.model.StreamPreset
import com.example.data.model.StreamSessionDoc
import com.example.data.model.StreamSettings
import com.example.data.model.StreamVisibility
import com.example.data.model.VideoResolution
import com.example.data.model.YouTubeChannelProfile
import com.example.data.model.ZroAppSettings
import com.example.studio.StudioPersistence
import com.example.studio.StudioWorkspaceState
import com.example.telemetry.ActiveLiveSessionSnapshot
import com.example.telemetry.SavedLiveConfigProfile
import com.example.ui.theme.ZroThemeStyle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val zroDataStoreCache = WeakHashMap<Context, DataStore<Preferences>>()

private val Context.zroDataStore: DataStore<Preferences>
    get() {
        val appContext = applicationContext
        return synchronized(zroDataStoreCache) {
            zroDataStoreCache.getOrPut(appContext) {
                PreferenceDataStoreFactory.create(
                    produceFile = { appContext.preferencesDataStoreFile("zro_live_settings") }
                )
            }
        }
    }

class SettingsStore(private val context: Context) {

    private object Keys {
        val RTMP_URL = stringPreferencesKey("rtmp_url")
        val STREAM_KEY = stringPreferencesKey("stream_key")
        val STREAM_TITLE = stringPreferencesKey("stream_title")
        val STREAM_DESC = stringPreferencesKey("stream_desc")
        val VISIBILITY = stringPreferencesKey("visibility")
        val PRESET = stringPreferencesKey("preset")
        val RESOLUTION = stringPreferencesKey("resolution")
        val FPS = intPreferencesKey("fps")
        val BITRATE_KBPS = intPreferencesKey("bitrate_kbps")
        val ADAPTIVE_BITRATE = booleanPreferencesKey("adaptive_bitrate")
        val ENCODER = stringPreferencesKey("encoder")
        val ORIENTATION = stringPreferencesKey("orientation")
        val STREAM_DELAY = intPreferencesKey("stream_delay")
        val CAPTURE_MODE = stringPreferencesKey("capture_mode")
        val FULL_SCREEN_EXPLICIT = booleanPreferencesKey("full_screen_explicit")
        val YT_VIDEO_ID = stringPreferencesKey("yt_video_id")
        val YT_API_TOKEN = stringPreferencesKey("yt_api_token")
        val ACTIVE_YT_BROADCAST_ID = stringPreferencesKey("active_yt_broadcast_id")
        val ACTIVE_YT_BROADCAST_CHANNEL_ID = stringPreferencesKey("active_yt_broadcast_channel_id")
        val CHAT_ENABLED = booleanPreferencesKey("chat_enabled")
        val CHAT_VISIBLE = booleanPreferencesKey("chat_visible")
        val CHAT_NOTIFS = booleanPreferencesKey("chat_notifs")

        val MIC_ENABLED = booleanPreferencesKey("mic_enabled")
        val GAME_ENABLED = booleanPreferencesKey("game_enabled")
        val TEAM_ENABLED = booleanPreferencesKey("team_enabled")
        val MIC_VOL = floatPreferencesKey("mic_vol")
        val GAME_VOL = floatPreferencesKey("game_vol")
        val TEAM_VOL = floatPreferencesKey("team_vol")
        val STEREO = booleanPreferencesKey("stereo")
        val AUDIO_BITRATE_KBPS = intPreferencesKey("audio_bitrate_kbps")
        val AEC = booleanPreferencesKey("aec")
        val AGC = booleanPreferencesKey("agc")
        val NS = booleanPreferencesKey("ns")
        val WIND = booleanPreferencesKey("wind")
        val CLARITY = booleanPreferencesKey("clarity")
        val GATE = booleanPreferencesKey("gate")
        val GATE_DB = floatPreferencesKey("gate_db")
        val NC_LEVEL = stringPreferencesKey("nc_level")
        val AUDIO_ROUTE = stringPreferencesKey("audio_route")

        val OVERLAY_ENABLED = booleanPreferencesKey("overlay_enabled")
        val OVERLAY_OPACITY = floatPreferencesKey("overlay_opacity")
        val OVERLAY_SIZE = stringPreferencesKey("overlay_size")
        val OVERLAY_SHAPE = stringPreferencesKey("overlay_shape")
        val OVERLAY_CUSTOM_SIZE_DP = intPreferencesKey("overlay_custom_size_dp")
        val OVERLAY_CUSTOM_WIDTH_DP = intPreferencesKey("overlay_custom_width_dp")
        val OVERLAY_CUSTOM_HEIGHT_DP = intPreferencesKey("overlay_custom_height_dp")
        val OVERLAY_CUSTOM_LOGO_URI = stringPreferencesKey("overlay_custom_logo_uri")
        val OVERLAY_POS = stringPreferencesKey("overlay_pos")
        val OVERLAY_CHAT_BUBBLE = booleanPreferencesKey("overlay_chat_bubble")
        val OVERLAY_QUICK_CONTROLS = booleanPreferencesKey("overlay_quick_controls")
        val OVERLAY_CHAT_FONT_SIZE = stringPreferencesKey("overlay_chat_font_size")
        val OVERLAY_HIDE_FROM_STREAM = booleanPreferencesKey("overlay_hide_from_stream")

        val NOTIF_LIVE = booleanPreferencesKey("notif_live")
        val NOTIF_TIMER = booleanPreferencesKey("notif_timer")
        val NOTIF_CONN = booleanPreferencesKey("notif_conn")
        val NOTIF_TEAM = booleanPreferencesKey("notif_team")

        val PERF_PROFILE = stringPreferencesKey("perf_profile")
        val PERF_LOW_RAM = booleanPreferencesKey("perf_low_ram")
        val PERF_REDUCE_ANIM = booleanPreferencesKey("perf_reduce_anim")
        val PERF_BATTERY = booleanPreferencesKey("perf_battery")
        val PERF_TEMP = booleanPreferencesKey("perf_temp")
        val PERF_THERMAL_STEP = booleanPreferencesKey("perf_thermal_step")
        val PERF_THERMAL_FPS_STEP = booleanPreferencesKey("perf_thermal_fps_step")
        val PERF_THERMAL_THRESHOLD = floatPreferencesKey("perf_thermal_threshold")

        val LANGUAGE = stringPreferencesKey("language")
        val THEME_STYLE = stringPreferencesKey("theme_style")
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
        val GUEST_MODE_SELECTED = booleanPreferencesKey("guest_mode_selected")

        val LOCAL_SESSIONS_JSON = stringPreferencesKey("local_sessions_json")

        // Dual-Phone Studio & Enhanced Audio keys (additive, preserves all existing user data)
        val LOW_DATA_MODE = booleanPreferencesKey("low_data_mode")
        val TEAM_VOICE_TO_LIVE = booleanPreferencesKey("team_voice_to_live")
        val MUSIC_ENABLED = booleanPreferencesKey("music_enabled")
        val MUSIC_VOL = floatPreferencesKey("music_vol")
        val MASTER_VOL = floatPreferencesKey("master_vol")
        val WIND_STRENGTH = floatPreferencesKey("wind_strength")
        val MIC_SENSITIVITY = floatPreferencesKey("mic_sensitivity")
        val VOICE_ISOLATION = floatPreferencesKey("voice_isolation")
        val AMBIENT_REDUCTION = floatPreferencesKey("ambient_reduction")
        val CLOSE_VOICE_FOCUS = booleanPreferencesKey("close_voice_focus")
        val STUDIO_WORKSPACE_JSON = stringPreferencesKey("studio_workspace_json")
        val STUDIO_PREVIOUS_BACKUP_JSON = stringPreferencesKey("studio_previous_backup_json")
        val STREAM_PLATFORM = stringPreferencesKey("stream_platform")
        val THUMBNAIL_URI = stringPreferencesKey("thumbnail_uri")
        val AUTHORIZED_LAYOUT_JSON = stringPreferencesKey("authorized_layout_json")
        val SCREEN_CAPTURE_NAME = stringPreferencesKey("screen_capture_name")
        val BACKUP_RTMP_URL = stringPreferencesKey("backup_rtmp_url")
        val USE_RTMPS = booleanPreferencesKey("use_rtmps")
        val USE_BACKUP_SERVER = booleanPreferencesKey("use_backup_server")
        val ACTIVE_LIVE_SNAPSHOT_JSON = stringPreferencesKey("active_live_snapshot_json")
        val SAVED_LIVE_PROFILES_JSON = stringPreferencesKey("saved_live_profiles_json")

        // Independent 16:9 Live & Shorts Live (9:16) settings & Studio workspaces
        val BROADCAST_MODE = stringPreferencesKey("broadcast_mode")
        val LANDSCAPE_RES = stringPreferencesKey("landscape_res")
        val LANDSCAPE_FPS = intPreferencesKey("landscape_fps")
        val LANDSCAPE_BITRATE = intPreferencesKey("landscape_bitrate")
        val SHORTS_RES = stringPreferencesKey("shorts_res")
        val SHORTS_FPS = intPreferencesKey("shorts_fps")
        val SHORTS_BITRATE = intPreferencesKey("shorts_bitrate")
        val DUAL_RES = stringPreferencesKey("dual_res")
        val DUAL_FPS = intPreferencesKey("dual_fps")
        val DUAL_BITRATE = intPreferencesKey("dual_bitrate")
        val SHORTS_RTMP_URL = stringPreferencesKey("shorts_rtmp_url")
        val SHORTS_STREAM_KEY = stringPreferencesKey("shorts_stream_key")
        val STUDIO_WORKSPACE_SHORTS_JSON = stringPreferencesKey("studio_workspace_shorts_json")
        val STUDIO_PREVIOUS_BACKUP_SHORTS_JSON = stringPreferencesKey("studio_previous_backup_shorts_json")
        val AUTHORIZED_LAYOUT_SHORTS_JSON = stringPreferencesKey("authorized_layout_shorts_json")
        val STUDIO_WORKSPACE_DUAL_JSON = stringPreferencesKey("studio_workspace_dual_json")
        val STUDIO_PREVIOUS_BACKUP_DUAL_JSON = stringPreferencesKey("studio_previous_backup_dual_json")
        val AUTHORIZED_LAYOUT_DUAL_JSON = stringPreferencesKey("authorized_layout_dual_json")

        // Permanent Secret Profile ID, Device Session Binding & Cloud Backup Sync
        val SECRET_PROFILE_ID = stringPreferencesKey("secret_profile_id")
        val DEVICE_INSTALLATION_ID = stringPreferencesKey("device_installation_id")
        val BOUND_DEVICE_ID = stringPreferencesKey("bound_device_id")
        val LAST_CLOUD_BACKUP_MS = longPreferencesKey("last_cloud_backup_ms")

        // Multi-Channel YouTube OAuth Profiles & Per-Channel Configs (never stores channel email PII)
        val YT_CHANNELS_JSON = stringPreferencesKey("yt_channels_json")
        val ACTIVE_YT_CHANNEL_ID = stringPreferencesKey("active_yt_channel_id")
        val CHANNEL_CONFIGS_JSON = stringPreferencesKey("channel_configs_json")
        // Local-only OAuth tokens per channelId (NEVER included in cloud backup exports)
        val YT_CHANNEL_TOKENS_JSON = stringPreferencesKey("yt_channel_tokens_json")
        val CUSTOM_WEB_CLIENT_ID = stringPreferencesKey("custom_web_client_id")
    }

    val settingsFlow: Flow<ZroAppSettings> = context.zroDataStore.data
        .catch { emit(androidx.datastore.preferences.core.emptyPreferences()) }
        .map { p ->
            val explicitFullScreen = p[Keys.FULL_SCREEN_EXPLICIT] ?: true
            val effectiveCaptureMode = p[Keys.CAPTURE_MODE]?.let { CaptureMode.fromName(it) }
                ?: CaptureMode.FULL_SCREEN

            ZroAppSettings(
                stream = StreamSettings(
                    platform = StreamPlatform.fromName(p[Keys.STREAM_PLATFORM]),
                    rtmpUrl = p[Keys.RTMP_URL] ?: "",
                    backupRtmpUrl = p[Keys.BACKUP_RTMP_URL] ?: "",
                    useRtmps = p[Keys.USE_RTMPS] ?: false,
                    useBackupServer = p[Keys.USE_BACKUP_SERVER] ?: false,
                    streamKey = p[Keys.STREAM_KEY] ?: "",
                    streamTitle = p[Keys.STREAM_TITLE] ?: "Mobile Gaming Live — Zro live",
                    streamDescription = p[Keys.STREAM_DESC] ?: "Streaming live gameplay with squad voice powered by Zro live.",
                    thumbnailUri = p[Keys.THUMBNAIL_URI]?.takeIf { it.isNotBlank() },
                    visibility = StreamVisibility.fromName(p[Keys.VISIBILITY]),
                    preset = StreamPreset.fromName(p[Keys.PRESET]),
                    resolution = VideoResolution.fromName(p[Keys.RESOLUTION]),
                    fps = p[Keys.FPS] ?: 30,
                    bitrateKbps = p[Keys.BITRATE_KBPS] ?: 4500,
                    adaptiveBitrate = p[Keys.ADAPTIVE_BITRATE] ?: true,
                    encoder = EncoderPreference.entries.firstOrNull { it.name == p[Keys.ENCODER] } ?: EncoderPreference.HARDWARE,
                    orientation = StreamOrientation.entries.firstOrNull { it.name == p[Keys.ORIENTATION] } ?: StreamOrientation.LANDSCAPE,
                    streamDelaySec = p[Keys.STREAM_DELAY] ?: 0,
                    captureMode = effectiveCaptureMode,
                    fullScreenExplicitlyEnabled = explicitFullScreen,
                    screenCaptureName = p[Keys.SCREEN_CAPTURE_NAME]?.takeIf { it.isNotBlank() } ?: "Gameplay Capture",
                    youtubeVideoId = p[Keys.YT_VIDEO_ID] ?: "",
                    youtubeApiKeyOrToken = p[Keys.YT_API_TOKEN] ?: "",
                    chatEnabled = p[Keys.CHAT_ENABLED] ?: true,
                    chatVisible = p[Keys.CHAT_VISIBLE] ?: true,
                    chatNotifications = p[Keys.CHAT_NOTIFS] ?: true,
                    lowDataMode = p[Keys.LOW_DATA_MODE] ?: false,
                    broadcastMode = LiveBroadcastMode.fromName(p[Keys.BROADCAST_MODE]),
                    landscapePreset = ModeStreamPreset(
                        resolution = VideoResolution.fromName(p[Keys.LANDSCAPE_RES] ?: p[Keys.RESOLUTION]),
                        fps = p[Keys.LANDSCAPE_FPS] ?: (p[Keys.FPS] ?: 30),
                        bitrateKbps = p[Keys.LANDSCAPE_BITRATE] ?: (p[Keys.BITRATE_KBPS] ?: 4500)
                    ),
                    shortsPreset = ModeStreamPreset(
                        resolution = VideoResolution.fromName(p[Keys.SHORTS_RES]),
                        fps = p[Keys.SHORTS_FPS] ?: 30,
                        bitrateKbps = p[Keys.SHORTS_BITRATE] ?: 4500
                    ),
                    dualPreset = ModeStreamPreset(
                        resolution = VideoResolution.fromName(p[Keys.DUAL_RES]),
                        fps = p[Keys.DUAL_FPS] ?: 30,
                        bitrateKbps = p[Keys.DUAL_BITRATE] ?: 3500
                    ),
                    shortsRtmpUrl = p[Keys.SHORTS_RTMP_URL] ?: "",
                    shortsStreamKey = p[Keys.SHORTS_STREAM_KEY] ?: ""
                ),
                audio = AudioSettings(
                    micEnabled = p[Keys.MIC_ENABLED] ?: true,
                    gameAudioEnabled = p[Keys.GAME_ENABLED] ?: true,
                    teamVoiceEnabled = p[Keys.TEAM_ENABLED] ?: true,
                    teamVoiceToLive = p[Keys.TEAM_VOICE_TO_LIVE] ?: false,
                    musicEnabled = p[Keys.MUSIC_ENABLED] ?: false,
                    musicVolume = (p[Keys.MUSIC_VOL] ?: 0.65f).coerceIn(0f, 1f),
                    micVolume = p[Keys.MIC_VOL] ?: 0.88f,
                    gameVolume = p[Keys.GAME_VOL] ?: 0.65f,
                    teamVolume = p[Keys.TEAM_VOL] ?: 0.85f,
                    masterVolume = p[Keys.MASTER_VOL] ?: 1.0f,
                    stereoOutput = p[Keys.STEREO] ?: true,
                    audioBitrateKbps = AudioSettings.clampAudioBitrateKbps(p[Keys.AUDIO_BITRATE_KBPS] ?: AudioSettings.DEFAULT_AUDIO_BITRATE_KBPS),
                    echoCancellation = p[Keys.AEC] ?: true,
                    automaticGainControl = p[Keys.AGC] ?: true,
                    noiseSuppression = p[Keys.NS] ?: true,
                    windNoiseReduction = p[Keys.WIND] ?: true,
                    windReductionStrength = p[Keys.WIND_STRENGTH] ?: 0.60f,
                    voiceClarityEnhancement = p[Keys.CLARITY] ?: true,
                    noiseGateEnabled = p[Keys.GATE] ?: true,
                    noiseGateThresholdDb = p[Keys.GATE_DB] ?: -42f,
                    micSensitivity = p[Keys.MIC_SENSITIVITY] ?: 1.0f,
                    voiceIsolationStrength = p[Keys.VOICE_ISOLATION] ?: 0.55f,
                    ambientNoiseReduction = p[Keys.AMBIENT_REDUCTION] ?: 0.50f,
                    closeVoiceFocusEnabled = p[Keys.CLOSE_VOICE_FOCUS] ?: false,
                    noiseCancellationLevel = NoiseCancellationLevel.fromName(p[Keys.NC_LEVEL]),
                    outputRoute = AudioOutputRoute.entries.firstOrNull { it.name == p[Keys.AUDIO_ROUTE] } ?: AudioOutputRoute.AUTO
                ),
                overlay = OverlaySettings(
                    enabled = p[Keys.OVERLAY_ENABLED] ?: false,
                    opacity = p[Keys.OVERLAY_OPACITY] ?: 0.90f,
                    iconSize = OverlayIconSize.fromName(p[Keys.OVERLAY_SIZE]),
                    shape = OverlayIconShape.fromName(p[Keys.OVERLAY_SHAPE]),
                    customSizeDp = (p[Keys.OVERLAY_CUSTOM_SIZE_DP] ?: 52).coerceIn(36, 88),
                    customWidthDp = (p[Keys.OVERLAY_CUSTOM_WIDTH_DP] ?: 68).coerceIn(48, 120),
                    customHeightDp = (p[Keys.OVERLAY_CUSTOM_HEIGHT_DP] ?: 44).coerceIn(34, 80),
                    customLogoUri = p[Keys.OVERLAY_CUSTOM_LOGO_URI]?.takeIf { it.isNotBlank() },
                    position = OverlayCorner.entries.firstOrNull { it.name == p[Keys.OVERLAY_POS] } ?: OverlayCorner.TOP_RIGHT,
                    showChatBubble = p[Keys.OVERLAY_CHAT_BUBBLE] ?: true,
                    showQuickControls = p[Keys.OVERLAY_QUICK_CONTROLS] ?: true,
                    chatFontSize = OverlayChatFontSize.fromName(p[Keys.OVERLAY_CHAT_FONT_SIZE]),
                    hideFloatingFromStream = p[Keys.OVERLAY_HIDE_FROM_STREAM] ?: true
                ),
                notifications = NotificationSettings(
                    liveNotificationEnabled = p[Keys.NOTIF_LIVE] ?: true,
                    showStreamTimer = p[Keys.NOTIF_TIMER] ?: true,
                    connectionAlerts = p[Keys.NOTIF_CONN] ?: true,
                    teammateAlerts = p[Keys.NOTIF_TEAM] ?: true
                ),
                performance = PerformanceSettings(
                    profile = PerformanceProfile.fromName(p[Keys.PERF_PROFILE]),
                    lowRamMode = p[Keys.PERF_LOW_RAM] ?: false,
                    reduceAnimationsDuringGameplay = p[Keys.PERF_REDUCE_ANIM] ?: true,
                    batteryOptimizationHint = p[Keys.PERF_BATTERY] ?: true,
                    temperatureMonitoring = p[Keys.PERF_TEMP] ?: true,
                    autoThermalQualityStepDown = p[Keys.PERF_THERMAL_STEP] ?: true,
                    autoThermalFpsStepDown = p[Keys.PERF_THERMAL_FPS_STEP] ?: true,
                    thermalThresholdCelsius = (p[Keys.PERF_THERMAL_THRESHOLD] ?: 42.0f).coerceIn(38f, 48f)
                ),
                general = GeneralSettings(
                    language = p[Keys.LANGUAGE] ?: "English",
                    themeStyle = ZroThemeStyle.entries.firstOrNull { it.name == p[Keys.THEME_STYLE] } ?: ZroThemeStyle.OBSIDIAN,
                    onboardingCompleted = p[Keys.ONBOARDING_DONE] ?: false,
                    guestModeSelected = p[Keys.GUEST_MODE_SELECTED] ?: false,
                    customWebClientId = com.example.auth.ZroGoogleAuthManager.sanitizeCustomWebClientId(
                        p[Keys.CUSTOM_WEB_CLIENT_ID] ?: ""
                    )
                )
            )
        }

    val localSessionsFlow: Flow<List<StreamSessionDoc>> = context.zroDataStore.data
        .catch { emit(androidx.datastore.preferences.core.emptyPreferences()) }
        .map { p -> parseLocalSessions(p[Keys.LOCAL_SESSIONS_JSON]) }

    suspend fun appendLocalSession(session: StreamSessionDoc) {
        upsertLocalSession(session)
    }

    /**
     * Upserts a broadcast session by its unique sessionId so reconnecting after a crash
     * or disconnect updates the exact same broadcast instead of creating duplicates.
     */
    suspend fun upsertLocalSession(session: StreamSessionDoc) {
        context.zroDataStore.edit { p ->
            val current = parseLocalSessions(p[Keys.LOCAL_SESSIONS_JSON]).toMutableList()
            val existingIdx = current.indexOfFirst { it.id == session.id && session.id.isNotBlank() }
            if (existingIdx >= 0) {
                val prev = current[existingIdx]
                val merged = session.copy(
                    durationSec = maxOf(prev.durationSec, session.durationSec),
                    peakBitrateKbps = maxOf(prev.peakBitrateKbps, session.peakBitrateKbps),
                    startedAtEpochMs = if (prev.startedAtEpochMs > 0L) prev.startedAtEpochMs else session.startedAtEpochMs
                )
                current.removeAt(existingIdx)
                current.add(0, merged)
            } else {
                current.add(0, session)
            }
            val trimmed = current.take(30)
            p[Keys.LOCAL_SESSIONS_JSON] = serializeLocalSessions(trimmed)
        }
    }

    suspend fun deleteLocalSession(sessionId: String) {
        context.zroDataStore.edit { p ->
            val current = parseLocalSessions(p[Keys.LOCAL_SESSIONS_JSON])
                .filterNot { it.id == sessionId }
            p[Keys.LOCAL_SESSIONS_JSON] = serializeLocalSessions(current)
        }
    }

    // --- CRASH RECOVERY SNAPSHOT (NEVER STORES STREAM KEY IN CLEAR LOGS) ---

    val activeLiveSnapshotFlow: Flow<ActiveLiveSessionSnapshot?> = context.zroDataStore.data
        .catch { emit(androidx.datastore.preferences.core.emptyPreferences()) }
        .map { p -> parseActiveLiveSnapshot(p[Keys.ACTIVE_LIVE_SNAPSHOT_JSON]) }

    suspend fun saveActiveLiveSnapshot(snapshot: ActiveLiveSessionSnapshot) {
        context.zroDataStore.edit { p ->
            p[Keys.ACTIVE_LIVE_SNAPSHOT_JSON] = serializeActiveLiveSnapshot(snapshot)
        }
    }

    suspend fun markActiveLiveCleanlyEnded() {
        context.zroDataStore.edit { p ->
            val cur = parseActiveLiveSnapshot(p[Keys.ACTIVE_LIVE_SNAPSHOT_JSON])
            if (cur != null) {
                p[Keys.ACTIVE_LIVE_SNAPSHOT_JSON] = serializeActiveLiveSnapshot(
                    cur.copy(cleanlyEnded = true, lastUpdatedEpochMs = System.currentTimeMillis())
                )
            }
        }
    }

    suspend fun clearActiveLiveSnapshot() {
        context.zroDataStore.edit { p ->
            p.remove(Keys.ACTIVE_LIVE_SNAPSHOT_JSON)
        }
    }

    // --- SAVED LIVE CONFIGURATION PROFILES ---

    val savedLiveProfilesFlow: Flow<List<SavedLiveConfigProfile>> = context.zroDataStore.data
        .catch { emit(androidx.datastore.preferences.core.emptyPreferences()) }
        .map { p -> parseSavedProfiles(p[Keys.SAVED_LIVE_PROFILES_JSON]) }

    suspend fun saveLiveConfigProfile(profile: SavedLiveConfigProfile) {
        context.zroDataStore.edit { p ->
            val current = parseSavedProfiles(p[Keys.SAVED_LIVE_PROFILES_JSON]).toMutableList()
            val idx = current.indexOfFirst { it.id == profile.id }
            if (idx >= 0) current.removeAt(idx)
            current.add(0, profile)
            p[Keys.SAVED_LIVE_PROFILES_JSON] = serializeSavedProfiles(current.take(20))
        }
    }

    suspend fun deleteLiveConfigProfile(profileId: String) {
        context.zroDataStore.edit { p ->
            val current = parseSavedProfiles(p[Keys.SAVED_LIVE_PROFILES_JSON])
                .filterNot { it.id == profileId }
            p[Keys.SAVED_LIVE_PROFILES_JSON] = serializeSavedProfiles(current)
        }
    }

    suspend fun saveStreamSettings(s: StreamSettings) {
        context.zroDataStore.edit { p ->
            p[Keys.STREAM_PLATFORM] = s.platform.name
            p[Keys.RTMP_URL] = s.rtmpUrl
            p[Keys.BACKUP_RTMP_URL] = s.backupRtmpUrl
            p[Keys.USE_RTMPS] = s.useRtmps
            p[Keys.USE_BACKUP_SERVER] = s.useBackupServer
            p[Keys.STREAM_KEY] = s.streamKey
            p[Keys.STREAM_TITLE] = s.streamTitle
            p[Keys.STREAM_DESC] = s.streamDescription
            p[Keys.THUMBNAIL_URI] = s.thumbnailUri ?: ""
            p[Keys.VISIBILITY] = s.visibility.name
            p[Keys.PRESET] = s.preset.name
            p[Keys.RESOLUTION] = s.resolution.name
            p[Keys.FPS] = s.fps
            p[Keys.BITRATE_KBPS] = s.bitrateKbps
            p[Keys.ADAPTIVE_BITRATE] = s.adaptiveBitrate
            p[Keys.ENCODER] = s.encoder.name
            p[Keys.ORIENTATION] = s.orientation.name
            p[Keys.STREAM_DELAY] = s.streamDelaySec
            p[Keys.CAPTURE_MODE] = s.captureMode.name
            p[Keys.FULL_SCREEN_EXPLICIT] = s.fullScreenExplicitlyEnabled
            p[Keys.SCREEN_CAPTURE_NAME] = s.screenCaptureName.trim().ifBlank { "Gameplay Capture" }
            p[Keys.YT_VIDEO_ID] = s.youtubeVideoId
            p[Keys.YT_API_TOKEN] = s.youtubeApiKeyOrToken
            p[Keys.CHAT_ENABLED] = s.chatEnabled
            p[Keys.CHAT_VISIBLE] = s.chatVisible
            p[Keys.CHAT_NOTIFS] = s.chatNotifications
            p[Keys.LOW_DATA_MODE] = s.lowDataMode
            val synced = s.withSyncedActiveModePreset()
            p[Keys.BROADCAST_MODE] = synced.broadcastMode.name
            p[Keys.LANDSCAPE_RES] = synced.landscapePreset.resolution.name
            p[Keys.LANDSCAPE_FPS] = synced.landscapePreset.fps
            p[Keys.LANDSCAPE_BITRATE] = synced.landscapePreset.bitrateKbps
            p[Keys.SHORTS_RES] = synced.shortsPreset.resolution.name
            p[Keys.SHORTS_FPS] = synced.shortsPreset.fps
            p[Keys.SHORTS_BITRATE] = synced.shortsPreset.bitrateKbps
            p[Keys.DUAL_RES] = synced.dualPreset.resolution.name
            p[Keys.DUAL_FPS] = synced.dualPreset.fps
            p[Keys.DUAL_BITRATE] = synced.dualPreset.bitrateKbps
            p[Keys.SHORTS_RTMP_URL] = synced.shortsRtmpUrl
            p[Keys.SHORTS_STREAM_KEY] = synced.shortsStreamKey
        }
    }

    suspend fun saveAudioSettings(a: AudioSettings) {
        context.zroDataStore.edit { p ->
            p[Keys.MIC_ENABLED] = a.micEnabled
            p[Keys.GAME_ENABLED] = a.gameAudioEnabled
            p[Keys.TEAM_ENABLED] = a.teamVoiceEnabled
            p[Keys.TEAM_VOICE_TO_LIVE] = a.teamVoiceToLive
            p[Keys.MUSIC_ENABLED] = a.musicEnabled
            p[Keys.MUSIC_VOL] = a.musicVolume.coerceIn(0f, 1f)
            p[Keys.MIC_VOL] = a.micVolume
            p[Keys.GAME_VOL] = a.gameVolume
            p[Keys.TEAM_VOL] = a.teamVolume
            p[Keys.MASTER_VOL] = a.masterVolume
            p[Keys.STEREO] = a.stereoOutput
            p[Keys.AUDIO_BITRATE_KBPS] = a.clampedAudioBitrateKbps()
            p[Keys.AEC] = a.echoCancellation
            p[Keys.AGC] = a.automaticGainControl
            p[Keys.NS] = a.noiseSuppression
            p[Keys.WIND] = a.windNoiseReduction
            p[Keys.WIND_STRENGTH] = a.windReductionStrength
            p[Keys.CLARITY] = a.voiceClarityEnhancement
            p[Keys.GATE] = a.noiseGateEnabled
            p[Keys.GATE_DB] = a.noiseGateThresholdDb
            p[Keys.MIC_SENSITIVITY] = a.micSensitivity
            p[Keys.VOICE_ISOLATION] = a.voiceIsolationStrength
            p[Keys.AMBIENT_REDUCTION] = a.ambientNoiseReduction
            p[Keys.CLOSE_VOICE_FOCUS] = a.closeVoiceFocusEnabled
            p[Keys.NC_LEVEL] = a.noiseCancellationLevel.name
            p[Keys.AUDIO_ROUTE] = a.outputRoute.name
        }
    }

    val studioWorkspaceFlow: Flow<StudioWorkspaceState> = context.zroDataStore.data
        .catch { emit(androidx.datastore.preferences.core.emptyPreferences()) }
        .map { p -> StudioPersistence.deserializeWorkspace(p[Keys.STUDIO_WORKSPACE_JSON], verticalDefault = false) }

    private fun workspaceKeyFor(mode: LiveBroadcastMode) = when (mode) {
        LiveBroadcastMode.LANDSCAPE_16_9 -> Keys.STUDIO_WORKSPACE_JSON
        LiveBroadcastMode.SHORTS_9_16 -> Keys.STUDIO_WORKSPACE_SHORTS_JSON
        LiveBroadcastMode.DUAL_LIVE -> Keys.STUDIO_WORKSPACE_DUAL_JSON
    }

    private fun backupKeyFor(mode: LiveBroadcastMode) = when (mode) {
        LiveBroadcastMode.LANDSCAPE_16_9 -> Keys.STUDIO_PREVIOUS_BACKUP_JSON
        LiveBroadcastMode.SHORTS_9_16 -> Keys.STUDIO_PREVIOUS_BACKUP_SHORTS_JSON
        LiveBroadcastMode.DUAL_LIVE -> Keys.STUDIO_PREVIOUS_BACKUP_DUAL_JSON
    }

    private fun authorizedKeyFor(mode: LiveBroadcastMode) = when (mode) {
        LiveBroadcastMode.LANDSCAPE_16_9 -> Keys.AUTHORIZED_LAYOUT_JSON
        LiveBroadcastMode.SHORTS_9_16 -> Keys.AUTHORIZED_LAYOUT_SHORTS_JSON
        LiveBroadcastMode.DUAL_LIVE -> Keys.AUTHORIZED_LAYOUT_DUAL_JSON
    }

    suspend fun loadStudioWorkspaceForMode(mode: LiveBroadcastMode): StudioWorkspaceState {
        val prefs = context.zroDataStore.data.first()
        val key = workspaceKeyFor(mode)
        return StudioPersistence.deserializeWorkspace(prefs[key], verticalDefault = mode.isVertical)
    }

    suspend fun saveStudioWorkspace(state: StudioWorkspaceState, mode: LiveBroadcastMode = LiveBroadcastMode.LANDSCAPE_16_9) {
        val key = workspaceKeyFor(mode)
        context.zroDataStore.edit { p ->
            p[key] = StudioPersistence.serializeWorkspace(state)
        }
    }

    suspend fun savePreviousStudioBackup(state: StudioWorkspaceState, mode: LiveBroadcastMode = LiveBroadcastMode.LANDSCAPE_16_9) {
        val key = backupKeyFor(mode)
        context.zroDataStore.edit { p ->
            p[key] = StudioPersistence.serializeWorkspace(state)
        }
    }

    suspend fun restorePreviousStudioBackup(mode: LiveBroadcastMode = LiveBroadcastMode.LANDSCAPE_16_9): StudioWorkspaceState? {
        val prefs = context.zroDataStore.data.first()
        val key = backupKeyFor(mode)
        val raw = prefs[key] ?: return null
        val restored = StudioPersistence.deserializeWorkspace(raw, verticalDefault = mode.isVertical)
        saveStudioWorkspace(restored, mode)
        return restored
    }

    suspend fun saveAuthorizedDeviceLayout(
        state: StudioWorkspaceState,
        mode: LiveBroadcastMode = LiveBroadcastMode.LANDSCAPE_16_9
    ) {
        val serialized = StudioPersistence.serializeWorkspace(state)
        val authKey = authorizedKeyFor(mode)
        val wsKey = workspaceKeyFor(mode)
        context.zroDataStore.edit { p ->
            p[authKey] = serialized
            p[wsKey] = serialized
        }
    }

    suspend fun loadAuthorizedDeviceLayout(
        mode: LiveBroadcastMode = LiveBroadcastMode.LANDSCAPE_16_9
    ): StudioWorkspaceState? {
        val prefs = context.zroDataStore.data.first()
        val authKey = authorizedKeyFor(mode)
        val wsKey = workspaceKeyFor(mode)
        val raw = prefs[authKey] ?: prefs[wsKey] ?: return null
        return StudioPersistence.deserializeWorkspace(raw, verticalDefault = mode.isVertical)
    }

    suspend fun saveOverlaySettings(o: OverlaySettings) {
        context.zroDataStore.edit { p ->
            p[Keys.OVERLAY_ENABLED] = o.enabled
            p[Keys.OVERLAY_OPACITY] = o.opacity
            p[Keys.OVERLAY_SIZE] = o.iconSize.name
            p[Keys.OVERLAY_SHAPE] = o.shape.name
            p[Keys.OVERLAY_CUSTOM_SIZE_DP] = o.customSizeDp.coerceIn(36, 88)
            p[Keys.OVERLAY_CUSTOM_WIDTH_DP] = o.customWidthDp.coerceIn(48, 120)
            p[Keys.OVERLAY_CUSTOM_HEIGHT_DP] = o.customHeightDp.coerceIn(34, 80)
            p[Keys.OVERLAY_CUSTOM_LOGO_URI] = o.customLogoUri ?: ""
            p[Keys.OVERLAY_POS] = o.position.name
            p[Keys.OVERLAY_CHAT_BUBBLE] = o.showChatBubble
            p[Keys.OVERLAY_QUICK_CONTROLS] = o.showQuickControls
            p[Keys.OVERLAY_CHAT_FONT_SIZE] = o.chatFontSize.name
            p[Keys.OVERLAY_HIDE_FROM_STREAM] = o.hideFloatingFromStream
        }
    }

    suspend fun saveNotificationSettings(n: NotificationSettings) {
        context.zroDataStore.edit { p ->
            p[Keys.NOTIF_LIVE] = n.liveNotificationEnabled
            p[Keys.NOTIF_TIMER] = n.showStreamTimer
            p[Keys.NOTIF_CONN] = n.connectionAlerts
            p[Keys.NOTIF_TEAM] = n.teammateAlerts
        }
    }

    suspend fun savePerformanceSettings(perf: PerformanceSettings) {
        context.zroDataStore.edit { p ->
            p[Keys.PERF_PROFILE] = perf.profile.name
            p[Keys.PERF_LOW_RAM] = perf.lowRamMode
            p[Keys.PERF_REDUCE_ANIM] = perf.reduceAnimationsDuringGameplay
            p[Keys.PERF_BATTERY] = perf.batteryOptimizationHint
            p[Keys.PERF_TEMP] = perf.temperatureMonitoring
            p[Keys.PERF_THERMAL_STEP] = perf.autoThermalQualityStepDown
            p[Keys.PERF_THERMAL_FPS_STEP] = perf.autoThermalFpsStepDown
            p[Keys.PERF_THERMAL_THRESHOLD] = perf.thermalThresholdCelsius.coerceIn(38f, 48f)
        }
    }

    suspend fun saveGeneralSettings(g: GeneralSettings) {
        context.zroDataStore.edit { p ->
            p[Keys.LANGUAGE] = g.language
            p[Keys.THEME_STYLE] = g.themeStyle.name
            p[Keys.ONBOARDING_DONE] = g.onboardingCompleted
            p[Keys.GUEST_MODE_SELECTED] = g.guestModeSelected
            p[Keys.CUSTOM_WEB_CLIENT_ID] =
                com.example.auth.ZroGoogleAuthManager.sanitizeCustomWebClientId(g.customWebClientId)
        }
    }

    private fun parseLocalSessions(raw: String?): List<StreamSessionDoc> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        StreamSessionDoc(
                            id = obj.optString("id", "local_$i"),
                            userId = obj.optString("userId", "guest"),
                            title = obj.optString("title", "Live Broadcast"),
                            visibility = obj.optString("visibility", "PUBLIC"),
                            resolutionLabel = obj.optString("resolutionLabel", "720p"),
                            fps = obj.optLong("fps", 30L),
                            bitrateKbps = obj.optLong("bitrateKbps", 4500L),
                            durationSec = obj.optLong("durationSec", 0L),
                            droppedFrames = obj.optLong("droppedFrames", 0L),
                            peakBitrateKbps = obj.optLong("peakBitrateKbps", 0L),
                            status = obj.optString("status", "ENDED"),
                            platformLabel = obj.optString("platformLabel", "RTMP Live"),
                            rtmpUrl = obj.optString("rtmpUrl", ""),
                            sceneSlotName = obj.optString("sceneSlotName", "SCENE_1"),
                            startedAtEpochMs = obj.optLong("startedAtEpochMs", 0L)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun serializeLocalSessions(sessions: List<StreamSessionDoc>): String {
        val arr = JSONArray()
        sessions.forEach { s ->
            arr.put(
                JSONObject().apply {
                    put("id", s.id)
                    put("userId", s.userId)
                    put("title", s.title)
                    put("visibility", s.visibility)
                    put("resolutionLabel", s.resolutionLabel)
                    put("fps", s.fps)
                    put("bitrateKbps", s.bitrateKbps)
                    put("durationSec", s.durationSec)
                    put("droppedFrames", s.droppedFrames)
                    put("peakBitrateKbps", s.peakBitrateKbps)
                    put("status", s.status)
                    put("platformLabel", s.platformLabel)
                    put("rtmpUrl", s.rtmpUrl)
                    put("sceneSlotName", s.sceneSlotName)
                    put("startedAtEpochMs", s.startedAtEpochMs)
                }
            )
        }
        return arr.toString()
    }

    private fun parseActiveLiveSnapshot(raw: String?): ActiveLiveSessionSnapshot? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val obj = JSONObject(raw)
            val id = obj.optString("sessionId", "")
            if (id.isBlank()) return null
            ActiveLiveSessionSnapshot(
                sessionId = id,
                title = obj.optString("title", "Live Broadcast"),
                rtmpUrl = obj.optString("rtmpUrl", ""),
                platformLabel = obj.optString("platformLabel", "RTMP Live"),
                resolutionName = obj.optString("resolutionName", "HD_720P"),
                fps = obj.optInt("fps", 30),
                bitrateKbps = obj.optInt("bitrateKbps", 4500),
                activeSceneSlotName = obj.optString("activeSceneSlotName", "SCENE_1"),
                startedAtEpochMs = obj.optLong("startedAtEpochMs", 0L),
                lastUpdatedEpochMs = obj.optLong("lastUpdatedEpochMs", 0L),
                durationSec = obj.optLong("durationSec", 0L),
                cleanlyEnded = obj.optBoolean("cleanlyEnded", false),
                lastError = obj.optString("lastError", "").takeIf { it.isNotBlank() }
            )
        }.getOrNull()
    }

    private fun serializeActiveLiveSnapshot(s: ActiveLiveSessionSnapshot): String {
        return JSONObject().apply {
            put("sessionId", s.sessionId)
            put("title", s.title)
            put("rtmpUrl", s.rtmpUrl)
            put("platformLabel", s.platformLabel)
            put("resolutionName", s.resolutionName)
            put("fps", s.fps)
            put("bitrateKbps", s.bitrateKbps)
            put("activeSceneSlotName", s.activeSceneSlotName)
            put("startedAtEpochMs", s.startedAtEpochMs)
            put("lastUpdatedEpochMs", s.lastUpdatedEpochMs)
            put("durationSec", s.durationSec)
            put("cleanlyEnded", s.cleanlyEnded)
            put("lastError", s.lastError ?: "")
        }.toString()
    }

    private fun parseSavedProfiles(raw: String?): List<SavedLiveConfigProfile> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        SavedLiveConfigProfile(
                            id = obj.optString("id", "profile_$i"),
                            name = obj.optString("name", "Saved Profile"),
                            title = obj.optString("title", "Live Broadcast"),
                            rtmpUrl = obj.optString("rtmpUrl", ""),
                            platformLabel = obj.optString("platformLabel", "RTMP Live"),
                            resolutionName = obj.optString("resolutionName", "HD_720P"),
                            fps = obj.optInt("fps", 30),
                            bitrateKbps = obj.optInt("bitrateKbps", 4500),
                            sceneSlotName = obj.optString("sceneSlotName", "SCENE_1"),
                            updatedAtEpochMs = obj.optLong("updatedAtEpochMs", 0L)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun serializeSavedProfiles(profiles: List<SavedLiveConfigProfile>): String {
        val arr = JSONArray()
        profiles.forEach { p ->
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("title", p.title)
                    put("rtmpUrl", p.rtmpUrl)
                    put("platformLabel", p.platformLabel)
                    put("resolutionName", p.resolutionName)
                    put("fps", p.fps)
                    put("bitrateKbps", p.bitrateKbps)
                    put("sceneSlotName", p.sceneSlotName)
                    put("updatedAtEpochMs", p.updatedAtEpochMs)
                }
            )
        }
        return arr.toString()
    }

    // --- PERMANENT SECRET PROFILE ID, DEVICE BINDING & MULTI-CHANNEL YOUTUBE STATE ---

    data class LocalIdentityState(
        val secretProfileId: String = "",
        val deviceInstallationId: String = "",
        val cloudBoundDeviceId: String = "",
        val lastCloudBackupEpochMs: Long = 0L
    )

    val localIdentityFlow: Flow<LocalIdentityState> = context.zroDataStore.data
        .catch { emit(androidx.datastore.preferences.core.emptyPreferences()) }
        .map { p ->
            LocalIdentityState(
                secretProfileId = p[Keys.SECRET_PROFILE_ID] ?: "",
                deviceInstallationId = p[Keys.DEVICE_INSTALLATION_ID] ?: "",
                cloudBoundDeviceId = p[Keys.BOUND_DEVICE_ID] ?: "",
                lastCloudBackupEpochMs = p[Keys.LAST_CLOUD_BACKUP_MS] ?: 0L
            )
        }

    val youTubeChannelsFlow: Flow<List<YouTubeChannelProfile>> = context.zroDataStore.data
        .catch { emit(androidx.datastore.preferences.core.emptyPreferences()) }
        .map { p -> parseYouTubeChannels(p[Keys.YT_CHANNELS_JSON]) }

    val activeYouTubeChannelIdFlow: Flow<String> = context.zroDataStore.data
        .catch { emit(androidx.datastore.preferences.core.emptyPreferences()) }
        .map { p -> p[Keys.ACTIVE_YT_CHANNEL_ID] ?: "" }

    val channelConfigsFlow: Flow<Map<String, ChannelSavedConfig>> = context.zroDataStore.data
        .catch { emit(androidx.datastore.preferences.core.emptyPreferences()) }
        .map { p -> parseChannelConfigs(p[Keys.CHANNEL_CONFIGS_JSON]) }

    suspend fun getOrCreateDeviceInstallationId(): String {
        val prefs = context.zroDataStore.data.first()
        val existing = prefs[Keys.DEVICE_INSTALLATION_ID].orEmpty()
        if (existing.isNotBlank()) return existing
        val generated = SecretProfileIdUtils.generateDeviceInstallationId()
        context.zroDataStore.edit { p ->
            if (p[Keys.DEVICE_INSTALLATION_ID].isNullOrBlank()) {
                p[Keys.DEVICE_INSTALLATION_ID] = generated
            }
        }
        return context.zroDataStore.data.first()[Keys.DEVICE_INSTALLATION_ID] ?: generated
    }

    suspend fun getOrCreateSecretProfileId(overrideFromCloud: String? = null): String {
        val prefs = context.zroDataStore.data.first()
        val current = prefs[Keys.SECRET_PROFILE_ID].orEmpty()
        val candidate = overrideFromCloud?.trim().takeIf { !it.isNullOrBlank() && SecretProfileIdUtils.isValidSecretProfileId(it) }
        if (candidate != null && candidate != current) {
            context.zroDataStore.edit { p -> p[Keys.SECRET_PROFILE_ID] = candidate }
            return candidate
        }
        if (current.isNotBlank() && SecretProfileIdUtils.isValidSecretProfileId(current)) {
            return current
        }
        val generated = SecretProfileIdUtils.generatePermanentId()
        context.zroDataStore.edit { p ->
            if (p[Keys.SECRET_PROFILE_ID].isNullOrBlank()) {
                p[Keys.SECRET_PROFILE_ID] = generated
            }
        }
        return context.zroDataStore.data.first()[Keys.SECRET_PROFILE_ID] ?: generated
    }

    suspend fun saveCloudSyncMetadata(
        boundDeviceId: String? = null,
        lastBackupEpochMs: Long? = null
    ) {
        context.zroDataStore.edit { p ->
            if (!boundDeviceId.isNullOrBlank()) {
                p[Keys.BOUND_DEVICE_ID] = boundDeviceId
            }
            if (lastBackupEpochMs != null && lastBackupEpochMs > 0L) {
                p[Keys.LAST_CLOUD_BACKUP_MS] = lastBackupEpochMs
            }
        }
    }

    suspend fun saveYouTubeChannels(channels: List<YouTubeChannelProfile>) {
        context.zroDataStore.edit { p ->
            p[Keys.YT_CHANNELS_JSON] = serializeYouTubeChannels(channels)
        }
    }

    suspend fun saveActiveYouTubeChannelId(channelId: String) {
        context.zroDataStore.edit { p ->
            p[Keys.ACTIVE_YT_CHANNEL_ID] = channelId
        }
    }

    suspend fun saveChannelConfig(config: ChannelSavedConfig) {
        if (config.channelId.isBlank()) return
        context.zroDataStore.edit { p ->
            val map = parseChannelConfigs(p[Keys.CHANNEL_CONFIGS_JSON]).toMutableMap()
            map[config.channelId] = config
            p[Keys.CHANNEL_CONFIGS_JSON] = serializeChannelConfigs(map)
        }
    }

    suspend fun saveAllChannelConfigs(configs: Map<String, ChannelSavedConfig>) {
        context.zroDataStore.edit { p ->
            p[Keys.CHANNEL_CONFIGS_JSON] = serializeChannelConfigs(configs)
        }
    }

    val youTubeChannelTokensFlow: Flow<Map<String, String>> = context.zroDataStore.data
        .catch { emit(androidx.datastore.preferences.core.emptyPreferences()) }
        .map { p -> parseYouTubeChannelTokens(p[Keys.YT_CHANNEL_TOKENS_JSON]) }

    suspend fun saveYouTubeChannelToken(channelId: String, accessToken: String) {
        if (channelId.isBlank() || accessToken.isBlank()) return
        context.zroDataStore.edit { p ->
            val map = parseYouTubeChannelTokens(p[Keys.YT_CHANNEL_TOKENS_JSON]).toMutableMap()
            map[channelId] = accessToken
            p[Keys.YT_CHANNEL_TOKENS_JSON] = serializeYouTubeChannelTokens(map)
        }
    }

    suspend fun getYouTubeChannelToken(channelId: String): String? {
        if (channelId.isBlank()) return null
        val prefs = context.zroDataStore.data.first()
        return parseYouTubeChannelTokens(prefs[Keys.YT_CHANNEL_TOKENS_JSON])[channelId]?.takeIf { it.isNotBlank() }
    }

    suspend fun removeYouTubeChannelToken(channelId: String) {
        if (channelId.isBlank()) return
        context.zroDataStore.edit { p ->
            val map = parseYouTubeChannelTokens(p[Keys.YT_CHANNEL_TOKENS_JSON]).toMutableMap()
            if (map.remove(channelId) != null) {
                p[Keys.YT_CHANNEL_TOKENS_JSON] = serializeYouTubeChannelTokens(map)
            }
        }
    }

    suspend fun removeYouTubeChannel(channelId: String) {
        context.zroDataStore.edit { p ->
            val channels = parseYouTubeChannels(p[Keys.YT_CHANNELS_JSON])
                .filterNot { it.channelId == channelId }
            p[Keys.YT_CHANNELS_JSON] = serializeYouTubeChannels(channels)
            val configs = parseChannelConfigs(p[Keys.CHANNEL_CONFIGS_JSON]).toMutableMap()
            configs.remove(channelId)
            p[Keys.CHANNEL_CONFIGS_JSON] = serializeChannelConfigs(configs)
            val tokens = parseYouTubeChannelTokens(p[Keys.YT_CHANNEL_TOKENS_JSON]).toMutableMap()
            tokens.remove(channelId)
            p[Keys.YT_CHANNEL_TOKENS_JSON] = serializeYouTubeChannelTokens(tokens)
            if (p[Keys.ACTIVE_YT_CHANNEL_ID] == channelId) {
                p[Keys.ACTIVE_YT_CHANNEL_ID] = ""
            }
        }
    }

    suspend fun saveActiveYouTubeBroadcast(broadcastId: String, channelId: String) {
        val cleanBroadcastId = broadcastId.trim()
        val cleanChannelId = channelId.trim()
        if (cleanBroadcastId.isBlank() || cleanChannelId.isBlank()) return
        context.zroDataStore.edit { p ->
            p[Keys.ACTIVE_YT_BROADCAST_ID] = cleanBroadcastId
            p[Keys.ACTIVE_YT_BROADCAST_CHANNEL_ID] = cleanChannelId
        }
    }

    suspend fun getActiveYouTubeBroadcast(): Pair<String, String> {
        val prefs = context.zroDataStore.data.first()
        val bid = prefs[Keys.ACTIVE_YT_BROADCAST_ID].orEmpty().trim()
        val cid = prefs[Keys.ACTIVE_YT_BROADCAST_CHANNEL_ID].orEmpty().trim()
        return bid to cid
    }

    suspend fun clearActiveYouTubeBroadcast() {
        context.zroDataStore.edit { p ->
            p.remove(Keys.ACTIVE_YT_BROADCAST_ID)
            p.remove(Keys.ACTIVE_YT_BROADCAST_CHANNEL_ID)
        }
    }

    suspend fun clearChannelBroadcastId(channelId: String) {
        if (channelId.isBlank()) return
        context.zroDataStore.edit { p ->
            val configs = parseChannelConfigs(p[Keys.CHANNEL_CONFIGS_JSON]).toMutableMap()
            val existing = configs[channelId] ?: return@edit
            if (existing.liveBroadcastId.isNotBlank()) {
                configs[channelId] = existing.copy(liveBroadcastId = "")
                p[Keys.CHANNEL_CONFIGS_JSON] = serializeChannelConfigs(configs)
            }
        }
    }

    /**
     * Serializes user settings, scene workspaces, presets, and multi-channel configurations
     * into a bounded JSON backup payload (strictly excludes any channel email PII).
     */
    suspend fun exportBackupPayloadJson(): String {
        val prefs = context.zroDataStore.data.first()
        val settings = settingsFlow.first()
        val root = JSONObject()
        root.put("schemaVersion", 1)
        root.put("exportedEpochMs", System.currentTimeMillis())

        val streamObj = JSONObject().apply {
            put("platform", settings.stream.platform.name)
            put("rtmpUrl", settings.stream.rtmpUrl)
            put("backupRtmpUrl", settings.stream.backupRtmpUrl)
            put("useRtmps", settings.stream.useRtmps)
            put("useBackupServer", settings.stream.useBackupServer)
            put("streamKey", settings.stream.streamKey)
            put("streamTitle", settings.stream.streamTitle)
            put("streamDescription", settings.stream.streamDescription)
            put("visibility", settings.stream.visibility.name)
            put("preset", settings.stream.preset.name)
            put("resolution", settings.stream.resolution.name)
            put("fps", settings.stream.fps)
            put("bitrateKbps", settings.stream.bitrateKbps)
            put("adaptiveBitrate", settings.stream.adaptiveBitrate)
            put("encoder", settings.stream.encoder.name)
            put("captureMode", settings.stream.captureMode.name)
            put("screenCaptureName", settings.stream.screenCaptureName)
            put("youtubeVideoId", settings.stream.youtubeVideoId)
            put("chatEnabled", settings.stream.chatEnabled)
            put("chatVisible", settings.stream.chatVisible)
            put("lowDataMode", settings.stream.lowDataMode)
            put("broadcastMode", settings.stream.broadcastMode.name)
            put("shortsRtmpUrl", settings.stream.shortsRtmpUrl)
            put("shortsStreamKey", settings.stream.shortsStreamKey)
            put("landscapeRes", settings.stream.landscapePreset.resolution.name)
            put("landscapeFps", settings.stream.landscapePreset.fps)
            put("landscapeBitrate", settings.stream.landscapePreset.bitrateKbps)
            put("shortsRes", settings.stream.shortsPreset.resolution.name)
            put("shortsFps", settings.stream.shortsPreset.fps)
            put("shortsBitrate", settings.stream.shortsPreset.bitrateKbps)
            put("dualRes", settings.stream.dualPreset.resolution.name)
            put("dualFps", settings.stream.dualPreset.fps)
            put("dualBitrate", settings.stream.dualPreset.bitrateKbps)
        }
        root.put("stream", streamObj)

        val audioObj = JSONObject().apply {
            put("micEnabled", settings.audio.micEnabled)
            put("gameAudioEnabled", settings.audio.gameAudioEnabled)
            put("teamVoiceEnabled", settings.audio.teamVoiceEnabled)
            put("teamVoiceToLive", settings.audio.teamVoiceToLive)
            put("musicEnabled", settings.audio.musicEnabled)
            put("musicVolume", settings.audio.musicVolume.toDouble())
            put("micVolume", settings.audio.micVolume.toDouble())
            put("gameVolume", settings.audio.gameVolume.toDouble())
            put("teamVolume", settings.audio.teamVolume.toDouble())
            put("masterVolume", settings.audio.masterVolume.toDouble())
            put("stereoOutput", settings.audio.stereoOutput)
            put("audioBitrateKbps", settings.audio.audioBitrateKbps)
            put("noiseCancellationLevel", settings.audio.noiseCancellationLevel.name)
        }
        root.put("audio", audioObj)

        val overlayObj = JSONObject().apply {
            put("enabled", settings.overlay.enabled)
            put("opacity", settings.overlay.opacity.toDouble())
            put("iconSize", settings.overlay.iconSize.name)
            put("shape", settings.overlay.shape.name)
            put("customSizeDp", settings.overlay.customSizeDp)
            put("position", settings.overlay.position.name)
            put("showChatBubble", settings.overlay.showChatBubble)
            put("showQuickControls", settings.overlay.showQuickControls)
        }
        root.put("overlay", overlayObj)

        val perfObj = JSONObject().apply {
            put("profile", settings.performance.profile.name)
            put("lowRamMode", settings.performance.lowRamMode)
            put("reduceAnimationsDuringGameplay", settings.performance.reduceAnimationsDuringGameplay)
            put("autoThermalQualityStepDown", settings.performance.autoThermalQualityStepDown)
            put("autoThermalFpsStepDown", settings.performance.autoThermalFpsStepDown)
            put("thermalThresholdCelsius", settings.performance.thermalThresholdCelsius.toDouble())
        }
        root.put("performance", perfObj)

        val generalObj = JSONObject().apply {
            put("language", settings.general.language)
            put("themeStyle", settings.general.themeStyle.name)
            val sanitizedWebId =
                com.example.auth.ZroGoogleAuthManager.sanitizeCustomWebClientId(settings.general.customWebClientId)
            if (sanitizedWebId.isNotBlank()) {
                put("customWebClientId", sanitizedWebId)
            }
        }
        root.put("general", generalObj)

        prefs[Keys.STUDIO_WORKSPACE_JSON]?.let { root.put("workspaceLandscape", it) }
        prefs[Keys.STUDIO_WORKSPACE_SHORTS_JSON]?.let { root.put("workspaceShorts", it) }
        prefs[Keys.STUDIO_WORKSPACE_DUAL_JSON]?.let { root.put("workspaceDual", it) }
        prefs[Keys.SAVED_LIVE_PROFILES_JSON]?.let { root.put("savedProfilesJson", it) }
        prefs[Keys.YT_CHANNELS_JSON]?.let { root.put("ytChannelsJson", it) }
        prefs[Keys.ACTIVE_YT_CHANNEL_ID]?.let { root.put("activeYtChannelId", it) }
        prefs[Keys.CHANNEL_CONFIGS_JSON]?.let { root.put("channelConfigsJson", it) }

        return root.toString()
    }

    /**
     * Restores backed-up user settings, scenes, presets, and multi-channel configurations into DataStore.
     */
    suspend fun importBackupPayloadJson(payloadJson: String): Boolean {
        if (payloadJson.isBlank()) return false
        return runCatching {
            val root = JSONObject(payloadJson)
            context.zroDataStore.edit { p ->
                root.optJSONObject("stream")?.let { s ->
                    p[Keys.STREAM_PLATFORM] = s.optString("platform", p[Keys.STREAM_PLATFORM] ?: StreamPlatform.YOUTUBE.name)
                    p[Keys.RTMP_URL] = s.optString("rtmpUrl", "")
                    p[Keys.BACKUP_RTMP_URL] = s.optString("backupRtmpUrl", "")
                    p[Keys.USE_RTMPS] = s.optBoolean("useRtmps", false)
                    p[Keys.USE_BACKUP_SERVER] = s.optBoolean("useBackupServer", false)
                    p[Keys.STREAM_KEY] = s.optString("streamKey", "")
                    p[Keys.STREAM_TITLE] = s.optString("streamTitle", "Mobile Gaming Live — Zro live")
                    p[Keys.STREAM_DESC] = s.optString("streamDescription", "")
                    p[Keys.VISIBILITY] = s.optString("visibility", StreamVisibility.PUBLIC.name)
                    p[Keys.PRESET] = s.optString("preset", StreamPreset.HD_SMOOTH.name)
                    p[Keys.RESOLUTION] = s.optString("resolution", VideoResolution.P1080.name)
                    p[Keys.FPS] = s.optInt("fps", 60)
                    p[Keys.BITRATE_KBPS] = s.optInt("bitrateKbps", 6000)
                    p[Keys.ADAPTIVE_BITRATE] = s.optBoolean("adaptiveBitrate", true)
                    p[Keys.ENCODER] = s.optString("encoder", EncoderPreference.HARDWARE.name)
                    p[Keys.CAPTURE_MODE] = s.optString("captureMode", CaptureMode.FULL_SCREEN.name)
                    p[Keys.SCREEN_CAPTURE_NAME] = s.optString("screenCaptureName", "Gameplay Capture")
                    p[Keys.YT_VIDEO_ID] = s.optString("youtubeVideoId", "")
                    p[Keys.CHAT_ENABLED] = s.optBoolean("chatEnabled", true)
                    p[Keys.CHAT_VISIBLE] = s.optBoolean("chatVisible", true)
                    p[Keys.LOW_DATA_MODE] = s.optBoolean("lowDataMode", false)
                    p[Keys.BROADCAST_MODE] = s.optString("broadcastMode", LiveBroadcastMode.LANDSCAPE_16_9.name)
                    p[Keys.SHORTS_RTMP_URL] = s.optString("shortsRtmpUrl", "")
                    p[Keys.SHORTS_STREAM_KEY] = s.optString("shortsStreamKey", "")
                    s.optString("landscapeRes", "").takeIf { it.isNotBlank() }?.let { p[Keys.LANDSCAPE_RES] = it }
                    if (s.has("landscapeFps")) p[Keys.LANDSCAPE_FPS] = s.optInt("landscapeFps", 60)
                    if (s.has("landscapeBitrate")) p[Keys.LANDSCAPE_BITRATE] = s.optInt("landscapeBitrate", 6000)
                    s.optString("shortsRes", "").takeIf { it.isNotBlank() }?.let { p[Keys.SHORTS_RES] = it }
                    if (s.has("shortsFps")) p[Keys.SHORTS_FPS] = s.optInt("shortsFps", 30)
                    if (s.has("shortsBitrate")) p[Keys.SHORTS_BITRATE] = s.optInt("shortsBitrate", 4500)
                    s.optString("dualRes", "").takeIf { it.isNotBlank() }?.let { p[Keys.DUAL_RES] = it }
                    if (s.has("dualFps")) p[Keys.DUAL_FPS] = s.optInt("dualFps", 30)
                    if (s.has("dualBitrate")) p[Keys.DUAL_BITRATE] = s.optInt("dualBitrate", 3500)
                }

                root.optJSONObject("audio")?.let { a ->
                    p[Keys.MIC_ENABLED] = a.optBoolean("micEnabled", true)
                    p[Keys.GAME_ENABLED] = a.optBoolean("gameAudioEnabled", true)
                    p[Keys.TEAM_ENABLED] = a.optBoolean("teamVoiceEnabled", true)
                    p[Keys.TEAM_VOICE_TO_LIVE] = a.optBoolean("teamVoiceToLive", false)
                    p[Keys.MUSIC_ENABLED] = a.optBoolean("musicEnabled", false)
                    p[Keys.MUSIC_VOL] = a.optDouble("musicVolume", 0.65).toFloat().coerceIn(0f, 1f)
                    p[Keys.MIC_VOL] = a.optDouble("micVolume", 0.88).toFloat().coerceIn(0f, 1.5f)
                    p[Keys.GAME_VOL] = a.optDouble("gameVolume", 0.65).toFloat().coerceIn(0f, 1.5f)
                    p[Keys.TEAM_VOL] = a.optDouble("teamVolume", 0.85).toFloat().coerceIn(0f, 1.5f)
                    p[Keys.MASTER_VOL] = a.optDouble("masterVolume", 1.0).toFloat().coerceIn(0f, 1.5f)
                    p[Keys.STEREO] = a.optBoolean("stereoOutput", true)
                    p[Keys.AUDIO_BITRATE_KBPS] = AudioSettings.clampAudioBitrateKbps(
                        a.optInt("audioBitrateKbps", AudioSettings.DEFAULT_AUDIO_BITRATE_KBPS)
                    )
                    p[Keys.NC_LEVEL] = a.optString("noiseCancellationLevel", NoiseCancellationLevel.MEDIUM.name)
                }

                root.optJSONObject("overlay")?.let { o ->
                    p[Keys.OVERLAY_ENABLED] = o.optBoolean("enabled", true)
                    p[Keys.OVERLAY_OPACITY] = o.optDouble("opacity", 0.9).toFloat().coerceIn(0.3f, 1f)
                    p[Keys.OVERLAY_SIZE] = o.optString("iconSize", OverlayIconSize.MEDIUM.name)
                    p[Keys.OVERLAY_SHAPE] = o.optString("shape", OverlayIconShape.CIRCLE.name)
                    p[Keys.OVERLAY_CUSTOM_SIZE_DP] = o.optInt("customSizeDp", 52).coerceIn(36, 88)
                    p[Keys.OVERLAY_POS] = o.optString("position", OverlayCorner.TOP_RIGHT.name)
                    p[Keys.OVERLAY_CHAT_BUBBLE] = o.optBoolean("showChatBubble", true)
                    p[Keys.OVERLAY_QUICK_CONTROLS] = o.optBoolean("showQuickControls", true)
                }

                root.optJSONObject("performance")?.let { pf ->
                    p[Keys.PERF_PROFILE] = pf.optString("profile", PerformanceProfile.PERFORMANCE.name)
                    p[Keys.PERF_LOW_RAM] = pf.optBoolean("lowRamMode", false)
                    p[Keys.PERF_REDUCE_ANIM] = pf.optBoolean("reduceAnimationsDuringGameplay", true)
                    p[Keys.PERF_THERMAL_STEP] = pf.optBoolean("autoThermalQualityStepDown", true)
                    p[Keys.PERF_THERMAL_FPS_STEP] = pf.optBoolean("autoThermalFpsStepDown", true)
                    p[Keys.PERF_THERMAL_THRESHOLD] = pf.optDouble("thermalThresholdCelsius", 42.0).toFloat().coerceIn(38f, 48f)
                }

                root.optJSONObject("general")?.let { g ->
                    p[Keys.LANGUAGE] = g.optString("language", "English")
                    p[Keys.THEME_STYLE] = g.optString("themeStyle", ZroThemeStyle.OBSIDIAN.name)
                    val importedWebId = com.example.auth.ZroGoogleAuthManager.sanitizeCustomWebClientId(
                        g.optString("customWebClientId", "")
                    )
                    if (importedWebId.isNotBlank()) {
                        p[Keys.CUSTOM_WEB_CLIENT_ID] = importedWebId
                    } else {
                        p.remove(Keys.CUSTOM_WEB_CLIENT_ID)
                    }
                }

                root.optString("workspaceLandscape", "").takeIf { it.isNotBlank() }?.let {
                    p[Keys.STUDIO_WORKSPACE_JSON] = it
                }
                root.optString("workspaceShorts", "").takeIf { it.isNotBlank() }?.let {
                    p[Keys.STUDIO_WORKSPACE_SHORTS_JSON] = it
                }
                root.optString("workspaceDual", "").takeIf { it.isNotBlank() }?.let {
                    p[Keys.STUDIO_WORKSPACE_DUAL_JSON] = it
                }
                root.optString("savedProfilesJson", "").takeIf { it.isNotBlank() }?.let {
                    p[Keys.SAVED_LIVE_PROFILES_JSON] = it
                }
                root.optString("ytChannelsJson", "").takeIf { it.isNotBlank() }?.let {
                    p[Keys.YT_CHANNELS_JSON] = it
                }
                root.optString("activeYtChannelId", "").takeIf { it.isNotBlank() }?.let {
                    p[Keys.ACTIVE_YT_CHANNEL_ID] = it
                }
                root.optString("channelConfigsJson", "").takeIf { it.isNotBlank() }?.let {
                    p[Keys.CHANNEL_CONFIGS_JSON] = it
                }
            }
            true
        }.getOrDefault(false)
    }

    private fun parseYouTubeChannels(raw: String?): List<YouTubeChannelProfile> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val id = obj.optString("channelId", "")
                    if (id.isNotBlank()) {
                        add(
                            YouTubeChannelProfile(
                                channelId = id,
                                channelTitle = obj.optString("channelTitle", "YouTube Channel"),
                                channelHandle = obj.optString("channelHandle", ""),
                                thumbnailUrl = obj.optString("thumbnailUrl", ""),
                                subscriberCountText = obj.optString("subscriberCountText", ""),
                                connectedEpochMs = obj.optLong("connectedEpochMs", 0L)
                            )
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun serializeYouTubeChannels(channels: List<YouTubeChannelProfile>): String {
        val arr = JSONArray()
        channels.forEach { c ->
            arr.put(
                JSONObject().apply {
                    put("channelId", c.channelId)
                    put("channelTitle", c.channelTitle)
                    put("channelHandle", c.channelHandle)
                    put("thumbnailUrl", c.thumbnailUrl)
                    put("subscriberCountText", c.subscriberCountText)
                    put("connectedEpochMs", c.connectedEpochMs)
                }
            )
        }
        return arr.toString()
    }

    private fun parseChannelConfigs(raw: String?): Map<String, ChannelSavedConfig> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val arr = JSONArray(raw)
            val map = LinkedHashMap<String, ChannelSavedConfig>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val id = obj.optString("channelId", "")
                if (id.isNotBlank()) {
                    map[id] = ChannelSavedConfig(
                        channelId = id,
                        rtmpUrl = obj.optString("rtmpUrl", ""),
                        streamKey = obj.optString("streamKey", ""),
                        streamTitle = obj.optString("streamTitle", ""),
                        streamDescription = obj.optString("streamDescription", ""),
                        visibility = StreamVisibility.fromName(obj.optString("visibility", "PUBLIC")),
                        resolution = VideoResolution.fromName(obj.optString("resolution", "P1080")),
                        fps = obj.optInt("fps", 60),
                        bitrateKbps = obj.optInt("bitrateKbps", 6000),
                        youtubeVideoId = obj.optString("youtubeVideoId", ""),
                        liveBroadcastId = obj.optString("liveBroadcastId", ""),
                        liveStreamId = obj.optString("liveStreamId", ""),
                        updatedEpochMs = obj.optLong("updatedEpochMs", 0L)
                    )
                }
            }
            map
        }.getOrDefault(emptyMap())
    }

    private fun serializeChannelConfigs(configs: Map<String, ChannelSavedConfig>): String {
        val arr = JSONArray()
        configs.values.forEach { c ->
            arr.put(
                JSONObject().apply {
                    put("channelId", c.channelId)
                    put("rtmpUrl", c.rtmpUrl)
                    put("streamKey", c.streamKey)
                    put("streamTitle", c.streamTitle)
                    put("streamDescription", c.streamDescription)
                    put("visibility", c.visibility.name)
                    put("resolution", c.resolution.name)
                    put("fps", c.fps)
                    put("bitrateKbps", c.bitrateKbps)
                    put("youtubeVideoId", c.youtubeVideoId)
                    put("liveBroadcastId", c.liveBroadcastId)
                    put("liveStreamId", c.liveStreamId)
                    put("updatedEpochMs", c.updatedEpochMs)
                }
            )
        }
        return arr.toString()
    }

    private fun parseYouTubeChannelTokens(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val map = LinkedHashMap<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val cid = keys.next()
                val token = obj.optString(cid, "").trim()
                if (cid.isNotBlank() && token.isNotBlank()) {
                    map[cid] = token
                }
            }
            map
        }.getOrDefault(emptyMap())
    }

    private fun serializeYouTubeChannelTokens(tokens: Map<String, String>): String {
        val obj = JSONObject()
        tokens.forEach { (cid, tok) ->
            if (cid.isNotBlank() && tok.isNotBlank()) {
                obj.put(cid, tok)
            }
        }
        return obj.toString()
    }
}
