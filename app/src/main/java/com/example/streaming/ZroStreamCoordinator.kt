package com.example.streaming

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.view.Surface
import com.example.chat.LiveStreamStats
import com.example.data.model.AudioSettings
import com.example.data.model.CaptureMode
import com.example.data.model.LiveVideoSource
import com.example.data.model.OverlayChatFontSize
import com.example.data.model.OverlaySettings
import com.example.data.model.PerformanceSettings
import com.example.data.model.StreamHealth
import com.example.data.model.StreamLifecycleState
import com.example.data.model.StreamRuntimeTelemetry
import com.example.data.model.StreamSettings
import com.example.data.model.YouTubeChatMessage
import com.example.studio.SceneSlot
import com.example.studio.StudioWorkspaceState
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.example.data.SettingsStore
import com.example.telemetry.DeviceTelemetryMonitor
import com.example.youtube.YouTubeAccountManager
import com.example.youtube.YouTubeApiHttpException
import com.example.youtube.YouTubeLiveApiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Single source of truth coordinating StreamingForegroundService, StudioLiveCompositor,
 * FloatingOverlayService, ZroAudioEngine, Capture Preview Surface, and Compose UI.
 * Syncs live OBS canvas edits and Screen 1–4 switches instantaneously to the active RTMP stream.
 */
object ZroStreamCoordinator {

    enum class DeepLinkTarget { LIVE_CONTROLS, LIVE_CHAT, VOICE_ROOM, SCREEN_MIRROR_PROMPT }

    private val _isAppInForeground = MutableStateFlow(false)
    val isAppInForeground: StateFlow<Boolean> = _isAppInForeground.asStateFlow()

    fun setAppInForeground(inForeground: Boolean) {
        _isAppInForeground.value = inForeground
    }

    private val _telemetry = MutableStateFlow(StreamRuntimeTelemetry())
    val telemetry: StateFlow<StreamRuntimeTelemetry> = _telemetry.asStateFlow()

    private val _overlayVisible = MutableStateFlow(false)
    val overlayVisible: StateFlow<Boolean> = _overlayVisible.asStateFlow()

    private val _overlayEdgeHidden = MutableStateFlow(false)
    val overlayEdgeHidden: StateFlow<Boolean> = _overlayEdgeHidden.asStateFlow()

    private val _floatingPreviewActive = MutableStateFlow(false)
    val floatingPreviewActive: StateFlow<Boolean> = _floatingPreviewActive.asStateFlow()

    private val _floatingPanelExpanded = MutableStateFlow(false)
    val floatingPanelExpanded: StateFlow<Boolean> = _floatingPanelExpanded.asStateFlow()

    private val _detectedLiveVideoId = MutableStateFlow("")
    val detectedLiveVideoId: StateFlow<String> = _detectedLiveVideoId.asStateFlow()

    /** Real YouTube concurrent watching & like counts for the active videoId (never simulated). */
    private val _liveStreamStats = MutableStateFlow(LiveStreamStats())
    val liveStreamStats: StateFlow<LiveStreamStats> = _liveStreamStats.asStateFlow()

    private val _activeVoiceRoomName = MutableStateFlow<String?>(null)
    val activeVoiceRoomName: StateFlow<String?> = _activeVoiceRoomName.asStateFlow()

    /** Latest live captured frame from THIS phone's MediaProjection for OBS Preview & StudioLiveCompositor. */
    private val _localCapturedFrame = MutableStateFlow<Bitmap?>(null)
    val localCapturedFrame: StateFlow<Bitmap?> = _localCapturedFrame.asStateFlow()

    /** Monotonic frame sequence incremented on every captured frame push (prevents Bitmap reference staleness). */
    private val _localCapturedFrameSeq = MutableStateFlow(0L)
    val localCapturedFrameSeq: StateFlow<Long> = _localCapturedFrameSeq.asStateFlow()

    /** Latest live OBS studio workspace (scenes, layers, crops, opacity, text, BRB) rendered straight into the live stream. */
    private val _activeStudioWorkspace = MutableStateFlow(StudioWorkspaceState())
    val activeStudioWorkspace: StateFlow<StudioWorkspaceState> = _activeStudioWorkspace.asStateFlow()

    /** Latest YouTube live chat messages rendered inside CHAT_OVERLAY layers on the live broadcast canvas. */
    private val _liveChatMessages = MutableStateFlow<List<YouTubeChatMessage>>(emptyList())
    val liveChatMessages: StateFlow<List<YouTubeChatMessage>> = _liveChatMessages.asStateFlow()

    /** Human-readable live chat connection status shared across In-App & Floating Live Chat. */
    private val _liveChatStatusText = MutableStateFlow("Waiting for chat messages...")
    val liveChatStatusText: StateFlow<String> = _liveChatStatusText.asStateFlow()

    /** Synchronized floating live chat text size preference (Small / Medium / Large). */
    private val _overlayChatFontSize = MutableStateFlow(OverlayChatFontSize.MEDIUM)
    val overlayChatFontSize: StateFlow<OverlayChatFontSize> = _overlayChatFontSize.asStateFlow()

    /** Latest real phone temperature label (e.g. "36.4°C" or "Unmeasured") shared with Notification & Floating Overlay. */
    private val _deviceTemperatureLabel = MutableStateFlow("Unmeasured")
    val deviceTemperatureLabel: StateFlow<String> = _deviceTemperatureLabel.asStateFlow()

    private val _navEvents = MutableSharedFlow<DeepLinkTarget>(extraBufferCapacity = 4)
    val navEvents: SharedFlow<DeepLinkTarget> = _navEvents.asSharedFlow()

    private val _audioQuickToggleEvents = MutableSharedFlow<AudioQuickAction>(extraBufferCapacity = 8)
    val audioQuickToggleEvents: SharedFlow<AudioQuickAction> = _audioQuickToggleEvents.asSharedFlow()

    private val _sceneSwitchEvents = MutableSharedFlow<SceneSlot>(extraBufferCapacity = 8)
    val sceneSwitchEvents: SharedFlow<SceneSlot> = _sceneSwitchEvents.asSharedFlow()

    private val _startLiveFromOverlayEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val startLiveFromOverlayEvents: SharedFlow<Unit> = _startLiveFromOverlayEvents.asSharedFlow()

    private val _overlayDismissedByUserEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val overlayDismissedByUserEvents: SharedFlow<Unit> = _overlayDismissedByUserEvents.asSharedFlow()

    private val _evictedLayerIds = MutableSharedFlow<Pair<String, String?>>(extraBufferCapacity = 16)
    val evictedLayerIds: SharedFlow<Pair<String, String?>> = _evictedLayerIds.asSharedFlow()

    private val _streamStopCallback = MutableSharedFlow<StreamFinalStats>(extraBufferCapacity = 4)
    val streamStopCallback: SharedFlow<StreamFinalStats> = _streamStopCallback.asSharedFlow()

    private val _previewRefreshEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val previewRefreshEvents: SharedFlow<Unit> = _previewRefreshEvents.asSharedFlow()

    private val _sendChatEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val sendChatEvents: SharedFlow<String> = _sendChatEvents.asSharedFlow()

    private val _refreshChatEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val refreshChatEvents: SharedFlow<Unit> = _refreshChatEvents.asSharedFlow()

    private val _overlayChatFontSizeEvents = MutableSharedFlow<OverlayChatFontSize>(extraBufferCapacity = 4)
    val overlayChatFontSizeEvents: SharedFlow<OverlayChatFontSize> = _overlayChatFontSizeEvents.asSharedFlow()

    private val _broadcastStopMessages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val broadcastStopMessages: SharedFlow<String> = _broadcastStopMessages.asSharedFlow()

    enum class AudioQuickAction { TOGGLE_MIC, TOGGLE_GAME, TOGGLE_TEAM, TOGGLE_MUSIC }

    data class StreamFinalStats(
        val sessionId: String?,
        val title: String,
        val visibility: String,
        val resolutionLabel: String,
        val fps: Int,
        val bitrateKbps: Int,
        val durationSec: Long,
        val droppedFrames: Long,
        val peakBitrateKbps: Int,
        val platformLabel: String = "RTMP Live",
        val rtmpUrl: String = "",
        val sceneSlotName: String = "GAMEPLAY_LIVE",
        val wasCleanStop: Boolean = true,
        val errorMessage: String? = null
    )

    private val _audioSettings = MutableStateFlow(AudioSettings())
    val audioSettings: StateFlow<AudioSettings> = _audioSettings.asStateFlow()

    // Volatile snapshot of latest settings for Service & Overlay access
    @Volatile var currentStreamSettings: StreamSettings = StreamSettings()
    var currentAudioSettings: AudioSettings
        get() = _audioSettings.value
        set(value) {
            _audioSettings.value = value
        }
    @Volatile var currentOverlaySettings: OverlaySettings = OverlaySettings()
    @Volatile var currentPerfSettings: PerformanceSettings = PerformanceSettings()
    @Volatile var activeSceneSlotName: String = SceneSlot.GAMEPLAY_LIVE.name
    @Volatile var activeYouTubeBroadcastId: String = ""
    @Volatile var activeYouTubeBroadcastChannelId: String = ""
    @Volatile var pendingMediaProjectionResultCode: Int = 0
    @Volatile var pendingMediaProjectionData: Intent? = null
    @Volatile var pendingCaptureMode: CaptureMode = CaptureMode.FULL_SCREEN

    private val coordinatorIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val broadcastStopMutex = Mutex()

    // Live pre-stream capture preview surface (bound by LiveStudioScreen SurfaceView)
    val previewSurfaceRef = AtomicReference<Surface?>(null)

    // Shared zero-copy OpenGL ES in-app preview Surface target (bound by StudioCanvasPreview TextureView)
    data class LivePreviewSurfaceTarget(
        val surface: Surface,
        val width: Int,
        val height: Int,
        val includeOverlays: Boolean = true
    )
    val previewSurfaceLock = Any()
    val liveStudioPreviewTarget = AtomicReference<LivePreviewSurfaceTarget?>(null)

    // Shared zero-copy OpenGL ES floating overlay Preview TextureView target (bound by FloatingOverlayService)
    val floatingPreviewSurfaceLock = Any()
    val floatingPreviewTarget = AtomicReference<LivePreviewSurfaceTarget?>(null)

    /**
     * Tracks whether a primary Compose LazyColumn is actively scrolling so the in-app
     * preview surface pauses texture swaps during touch flings (locking 120fps UI smoothness
     * while RTMP encoding continues uninterrupted at full FPS).
     */
    val uiScrollInProgress = AtomicBoolean(false)

    fun setUiScrollInProgress(scrolling: Boolean) {
        uiScrollInProgress.set(scrolling)
    }

    private val sessionLock = AtomicBoolean(false)
    private val captureLock = AtomicBoolean(false)

    fun tryAcquireSessionLock(): Boolean = sessionLock.compareAndSet(false, true)
    fun releaseSessionLock() { sessionLock.set(false) }
    fun isSessionActive(): Boolean = sessionLock.get()

    fun tryAcquireCaptureLock(): Boolean = captureLock.compareAndSet(false, true)
    fun releaseCaptureLock() { captureLock.set(false) }
    fun isCaptureActive(): Boolean = captureLock.get()

    fun clearPendingMediaProjection() {
        pendingMediaProjectionResultCode = 0
        pendingMediaProjectionData = null
    }

    fun updateLocalCapturedFrame(bitmap: Bitmap?) {
        _localCapturedFrame.value = bitmap
        _localCapturedFrameSeq.value = _localCapturedFrameSeq.value + 1L
    }

    fun requestPreviewRefresh() {
        _previewRefreshEvents.tryEmit(Unit)
    }

    fun setFloatingPreviewActive(active: Boolean) {
        _floatingPreviewActive.value = active
        if (active) {
            _previewRefreshEvents.tryEmit(Unit)
        }
    }

    @Volatile
    var floatingPanelCollapsedAtMs: Long = 0L

    fun setFloatingPanelExpanded(expanded: Boolean) {
        val wasExpanded = _floatingPanelExpanded.value
        _floatingPanelExpanded.value = expanded
        if (wasExpanded && !expanded) {
            floatingPanelCollapsedAtMs = android.os.SystemClock.elapsedRealtime()
        }
    }

    fun effectiveCaptureMode(): CaptureMode {
        return if (isSessionActive() || isCaptureActive()) {
            _telemetry.value.captureMode
        } else {
            currentStreamSettings.captureMode
        }
    }

    fun updateDetectedLiveVideoId(videoId: String) {
        val clean = videoId.trim()
        if (clean.isNotBlank() && _detectedLiveVideoId.value != clean) {
            _detectedLiveVideoId.value = clean
        }
    }

    fun updateLiveStreamStats(stats: LiveStreamStats) {
        _liveStreamStats.value = stats
    }

    fun resetLiveStreamStats() {
        _liveStreamStats.value = LiveStreamStats()
    }

    fun notifyLayerEvicted(layerId: String, mediaUri: String? = null) {
        if (layerId.isNotBlank()) {
            _evictedLayerIds.tryEmit(layerId to mediaUri)
        }
    }

    fun notifyOverlayDismissedByUser() {
        _overlayVisible.value = false
        _overlayEdgeHidden.value = false
        _floatingPreviewActive.value = false
        _overlayDismissedByUserEvents.tryEmit(Unit)
    }

    fun updateStudioWorkspace(workspace: StudioWorkspaceState) {
        _activeStudioWorkspace.value = workspace
        activeSceneSlotName = workspace.activeSceneSlot.name
        _telemetry.update { prev ->
            if (prev.activeSceneName != workspace.activeScene.name) {
                prev.copy(activeSceneName = workspace.activeScene.name)
            } else {
                prev
            }
        }
    }

    fun updateLiveChatMessages(messages: List<YouTubeChatMessage>) {
        _liveChatMessages.value = messages
    }

    fun updateLiveChatStatus(status: String) {
        if (status.isNotBlank()) {
            _liveChatStatusText.value = status
        }
    }

    fun requestSendLiveChatMessage(text: String) {
        val clean = text.trim()
        if (clean.isNotEmpty()) {
            _sendChatEvents.tryEmit(clean)
        }
    }

    fun requestRefreshLiveChat() {
        _refreshChatEvents.tryEmit(Unit)
    }

    fun syncOverlayChatFontSize(size: OverlayChatFontSize) {
        _overlayChatFontSize.value = size
    }

    fun requestUpdateOverlayChatFontSize(size: OverlayChatFontSize) {
        _overlayChatFontSize.value = size
        _overlayChatFontSizeEvents.tryEmit(size)
    }

    fun updateDeviceTemperature(tempC: Float?, label: String) {
        _deviceTemperatureLabel.value = label
        _telemetry.update { prev ->
            if (prev.deviceTempCelsius != tempC || prev.thermalLabel != label) {
                prev.copy(deviceTempCelsius = tempC, thermalLabel = label)
            } else {
                prev
            }
        }
    }

    /**
     * Switches Screen 1 / Screen 2 / Screen 3 / Screen 4 immediately — works from
     * the notification shade, floating overlay, or studio UI without opening MainActivity!
     */
    fun requestSwitchScene(context: Context?, slot: SceneSlot) {
        activeSceneSlotName = slot.name
        val current = _activeStudioWorkspace.value
        val updated = current.copy(
            activeSceneSlot = slot,
            brbActive = slot == SceneSlot.BRB_BREAK,
            selectedLayerId = null
        )
        _activeStudioWorkspace.value = updated
        _telemetry.update { it.copy(activeSceneName = updated.activeScene.name) }
        _sceneSwitchEvents.tryEmit(slot)

        // Immediately switch exclusive background music playback to the newly active screen
        if (context != null) {
            val audio = currentAudioSettings
            com.example.audio.BackgroundMusicEngine.syncWithWorkspace(
                context = context,
                workspace = updated,
                musicEnabled = audio.musicEnabled,
                musicVolume = audio.musicVolume
            )
        }

        if (context != null && (isSessionActive() || isCaptureActive())) {
            val intent = Intent(context, StreamingForegroundService::class.java).apply {
                action = StreamingForegroundService.ACTION_SWITCH_SCENE
                putExtra(StreamingForegroundService.EXTRA_SCENE_SLOT, slot.name)
            }
            runCatching { context.startService(intent) }
        }
    }

    fun requestStartLiveFromOverlay() {
        _startLiveFromOverlayEvents.tryEmit(Unit)
    }

    fun attachPreviewSurface(context: Context, surface: Surface?) {
        previewSurfaceRef.set(surface)
        if (isCaptureActive() && !isSessionActive()) {
            val intent = Intent(context, StreamingForegroundService::class.java).apply {
                action = StreamingForegroundService.ACTION_UPDATE_PREVIEW_SURFACE
            }
            runCatching { context.startService(intent) }
        }
    }

    fun setLiveStudioPreviewSurface(
        surface: Surface?,
        width: Int,
        height: Int,
        includeOverlays: Boolean = true
    ) {
        synchronized(previewSurfaceLock) {
            if (surface == null || !surface.isValid || width <= 0 || height <= 0) {
                liveStudioPreviewTarget.set(null)
            } else {
                liveStudioPreviewTarget.set(
                    LivePreviewSurfaceTarget(
                        surface = surface,
                        width = width,
                        height = height,
                        includeOverlays = includeOverlays
                    )
                )
            }
        }
    }

    fun clearLiveStudioPreviewSurfaceIfMatches(surface: Surface?, releaseAfterClear: Boolean = false) {
        if (surface == null) return
        synchronized(previewSurfaceLock) {
            val current = liveStudioPreviewTarget.get()
            if (current?.surface === surface) {
                liveStudioPreviewTarget.compareAndSet(current, null)
            }
            if (releaseAfterClear) {
                runCatching { surface.release() }
            }
        }
    }

    fun setFloatingPreviewSurface(
        surface: Surface?,
        width: Int,
        height: Int
    ) {
        synchronized(floatingPreviewSurfaceLock) {
            if (surface == null || !surface.isValid || width <= 0 || height <= 0) {
                floatingPreviewTarget.set(null)
            } else {
                floatingPreviewTarget.set(
                    LivePreviewSurfaceTarget(
                        surface = surface,
                        width = width,
                        height = height,
                        includeOverlays = true
                    )
                )
            }
        }
    }

    fun clearFloatingPreviewSurfaceIfMatches(surface: Surface?, releaseAfterClear: Boolean = false) {
        if (surface == null) return
        synchronized(floatingPreviewSurfaceLock) {
            val current = floatingPreviewTarget.get()
            if (current?.surface === surface) {
                floatingPreviewTarget.compareAndSet(current, null)
            }
            if (releaseAfterClear) {
                runCatching { surface.release() }
            }
        }
    }

    fun updateTelemetry(transform: (StreamRuntimeTelemetry) -> StreamRuntimeTelemetry) {
        _telemetry.update(transform)
    }

    fun setOverlayVisible(visible: Boolean) {
        _overlayVisible.value = visible
        if (!visible) {
            _floatingPanelExpanded.value = false
            _floatingPreviewActive.value = false
            _overlayEdgeHidden.value = false
        }
    }

    fun setOverlayEdgeHidden(edgeHidden: Boolean) {
        _overlayEdgeHidden.value = edgeHidden
    }

    fun requestRestoreOverlay(context: Context) {
        _overlayEdgeHidden.value = false
        val intent = Intent(context, com.example.overlay.FloatingOverlayService::class.java).apply {
            action = com.example.overlay.FloatingOverlayService.ACTION_RESTORE
        }
        runCatching { context.startService(intent) }
    }

    fun requestUpdateLiveBitrate(context: Context, bitrateKbps: Int) {
        val safeKbps = bitrateKbps.coerceIn(
            DeviceTelemetryMonitor.MIN_BITRATE_KBPS,
            DeviceTelemetryMonitor.MAX_PLATFORM_BITRATE_KBPS
        )
        _telemetry.update { prev ->
            prev.copy(
                selectedBitrateKbps = safeKbps,
                targetBitrateKbps = if (isSessionActive()) prev.targetBitrateKbps else safeKbps
            )
        }
        if (isSessionActive()) {
            val intent = Intent(context, StreamingForegroundService::class.java).apply {
                action = StreamingForegroundService.ACTION_UPDATE_LIVE_BITRATE
                putExtra(StreamingForegroundService.EXTRA_BITRATE_KBPS, safeKbps)
            }
            runCatching { context.startService(intent) }
        }
    }

    fun setActiveVoiceRoomName(name: String?) {
        _activeVoiceRoomName.value = name
    }

    fun emitNavEvent(target: DeepLinkTarget) {
        _navEvents.tryEmit(target)
    }

    fun emitAudioQuickAction(action: AudioQuickAction) {
        _audioQuickToggleEvents.tryEmit(action)
    }

    fun notifyStreamFinalized(stats: StreamFinalStats) {
        _streamStopCallback.tryEmit(stats)
    }

    fun setActiveYouTubeBroadcast(broadcastId: String, channelId: String) {
        activeYouTubeBroadcastId = broadcastId.trim()
        activeYouTubeBroadcastChannelId = channelId.trim()
    }

    fun clearActiveYouTubeBroadcastState() {
        activeYouTubeBroadcastId = ""
        activeYouTubeBroadcastChannelId = ""
    }

    fun hasPendingActiveYouTubeBroadcast(): Boolean =
        activeYouTubeBroadcastId.isNotBlank() && activeYouTubeBroadcastChannelId.isNotBlank()

    /**
     * Single shared Stop Live handler invoked by both in-app Stop buttons and the Floating Overlay
     * Stop button. Stops RTMP/encoding cleanly first in [StreamingForegroundService], then transitions
     * the active YouTube Live broadcast to `"complete"` (if started via a connected YouTube channel).
     */
    fun stopLiveStream(context: Context) {
        val appCtx = context.applicationContext ?: context
        val wasActive = isSessionActive()
        requestStopStream(appCtx)
        if (wasActive) {
            // Watchdog fallback in case the foreground service had already exited before receiving ACTION_STOP_STREAM
            coordinatorIoScope.launch {
                delay(1500L)
                if (!isSessionActive()) {
                    val (storedBid, storedCid) = runCatching {
                        SettingsStore(appCtx).getActiveYouTubeBroadcast()
                    }.getOrDefault("" to "")
                    if (hasPendingActiveYouTubeBroadcast() || (storedBid.isNotBlank() && storedCid.isNotBlank())) {
                        completeActiveYouTubeBroadcastIfNeeded(appCtx)
                    }
                }
            }
        } else {
            completeActiveYouTubeBroadcastIfNeeded(appCtx)
        }
    }

    /**
     * Transitions the currently active YouTube broadcast to `"complete"` after RTMP push stops.
     * Uses an independent IO scope so `StreamingForegroundService.onDestroy()` never cancels the HTTP call.
     */
    fun completeActiveYouTubeBroadcastIfNeeded(context: Context) {
        val appCtx = context.applicationContext ?: context
        coordinatorIoScope.launch {
            completeActiveYouTubeBroadcastInternal(appCtx)
        }
    }

    internal suspend fun completeActiveYouTubeBroadcastInternal(
        context: Context,
        retryDelayMs: Long = 1200L,
        transitionRunner: (suspend (accessToken: String, broadcastId: String) -> Result<String>)? = null,
        tokenProvider: (suspend (channelId: String, forceRefresh: Boolean) -> String?)? = null,
        onErrorUiFeedback: ((String) -> Unit)? = null
    ): Boolean = broadcastStopMutex.withLock {
        val store = SettingsStore(context)
        var broadcastId = activeYouTubeBroadcastId.trim()
        var channelId = activeYouTubeBroadcastChannelId.trim()

        if (broadcastId.isBlank() || channelId.isBlank()) {
            val (persistedBid, persistedCid) = runCatching { store.getActiveYouTubeBroadcast() }
                .getOrDefault("" to "")
            if (broadcastId.isBlank()) broadcastId = persistedBid
            if (channelId.isBlank()) channelId = persistedCid
        }

        // Manual RTMP-only mode (no active YouTube broadcastId/channel): nothing to transition
        if (broadcastId.isBlank() || channelId.isBlank()) {
            return@withLock true
        }

        val apiClient by lazy { YouTubeLiveApiClient() }
        val accountManager by lazy { YouTubeAccountManager(context) }

        suspend fun resolveToken(forceRefresh: Boolean): String? {
            if (tokenProvider != null) {
                return tokenProvider(channelId, forceRefresh)
            }
            if (!forceRefresh) {
                accountManager.getCachedToken(channelId)?.takeIf { it.isNotBlank() }?.let { return it }
                store.getYouTubeChannelToken(channelId)?.takeIf { it.isNotBlank() }?.let { saved ->
                    accountManager.cacheChannelToken(channelId, saved)
                    return saved
                }
            } else {
                accountManager.clearAndEvictChannelToken(channelId)
            }
            return when (val outcome = accountManager.tryRefreshChannelToken(channelId)) {
                is YouTubeAccountManager.TokenOutcome.Authorized -> {
                    accountManager.cacheChannelToken(channelId, outcome.accessToken)
                    store.saveYouTubeChannelToken(channelId, outcome.accessToken)
                    outcome.accessToken
                }
                else -> null
            }
        }

        suspend fun executeTransitionAttempt(accessToken: String): Result<String> {
            return transitionRunner?.invoke(accessToken, broadcastId)
                ?: apiClient.transitionBroadcast(
                    accessToken = accessToken,
                    broadcastId = broadcastId,
                    broadcastStatus = "complete"
                )
        }

        var token = resolveToken(forceRefresh = false)
        var lastError: Throwable? = null

        for (attempt in 1..2) {
            if (token.isNullOrBlank()) {
                token = resolveToken(forceRefresh = true)
            }
            if (token.isNullOrBlank()) {
                lastError = IllegalStateException("YouTube OAuth token unavailable for channel.")
            } else {
                var result = executeTransitionAttempt(token)
                val authExpired = (result.exceptionOrNull() as? YouTubeApiHttpException)?.statusCode == 401
                if (result.isFailure && authExpired) {
                    val refreshed = resolveToken(forceRefresh = true)
                    if (!refreshed.isNullOrBlank()) {
                        token = refreshed
                        result = executeTransitionAttempt(token)
                    }
                }
                if (result.isSuccess) {
                    clearActiveYouTubeBroadcastState()
                    runCatching { store.clearActiveYouTubeBroadcast() }
                    runCatching { store.clearChannelBroadcastId(channelId) }
                    _telemetry.update { cur ->
                        if (!cur.state.isActive) {
                            cur.copy(statusDetail = "Offline — YouTube broadcast ended cleanly.")
                        } else {
                            cur
                        }
                    }
                    return@withLock true
                }
                lastError = result.exceptionOrNull()
            }
            // Retry once automatically on transient network/API failure before giving up
            if (attempt == 1) {
                if (retryDelayMs > 0L) delay(retryDelayMs)
            }
        }

        val errReason = lastError?.localizedMessage?.takeIf { it.isNotBlank() }
            ?: "Could not reach YouTube."
        val userMsg = "Stream stopped locally, but YouTube failed to end broadcast ($errReason)."
        _telemetry.update { cur ->
            if (!cur.state.isActive) {
                cur.copy(statusDetail = userMsg)
            } else {
                cur
            }
        }
        _broadcastStopMessages.tryEmit(userMsg)
        if (onErrorUiFeedback != null) {
            onErrorUiFeedback(userMsg)
        } else {
            runCatching {
                Handler(Looper.getMainLooper()).post {
                    runCatching { Toast.makeText(context, userMsg, Toast.LENGTH_LONG).show() }
                }
            }
        }
        false
    }

    fun requestStopStream(context: Context) {
        val intent = Intent(context, StreamingForegroundService::class.java).apply {
            action = StreamingForegroundService.ACTION_STOP_STREAM
        }
        runCatching { context.startService(intent) }
    }

    fun requestStopCapture(context: Context) {
        val intent = Intent(context, StreamingForegroundService::class.java).apply {
            action = StreamingForegroundService.ACTION_STOP_CAPTURE
        }
        runCatching { context.startService(intent) }
    }

    fun requestPauseResumeStream(context: Context) {
        val intent = Intent(context, StreamingForegroundService::class.java).apply {
            action = StreamingForegroundService.ACTION_TOGGLE_PAUSE
        }
        runCatching { context.startService(intent) }
    }

    /**
     * Switches live stream video source seamlessly between Phone 1 full-screen capture
     * and Phone 2 mirrored gameplay feed without disconnecting YouTube / RTMP Live.
     */
    fun requestSwitchVideoSource(context: Context, source: LiveVideoSource) {
        updateTelemetry {
            it.copy(
                activeVideoSource = source,
                captureSourceLabel = when (source) {
                    LiveVideoSource.REMOTE_SECOND_PHONE -> "2nd Phone Screen (Live Source)"
                    LiveVideoSource.LOCAL_FULL_SCREEN -> "This Phone Full Screen"
                }
            )
        }
        if (isSessionActive()) {
            val intent = Intent(context, StreamingForegroundService::class.java).apply {
                action = StreamingForegroundService.ACTION_SWITCH_VIDEO_SOURCE
                putExtra(StreamingForegroundService.EXTRA_VIDEO_SOURCE, source.name)
            }
            runCatching { context.startService(intent) }
        }
    }

    fun formatDuration(seconds: Long): String {
        val safe = seconds.coerceAtLeast(0L)
        val h = safe / 3600
        val m = (safe % 3600) / 60
        val s = safe % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    fun resetToIdle(error: String? = null) {
        releaseSessionLock()
        releaseCaptureLock()
        clearPendingMediaProjection()
        _localCapturedFrame.value = null
        _localCapturedFrameSeq.value = _localCapturedFrameSeq.value + 1L
        resetLiveStreamStats()
        val prevTemp = _telemetry.value.deviceTempCelsius
        val prevThermal = _telemetry.value.thermalLabel
        val prevScene = _activeStudioWorkspace.value.activeScene.name
        _telemetry.value = StreamRuntimeTelemetry(
            state = if (error != null) StreamLifecycleState.ERROR else StreamLifecycleState.IDLE,
            streamHealth = StreamHealth.OFFLINE,
            targetBitrateKbps = currentStreamSettings.bitrateKbps,
            selectedBitrateKbps = currentStreamSettings.bitrateKbps,
            liveBitrateChangeSupported = true,
            liveBitrateStatusMessage = null,
            weakNetworkSuggestedBitrateKbps = null,
            thermalFpsThrottled = false,
            targetFps = currentStreamSettings.fps,
            resolutionLabel = currentStreamSettings.resolution.shortLabel,
            captureActive = false,
            capturePreviewActive = false,
            captureMode = currentStreamSettings.captureMode,
            activeVideoSource = LiveVideoSource.LOCAL_FULL_SCREEN,
            captureSourceLabel = "This Phone Full Screen",
            capturedContentVisible = true,
            privacyShieldActive = false,
            errorMessage = error,
            deviceTempCelsius = prevTemp,
            thermalLabel = prevThermal,
            activeSceneName = prevScene
        )
    }
}
