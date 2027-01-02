package com.example.streaming

import android.app.Activity
import android.app.ActivityManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.net.wifi.WifiManager
import android.content.ComponentCallbacks2
import com.example.audio.ZroAudioEngine
import com.example.ui.components.StudioImageLoaderProvider
import com.example.data.SettingsStore
import com.example.data.model.CaptureMode
import com.example.data.model.LiveBroadcastMode
import com.example.data.model.LiveVideoSource
import com.example.data.model.PerformanceProfile
import com.example.data.model.StreamHealth
import com.example.data.model.StreamLifecycleState
import com.example.data.model.StreamOrientation
import com.example.dualphone.DualMirrorCodecConfig
import com.example.dualphone.DualPhoneEngine
import com.example.studio.DualConnectionMethod
import com.example.studio.DualLinkState
import com.example.studio.DualPhoneRole
import com.example.studio.SceneSlot
import com.example.telemetry.ActiveLiveSessionSnapshot
import com.example.telemetry.CrashRecoveryStore
import com.example.telemetry.DeviceTelemetryMonitor
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Lifecycle-safe, resource-efficient Android 14+ Foreground Service executing:
 * - Privacy-first MediaProjection capture preview (live preview of selected game/app window before going live)
 * - Android 14+ MediaProjection.Callback visibility handling (Privacy Shield pauses video immediately when game is hidden/closed)
 * - Hardware-accelerated H.264/AVC encoding with zero per-frame buffer allocations
 * - Dynamic Adaptive Bitrate + Thermal Auto-Protection + Performance Profile caps
 * - Complete teardown of VirtualDisplay, MediaProjection, Encoders, Surfaces, Audio & RTMP socket on stop
 */
class StreamingForegroundService : Service() {

    companion object {
        private const val TAG = "ZroStreamService"
        const val ACTION_START_CAPTURE_PREVIEW = "com.example.zro.ACTION_START_CAPTURE_PREVIEW"
        const val ACTION_UPDATE_PREVIEW_SURFACE = "com.example.zro.ACTION_UPDATE_PREVIEW_SURFACE"
        const val ACTION_STOP_CAPTURE = "com.example.zro.ACTION_STOP_CAPTURE"
        const val ACTION_START_STREAM = "com.example.zro.ACTION_START_STREAM"
        const val ACTION_STOP_STREAM = "com.example.zro.ACTION_STOP_STREAM"
        const val ACTION_TOGGLE_PAUSE = "com.example.zro.ACTION_TOGGLE_PAUSE"
        const val ACTION_TOGGLE_MIC = "com.example.zro.ACTION_TOGGLE_MIC"
        const val ACTION_START_VOICE_FG = "com.example.zro.ACTION_START_VOICE_FG"
        const val ACTION_STOP_VOICE_FG = "com.example.zro.ACTION_STOP_VOICE_FG"
        const val ACTION_SWITCH_VIDEO_SOURCE = "com.example.zro.ACTION_SWITCH_VIDEO_SOURCE"
        const val ACTION_SWITCH_SCENE = "com.example.zro.ACTION_SWITCH_SCENE"
        const val ACTION_UPDATE_LIVE_BITRATE = "com.example.zro.ACTION_UPDATE_LIVE_BITRATE"
        const val EXTRA_SESSION_ID = "extra_session_id"
        const val EXTRA_VIDEO_SOURCE = "extra_video_source"
        const val EXTRA_SCENE_SLOT = "extra_scene_slot"
        const val EXTRA_IS_RECONNECT = "extra_is_reconnect"
        const val EXTRA_BITRATE_KBPS = "extra_bitrate_kbps"
        const val DISCONNECT_WATCHDOG_TIMEOUT_MS = 105_000L

        /**
         * Returns true when a continuous disconnect has reached or exceeded the watchdog limit (default 105s).
         */
        fun shouldStopAfterDisconnectTimeout(
            elapsedDisconnectedMs: Long,
            timeoutMs: Long = DISCONNECT_WATCHDOG_TIMEOUT_MS
        ): Boolean = elapsedDisconnectedMs >= timeoutMs

        /**
         * Suggests a safer lower bitrate when network uplink degrades (POOR health, rising dropped frames,
         * or measured uplink sustainably below 65% of target). Returns null when network is healthy.
         */
        fun computeWeakNetworkSuggestedBitrate(
            measuredKbps: Int,
            activeTargetKbps: Int,
            health: StreamHealth,
            recentDroppedFrames: Long
        ): Int? {
            if (activeTargetKbps <= 1500) return null
            val uplinkStarved = measuredKbps in 100 until (activeTargetKbps * 0.65f).toInt()
            val degraded = health == StreamHealth.POOR || recentDroppedFrames >= 3L || uplinkStarved
            if (!degraded) return null
            val baseTarget = if (measuredKbps >= 800) {
                (measuredKbps * 0.85f).toInt()
            } else {
                (activeTargetKbps * 0.70f).toInt()
            }
            val rounded = ((baseTarget / 500) * 500).coerceIn(1000, (activeTargetKbps - 500).coerceAtLeast(1000))
            return if (rounded < activeTargetKbps) rounded else null
        }

        /**
         * Computes sanitized `(bitrateKbps, fps)` strictly over a monotonic window (`elapsedMs >= 1000`).
         * Returns `null` when `elapsedMs < 1000L` so callers skip emitting until a full second has elapsed,
         * preventing division spikes like `10577/60` FPS or `975.8M` bitrate during stalled loops or wakeups.
         */
        fun computeSanitizedStreamStats(
            bytesSent: Long,
            framesSent: Int,
            elapsedMs: Long,
            targetFps: Int,
            targetBitrateKbps: Int
        ): Pair<Int, Int>? {
            if (elapsedMs < 1000L) return null
            val safeBytes = bytesSent.coerceAtLeast(0L)
            val safeFrames = framesSent.coerceAtLeast(0)
            val rawKbps = (safeBytes * 8L) / elapsedMs
            val rawFps = (safeFrames * 1000L) / elapsedMs
            val maxKbps = maxOf(targetBitrateKbps * 3, 60_000).toLong()
            val safeTargetFps = targetFps.coerceIn(15, 120)
            val maxFps = maxOf((safeTargetFps * 1.25f).toInt(), safeTargetFps + 5).toLong()
            return rawKbps.coerceIn(0L, maxKbps).toInt() to rawFps.coerceIn(0L, maxFps).toInt()
        }

        /**
         * Preserves exact native broadcast resolutions (4K 3840x2160, 2K 2560x1440,
         * 1080p 1920x1080, 720p 1280x720, and portrait 9:16) with zero downscaling blur.
         */
        fun resolveAlignedDimensions(rawW: Int, rawH: Int, portrait: Boolean): Pair<Int, Int> {
            val w = if (portrait) minOf(rawW, rawH) else maxOf(rawW, rawH)
            val h = if (portrait) maxOf(rawW, rawH) else minOf(rawW, rawH)
            val (sharpW, sharpH) = ZroStreamingEngine.resolveSharpNativeDimensions(w, h)
            return sharpW.coerceAtLeast(320) to sharpH.coerceAtLeast(192)
        }

        /**
         * Computes even-aligned VirtualDisplay capture dimensions without downscaling blur:
         * - When display and broadcast share orientation (e.g. landscape game -> 16:9 stream,
         *   or portrait -> 9:16 stream), returns the **exact full broadcast resolution**
         *   (`1920x1080` for 1080p, `1280x720` for 720p, `2560x1440`, `3840x2160`) for 1:1
         *   pixel mapping with the encoder and zero vertical softening.
         * - When display and broadcast orientations differ (e.g. portrait phone screen inside
         *   a 16:9 landscape canvas), preserves the true portrait aspect ratio scaled by the
         *   broadcast short edge (e.g. `1080x2400` for 1080p, `720x1600` for 720p) so text
         *   stays crisp and centers cleanly at full canvas height.
         */
        fun computeCaptureVirtualDisplaySize(
            displayW: Int,
            displayH: Int,
            outputW: Int,
            outputH: Int
        ): Pair<Int, Int> {
            val safeOutW = ((outputW.coerceAtLeast(320) + 1) / 2) * 2
            val safeOutH = ((outputH.coerceAtLeast(192) + 1) / 2) * 2
            if (displayW <= 0 || displayH <= 0) return safeOutW to safeOutH

            val displayPortrait = displayH > displayW
            val outputPortrait = safeOutH > safeOutW
            if (displayPortrait == outputPortrait) {
                return safeOutW to safeOutH
            }

            val outShort = minOf(safeOutW, safeOutH).coerceAtLeast(320)
            val dispShort = minOf(displayW, displayH).toFloat()
            val scale = (outShort / dispShort).coerceAtMost(1f)
            val rawW = (displayW * scale).toInt().coerceAtLeast(16)
            val rawH = (displayH * scale).toInt().coerceAtLeast(16)
            val alignedW = ((rawW + 1) / 2) * 2
            val alignedH = ((rawH + 1) / 2) * 2
            return alignedW to alignedH
        }

        /**
         * Verifies whether this device can genuinely sustain simultaneous Dual Live (16:9 + 9:16)
         * using two concurrent H.264 video encoders. Never fakes support on constrained devices.
         */
        fun checkDualLiveSupport(context: Context): Pair<Boolean, String> {
            return try {
                if (ZroStreamCoordinator.currentPerfSettings.lowRamMode) {
                    return false to "Dual Live is disabled while Low-RAM mode is active. Switch to 16:9 Live or Shorts Live."
                }
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val memInfo = ActivityManager.MemoryInfo()
                am?.getMemoryInfo(memInfo)
                val totalRamMb = if (memInfo.totalMem > 0L) memInfo.totalMem / (1024L * 1024L) else 4096L
                if (totalRamMb < 3400L) {
                    return false to "Dual Live requires at least 4 GB RAM (${totalRamMb} MB detected). Use 16:9 Live or Shorts Live."
                }

                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                val avcEncoders = list.codecInfos.filter { info ->
                    info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
                }
                val maxInstances = avcEncoders.maxOfOrNull { info ->
                    runCatching {
                        info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).maxSupportedInstances
                    }.getOrDefault(1)
                } ?: 0

                if (maxInstances >= 2 || avcEncoders.size >= 2) {
                    true to "Supported (${totalRamMb / 1024} GB RAM • concurrent H.264 encoders ready)"
                } else {
                    false to "This device only exposes 1 H.264 encoder instance. Dual Live requires 2 concurrent encoders."
                }
            } catch (e: Exception) {
                false to "Unable to verify dual H.264 encoder capability (${e.localizedMessage ?: "unknown error"})."
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainLooperHandler = Handler(Looper.getMainLooper())
    private lateinit var streamingEngine: ZroStreamingEngine
    private lateinit var notifManager: StreamNotificationManager
    private lateinit var telemetryMonitor: DeviceTelemetryMonitor
    private lateinit var settingsStore: SettingsStore
    private lateinit var liveCompositor: StudioLiveCompositor
    private var streamWakeLock: PowerManager.WakeLock? = null
    private var streamWifiLock: WifiManager.WifiLock? = null

    // Pure GPU Zero-Copy OpenGL ES compositor (VirtualDisplay -> SurfaceTexture OES -> MediaCodec InputSurface)
    private var glCompositor: GlLiveStreamCompositor? = null
    private var glRenderThread: HandlerThread? = null
    @Volatile private var glLoopRunning = false

    private var mediaProjection: MediaProjection? = null
    private val projectionStopped = AtomicBoolean(false)
    private var virtualDisplay: VirtualDisplay? = null
    private var localCaptureImageReader: ImageReader? = null
    private var localCaptureHandlerThread: HandlerThread? = null
    private var mirrorImageReader: ImageReader? = null
    private var mirrorHandlerThread: HandlerThread? = null
    private var mirrorVideoEncoder: MediaCodec? = null
    private var mirrorVideoInputSurface: Surface? = null
    private var mirrorVideoDrainJob: Job? = null
    private var mirrorAudioEncoder: MediaCodec? = null
    private var mirrorAudioDrainJob: Job? = null
    private var mirrorKeyframeObserverJob: Job? = null
    private var videoEncoder: MediaCodec? = null
    private var videoInputSurface: Surface? = null
    private var audioEncoder: MediaCodec? = null
    private var rtmpPublisher: RtmpPublisher? = null

    // Secondary encoder & RTMP publisher for simultaneous Dual Live (16:9 + 9:16 Shorts)
    private var secondaryVirtualDisplay: VirtualDisplay? = null
    private var secondaryVideoEncoder: MediaCodec? = null
    private var secondaryVideoInputSurface: Surface? = null
    private var secondaryRtmpPublisher: RtmpPublisher? = null
    private var secondaryVideoDrainJob: Job? = null
    private var secondaryCachedSps: ByteArray? = null
    private var secondaryCachedPps: ByteArray? = null
    private var secondaryFirstVideoPtsUs = -1L
    private val isDualLiveActive = AtomicBoolean(false)
    private var activeSecondaryWidth = 720
    private var activeSecondaryHeight = 1280

    private var videoDrainJob: Job? = null
    private var audioDrainJob: Job? = null
    private var silentAudioFallbackJob: Job? = null
    private var monitorJob: Job? = null
    private var liveTimerJob: Job? = null
    private var compositorPumpJob: Job? = null
    private var dualMirrorObserverJob: Job? = null

    private val isStreaming = AtomicBoolean(false)
    private val isLiveConfirmed = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val isPrivacyShieldActive = AtomicBoolean(false)
    private val isVoiceForeground = AtomicBoolean(false)
    private val encodedVideoFrames = AtomicLong(0L)
    private val droppedVideoFrames = AtomicLong(0L)
    private val framesInLastSecond = AtomicInteger(0)
    private val peakBitrateKbps = AtomicInteger(0)

    private var activeBitrateKbps = 3800
    private var selectedTargetBitrateKbps = 3800
    private var activeCaptureMode = CaptureMode.FULL_SCREEN
    @Volatile private var activeVideoSource = LiveVideoSource.LOCAL_FULL_SCREEN
    private var activeIsReconnect = false
    private var activeRtmpUrlUsed = ""
    private var activePlatformLabel = "RTMP Live"
    private var streamStartEpochMs = 0L
    private var streamStartElapsedRealtime = 0L
    private var streamClockOriginNs = 0L
    private var activeSessionId: String? = null
    private var activeSessionTitle = "Mobile Gaming Live"
    private var activeSessionVisibility = "PUBLIC"
    private var activeSessionResolutionName = "P720"
    private var activeSessionResolutionLabel = "720p"
    @Volatile private var activeSessionFps = 30
    @Volatile private var baseSessionFps = 30
    @Volatile private var thermalFpsThrottledFlag = false
    private var activeStreamWidth = 1280
    private var activeStreamHeight = 720
    private var activeStereoAudio = true
    private var activeAudioBitrateKbps = 128
    private var thermalStatusListener: Any? = null
    private var instantIdrBoosterJob: Job? = null
    private var cachedSps: ByteArray? = null
    private var cachedPps: ByteArray? = null
    private var cachedAsc: ByteArray? = null
    private var firstVideoPtsUs = -1L
    private var firstAudioPtsUs = -1L
    private var captureDisplayManager: DisplayManager? = null
    private var captureDisplayListener: DisplayManager.DisplayListener? = null
    @Volatile private var lastCaptureDisplayW = 0
    @Volatile private var lastCaptureDisplayH = 0
    private var pendingReaderCloseRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        streamingEngine = ZroStreamingEngine()
        notifManager = StreamNotificationManager(this)
        telemetryMonitor = DeviceTelemetryMonitor(this)
        settingsStore = SettingsStore(applicationContext)
        liveCompositor = StudioLiveCompositor(applicationContext)
        val initialDev = telemetryMonitor.snapshot()
        ZroStreamCoordinator.updateDeviceTemperature(
            initialDev.batteryTempCelsius,
            DeviceTelemetryMonitor.formatTemperature(initialDev)
        )
        dualMirrorObserverJob = serviceScope.launch {
            DualPhoneEngine.shared.telemetry.collect { dt ->
                val proj = mediaProjection
                // Never create a duplicate VirtualDisplay on Android 14+; reuse the single active VirtualDisplay via ImageReader only when offline/no GL compositor
                if (proj != null &&
                    !projectionStopped.get() &&
                    !isStreaming.get() &&
                    !glLoopRunning &&
                    glCompositor == null &&
                    mirrorVideoEncoder == null &&
                    localCaptureImageReader == null &&
                    dt.role == DualPhoneRole.PHONE1_GAMEPLAY &&
                    dt.linkState == DualLinkState.CONNECTED
                ) {
                    val cfg = ZroStreamCoordinator.currentStreamSettings
                    val (w, h) = resolveDimensions(cfg.resolution.width, cfg.resolution.height, cfg.effectiveOrientation())
                    startLocalScreenFrameCapture(proj, w, h)
                }
            }
        }
        serviceScope.launch {
            ZroStreamCoordinator.evictedLayerIds.collect { (layerId, mediaUri) ->
                glCompositor?.evictLayerTexture(layerId)
                if (::liveCompositor.isInitialized) {
                    liveCompositor.evictLayer(layerId, mediaUri)
                }
            }
        }
        serviceScope.launch {
            ZroStreamCoordinator.previewRefreshEvents.collect {
                glCompositor?.requestThumbnailNow()
                val proj = mediaProjection
                if (!isStreaming.get() &&
                    proj != null &&
                    !projectionStopped.get() &&
                    !glLoopRunning &&
                    glCompositor == null &&
                    mirrorVideoEncoder == null &&
                    localCaptureImageReader == null
                ) {
                    val cfg = ZroStreamCoordinator.currentStreamSettings
                    val (w, h) = resolveDimensions(cfg.resolution.width, cfg.resolution.height, cfg.effectiveOrientation())
                    startLocalScreenFrameCapture(proj, w, h)
                } else if (virtualDisplay != null) {
                    syncCaptureDisplayOrientation()
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Clear non-essential UI bitmap/image caches during BGMI matches while keeping GPU compositor & encoders active
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            StudioImageLoaderProvider.clearMemoryCache()
            if (::liveCompositor.isInitialized) {
                liveCompositor.trimMemory()
            }
            glCompositor?.trimNonEssentialCaches()
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND && isStreaming.get()) {
            val floor = if (maxOf(activeStreamWidth, activeStreamHeight) >= 1280) {
                ZroStreamingEngine.MIN_ABR_FLOOR_720P_KBPS
            } else {
                1200
            }
            if (activeBitrateKbps > floor) {
                val reduced = (activeBitrateKbps * 0.85f).toInt().coerceAtLeast(floor)
                applyDynamicVideoBitrate(reduced)
                CrashRecoveryStore.recordEvent(
                    applicationContext,
                    "MEMORY",
                    "Trim memory level $level — cleared UI bitmap caches & stepped bitrate to ${reduced} kbps."
                )
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_CAPTURE_PREVIEW -> startCapturePreviewOnly()
            ACTION_UPDATE_PREVIEW_SURFACE -> attachOrDetachPreviewSurface()
            ACTION_STOP_CAPTURE -> stopAllCaptureAndBroadcast(error = null)
            ACTION_START_STREAM -> {
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
                val isReconnect = intent.getBooleanExtra(EXTRA_IS_RECONNECT, false)
                startBroadcastSession(sessionId, isReconnect)
            }
            ACTION_SWITCH_VIDEO_SOURCE -> {
                val raw = intent.getStringExtra(EXTRA_VIDEO_SOURCE)
                val target = LiveVideoSource.entries.firstOrNull { it.name == raw } ?: LiveVideoSource.LOCAL_FULL_SCREEN
                switchActiveVideoSource(target)
            }
            ACTION_SWITCH_SCENE -> {
                val raw = intent.getStringExtra(EXTRA_SCENE_SLOT)
                val slot = SceneSlot.fromName(raw)
                // Switch active OBS scene immediately inside ForegroundService so Screen 1-4 updates
                // live RTMP video output + floating Preview even when MainActivity is in background.
                val currentWs = ZroStreamCoordinator.activeStudioWorkspace.value
                if (currentWs.activeSceneSlot != slot) {
                    val nextWs = com.example.studio.StudioWorkspaceReducer.switchScene(currentWs, slot)
                    ZroStreamCoordinator.updateStudioWorkspace(nextWs)
                    ZroStreamCoordinator.requestSwitchScene(null, slot)
                }
                if (isStreaming.get()) {
                    requestVideoKeyFrame()
                }
                refreshNotification()
            }
            ACTION_UPDATE_LIVE_BITRATE -> {
                val requested = intent.getIntExtra(EXTRA_BITRATE_KBPS, activeBitrateKbps)
                handleLiveBitrateUpdate(requested)
            }
            ACTION_STOP_STREAM -> stopAllCaptureAndBroadcast(error = null)
            ACTION_TOGGLE_PAUSE -> {
                if (isStreaming.get()) {
                    val nowPaused = !isPaused.get()
                    isPaused.set(nowPaused)
                    StreamStateManager.setPaused(nowPaused)
                    ZroStreamCoordinator.updateTelemetry {
                        it.copy(state = if (nowPaused) StreamLifecycleState.PAUSED else StreamLifecycleState.LIVE)
                    }
                    if (!nowPaused) requestVideoKeyFrame()
                    refreshNotification()
                }
            }
            ACTION_TOGGLE_MIC -> {
                ZroStreamCoordinator.emitAudioQuickAction(ZroStreamCoordinator.AudioQuickAction.TOGGLE_MIC)
                refreshNotification()
            }
            ACTION_START_VOICE_FG -> {
                isVoiceForeground.set(true)
                if (!isStreaming.get() && mediaProjection == null) {
                    promoteForeground(includeMediaProjection = false)
                } else {
                    refreshNotification()
                }
            }
            ACTION_STOP_VOICE_FG -> {
                isVoiceForeground.set(false)
                if (!isStreaming.get() && mediaProjection == null) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    refreshNotification()
                }
            }
        }
        // Anti-kill foreground persistence while BGMI is in foreground
        return START_STICKY
    }

    private fun promoteForeground(includeMediaProjection: Boolean) {
        val notif = notifManager.buildNotification(
            telemetry = ZroStreamCoordinator.telemetry.value,
            micMuted = !ZroStreamCoordinator.currentAudioSettings.micEnabled,
            voiceRoomName = ZroStreamCoordinator.activeVoiceRoomName.value
        )
        try {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> {
                    val type = if (includeMediaProjection) {
                        if (ZroAudioEngine.hasMicPermission(this)) {
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                        } else {
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                        }
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    }
                    startForeground(StreamNotificationManager.NOTIFICATION_ID_STREAM, notif, type)
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                    // Android 10 (API 29): FOREGROUND_SERVICE_TYPE_MICROPHONE was added in API 30.
                    // Only FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION is valid on Android 10.
                    if (includeMediaProjection) {
                        startForeground(
                            StreamNotificationManager.NOTIFICATION_ID_STREAM,
                            notif,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                        )
                    } else {
                        startForeground(StreamNotificationManager.NOTIFICATION_ID_STREAM, notif)
                    }
                }
                else -> {
                    startForeground(StreamNotificationManager.NOTIFICATION_ID_STREAM, notif)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Foreground promotion error: ${e.message}", e)
            runCatching { startForeground(StreamNotificationManager.NOTIFICATION_ID_STREAM, notif) }
        }
    }

    /**
     * Stage 1: Starts privacy-first capture preview so the user sees the actual captured game/app
     * before tapping Go Live. Releases immediately if cancelled or stopped.
     */
    private fun startCapturePreviewOnly() {
        if (isStreaming.get()) {
            Log.w(TAG, "Cannot start preview while already streaming")
            return
        }
        if (mediaProjection != null) {
            // Replace existing capture cleanly if user picks a different game
            releaseCaptureOnly()
        }

        val resultCode = ZroStreamCoordinator.pendingMediaProjectionResultCode
        val resultData = ZroStreamCoordinator.pendingMediaProjectionData
        if (resultCode != Activity.RESULT_OK || resultData == null) {
            ZroStreamCoordinator.resetToIdle("Game capture permission was not granted.")
            return
        }
        activeCaptureMode = ZroStreamCoordinator.pendingCaptureMode
        notifyFloatingOverlayRefresh()

        if (!ZroStreamCoordinator.tryAcquireCaptureLock()) {
            // Already locked; proceed after previous cleanup
            ZroStreamCoordinator.releaseCaptureLock()
            ZroStreamCoordinator.tryAcquireCaptureLock()
        }

        // Android 14+ requirement: call startForeground(MEDIA_PROJECTION) BEFORE getMediaProjection()
        promoteForeground(includeMediaProjection = true)

        try {
            val projMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = projMgr.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("MediaProjection could not be initialized.")
            // Clear pending permission intent immediately so it is never retained
            ZroStreamCoordinator.clearPendingMediaProjection()
            projectionStopped.set(false)
            mediaProjection = projection
            registerProjectionCallback(projection)

            val settings = ZroStreamCoordinator.currentStreamSettings
            val dtNow = DualPhoneEngine.shared.telemetry.value
            val isPhone1Mirroring = dtNow.role == DualPhoneRole.PHONE1_GAMEPLAY
            val (width, height) = if (isPhone1Mirroring) {
                // Full crisp 1080p native resolution (1:1 mapping, no 720p downscale unless explicitly selected)
                val isPortrait = settings.effectiveOrientation() == StreamOrientation.PORTRAIT
                if (isPortrait) 1080 to 1920 else 1920 to 1080
            } else {
                resolveDimensions(settings.resolution.width, settings.resolution.height, settings.effectiveOrientation())
            }
            if (isPhone1Mirroring) {
                val mirrorFps = settings.fps.coerceIn(30, 60)
                val isUsb = dtNow.connectionMethod == DualConnectionMethod.USB_CABLE
                val mirrorBitrateKbps = DualMirrorCodecConfig.recommendedMirrorBitrateKbps(isUsbCable = isUsb)
                startPhone1HardwareMirrorPipeline(
                    projection = projection,
                    width = width,
                    height = height,
                    fps = mirrorFps,
                    bitrateKbps = mirrorBitrateKbps
                )
            } else {
                // Unified Test Mode + Live Mode GL pipeline (Android 10-15+):
                // Start the exact same GL compositor + SurfaceTexture + single VirtualDisplay immediately
                // in offline preview (pbuffer mode, no encoder yet) so Broadcast, Remote Studio, and Floating
                // Previews always share the real live capture source without going black offline.
                activeStreamWidth = width
                activeStreamHeight = height
                activeSessionFps = ZroStreamingEngine.clampTargetFpsForResolution(width, height, settings.fps)
                startStudioCompositorLoop(
                    projection = projection,
                    width = width,
                    height = height,
                    lockLandscape16x9 = !settings.broadcastMode.isVertical,
                    primarySurface = null
                )
            }

            val sourceLabel = if (activeCaptureMode == CaptureMode.GAME_APP_ONLY) {
                "Selected Game / App Window (Private)"
            } else {
                "Full Phone Screen (Opt-In)"
            }

            isPrivacyShieldActive.set(false)
            val readyConfig = RtmpPublisher.validateConfig(
                primaryUrl = settings.effectivePrimaryServerUrl(),
                backupUrl = settings.effectiveBackupServerUrl(),
                streamKey = settings.streamKey
            ).valid
            ZroStreamCoordinator.updateTelemetry {
                it.copy(
                    state = StreamLifecycleState.IDLE,
                    statusDetail = when {
                        readyConfig -> "Offline — screen capture preview active. Press START LIVE to connect."
                        settings.platform == com.example.data.model.StreamPlatform.YOUTUBE ->
                            "Offline — capture preview active. Press START LIVE to auto-connect YouTube."
                        else -> "Offline — capture preview active. Configure RTMP URL & Stream Key in Live Setup."
                    },
                    captureActive = true,
                    capturePreviewActive = true,
                    captureMode = activeCaptureMode,
                    captureSourceLabel = sourceLabel,
                    capturedContentVisible = true,
                    privacyShieldActive = false,
                    capturedWidth = width,
                    capturedHeight = height,
                    errorMessage = null
                )
            }
            notifyFloatingOverlayRefresh()
            refreshNotification()
        } catch (e: Exception) {
            Log.e(TAG, "Capture preview init failed: ${e.message}", e)
            stopAllCaptureAndBroadcast(error = e.localizedMessage ?: "Failed to initialize game capture preview.")
        }
    }

    private fun attachOrDetachPreviewSurface() {
        if (isStreaming.get() || glCompositor != null) return
        val vd = virtualDisplay ?: return
        val previewSurface = ZroStreamCoordinator.previewSurfaceRef.get()?.takeIf { it.isValid }
        val fallbackReaderSurface = localCaptureImageReader?.surface?.takeIf { it.isValid }
        // Never null out the sole VirtualDisplay surface when switching tabs if an ImageReader fallback is active
        val targetSurface = previewSurface ?: fallbackReaderSurface
        runCatching {
            if (targetSurface != null) {
                vd.surface = targetSurface
            }
        }
    }

    private fun registerProjectionCallback(projection: MediaProjection) {
        streamingEngine.registerProjectionCallback(
            projection = projection,
            onStopped = {
                projectionStopped.set(true)
                mediaProjection = null
                Log.i(TAG, "MediaProjection stopped by system or captured app ended")
                stopAllCaptureAndBroadcast(error = null)
            },
            onResized = { width, height ->
                if (width > 0 && height > 0) {
                    applySynchronizedCaptureResize(width, height)
                }
            },
            onVisibilityChanged = { isVisible ->
                val shieldOn = !isVisible
                isPrivacyShieldActive.set(shieldOn)
                Log.i(TAG, "Captured content visibility changed: visible=$isVisible, privacyShield=$shieldOn")
                ZroStreamCoordinator.updateTelemetry {
                    it.copy(
                        capturedContentVisible = isVisible,
                        privacyShieldActive = shieldOn
                    )
                }
                if (isVisible && isStreaming.get() && !isPaused.get()) {
                    requestVideoKeyFrame()
                }
                refreshNotification()
            }
        )
    }

    /**
     * Stage 2: Starts RTMP / YouTube Live broadcast.
     * - Default (1-Phone): captures Phone 1's full screen directly.
     * - 2-Phone Connected: streams the connected 2nd phone's mirrored screen immediately
     *   and supports automatic mid-stream switching between Phone 1 and Phone 2.
     */
    private fun startBroadcastSession(sessionId: String?, isReconnect: Boolean = false) {
        if (!ZroStreamCoordinator.tryAcquireSessionLock()) {
            Log.w(TAG, "Ignored duplicate stream start request")
            return
        }

        val dualState = DualPhoneEngine.shared.telemetry.value
        val secondPhoneAlreadyConnected =
            dualState.linkState == DualLinkState.CONNECTED &&
                dualState.role == DualPhoneRole.PHONE2_STUDIO

        val existingProjection = if (!projectionStopped.get()) mediaProjection else null
        val resultCode = ZroStreamCoordinator.pendingMediaProjectionResultCode
        val resultData = ZroStreamCoordinator.pendingMediaProjectionData
        val hasLocalProjectionGrant = existingProjection != null || (resultCode == Activity.RESULT_OK && resultData != null)

        val settings = ZroStreamCoordinator.currentStreamSettings
        val primaryUrl = settings.effectivePrimaryServerUrl()
        val backupUrl = settings.effectiveBackupServerUrl()
        val isDualMode = settings.broadcastMode == LiveBroadcastMode.DUAL_LIVE
        val shortsUrl = settings.effectiveShortsServerUrl()

        // Step 1: Strict pre-flight validation BEFORE initializing MediaProjection, encoders, or RTMP sockets
        val preflight = streamingEngine.validatePreflight(
            context = this,
            settings = settings,
            hasLocalProjectionGrant = hasLocalProjectionGrant,
            secondPhoneConnected = secondPhoneAlreadyConnected
        )
        if (!preflight.ready) {
            ZroStreamCoordinator.resetToIdle(preflight.errorMessage ?: "Stream pre-flight validation failed.")
            return
        }
        preflight.warnings.forEach { warn ->
            Log.w(TAG, "Preflight notice: $warn")
        }

        val perf = ZroStreamCoordinator.currentPerfSettings
        val devSnapshot = telemetryMonitor.snapshot()
        ZroStreamCoordinator.updateDeviceTemperature(
            devSnapshot.batteryTempCelsius,
            DeviceTelemetryMonitor.formatTemperature(devSnapshot)
        )
        val hardwareAllowedBitrate = DeviceTelemetryMonitor.maxAllowedBitrateKbps(
            telemetry = devSnapshot,
            profile = perf.profile,
            lowRamMode = perf.lowRamMode,
            lowDataMode = settings.lowDataMode
        ).coerceAtLeast(DeviceTelemetryMonitor.UNLOCKED_MAX_BITRATE_KBPS)
        val effectiveInitialBitrate = settings.bitrateKbps
            .coerceIn(DeviceTelemetryMonitor.MIN_BITRATE_KBPS, hardwareAllowedBitrate)

        activeSessionId = sessionId ?: "live_${System.currentTimeMillis()}"
        activeIsReconnect = isReconnect
        activeRtmpUrlUsed = primaryUrl
        activePlatformLabel = if (primaryUrl.contains("youtube.com", ignoreCase = true)) "YouTube Live" else "Custom RTMP"
        activeSessionTitle = settings.streamTitle
        activeSessionVisibility = settings.visibility.name
        activeSessionResolutionName = settings.resolution.name
        activeSessionResolutionLabel = settings.resolution.shortLabel
        val clampedFps = ZroStreamingEngine.clampTargetFpsForResolution(
            width = settings.resolution.width,
            height = settings.resolution.height,
            requestedFps = settings.fps
        )
        activeSessionFps = if (devSnapshot.isOverheating) {
            minOf(clampedFps, 60).coerceAtLeast(30)
        } else {
            clampedFps
        }
        activeBitrateKbps = effectiveInitialBitrate
        activeStereoAudio = ZroStreamCoordinator.currentAudioSettings.stereoOutput
        if (existingProjection == null) {
            activeCaptureMode = ZroStreamCoordinator.pendingCaptureMode
        }
        notifyFloatingOverlayRefresh()
        activeVideoSource = if (secondPhoneAlreadyConnected) {
            LiveVideoSource.REMOTE_SECOND_PHONE
        } else {
            LiveVideoSource.LOCAL_FULL_SCREEN
        }

        peakBitrateKbps.set(0)
        encodedVideoFrames.set(0L)
        droppedVideoFrames.set(0L)
        framesInLastSecond.set(0)
        isLiveConfirmed.set(false)
        isPaused.set(false)
        isPrivacyShieldActive.set(false)
        streamStartEpochMs = 0L
        cachedSps = null
        cachedPps = null
        cachedAsc = null
        firstVideoPtsUs = -1L
        firstAudioPtsUs = -1L

        val sourceLabel = when (activeVideoSource) {
            LiveVideoSource.REMOTE_SECOND_PHONE -> "2nd Phone Screen (Live Source)"
            LiveVideoSource.LOCAL_FULL_SCREEN -> if (activeCaptureMode == CaptureMode.GAME_APP_ONLY) {
                "Selected App Window"
            } else {
                "This Phone Full Screen"
            }
        }

        ZroStreamCoordinator.updateTelemetry {
            it.copy(
                state = StreamLifecycleState.CONNECTING,
                statusDetail = if (isReconnect) "Reconnecting to previous live session…" else "Initializing encoders & connecting to server…",
                activeServerUrl = primaryUrl,
                usingBackupServer = false,
                videoEncoderReady = false,
                audioEncoderReady = false,
                bytesSentTotal = 0L,
                durationSec = 0L,
                actualBitrateKbps = 0,
                targetBitrateKbps = activeBitrateKbps,
                actualFps = 0,
                targetFps = activeSessionFps,
                resolutionLabel = settings.resolution.shortLabel,
                droppedFrames = 0L,
                totalFrames = 0L,
                streamHealth = StreamHealth.GOOD,
                captureActive = true,
                capturePreviewActive = false,
                captureMode = activeCaptureMode,
                activeVideoSource = activeVideoSource,
                isReconnectedSession = isReconnect,
                captureSourceLabel = sourceLabel,
                thermalThrottled = false,
                errorMessage = null,
                activeSessionId = activeSessionId
            )
        }

        // Android 14+ requirement: call startForeground(MEDIA_PROJECTION) BEFORE getMediaProjection()
        promoteForeground(includeMediaProjection = hasLocalProjectionGrant)

        serviceScope.launch {
            try {
                // Persist active session snapshot for crash recovery (never writes stream key!)
                persistRecoverySnapshot(cleanlyEnded = false, lastError = null)
                if (isReconnect) {
                    CrashRecoveryStore.recordEvent(
                        applicationContext,
                        "RECOVERY",
                        "Reconnecting to previous live session (${activeSessionId ?: "unknown"})."
                    )
                }

                // Obtain or reuse valid MediaProjection strictly on ZroLiveEngineThread (guaranteed active Looper!)
                val projection: MediaProjection? = existingProjection ?: if (resultCode == Activity.RESULT_OK && resultData != null) {
                    val p = streamingEngine.acquireMediaProjection(
                        context = this@StreamingForegroundService,
                        resultCode = resultCode,
                        resultData = resultData,
                        onStopped = {
                            projectionStopped.set(true)
                            mediaProjection = null
                            Log.i(TAG, "MediaProjection stopped by system or captured app ended")
                            stopAllCaptureAndBroadcast(error = null)
                        },
                        onResized = { width, height ->
                            if (width > 0 && height > 0) {
                                applySynchronizedCaptureResize(width, height)
                            }
                        },
                        onVisibilityChanged = { isVisible ->
                            val shieldOn = !isVisible
                            isPrivacyShieldActive.set(shieldOn)
                            Log.i(TAG, "Captured content visibility changed: visible=$isVisible, privacyShield=$shieldOn")
                            ZroStreamCoordinator.updateTelemetry {
                                it.copy(
                                    capturedContentVisible = isVisible,
                                    privacyShieldActive = shieldOn
                                )
                            }
                            if (isVisible && isStreaming.get() && !isPaused.get()) {
                                requestVideoKeyFrame()
                            }
                            refreshNotification()
                        }
                    )
                    ZroStreamCoordinator.clearPendingMediaProjection()
                    ZroStreamCoordinator.tryAcquireCaptureLock()
                    projectionStopped.set(false)
                    mediaProjection = p
                    p
                } else {
                    null
                }

                // Step 2: Connect to RTMP/RTMPS server FIRST so SPS/PPS, AAC sequence header,
                // and the initial IDR keyframe are sent immediately with zero startup loss.
                ZroStreamCoordinator.updateTelemetry {
                    it.copy(
                        state = StreamLifecycleState.CONNECTING,
                        statusDetail = "Handshaking with streaming server…"
                    )
                }
                val publisher = RtmpPublisher()
                rtmpPublisher = publisher
                val connectResult = publisher.connectWithFailover(
                    primaryUrl = primaryUrl,
                    backupUrl = backupUrl,
                    streamKey = settings.streamKey,
                    preferBackup = settings.useBackupServer
                )
                if (connectResult.isFailure) {
                    val msg = connectResult.exceptionOrNull()?.localizedMessage
                        ?: "Unable to connect to RTMP server. Verify your Stream RTMP URL, Stream Key, and internet connection."
                    stopAllCaptureAndBroadcast(error = msg)
                    return@launch
                }

                val connInfo = connectResult.getOrThrow()
                val (width, height) = resolveDimensions(settings.resolution.width, settings.resolution.height, settings.effectiveOrientation())
                activeStreamWidth = width
                activeStreamHeight = height
                activeSessionFps = ZroStreamingEngine.clampTargetFpsForResolution(width, height, activeSessionFps)
                publisher.configureTargetFps(activeSessionFps)

                ZroStreamCoordinator.updateTelemetry {
                    it.copy(
                        state = StreamLifecycleState.CONNECTED,
                        activeServerUrl = connInfo.serverUrl,
                        usingBackupServer = connInfo.usedBackup,
                        statusDetail = "Connected (${connInfo.latencyMs} ms). Starting H.264 video & AAC audio encoders…"
                    )
                }
                refreshNotification()

                // Step 3: Send onMetaData & initial AAC sequence header immediately after publish confirmation
                activeAudioBitrateKbps = ZroStreamCoordinator.currentAudioSettings.clampedAudioBitrateKbps()
                publisher.sendMetaData(
                    width = width,
                    height = height,
                    fps = activeSessionFps,
                    videoBitrateKbps = activeBitrateKbps,
                    audioSampleRate = ZroAudioEngine.SAMPLE_RATE,
                    audioBitrateKbps = activeAudioBitrateKbps,
                    stereo = activeStereoAudio
                )
                val fallbackAsc = RtmpPublisher.buildAacAudioSpecificConfig(ZroAudioEngine.SAMPLE_RATE, activeStereoAudio)
                cachedAsc = fallbackAsc
                publisher.sendAacSequenceHeader(fallbackAsc)

                // Acquire CPU partial wake lock + high-performance Wi-Fi lock + thermal listener for BGMI stability
                acquireBroadcastWakeLock()
                registerThermalStatusListenerIfSupported()

                // Step 4: Initialize Hardware H.264 Video Encoder & Single Monotonic A/V Clock
                selectedTargetBitrateKbps = activeBitrateKbps
                baseSessionFps = activeSessionFps
                thermalFpsThrottledFlag = false
                streamClockOriginNs = System.nanoTime()
                val encoderName = setupVideoEncoder(width, height, activeSessionFps, activeBitrateKbps)
                Log.i(
                    TAG,
                    "Broadcast encoder initialized: ${width}x${height}@${activeSessionFps}fps target=${activeBitrateKbps}kbps encoder=$encoderName"
                )
                // Re-assert target bitrate in telemetry immediately on start so HUD shows the exact configured target.
                ZroStreamCoordinator.updateTelemetry {
                    it.copy(
                        targetBitrateKbps = activeBitrateKbps,
                        selectedBitrateKbps = selectedTargetBitrateKbps,
                        targetFps = activeSessionFps
                    )
                }
                // Keep any existing VirtualDisplay alive until GlLiveStreamCompositor rebinds its SurfaceTexture
                // so Android 14+ MediaProjection never loses its sole display or goes permanently black.

                // Step 4B: If Dual Live (16:9 + 9:16), initialize separate secondary portrait H.264 encoder & RTMP publisher
                isDualLiveActive.set(false)
                secondaryCachedSps = null
                secondaryCachedPps = null
                secondaryFirstVideoPtsUs = -1L
                if (isDualMode) {
                    ZroStreamCoordinator.updateTelemetry {
                        it.copy(statusDetail = "16:9 connected. Connecting 9:16 Shorts Live secondary encoder…")
                    }
                    val secPub = RtmpPublisher()
                    secondaryRtmpPublisher = secPub
                    val secConnect = secPub.connectWithFailover(
                        primaryUrl = shortsUrl,
                        backupUrl = "",
                        streamKey = settings.shortsStreamKey,
                        preferBackup = false
                    )
                    if (secConnect.isFailure) {
                        val secErr = secConnect.exceptionOrNull()?.localizedMessage ?: "Secondary Shorts RTMP connection failed."
                        stopAllCaptureAndBroadcast(error = "Dual Live Shorts RTMP failed: $secErr")
                        return@launch
                    }
                    val (secRawW, secRawH) = settings.effectiveSecondaryShortsDimensions()
                    val (secW, secH) = resolveAlignedDimensions(secRawW, secRawH, portrait = true)
                    activeSecondaryWidth = secW
                    activeSecondaryHeight = secH
                    val secFps = minOf(activeSessionFps, 30)
                    val secBitrate = (activeBitrateKbps * 0.65f).toInt().coerceIn(1500, 6000)
                    secPub.sendMetaData(
                        width = secW,
                        height = secH,
                        fps = secFps,
                        videoBitrateKbps = secBitrate,
                        audioSampleRate = ZroAudioEngine.SAMPLE_RATE,
                        audioBitrateKbps = activeAudioBitrateKbps,
                        stereo = activeStereoAudio
                    )
                    secPub.sendAacSequenceHeader(fallbackAsc)
                    setupSecondaryVideoEncoder(secW, secH, secFps, secBitrate)
                    isDualLiveActive.set(true)
                }

                ZroStreamCoordinator.updateTelemetry {
                    it.copy(
                        activeEncoderName = if (isDualLiveActive.get()) "$encoderName + Dual 9:16" else encoderName,
                        videoEncoderReady = true,
                        statusDetail = if (isDualLiveActive.get()) {
                            "Dual Live encoders active (16:9 + 9:16). Starting AAC audio mixer…"
                        } else {
                            "Video encoder active ($encoderName). Starting AAC audio mixer…"
                        }
                    )
                }

                // Step 5: Initialize AAC Audio Encoder & attach unified ZroAudioEngine mixer with custom 64-360 kbps
                setupAudioEncoder(activeStereoAudio, activeAudioBitrateKbps)
                ZroAudioEngine.applyPerformanceSettings(perf)
                val hasMic = ZroAudioEngine.hasMicPermission(this@StreamingForegroundService)
                ZroAudioEngine.startStreamingAudio(
                    context = this@StreamingForegroundService,
                    mediaProjection = projection,
                    forceStereo = activeStereoAudio
                )
                if (hasMic) {
                    ZroAudioEngine.setBroadcastPcmConsumer { pcmBytes, length, ptsUs ->
                        if (!isPaused.get() && isStreaming.get()) {
                            feedPcmToAacEncoder(pcmBytes, length, ptsUs)
                        }
                    }
                } else {
                    // Keep YouTube Live audio track alive with valid silent AAC frames if mic permission is denied
                    startSilentAudioFallbackLoop(activeStereoAudio)
                }

                isStreaming.set(true)
                // Anchor authoritative monotonic Foreground Service timer immediately on RTMP start
                streamStartEpochMs = System.currentTimeMillis()
                streamStartElapsedRealtime = SystemClock.elapsedRealtime()
                StreamStateManager.markStreamStarted(
                    startElapsedRealtime = streamStartElapsedRealtime,
                    targetBitrateKbps = selectedTargetBitrateKbps
                )
                startLiveTimerLoop()

                ZroStreamCoordinator.updateTelemetry {
                    it.copy(
                        state = StreamLifecycleState.SENDING_VIDEO,
                        audioEncoderReady = true,
                        gameAudioCaptureActive = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && projection != null,
                        gameAudioCaptureNote = ZroAudioEngine.gameCaptureStatus.value,
                        statusDetail = if (isDualLiveActive.get()) {
                            "Sending Dual Live (16:9 + 9:16 Shorts) H.264 & AAC…"
                        } else {
                            "Sending GPU Zero-Copy H.264 video & AAC audio…"
                        }
                    )
                }
                refreshNotification()

                // Start pure GPU Zero-Copy OpenGL compositor (VirtualDisplay -> SurfaceTexture OES -> MediaCodec InputSurface)
                // Falls back to StudioLiveCompositor hardware canvas only if EGL is unavailable or Dual Live secondary surface needs canvas
                startStudioCompositorLoop(projection, width, height, lockLandscape16x9 = !settings.broadcastMode.isVertical)

                // Request an immediate IDR keyframe, start draining, and run a 150ms instant Go-Live booster
                // so YouTube Studio locks onto SPS/PPS + first IDR keyframe within 200ms with zero delay.
                requestVideoKeyFrame()
                startVideoDrainLoop()
                if (isDualLiveActive.get()) {
                    startSecondaryVideoDrainLoop()
                }
                startAudioDrainLoop()
                launchInstantGoLiveIdrBooster()
                startTelemetryAndStabilityLoop()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start broadcast: ${e.message}", e)
                CrashRecoveryStore.recordEvent(applicationContext, "ENCODER", "Broadcast init error: ${e.localizedMessage}")
                stopAllCaptureAndBroadcast(error = e.localizedMessage ?: "Broadcast initialization failed.")
            }
        }
    }

    /**
     * Switches live video source on the fly without disconnecting RTMP/YouTube Live:
     * Because StudioLiveCompositor pulls from the active video source every frame,
     * switching between 2nd Phone and Auto Solo local screen is seamless with zero RTMP drop.
     */
    private fun switchActiveVideoSource(target: LiveVideoSource) {
        if (activeVideoSource == target) return
        activeVideoSource = target
        if (!isStreaming.get()) {
            ZroStreamCoordinator.updateTelemetry {
                it.copy(
                    activeVideoSource = target,
                    captureSourceLabel = if (target == LiveVideoSource.REMOTE_SECOND_PHONE) {
                        "2nd Phone Screen (Live Source)"
                    } else {
                        "This Phone Full Screen"
                    }
                )
            }
            return
        }

        if (target == LiveVideoSource.REMOTE_SECOND_PHONE) {
            requestVideoKeyFrame()
            ZroStreamCoordinator.updateTelemetry {
                it.copy(
                    activeVideoSource = LiveVideoSource.REMOTE_SECOND_PHONE,
                    captureSourceLabel = "2nd Phone Screen (Auto-Switched)",
                    statusDetail = "Live — restored 2nd phone gameplay capture"
                )
            }
        } else {
            val proj = if (!projectionStopped.get()) mediaProjection else null
            if (proj != null && glCompositor == null && localCaptureImageReader == null) {
                startLocalScreenFrameCapture(proj, activeStreamWidth, activeStreamHeight)
            }
            requestVideoKeyFrame()
            ZroStreamCoordinator.updateTelemetry {
                it.copy(
                    activeVideoSource = LiveVideoSource.LOCAL_FULL_SCREEN,
                    captureSourceLabel = if (proj != null) {
                        "This Phone Screen (Auto Solo Mode)"
                    } else {
                        "Auto Solo — Standby (Grant screen capture)"
                    },
                    statusDetail = if (proj != null) {
                        "Auto Solo Mode: switched to this phone's screen capture"
                    } else {
                        "2nd phone disconnected. Grant screen capture or reconnect 2nd phone."
                    }
                )
            }
        }
        refreshNotification()
    }

    /**
     * Captures this phone's real MediaProjection display frames via ImageReader on a dedicated HandlerThread.
     * Feeds BOTH StudioCanvasPreview (OBS Preview) and StudioLiveCompositor (Live RTMP H.264 output).
     */
    private fun startLocalScreenFrameCapture(projection: MediaProjection, targetW: Int, targetH: Int) {
        stopLocalScreenFrameCapture()
        runCatching {
            // Preserve the real display orientation aspect ratio so portrait (9:16) is never squished
            // into a square (1080x1080) or misaligned vertical strip during local Test/Preview.
            val (physW, physH) = resolveCurrentPhysicalDisplaySize()
            val refW = if (physW > 0 && physH > 0) physW else targetW
            val refH = if (physW > 0 && physH > 0) physH else targetH
            val maxLongEdge = 1280f
            val longEdge = maxOf(refW, refH).coerceAtLeast(16).toFloat()
            val scale = if (longEdge > maxLongEdge) maxLongEdge / longEdge else 1f
            val capW = (((refW * scale).toInt().coerceAtLeast(16) + 1) / 2) * 2
            val capH = (((refH * scale).toInt().coerceAtLeast(16) + 1) / 2) * 2
            lastCaptureDisplayW = capW
            lastCaptureDisplayH = capH
            val thread = HandlerThread("ZroLocalCapture").apply { start() }
            localCaptureHandlerThread = thread
            val handler = Handler(thread.looper)
            val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3)
            localCaptureImageReader = reader

            // Double-buffered bitmaps + pre-bound Canvas eliminate per-frame allocations & reduce GC heat
            var writeIndex = 0
            val frontBuffers = arrayOfNulls<Bitmap>(2)
            val frontCanvases = arrayOfNulls<Canvas>(2)
            var paddedTmp: Bitmap? = null
            val srcCrop = Rect(0, 0, capW, capH)
            val dstCrop = Rect(0, 0, capW, capH)
            val copyPaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)

            // Reuse a single downscaled mirror buffer when acting as Dual-Phone Phone 1 (eliminates a 2nd VirtualDisplay!)
            val mirrorW = 854
            val mirrorH = 480
            var mirrorScaledBmp: Bitmap? = null
            var mirrorScaledCanvas: Canvas? = null
            val mirrorDstRect = Rect(0, 0, mirrorW, mirrorH)
            val mirrorBaos = ByteArrayOutputStream(48 * 1024)
            var lastMirrorPushMs = 0L

            reader.setOnImageAvailableListener({ r ->
                val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    if (isPrivacyShieldActive.get()) return@setOnImageAvailableListener
                    val plane = img.planes.firstOrNull() ?: return@setOnImageAvailableListener
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * capW
                    val paddedW = capW + rowPadding / pixelStride

                    val nextIdx = (writeIndex + 1) % 2
                    var outBmp = frontBuffers[nextIdx]
                    if (outBmp == null || outBmp.isRecycled || outBmp.width != capW || outBmp.height != capH) {
                        outBmp = Bitmap.createBitmap(capW, capH, Bitmap.Config.ARGB_8888)
                        frontBuffers[nextIdx] = outBmp
                        frontCanvases[nextIdx] = Canvas(outBmp)
                    }

                    if (paddedW == capW) {
                        outBmp.copyPixelsFromBuffer(plane.buffer)
                    } else {
                        var tmp = paddedTmp
                        if (tmp == null || tmp.isRecycled || tmp.width != paddedW || tmp.height != capH) {
                            tmp = Bitmap.createBitmap(paddedW, capH, Bitmap.Config.ARGB_8888)
                            paddedTmp = tmp
                        }
                        tmp.copyPixelsFromBuffer(plane.buffer)
                        val dstCanvas = frontCanvases[nextIdx] ?: Canvas(outBmp).also { frontCanvases[nextIdx] = it }
                        dstCanvas.drawBitmap(tmp, srcCrop, dstCrop, copyPaint)
                    }
                    writeIndex = nextIdx
                    ZroStreamCoordinator.updateLocalCapturedFrame(outBmp)

                    // Unified Dual-Phone mirror push (~15 FPS) without running a duplicate VirtualDisplay
                    val dt = DualPhoneEngine.shared.telemetry.value
                    if (dt.role == DualPhoneRole.PHONE1_GAMEPLAY &&
                        dt.linkState == DualLinkState.CONNECTED &&
                        !isPaused.get()
                    ) {
                        val now = System.currentTimeMillis()
                        if (now - lastMirrorPushMs >= 66L) {
                            lastMirrorPushMs = now
                            var mBmp = mirrorScaledBmp
                            if (mBmp == null || mBmp.isRecycled) {
                                mBmp = Bitmap.createBitmap(mirrorW, mirrorH, Bitmap.Config.ARGB_8888)
                                mirrorScaledBmp = mBmp
                                mirrorScaledCanvas = Canvas(mBmp)
                            }
                            mirrorScaledCanvas?.drawBitmap(outBmp, srcCrop, mirrorDstRect, null)
                            mirrorBaos.reset()
                            mBmp.compress(Bitmap.CompressFormat.JPEG, 68, mirrorBaos)
                            DualPhoneEngine.shared.pushMirroredFrameJpeg(mirrorBaos.toByteArray(), mirrorW, mirrorH, minIntervalMs = 66L)
                        }
                    }
                } catch (_: Exception) {
                    // Best-effort frame acquisition
                } finally {
                    runCatching { img.close() }
                }
            }, handler)

            // Reuse the SINGLE VirtualDisplay on Android 10-15+ (never call projection.createVirtualDisplay twice!)
            createOrUpdateVirtualDisplay(projection, capW, capH, reader.surface)
        }.onFailure { e ->
            Log.w(TAG, "Local screen frame capture init warning: ${e.message}")
            stopLocalScreenFrameCapture()
        }
    }

    /** Closes only the preview ImageReader/thread while keeping the sole VirtualDisplay alive for GL handoff. */
    private fun stopLocalScreenFrameCaptureReaderOnly() {
        pendingReaderCloseRunnable?.let { mainLooperHandler.removeCallbacks(it) }
        pendingReaderCloseRunnable = null
        runCatching { localCaptureImageReader?.close() }; localCaptureImageReader = null
        runCatching { localCaptureHandlerThread?.quitSafely() }; localCaptureHandlerThread = null
    }

    private fun stopLocalScreenFrameCapture() {
        stopLocalScreenFrameCaptureReaderOnly()
    }

    /**
     * Dedicated 500ms monotonic live timer running strictly inside [StreamingForegroundService].
     * Publishes `HH:MM:SS` to [StreamStateManager] (Start Live, Remote Control, Floating Overlay,
     * and Persistent Notification) so the timer never freezes at `00:00:02` when switching to BGMI.
     */
    private fun startLiveTimerLoop() {
        liveTimerJob?.cancel()
        liveTimerJob = serviceScope.launch(Dispatchers.Main.immediate) {
            var tickCount = 0
            while (isActive && isStreaming.get()) {
                try {
                    val snap = StreamStateManager.tick(SystemClock.elapsedRealtime())
                    ZroStreamCoordinator.updateTelemetry { prev ->
                        if (prev.durationSec == snap.elapsedSeconds) prev else prev.copy(durationSec = snap.elapsedSeconds)
                    }
                    tickCount++
                    // Update persistent notification smoothly every 1s (every 2x 500ms ticks)
                    if (tickCount % 2 == 0) {
                        refreshNotification()
                    }
                } catch (_: Throwable) {
                    // Never allow a transient UI/notification error to halt the monotonic live timer
                }
                delay(StreamStateManager.TIMER_TICK_INTERVAL_MS)
            }
        }
    }

    /**
     * Pure GPU Zero-Copy Broadcast Compositor Loop:
     *   `VirtualDisplay` -> `SurfaceTexture (OES)` -> `GlLiveStreamCompositor` -> `MediaCodec.createInputSurface()`
     *
     * Strictly paced to `activeSessionFps` (30 FPS / 33.3ms default) with zero per-frame allocations
     * and monotonic `System.nanoTime()` presentation timestamps synced with [ZroAudioEngine].
     * Removes CPU `ImageReader` / `Bitmap.compress()` from the live encoding path.
     */
    private fun startStudioCompositorLoop(
        projection: MediaProjection? = mediaProjection,
        width: Int = activeStreamWidth,
        height: Int = activeStreamHeight,
        lockLandscape16x9: Boolean = width >= height,
        primarySurface: Surface? = videoInputSurface
    ) {
        // Fast zero-reset upgrade: when transitioning from Test Mode (pbuffer) -> Live Mode (encoder Surface),
        // keep the exact same GL thread, oesTextureId, SurfaceTexture, and VirtualDisplay alive!
        val existingComp = glCompositor
        val existingThread = glRenderThread
        val existingLooper = existingThread?.looper
        val (sharpW, sharpH) = ZroStreamingEngine.resolveSharpNativeDimensions(width, height)
        val sameOutputSize = existingComp != null &&
            existingComp.outputWidth == sharpW &&
            existingComp.outputHeight == sharpH
        if (glLoopRunning && existingComp != null && sameOutputSize && existingThread != null && existingThread.isAlive && existingLooper != null) {
            val existingHandler = Handler(existingLooper)
            val (physW, physH) = resolveCurrentPhysicalDisplaySize()
            val (initCapW, initCapH) = computeCaptureVirtualDisplaySize(physW, physH, sharpW, sharpH)
            existingComp.updateSourceDimensions(initCapW, initCapH)
            existingComp.thermalMitigationActive = thermalFpsThrottledFlag || ZroStreamCoordinator.currentPerfSettings.lowRamMode
            existingHandler.post {
                val switched = existingComp.attachEncoderSurface(primarySurface)
                if (!switched && primarySurface != null) {
                    Log.w(TAG, "Hot encoder surface attach failed; rebuilding GL compositor cleanly")
                    startStudioCompositorLoopFresh(projection, width, height, lockLandscape16x9, primarySurface)
                } else if (primarySurface != null) {
                    requestVideoKeyFrame()
                }
            }
            if (isDualLiveActive.get() && secondaryVideoInputSurface != null) {
                startSecondaryDualCanvasLoop()
            }
            return
        }
        startStudioCompositorLoopFresh(projection, width, height, lockLandscape16x9, primarySurface)
    }

    private fun startStudioCompositorLoopFresh(
        projection: MediaProjection? = mediaProjection,
        width: Int = activeStreamWidth,
        height: Int = activeStreamHeight,
        lockLandscape16x9: Boolean = width >= height,
        primarySurface: Surface? = videoInputSurface
    ) {
        stopStudioCompositorLoop()

        val thread = HandlerThread(
            "ZroGlCompositorThread",
            android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY
        ).apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
        glRenderThread = thread
        val glHandler = Handler(thread.looper)
        glLoopRunning = true

        glHandler.post {
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            val (sharpW, sharpH) = ZroStreamingEngine.resolveSharpNativeDimensions(width, height)
            val (physW, physH) = resolveCurrentPhysicalDisplaySize()
            val (initCapW, initCapH) = computeCaptureVirtualDisplaySize(physW, physH, sharpW, sharpH)
            val compositor = GlLiveStreamCompositor(
                context = applicationContext,
                outputWidth = sharpW,
                outputHeight = sharpH,
                targetFps = activeSessionFps.coerceIn(15, 90),
                lockLandscape16x9 = lockLandscape16x9
            )
            compositor.updateSourceDimensions(initCapW, initCapH)
            val glReady = compositor.initialize(primarySurface, glHandler)
            if (glReady) {
                compositor.thermalMitigationActive = thermalFpsThrottledFlag || ZroStreamCoordinator.currentPerfSettings.lowRamMode
                glCompositor = compositor
                lastCaptureDisplayW = initCapW
                lastCaptureDisplayH = initCapH
                registerCaptureDisplayListener()
                val vdSurface = compositor.virtualDisplaySurface
                if (projection != null && !projectionStopped.get() && vdSurface != null && vdSurface.isValid) {
                    streamingEngine.postOnEngineThread {
                        if (glLoopRunning && !projectionStopped.get()) {
                            // Bind the SINGLE VirtualDisplay straight to the GL SurfaceTexture surface FIRST
                            // using real display orientation ratio, then delay closing the old preview ImageReader
                            // so SurfaceFlinger finishes switching BufferQueue producers cleanly with zero black frames.
                            val boundOk = createOrUpdateVirtualDisplay(projection, initCapW, initCapH, vdSurface)
                            scheduleDelayedReaderClose()
                            if (!boundOk) {
                                Log.e(TAG, "VirtualDisplay failed to bind to GL SurfaceTexture — projection invalid or revoked")
                                projectionStopped.set(true)
                                mediaProjection = null
                                stopAllCaptureAndBroadcast(
                                    error = "Screen capture permission expired or was revoked. Tap Start Live to grant permission again."
                                )
                            } else {
                                requestVideoKeyFrame()
                                Log.i(
                                    TAG,
                                    "1:1 capture lock active: encoder=${sharpW}x${sharpH}@${activeSessionFps}fps " +
                                        "target=${activeBitrateKbps}kbps virtualDisplay=${initCapW}x${initCapH}@${resolveDensityDpi()}dpi"
                                )
                            }
                        }
                    }
                } else if (activeVideoSource == LiveVideoSource.REMOTE_SECOND_PHONE && vdSurface != null && vdSurface.isValid) {
                    // Phone 2 Studio Host: decode Phone 1's H.264 feed straight into GL OES SurfaceTexture (zero CPU copy!)
                    DualPhoneEngine.shared.setCompositorDecoderSurface(vdSurface)
                    DualPhoneEngine.shared.sendKeyframeRequest()
                } else if (activeVideoSource != LiveVideoSource.REMOTE_SECOND_PHONE) {
                    Log.e(TAG, "GL compositor started without valid MediaProjection (proj=${projection != null}, stopped=${projectionStopped.get()}, vdValid=${vdSurface?.isValid})")
                    stopAllCaptureAndBroadcast(
                        error = "Screen capture session unavailable. Tap Start Live to grant screen capture permission again."
                    )
                    return@post
                }
                var nextFrameDeadlineNs = System.nanoTime()
                val renderTick = object : Runnable {
                    override fun run() {
                        val captureAlive = isStreaming.get() ||
                            ZroStreamCoordinator.isCaptureActive() ||
                            (mediaProjection != null && !projectionStopped.get())
                        if (!glLoopRunning || !captureAlive) {
                            compositor.release()
                            if (glCompositor === compositor) glCompositor = null
                            return
                        }
                        val liveNow = isStreaming.get()
                        val isMirrorEncoding = mirrorVideoEncoder != null && !projectionStopped.get()
                        val workspace = ZroStreamCoordinator.activeStudioWorkspace.value
                        val isStaticScene = !isMirrorEncoding && (
                            isPrivacyShieldActive.get() ||
                                workspace.brbActive ||
                                workspace.activeSceneSlot != SceneSlot.GAMEPLAY_LIVE
                            )
                        val hasAnyPreview = ZroStreamCoordinator.liveStudioPreviewTarget.get() != null ||
                            ZroStreamCoordinator.floatingPreviewTarget.get() != null ||
                            ZroStreamCoordinator.floatingPreviewActive.value
                        val targetFps = when {
                            isMirrorEncoding -> activeSessionFps.coerceIn(30, 60)
                            !liveNow && (!hasAnyPreview || isStaticScene) -> 15
                            !liveNow -> minOf(activeSessionFps, 30).coerceAtLeast(15)
                            isStaticScene -> minOf(activeSessionFps, 15).coerceAtLeast(10)
                            else -> activeSessionFps.coerceAtLeast(15).coerceAtMost(90)
                        }
                        val frameIntervalNs = 1_000_000_000L / targetFps

                        if (!isPaused.get()) {
                            // Keep SurfaceTexture draining + in-app/floating previews alive even offline or under RTMP congestion
                            val congested = liveNow && rtmpPublisher?.isQueueCongested == true
                            val submitNow = ((liveNow && !congested) || isMirrorEncoding) && compositor.hasEncoderSurface
                            val remoteFrame = if (!isMirrorEncoding && activeVideoSource == LiveVideoSource.REMOTE_SECOND_PHONE) {
                                DualPhoneEngine.shared.mirroredFrame.value
                            } else {
                                null
                            }
                            val nowNs = System.nanoTime()
                            compositor.onDrawFrame(
                                presentationTimeNs = nowNs,
                                workspace = workspace,
                                privacyShieldActive = !isMirrorEncoding && isPrivacyShieldActive.get(),
                                remoteGameplayBitmap = remoteFrame,
                                submitToEncoder = submitNow
                            )
                            if (liveNow && congested) {
                                droppedVideoFrames.incrementAndGet()
                            }
                        }

                        nextFrameDeadlineNs += frameIntervalNs
                        val nowAfterNs = System.nanoTime()
                        if (nextFrameDeadlineNs < nowAfterNs - frameIntervalNs) {
                            nextFrameDeadlineNs = nowAfterNs + frameIntervalNs
                        }
                        val remainingNs = (nextFrameDeadlineNs - nowAfterNs).coerceIn(0L, 100_000_000L)
                        val remainingMs = (remainingNs + 500_000L) / 1_000_000L
                        if (remainingMs <= 0L) {
                            glHandler.post(this)
                        } else {
                            val targetUptimeMs = SystemClock.uptimeMillis() + remainingMs
                            glHandler.postAtTime(this, targetUptimeMs)
                        }
                    }
                }
                glHandler.post(renderTick)
            } else {
                compositor.release()
                // Headless / non-EGL fallback (e.g., Robolectric tests or unsupported GPU driver)
                if (projection != null && !projectionStopped.get() && localCaptureImageReader == null) {
                    startLocalScreenFrameCapture(projection, sharpW, sharpH)
                }
                if (primarySurface != null) {
                    startHardwareCanvasFallbackLoop(primarySurface)
                }
            }
        }

        // Secondary 9:16 Shorts surface pump when Dual Live is active
        if (isDualLiveActive.get() && secondaryVideoInputSurface != null) {
            startSecondaryDualCanvasLoop()
        }
    }

    private fun startHardwareCanvasFallbackLoop(primarySurface: Surface) {
        compositorPumpJob?.cancel()
        compositorPumpJob = serviceScope.launch {
            while (isActive && isStreaming.get()) {
                val frameStartMs = System.currentTimeMillis()
                val workspace = ZroStreamCoordinator.activeStudioWorkspace.value
                val effectiveFps = activeSessionFps.coerceIn(15, 90)
                val targetIntervalMs = (1000L / effectiveFps).coerceAtLeast(10L)

                if (!isPaused.get()) {
                    val meters = ZroAudioEngine.meterState.value
                    val chat = ZroStreamCoordinator.liveChatMessages.value
                    val remoteFrame = DualPhoneEngine.shared.mirroredFrame.value
                    val localFrame = ZroStreamCoordinator.localCapturedFrame.value
                    val gameplayFrame = if (activeVideoSource == LiveVideoSource.REMOTE_SECOND_PHONE) {
                        remoteFrame ?: localFrame
                    } else {
                        localFrame ?: remoteFrame
                    }
                    try {
                        if (!primarySurface.isValid) break
                        val canvas = primarySurface.lockHardwareCanvas()
                        try {
                            liveCompositor.renderFrame(
                                canvas = canvas,
                                workspace = workspace,
                                gameplayBitmap = gameplayFrame,
                                audioMeters = meters,
                                chatMessages = chat,
                                privacyShieldActive = isPrivacyShieldActive.get(),
                                forceVerticalSceneOverride = false
                            )
                        } finally {
                            primarySurface.unlockCanvasAndPost(canvas)
                        }
                    } catch (_: Exception) {
                        delay(24L)
                    }
                }
                val elapsed = System.currentTimeMillis() - frameStartMs
                delay((targetIntervalMs - elapsed).coerceAtLeast(4L))
            }
        }
    }

    private fun startSecondaryDualCanvasLoop() {
        val secSurface = secondaryVideoInputSurface ?: return
        compositorPumpJob = serviceScope.launch {
            while (isActive && isStreaming.get() && isDualLiveActive.get()) {
                val frameStartMs = System.currentTimeMillis()
                val targetIntervalMs = (1000L / minOf(activeSessionFps, 30).coerceAtLeast(15))
                if (!isPaused.get() && secSurface.isValid) {
                    val workspace = ZroStreamCoordinator.activeStudioWorkspace.value
                    val gameplayFrame = DualPhoneEngine.shared.mirroredFrame.value
                        ?: ZroStreamCoordinator.localCapturedFrame.value
                    try {
                        val secCanvas = secSurface.lockHardwareCanvas()
                        try {
                            liveCompositor.renderFrame(
                                canvas = secCanvas,
                                workspace = workspace,
                                gameplayBitmap = gameplayFrame,
                                audioMeters = ZroAudioEngine.meterState.value,
                                chatMessages = ZroStreamCoordinator.liveChatMessages.value,
                                privacyShieldActive = isPrivacyShieldActive.get(),
                                forceVerticalSceneOverride = true
                            )
                        } finally {
                            secSurface.unlockCanvasAndPost(secCanvas)
                        }
                    } catch (_: Exception) {
                        delay(24L)
                    }
                }
                val elapsed = System.currentTimeMillis() - frameStartMs
                delay((targetIntervalMs - elapsed).coerceAtLeast(4L))
            }
        }
    }

    private fun stopStudioCompositorLoop() {
        glLoopRunning = false
        DualPhoneEngine.shared.setCompositorDecoderSurface(null)
        compositorPumpJob?.cancel()
        compositorPumpJob = null
        val thread = glRenderThread
        glRenderThread = null
        val comp = glCompositor
        glCompositor = null
        val threadLooper = thread?.looper
        if (thread != null && thread.isAlive && threadLooper != null) {
            runCatching {
                Handler(threadLooper).post {
                    runCatching { comp?.release() }
                    runCatching { thread.quitSafely() }
                }
            }.onFailure {
                runCatching { comp?.release() }
                runCatching { thread.quitSafely() }
            }
        } else {
            runCatching { comp?.release() }
            runCatching { thread?.quitSafely() }
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireBroadcastWakeLock() {
        runCatching {
            if (streamWakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                streamWakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ZroLive:BroadcastWakeLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (streamWakeLock?.isHeld != true) {
                streamWakeLock?.acquire(6 * 60 * 60 * 1000L) // Max 6h safety timeout
            }
        }
        runCatching {
            if (streamWifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                streamWifiLock = runCatching {
                    wm?.createWifiLock(lockMode, "ZroLive:BroadcastWifiLock")
                }.getOrNull() ?: wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ZroLive:BroadcastWifiLock")
                streamWifiLock?.setReferenceCounted(false)
            }
            if (streamWifiLock?.isHeld != true) {
                streamWifiLock?.acquire()
            }
        }
    }

    private fun releaseBroadcastWakeLock() {
        runCatching {
            if (streamWakeLock?.isHeld == true) {
                streamWakeLock?.release()
            }
        }
        runCatching {
            if (streamWifiLock?.isHeld == true) {
                streamWifiLock?.release()
            }
        }
    }

    private fun releaseVirtualDisplayOnly() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
    }

    private suspend fun persistRecoverySnapshot(cleanlyEnded: Boolean, lastError: String?) {
        val sid = activeSessionId ?: return
        val cfg = ZroStreamCoordinator.currentStreamSettings
        val now = System.currentTimeMillis()
        val elapsed = if (streamStartEpochMs > 0L) (now - streamStartEpochMs) / 1000L else 0L
        runCatching {
            settingsStore.saveActiveLiveSnapshot(
                ActiveLiveSessionSnapshot(
                    sessionId = sid,
                    title = activeSessionTitle,
                    rtmpUrl = activeRtmpUrlUsed.ifBlank { cfg.effectivePrimaryServerUrl() },
                    platformLabel = activePlatformLabel,
                    resolutionName = activeSessionResolutionName.ifBlank { cfg.resolution.name },
                    resolutionLabel = activeSessionResolutionLabel.ifBlank { cfg.resolution.shortLabel },
                    fps = activeSessionFps,
                    bitrateKbps = activeBitrateKbps,
                    activeSceneSlotName = ZroStreamCoordinator.activeSceneSlotName,
                    startedAtEpochMs = if (streamStartEpochMs > 0L) streamStartEpochMs else now,
                    lastUpdatedEpochMs = now,
                    durationSec = elapsed,
                    cleanlyEnded = cleanlyEnded,
                    lastError = lastError?.let { CrashRecoveryStore.scrubSecrets(it) }
                )
            )
        }
    }

    private fun hasActiveInternetConnection(): Boolean = streamingEngine.checkActiveInternet(this)

    private fun resolveDimensions(rawW: Int, rawH: Int, orientation: StreamOrientation): Pair<Int, Int> {
        val portrait = when (orientation) {
            StreamOrientation.PORTRAIT -> true
            StreamOrientation.LANDSCAPE -> false
            StreamOrientation.AUTO -> resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
        }
        return resolveAlignedDimensions(rawW, rawH, portrait)
    }

    private fun setupVideoEncoder(width: Int, height: Int, fps: Int, bitrateKbps: Int): String {
        val handle = streamingEngine.createVideoEncoder(
            width = width,
            height = height,
            fps = fps,
            bitrateKbps = bitrateKbps,
            preferHardware = true
        )
        videoInputSurface = handle.inputSurface
        videoEncoder = handle.codec
        return handle.encoderName
    }

    private fun setupSecondaryVideoEncoder(width: Int, height: Int, fps: Int, bitrateKbps: Int): String {
        val handle = streamingEngine.createVideoEncoder(
            width = width,
            height = height,
            fps = fps,
            bitrateKbps = bitrateKbps,
            preferHardware = true
        )
        secondaryVideoInputSurface = handle.inputSurface
        secondaryVideoEncoder = handle.codec
        return handle.encoderName
    }

    private fun createSecondaryVirtualDisplay(projection: MediaProjection, width: Int, height: Int, surface: Surface?) {
        secondaryVirtualDisplay = streamingEngine.createOrUpdateVirtualDisplay(
            projection = projection,
            name = "ZroLiveDualShortsCapture",
            width = width,
            height = height,
            densityDpi = resolveDensityDpi(),
            surface = surface,
            existing = secondaryVirtualDisplay
        )
    }

    private fun startSecondaryVideoDrainLoop() {
        secondaryVideoDrainJob?.cancel()
        secondaryVideoDrainJob = serviceScope.launch {
            val bufferInfo = MediaCodec.BufferInfo()
            var reusableNalBuf = ByteArray(192 * 1024)
            while (isActive && isStreaming.get() && isDualLiveActive.get()) {
                val codec = secondaryVideoEncoder ?: break
                try {
                    val outIdx = codec.dequeueOutputBuffer(bufferInfo, 20_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val fmt = codec.outputFormat
                            val csd0 = fmt.getByteBuffer("csd-0")
                            val csd1 = fmt.getByteBuffer("csd-1")
                            if (csd0 != null) {
                                val b0 = duplicateToBytes(csd0)
                                val (s0, p0) = RtmpPublisher.extractSpsPpsFromBuffer(b0, b0.size)
                                if (s0 != null) secondaryCachedSps = s0
                                if (p0 != null) secondaryCachedPps = p0
                            }
                            if (csd1 != null) {
                                val b1 = duplicateToBytes(csd1)
                                val (s1, p1) = RtmpPublisher.extractSpsPpsFromBuffer(b1, b1.size)
                                if (p1 != null) secondaryCachedPps = p1
                                else if (secondaryCachedPps == null && b1.isNotEmpty()) secondaryCachedPps = extractNalWithoutStartCode(csd1)
                                if (s1 != null && secondaryCachedSps == null) secondaryCachedSps = s1
                            }
                            if (secondaryCachedSps != null && secondaryCachedPps != null) {
                                secondaryRtmpPublisher?.sendAvcSequenceHeader(secondaryCachedSps!!, secondaryCachedPps!!)
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            val size = bufferInfo.size
                            if (outBuf != null && size > 0) {
                                if (reusableNalBuf.size < size) {
                                    reusableNalBuf = ByteArray(maxOf(size, reusableNalBuf.size * 2))
                                }
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + size)
                                outBuf.get(reusableNalBuf, 0, size)

                                val isCodecConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                if (isCodecConfig) {
                                    val (sps, pps) = RtmpPublisher.extractSpsPpsFromBuffer(reusableNalBuf, size)
                                    if (sps != null) secondaryCachedSps = sps
                                    if (pps != null) secondaryCachedPps = pps
                                    if (secondaryCachedSps != null && secondaryCachedPps != null) {
                                        secondaryRtmpPublisher?.sendAvcSequenceHeader(secondaryCachedSps!!, secondaryCachedPps!!)
                                    }
                                } else if (!isPaused.get() && !isPrivacyShieldActive.get()) {
                                    val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                    val ptsUs = bufferInfo.presentationTimeUs
                                    val tsMs = if (ptsUs > 0L) {
                                        if (secondaryFirstVideoPtsUs < 0L) secondaryFirstVideoPtsUs = ptsUs
                                        ((ptsUs - secondaryFirstVideoPtsUs) / 1000L).coerceAtLeast(0L).toInt()
                                    } else {
                                        val base = if (streamStartEpochMs > 0L) streamStartEpochMs else System.currentTimeMillis()
                                        (System.currentTimeMillis() - base).coerceAtLeast(0L).toInt()
                                    }
                                    secondaryRtmpPublisher?.sendVideoFrame(reusableNalBuf, size, isKey, tsMs)
                                }
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                    }
                } catch (e: Exception) {
                    if (isStreaming.get() && isDualLiveActive.get()) {
                        Log.w(TAG, "Secondary Dual Live encoder error: ${e.message}")
                        delay(50)
                    }
                }
            }
        }
    }

    private fun createOrUpdateVirtualDisplay(
        projection: MediaProjection,
        width: Int,
        height: Int,
        surface: Surface?
    ): Boolean {
        val (sharpW, sharpH) = ZroStreamingEngine.resolveSharpNativeDimensions(width, height)
        val dpi = resolveDensityDpi(sharpW, sharpH)
        glCompositor?.updateSourceDimensions(sharpW, sharpH)
        val updated = runCatching {
            streamingEngine.createOrUpdateVirtualDisplay(
                projection = projection,
                name = "ZroLiveCapture",
                width = sharpW,
                height = sharpH,
                densityDpi = dpi,
                surface = surface,
                existing = virtualDisplay,
                onStopped = {
                    Log.w(TAG, "ZroLiveCapture VirtualDisplay stopped")
                }
            )
        }.onFailure { e ->
            Log.e(TAG, "createOrUpdateVirtualDisplay failed (${sharpW}x${sharpH}@${dpi}dpi): ${e.message}", e)
        }.getOrNull()
        virtualDisplay = updated
        if (updated != null) {
            Log.i(
                TAG,
                "VirtualDisplay active (AUTO_MIRROR): ${sharpW}x${sharpH}@${dpi}dpi " +
                    "(deviceDpi=${resources.displayMetrics.densityDpi}, surfaceValid=${surface?.isValid == true})"
            )
            ZroStreamCoordinator.updateTelemetry {
                it.copy(capturedWidth = sharpW, capturedHeight = sharpH, captureActive = true)
            }
            return true
        }
        return false
    }

    private fun resolveDensityDpi(
        width: Int = activeStreamWidth,
        height: Int = activeStreamHeight
    ): Int = ZroStreamingEngine.resolveVirtualDisplayDpi(
        width = width,
        height = height,
        deviceDensityDpi = resources.displayMetrics.densityDpi
    )

    private fun setupAudioEncoder(stereo: Boolean, audioBitrateKbps: Int) {
        audioEncoder = streamingEngine.createAudioEncoder(
            sampleRate = ZroAudioEngine.SAMPLE_RATE,
            stereo = stereo,
            audioBitrateKbps = audioBitrateKbps
        )
    }

    /**
     * Instant Go-Live IDR Booster: verifies within 150ms (< 200ms SLA) after RTMP connect that
     * H.264 SPS/PPS (`CSD-0`/`CSD-1`) and an IDR keyframe have been dispatched immediately.
     */
    private fun launchInstantGoLiveIdrBooster() {
        instantIdrBoosterJob?.cancel()
        instantIdrBoosterJob = serviceScope.launch {
            delay(ZroStreamingEngine.INSTANT_GO_LIVE_IDR_DELAY_MS)
            if (!isStreaming.get() || isPaused.get()) return@launch
            val pub = rtmpPublisher ?: return@launch
            if (!pub.hasSentFirstKeyframe) {
                val sps = cachedSps
                val pps = cachedPps
                if (sps != null && pps != null) {
                    pub.sendAvcSequenceHeader(sps, pps)
                }
                requestVideoKeyFrame()
            }
        }
    }

    private fun registerThermalStatusListenerIfSupported() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (thermalStatusListener != null) return
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                if (!isStreaming.get() || isPaused.get()) return@OnThermalStatusChangedListener
                val perf = ZroStreamCoordinator.currentPerfSettings
                if (!perf.autoThermalQualityStepDown) return@OnThermalStatusChangedListener
                val nextBitrate = ZroStreamingEngine.computeThermalScaledBitrateKbps(
                    currentBitrateKbps = activeBitrateKbps,
                    targetBitrateKbps = selectedTargetBitrateKbps,
                    thermalStatus = status,
                    width = activeStreamWidth,
                    height = activeStreamHeight
                )
                val nextFps = ZroStreamingEngine.computeThermalTargetFps(
                    baseFps = baseSessionFps,
                    thermalStatus = status
                )
                val fpsChanged = nextFps != activeSessionFps
                if (fpsChanged) {
                    activeSessionFps = nextFps
                    thermalFpsThrottledFlag = nextFps < baseSessionFps
                    rtmpPublisher?.configureTargetFps(activeSessionFps)
                    glCompositor?.thermalMitigationActive = thermalFpsThrottledFlag || perf.lowRamMode
                    ZroStreamCoordinator.updateTelemetry { prev ->
                        prev.copy(
                            targetFps = activeSessionFps,
                            thermalFpsThrottled = thermalFpsThrottledFlag
                        )
                    }
                }
                if (nextBitrate != activeBitrateKbps) {
                    applyDynamicVideoBitrate(nextBitrate)
                    StreamStateManager.updateNetworkMetrics(
                        socketWriteLatencyMs = rtmpPublisher?.latestWriteLatencyMs ?: 0L,
                        activeBitrateKbps = activeBitrateKbps,
                        targetBitrateKbps = selectedTargetBitrateKbps,
                        abrActive = activeBitrateKbps < selectedTargetBitrateKbps
                    )
                }
            }
            pm.addThermalStatusListener(listener)
            thermalStatusListener = listener
        }
    }

    private fun unregisterThermalStatusListenerIfSupported() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val listener = thermalStatusListener as? PowerManager.OnThermalStatusChangedListener ?: return
        thermalStatusListener = null
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.removeThermalStatusListener(listener)
        }
    }

    private fun startSilentAudioFallbackLoop(stereo: Boolean) {
        silentAudioFallbackJob?.cancel()
        silentAudioFallbackJob = serviceScope.launch {
            val frameBytes = ByteArray(ZroAudioEngine.FRAME_SAMPLES * if (stereo) 4 else 2)
            val frameDurationUs = (ZroAudioEngine.FRAME_SAMPLES * 1_000_000L) / ZroAudioEngine.SAMPLE_RATE
            val frameDurationMs = (frameDurationUs / 1000L).coerceAtLeast(20L)
            var nextPtsUs = System.nanoTime() / 1000L
            while (isActive) {
                val nowUs = System.nanoTime() / 1000L
                if (kotlin.math.abs(nowUs - nextPtsUs) > 120_000L) {
                    nextPtsUs = nowUs
                }
                if (isStreaming.get() && !isPaused.get()) {
                    feedPcmToAacEncoder(frameBytes, frameBytes.size, nextPtsUs)
                }
                nextPtsUs += frameDurationUs
                val sleepMs = ((nextPtsUs - (System.nanoTime() / 1000L)) / 1000L).coerceIn(10L, frameDurationMs + 8L)
                delay(sleepMs)
            }
        }
    }

    private fun feedPcmToAacEncoder(bytes: ByteArray, length: Int, ptsUs: Long) {
        val codec = audioEncoder ?: return
        try {
            val inputIdx = codec.dequeueInputBuffer(5_000)
            if (inputIdx >= 0) {
                val buf = codec.getInputBuffer(inputIdx) ?: return
                buf.clear()
                val copyLen = minOf(length, buf.remaining())
                buf.put(bytes, 0, copyLen)
                codec.queueInputBuffer(inputIdx, 0, copyLen, ptsUs, 0)
            }
        } catch (_: Exception) {
            // Encoder closing or busy
        }
    }

    private fun startVideoDrainLoop() {
        videoDrainJob = serviceScope.launch {
            val bufferInfo = MediaCodec.BufferInfo()
            var reusableNalBuf = ByteArray(256 * 1024)
            var consecutiveCodecErrors = 0

            while (isActive && isStreaming.get()) {
                val codec = videoEncoder ?: break
                try {
                    val outIdx = codec.dequeueOutputBuffer(bufferInfo, 20_000)
                    consecutiveCodecErrors = 0
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            extractAndSendAvcConfigFromFormat(codec.outputFormat)
                        }
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            val size = bufferInfo.size
                            if (outBuf != null && size > 0) {
                                if (reusableNalBuf.size < size) {
                                    reusableNalBuf = ByteArray(maxOf(size, reusableNalBuf.size * 2))
                                }
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + size)
                                outBuf.get(reusableNalBuf, 0, size)

                                val isCodecConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                if (isCodecConfig) {
                                    // Many Android encoders deliver combined SPS+PPS via BUFFER_FLAG_CODEC_CONFIG
                                    val (sps, pps) = RtmpPublisher.extractSpsPpsFromBuffer(reusableNalBuf, size)
                                    if (sps != null) cachedSps = sps
                                    if (pps != null) cachedPps = pps
                                    if (cachedSps != null && cachedPps != null) {
                                        rtmpPublisher?.sendAvcSequenceHeader(cachedSps!!, cachedPps!!)
                                    }
                                } else if (!isPaused.get() && !isPrivacyShieldActive.get()) {
                                    val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                    val tsMs = computeRelativeVideoTimestampMs(bufferInfo.presentationTimeUs)
                                    val sent = rtmpPublisher?.sendVideoFrame(reusableNalBuf, size, isKey, tsMs) ?: false
                                    encodedVideoFrames.incrementAndGet()
                                    if (sent) {
                                        framesInLastSecond.incrementAndGet()
                                        // Confirm LIVE state once first real H.264 frame queues cleanly (timer is already anchored monotonically)
                                        if (isLiveConfirmed.compareAndSet(false, true)) {
                                            if (streamStartElapsedRealtime <= 0L) {
                                                streamStartEpochMs = System.currentTimeMillis()
                                                streamStartElapsedRealtime = SystemClock.elapsedRealtime()
                                                StreamStateManager.markStreamStarted(
                                                    startElapsedRealtime = streamStartElapsedRealtime,
                                                    targetBitrateKbps = selectedTargetBitrateKbps
                                                )
                                            }
                                            ZroStreamCoordinator.updateTelemetry { prev ->
                                                prev.copy(
                                                    state = StreamLifecycleState.LIVE,
                                                    statusDetail = "Live — GPU Zero-Copy H.264 video & AAC audio"
                                                )
                                            }
                                            refreshNotification()
                                        }
                                    } else {
                                        droppedVideoFrames.incrementAndGet()
                                    }
                                }
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                    }
                } catch (ce: MediaCodec.CodecException) {
                    Log.e(TAG, "Hardware video encoder failure: ${ce.diagnosticInfo}", ce)
                    stopAllCaptureAndBroadcast(error = "Video encoder stopped (${ce.errorCode}). Try a lower resolution or 30 FPS.")
                    break
                } catch (e: Exception) {
                    if (isStreaming.get()) {
                        consecutiveCodecErrors++
                        Log.w(TAG, "Video drain warning ($consecutiveCodecErrors): ${e.message}")
                        if (consecutiveCodecErrors >= 10) {
                            stopAllCaptureAndBroadcast(error = "Video encoder stopped unexpectedly. Resources released safely.")
                            break
                        }
                        delay(50)
                    }
                }
            }
        }
    }

    private fun extractAndSendAvcConfigFromFormat(fmt: MediaFormat) {
        val csd0 = fmt.getByteBuffer("csd-0")
        val csd1 = fmt.getByteBuffer("csd-1")
        if (csd0 != null) {
            val bytes0 = duplicateToBytes(csd0)
            val (spsFrom0, ppsFrom0) = RtmpPublisher.extractSpsPpsFromBuffer(bytes0, bytes0.size)
            if (spsFrom0 != null) cachedSps = spsFrom0
            if (ppsFrom0 != null) cachedPps = ppsFrom0
        }
        if (csd1 != null) {
            val bytes1 = duplicateToBytes(csd1)
            val (spsFrom1, ppsFrom1) = RtmpPublisher.extractSpsPpsFromBuffer(bytes1, bytes1.size)
            if (ppsFrom1 != null) cachedPps = ppsFrom1
            else if (cachedPps == null && bytes1.isNotEmpty()) cachedPps = extractNalWithoutStartCode(csd1)
            if (spsFrom1 != null && cachedSps == null) cachedSps = spsFrom1
        }
        if (cachedSps != null && cachedPps != null) {
            rtmpPublisher?.sendAvcSequenceHeader(cachedSps!!, cachedPps!!)
        }
    }

    /**
     * Computes RTMP timestamp (ms) anchored to the single monotonic clock (`System.nanoTime() / 1000L`)
     * shared identically by both Video (`EGLExt.eglPresentationTimeANDROID`) and Audio (`ZroAudioEngine`)
     * for drift-free A/V sync across multi-hour BGMI sessions.
     */
    private fun computeRelativeVideoTimestampMs(ptsUs: Long): Int {
        val originUs = if (streamClockOriginNs > 0L) streamClockOriginNs / 1000L else -1L
        if (ptsUs > 0L) {
            if (originUs > 0L && kotlin.math.abs(ptsUs - originUs) < 3_600_000_000L) {
                return ((ptsUs - originUs) / 1000L).coerceAtLeast(0L).toInt()
            }
            if (firstVideoPtsUs < 0L) firstVideoPtsUs = ptsUs
            return ((ptsUs - firstVideoPtsUs) / 1000L).coerceAtLeast(0L).toInt()
        }
        return StreamStateManager.state.value.elapsedMillis.coerceAtLeast(0L).toInt()
    }

    private fun computeRelativeAudioTimestampMs(ptsUs: Long): Int {
        val originUs = if (streamClockOriginNs > 0L) streamClockOriginNs / 1000L else -1L
        if (ptsUs > 0L) {
            if (originUs > 0L && kotlin.math.abs(ptsUs - originUs) < 3_600_000_000L) {
                return ((ptsUs - originUs) / 1000L).coerceAtLeast(0L).toInt()
            }
            if (firstAudioPtsUs < 0L) {
                firstAudioPtsUs = if (firstVideoPtsUs > 0L && kotlin.math.abs(ptsUs - firstVideoPtsUs) < 5_000_000L) {
                    firstVideoPtsUs
                } else {
                    ptsUs
                }
            }
            return ((ptsUs - firstAudioPtsUs) / 1000L).coerceAtLeast(0L).toInt()
        }
        return StreamStateManager.state.value.elapsedMillis.coerceAtLeast(0L).toInt()
    }

    private fun startAudioDrainLoop() {
        audioDrainJob = serviceScope.launch {
            val bufferInfo = MediaCodec.BufferInfo()
            var reusableAacBuf = ByteArray(8 * 1024)

            while (isActive && isStreaming.get()) {
                val codec = audioEncoder ?: break
                try {
                    val outIdx = codec.dequeueOutputBuffer(bufferInfo, 20_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val csd = codec.outputFormat.getByteBuffer("csd-0")
                            if (csd != null) {
                                val asc = duplicateToBytes(csd)
                                if (asc.isNotEmpty()) {
                                    cachedAsc = asc
                                    rtmpPublisher?.sendAacSequenceHeader(asc)
                                    if (isDualLiveActive.get()) secondaryRtmpPublisher?.sendAacSequenceHeader(asc)
                                }
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            val size = bufferInfo.size
                            if (outBuf != null && size > 0) {
                                val isCodecConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                if (isCodecConfig) {
                                    val asc = ByteArray(size)
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + size)
                                    outBuf.get(asc, 0, size)
                                    cachedAsc = asc
                                    rtmpPublisher?.sendAacSequenceHeader(asc)
                                    if (isDualLiveActive.get()) secondaryRtmpPublisher?.sendAacSequenceHeader(asc)
                                } else if (!isPaused.get()) {
                                    if (reusableAacBuf.size < size) {
                                        reusableAacBuf = ByteArray(maxOf(size, reusableAacBuf.size * 2))
                                    }
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + size)
                                    outBuf.get(reusableAacBuf, 0, size)
                                    val tsMs = computeRelativeAudioTimestampMs(bufferInfo.presentationTimeUs)
                                    rtmpPublisher?.sendAudioFrame(reusableAacBuf, size, tsMs)
                                    if (isDualLiveActive.get()) secondaryRtmpPublisher?.sendAudioFrame(reusableAacBuf, size, tsMs)
                                }
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                    }
                } catch (_: Exception) {
                    if (isStreaming.get()) delay(50)
                }
            }
        }
    }

    private fun startTelemetryAndStabilityLoop() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            var tick = 0
            var lastDropped = 0L
            var ticksWithoutVideoSignal = 0
            var consecutiveHealthyLatencyTicks = 0
            var consecutiveHighLatencyTicks = 0
            // Anchor monotonic stats window and clear any startup pre-loop bytes/frames.
            var lastStatsWindowMs = SystemClock.elapsedRealtime()
            rtmpPublisher?.consumeBytesSentSinceLast()
            rtmpPublisher?.consumeMaxWriteLatencyMs()
            framesInLastSecond.set(0)

            while (isActive && isStreaming.get()) {
                delay(1000L)
                val nowMs = SystemClock.elapsedRealtime()
                val elapsedMs = nowMs - lastStatsWindowMs
                if (elapsedMs < 1000L) continue
                tick++

                val pub = rtmpPublisher
                pub?.pollServerControlMessages()

                // Read authoritative monotonic timer from StreamStateManager (never freezes)
                val elapsedSec = StreamStateManager.state.value.elapsedSeconds
                val bytes = pub?.consumeBytesSentSinceLast() ?: 0L
                val totalBytes = pub?.totalBytesSent ?: 0L
                val frames = framesInLastSecond.getAndSet(0)
                lastStatsWindowMs = nowMs
                val (kbps, fpsNow) = computeSanitizedStreamStats(
                    bytesSent = bytes,
                    framesSent = frames,
                    elapsedMs = elapsedMs,
                    targetFps = activeSessionFps,
                    targetBitrateKbps = selectedTargetBitrateKbps
                ) ?: continue
                if (kbps > peakBitrateKbps.get()) peakBitrateKbps.set(kbps)
                val dropped = droppedVideoFrames.get() + (pub?.queueDroppedPFrames ?: 0L)
                val total = encodedVideoFrames.get()

                // 1-Second BGMI Ping Guard ABR with hysteresis: require 3 consecutive high-latency ticks
                // before stepping down so a single transient jitter spike never crushes video quality.
                val writeLatencyMs = pub?.consumeMaxWriteLatencyMs() ?: 0L
                val streamCfgNow = ZroStreamCoordinator.currentStreamSettings
                if (writeLatencyMs > ZroStreamingEngine.BGMI_PING_GUARD_LATENCY_MS) {
                    consecutiveHighLatencyTicks++
                    consecutiveHealthyLatencyTicks = 0
                } else {
                    consecutiveHighLatencyTicks = 0
                    if (writeLatencyMs <= ZroStreamingEngine.ABR_RECOVERY_LATENCY_MS) {
                        consecutiveHealthyLatencyTicks++
                    } else {
                        consecutiveHealthyLatencyTicks = 0
                    }
                }
                var abrActiveNow = false
                if (streamCfgNow.adaptiveBitrate && !isPaused.get()) {
                    val effectiveLatencyForAbr = if (writeLatencyMs > ZroStreamingEngine.BGMI_PING_GUARD_LATENCY_MS && consecutiveHighLatencyTicks < 3) {
                        ZroStreamingEngine.BGMI_PING_GUARD_LATENCY_MS
                    } else {
                        writeLatencyMs
                    }
                    val (nextBitrate, abrActive) = ZroStreamingEngine.computePingGuardBitrateKbps(
                        currentBitrateKbps = activeBitrateKbps,
                        targetBitrateKbps = selectedTargetBitrateKbps,
                        writeLatencyMs = effectiveLatencyForAbr,
                        width = activeStreamWidth,
                        height = activeStreamHeight,
                        consecutiveHealthyTicks = consecutiveHealthyLatencyTicks
                    )
                    abrActiveNow = abrActive
                    if (nextBitrate != activeBitrateKbps) {
                        val droppedStep = nextBitrate < activeBitrateKbps
                        applyDynamicVideoBitrate(nextBitrate)
                        if (droppedStep) {
                            consecutiveHealthyLatencyTicks = 0
                            consecutiveHighLatencyTicks = 0
                        }
                    }
                }
                StreamStateManager.updateNetworkMetrics(
                    socketWriteLatencyMs = writeLatencyMs,
                    activeBitrateKbps = activeBitrateKbps,
                    targetBitrateKbps = selectedTargetBitrateKbps,
                    abrActive = abrActiveNow
                )

                // If encoder is connected but produces no video frames within 4s, request a sync frame
                if (!isLiveConfirmed.get() && !isPaused.get() && !isPrivacyShieldActive.get()) {
                    ticksWithoutVideoSignal++
                    if (ticksWithoutVideoSignal == 3 || ticksWithoutVideoSignal == 6) {
                        requestVideoKeyFrame()
                    }
                }
                // Zero-frame capture watchdog: nudge the single VirtualDisplay surface once if 0 OES frames arrived after 4s
                if (tick == 4 &&
                    !isPaused.get() &&
                    !isPrivacyShieldActive.get() &&
                    activeVideoSource != LiveVideoSource.REMOTE_SECOND_PHONE
                ) {
                    val comp = glCompositor
                    val vd = virtualDisplay
                    val vdSurf = comp?.virtualDisplaySurface
                    if (comp != null && comp.oesFramesReceived == 0L) {
                        Log.w(
                            TAG,
                            "Zero OES gameplay frames after 4s (vd=${vd != null}, surfaceValid=${vdSurf?.isValid == true}, projStopped=${projectionStopped.get()}). Re-binding surface."
                        )
                        if (vd != null && vdSurf != null && vdSurf.isValid) {
                            runCatching { vd.surface = vdSurf }
                        }
                        requestVideoKeyFrame()
                    }
                }

                // Auto-reconnect on transient RTMP socket drop
                if (pub != null && !pub.isConnected && !isPaused.get()) {
                    attemptReconnect(pub)
                    // Re-anchor monotonic window after reconnect stalls so next tick never spikes
                    lastStatsWindowMs = SystemClock.elapsedRealtime()
                    pub.consumeBytesSentSinceLast()
                    pub.consumeMaxWriteLatencyMs()
                    framesInLastSecond.set(0)
                }

                // Adaptive Bitrate, Weak-Network Suggestions & Honest Thermal Auto-Protection every 5s
                var thermalStepApplied = ZroStreamCoordinator.telemetry.value.thermalThrottled
                var suggestedWeakBitrate = ZroStreamCoordinator.telemetry.value.weakNetworkSuggestedBitrateKbps
                var recentDropsWindow = 0L
                if (tick % 5 == 0) {
                    val perf = ZroStreamCoordinator.currentPerfSettings
                    val streamCfg = ZroStreamCoordinator.currentStreamSettings
                    val dev = telemetryMonitor.snapshot()
                    val tempMeasured = dev.batteryTempCelsius
                    val isThermalHot = dev.isOverheating ||
                        (tempMeasured != null && tempMeasured >= perf.thermalThresholdCelsius)
                    val isThermalSevere = tempMeasured != null && tempMeasured >= (perf.thermalThresholdCelsius + 3f)
                    ZroStreamCoordinator.updateDeviceTemperature(
                        dev.batteryTempCelsius,
                        DeviceTelemetryMonitor.formatTemperature(dev)
                    )
                    val recentDrops = dropped - lastDropped
                    recentDropsWindow = recentDrops
                    lastDropped = dropped

                    if (isThermalHot) {
                        val thermalFloor = if (maxOf(activeStreamWidth, activeStreamHeight) >= 1920) {
                            ZroStreamingEngine.MIN_ABR_FLOOR_1080P_KBPS
                        } else {
                            1500
                        }
                        if (perf.autoThermalQualityStepDown && activeBitrateKbps > thermalFloor) {
                            val stepped = (activeBitrateKbps * 0.78f).toInt().coerceAtLeast(thermalFloor)
                            applyDynamicVideoBitrate(stepped)
                            thermalStepApplied = true
                        }
                        if (perf.autoThermalFpsStepDown) {
                            val thermalStatusForCap = if (isThermalSevere) 3 else 2
                            val desiredFpsCap = ZroStreamingEngine.computeThermalTargetFps(
                                baseFps = baseSessionFps,
                                thermalStatus = thermalStatusForCap
                            )
                            if (desiredFpsCap < activeSessionFps) {
                                activeSessionFps = desiredFpsCap
                                thermalFpsThrottledFlag = true
                                thermalStepApplied = true
                                rtmpPublisher?.configureTargetFps(activeSessionFps)
                            }
                        }
                        glCompositor?.thermalMitigationActive = true
                    } else {
                        // Restore thermal FPS step-down once device cools safely below (threshold - 2°C)
                        if (thermalFpsThrottledFlag &&
                            (tempMeasured == null || tempMeasured <= (perf.thermalThresholdCelsius - 2f))
                        ) {
                            activeSessionFps = baseSessionFps
                            thermalFpsThrottledFlag = false
                            rtmpPublisher?.configureTargetFps(activeSessionFps)
                        }
                        glCompositor?.thermalMitigationActive = thermalFpsThrottledFlag || perf.lowRamMode
                        if (streamCfg.adaptiveBitrate && recentDrops >= 4 && activeBitrateKbps > 1000) {
                            val stepped = (activeBitrateKbps * 0.85f).toInt().coerceAtLeast(1000)
                            applyDynamicVideoBitrate(stepped)
                        } else if (streamCfg.adaptiveBitrate && recentDrops == 0L && activeBitrateKbps < selectedTargetBitrateKbps) {
                            val cap = minOf(
                                selectedTargetBitrateKbps,
                                DeviceTelemetryMonitor.maxAllowedBitrateKbps(dev, perf.profile, perf.lowRamMode, streamCfg.lowDataMode)
                                    .coerceAtLeast(DeviceTelemetryMonitor.UNLOCKED_MAX_BITRATE_KBPS)
                            )
                            if (activeBitrateKbps < cap) {
                                val recoveryStep = maxOf(500, (cap - activeBitrateKbps) / 3)
                                val recovered = (activeBitrateKbps + recoveryStep).coerceAtMost(cap)
                                applyDynamicVideoBitrate(recovered)
                            }
                        }
                    }

                    // Persist active live session heartbeat every 5s off the 1s stats loop
                    if (isLiveConfirmed.get()) {
                        serviceScope.launch(Dispatchers.IO) {
                            persistRecoverySnapshot(cleanlyEnded = false, lastError = null)
                        }
                    }
                }

                val dropRatio = if (total > 0) dropped.toFloat() / total.toFloat() else 0f
                val health = when {
                    rtmpPublisher?.isConnected != true -> StreamHealth.POOR
                    dropRatio > 0.08f -> StreamHealth.POOR
                    dropRatio > 0.03f -> StreamHealth.FAIR
                    kbps >= activeBitrateKbps * 0.65 -> StreamHealth.EXCELLENT
                    else -> StreamHealth.GOOD
                }

                if (isLiveConfirmed.get() && tick >= 6) {
                    suggestedWeakBitrate = if (health == StreamHealth.EXCELLENT || health == StreamHealth.GOOD) {
                        null
                    } else {
                        computeWeakNetworkSuggestedBitrate(
                            measuredKbps = kbps,
                            activeTargetKbps = activeBitrateKbps,
                            health = health,
                            recentDroppedFrames = recentDropsWindow
                        )
                    }
                }

                ZroStreamCoordinator.updateTelemetry { prev ->
                    prev.copy(
                        durationSec = elapsedSec,
                        actualBitrateKbps = kbps,
                        targetBitrateKbps = activeBitrateKbps,
                        selectedBitrateKbps = selectedTargetBitrateKbps,
                        weakNetworkSuggestedBitrateKbps = suggestedWeakBitrate,
                        targetFps = activeSessionFps,
                        actualFps = fpsNow,
                        droppedFrames = dropped,
                        totalFrames = total,
                        bytesSentTotal = totalBytes,
                        streamHealth = health,
                        thermalThrottled = thermalStepApplied,
                        thermalFpsThrottled = thermalFpsThrottledFlag,
                        gameAudioCaptureNote = ZroAudioEngine.gameCaptureStatus.value
                    )
                }

                // Sync real telemetry to Phone 2 Studio when Dual-Phone link is connected
                if (tick % 2 == 0) {
                    DualPhoneEngine.shared.sendTelemetrySnapshot(
                        resolution = activeSessionResolutionLabel,
                        fps = fpsNow,
                        uploadKbps = kbps,
                        packetLossPercent = (dropRatio * 100f).coerceIn(0f, 100f)
                    )
                }

                // Battery-friendly notification refresh (every 3s in Battery/Perf mode, 2s in Balanced)
                val notifMod = if (ZroStreamCoordinator.currentPerfSettings.profile == PerformanceProfile.BALANCED) 2 else 3
                if (tick % notifMod == 0) {
                    refreshNotification()
                }
            }
        }
    }

    private suspend fun attemptReconnect(publisher: RtmpPublisher) {
        val settings = ZroStreamCoordinator.currentStreamSettings
        val primaryUrl = settings.effectivePrimaryServerUrl()
        val backupUrl = settings.effectiveBackupServerUrl()
        val disconnectStartMs = SystemClock.elapsedRealtime()
        val timeoutSec = DISCONNECT_WATCHDOG_TIMEOUT_MS / 1000L
        var attempt = 0
        while (isStreaming.get()) {
            val elapsedDisconnectedMs = SystemClock.elapsedRealtime() - disconnectStartMs
            if (shouldStopAfterDisconnectTimeout(elapsedDisconnectedMs)) {
                break
            }
            attempt++
            val elapsedSec = (elapsedDisconnectedMs / 1000L).coerceAtMost(timeoutSec)
            val liveTimerSec = StreamStateManager.state.value.elapsedSeconds
            ZroStreamCoordinator.updateTelemetry {
                it.copy(
                    state = StreamLifecycleState.RECONNECTING,
                    statusDetail = "Connection dropped. Reconnecting (${elapsedSec}s / ${timeoutSec}s)…",
                    durationSec = liveTimerSec,
                    actualBitrateKbps = 0,
                    reconnectAttempt = attempt,
                    streamHealth = StreamHealth.POOR
                )
            }
            refreshNotification()
            // Jittered exponential backoff capped for responsive reconnect within the 105s watchdog window
            val backoffMs = ZroStreamingEngine.computeReconnectBackoffMs(attempt.coerceAtMost(5))
            val remainingMs = (DISCONNECT_WATCHDOG_TIMEOUT_MS - (SystemClock.elapsedRealtime() - disconnectStartMs))
                .coerceAtLeast(0L)
            if (remainingMs <= 0L) break
            delay(minOf(backoffMs, remainingMs))
            if (!isStreaming.get()) return
            if (!hasActiveInternetConnection()) continue

            val res = runCatching {
                publisher.connectWithFailover(
                    primaryUrl = primaryUrl,
                    backupUrl = backupUrl,
                    streamKey = settings.streamKey,
                    preferBackup = settings.useBackupServer || (attempt % 2 == 0 && backupUrl.isNotBlank())
                )
            }.getOrElse { Result.failure(it) }
            if (res.isSuccess) {
                val info = res.getOrThrow()
                publisher.sendMetaData(
                    width = activeStreamWidth,
                    height = activeStreamHeight,
                    fps = activeSessionFps,
                    videoBitrateKbps = activeBitrateKbps,
                    audioSampleRate = ZroAudioEngine.SAMPLE_RATE,
                    audioBitrateKbps = activeAudioBitrateKbps,
                    stereo = activeStereoAudio
                )
                val sps = cachedSps
                val pps = cachedPps
                val asc = cachedAsc ?: RtmpPublisher.buildAacAudioSpecificConfig(ZroAudioEngine.SAMPLE_RATE, activeStereoAudio)
                if (sps != null && pps != null) publisher.sendAvcSequenceHeader(sps, pps)
                publisher.sendAacSequenceHeader(asc)
                requestVideoKeyFrame()
                CrashRecoveryStore.recordEvent(applicationContext, "NETWORK", "Auto-reconnected to ${info.serverUrl} on attempt $attempt.")
                ZroStreamCoordinator.updateTelemetry {
                    it.copy(
                        state = when {
                            isPaused.get() -> StreamLifecycleState.PAUSED
                            isLiveConfirmed.get() -> StreamLifecycleState.LIVE
                            else -> StreamLifecycleState.SENDING_VIDEO
                        },
                        activeServerUrl = info.serverUrl,
                        usingBackupServer = info.usedBackup,
                        statusDetail = if (info.usedBackup) "Reconnected via Backup server" else "Reconnected to stream server",
                        reconnectAttempt = 0
                    )
                }
                refreshNotification()
                return
            }
        }
        val errMsg = "Connection lost for over 90 seconds. Use Reconnect to Previous Live once network returns."
        CrashRecoveryStore.recordEvent(applicationContext, "NETWORK", errMsg)
        stopAllCaptureAndBroadcast(error = errMsg)
    }

    private fun duplicateToBytes(buf: ByteBuffer): ByteArray {
        val dup = buf.duplicate()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        return arr
    }

    /**
     * Adjusts video bitrate live without restarting the RTMP stream using MediaCodec.setParameters.
     * Reports honest feedback if the device H.264 encoder does not support dynamic runtime bitrate changes.
     */
    private fun handleLiveBitrateUpdate(requestedKbps: Int) {
        val perf = ZroStreamCoordinator.currentPerfSettings
        val streamCfg = ZroStreamCoordinator.currentStreamSettings
        val dev = telemetryMonitor.snapshot()
        val maxSafe = DeviceTelemetryMonitor.maxAllowedBitrateKbps(
            dev,
            perf.profile,
            perf.lowRamMode,
            streamCfg.lowDataMode
        ).coerceAtLeast(DeviceTelemetryMonitor.UNLOCKED_MAX_BITRATE_KBPS)
        val clamped = requestedKbps.coerceIn(DeviceTelemetryMonitor.MIN_BITRATE_KBPS, maxSafe)
        selectedTargetBitrateKbps = clamped

        if (!isStreaming.get() || videoEncoder == null) {
            activeBitrateKbps = clamped
            ZroStreamCoordinator.updateTelemetry { prev ->
                prev.copy(
                    selectedBitrateKbps = clamped,
                    targetBitrateKbps = clamped,
                    weakNetworkSuggestedBitrateKbps = null
                )
            }
            return
        }

        val applied = applyDynamicVideoBitrate(clamped)
        if (applied) {
            val mbps = String.format(java.util.Locale.US, "%.1f", clamped / 1000f)
            val capNote = if (clamped < requestedKbps) " (capped for thermal/device safety)" else ""
            ZroStreamCoordinator.updateTelemetry { prev ->
                prev.copy(
                    selectedBitrateKbps = clamped,
                    targetBitrateKbps = clamped,
                    liveBitrateChangeSupported = true,
                    liveBitrateStatusMessage = "Live bitrate applied: $mbps Mbps$capNote",
                    weakNetworkSuggestedBitrateKbps = null
                )
            }
            refreshNotification()
        } else {
            ZroStreamCoordinator.updateTelemetry { prev ->
                prev.copy(
                    selectedBitrateKbps = clamped,
                    liveBitrateChangeSupported = false,
                    liveBitrateStatusMessage = "This device's H.264 encoder rejected live bitrate changes. Stop stream, adjust bitrate in Live Setup, and reconnect."
                )
            }
        }
    }

    private fun applyDynamicVideoBitrate(newBitrateKbps: Int): Boolean {
        val encoder = videoEncoder ?: return false
        return runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, newBitrateKbps * 1000)
            }
            encoder.setParameters(params)
            if (isDualLiveActive.get()) {
                val secKbps = (newBitrateKbps * 0.65f).toInt().coerceIn(1000, 6000)
                val secParams = Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, secKbps * 1000)
                }
                runCatching { secondaryVideoEncoder?.setParameters(secParams) }
            }
            if (activeBitrateKbps != newBitrateKbps) {
                Log.i(TAG, "Dynamic video bitrate changed: $activeBitrateKbps -> $newBitrateKbps kbps")
            }
            activeBitrateKbps = newBitrateKbps
            true
        }.getOrElse { e ->
            Log.w(TAG, "Dynamic bitrate change rejected by encoder: ${e.message}")
            false
        }
    }

    private fun requestVideoKeyFrame() {
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            videoEncoder?.setParameters(params)
            if (isDualLiveActive.get()) {
                secondaryVideoEncoder?.setParameters(params)
            }
        }
    }

    private fun extractNalWithoutStartCode(buf: ByteBuffer): ByteArray {
        val dup = buf.duplicate()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        val offset = when {
            arr.size >= 4 && arr[0] == 0.toByte() && arr[1] == 0.toByte() && arr[2] == 0.toByte() && arr[3] == 1.toByte() -> 4
            arr.size >= 3 && arr[0] == 0.toByte() && arr[1] == 0.toByte() && arr[2] == 1.toByte() -> 3
            else -> 0
        }
        return arr.copyOfRange(offset, arr.size)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isStreaming.get() || virtualDisplay != null) {
            syncCaptureDisplayOrientation()
        }
    }

    private fun resolveCurrentPhysicalDisplaySize(): Pair<Int, Int> {
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (wm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val b = wm.currentWindowMetrics.bounds
                    if (b.width() > 0 && b.height() > 0) return b.width() to b.height()
                }
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay?.getRealMetrics(dm)
                if (dm.widthPixels > 0 && dm.heightPixels > 0) return dm.widthPixels to dm.heightPixels
            }
            resources.displayMetrics.widthPixels to resources.displayMetrics.heightPixels
        } catch (_: Throwable) {
            activeStreamWidth to activeStreamHeight
        }
    }

    private fun registerCaptureDisplayListener() {
        if (captureDisplayListener != null) return
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == android.view.Display.DEFAULT_DISPLAY) {
                    syncCaptureDisplayOrientation()
                }
            }
        }
        captureDisplayManager = dm
        captureDisplayListener = listener
        runCatching { dm.registerDisplayListener(listener, mainLooperHandler) }
    }

    private fun unregisterCaptureDisplayListener() {
        val listener = captureDisplayListener
        captureDisplayListener = null
        if (listener != null) {
            runCatching { captureDisplayManager?.unregisterDisplayListener(listener) }
        }
        captureDisplayManager = null
    }

    private fun syncCaptureDisplayOrientation() {
        if (projectionStopped.get()) return
        val (physW, physH) = resolveCurrentPhysicalDisplaySize()
        if (physW <= 0 || physH <= 0) return
        applySynchronizedCaptureResize(physW, physH)
    }

    private fun applySynchronizedCaptureResize(rawWidth: Int, rawHeight: Int) {
        if (rawWidth <= 0 || rawHeight <= 0) return
        val outW = activeStreamWidth.takeIf { it > 0 } ?: rawWidth
        val outH = activeStreamHeight.takeIf { it > 0 } ?: rawHeight
        if (!isStreaming.get() && !glLoopRunning && glCompositor == null && localCaptureImageReader != null) {
            val proj = mediaProjection
            if (proj != null && !projectionStopped.get()) {
                val maxLongEdge = 1280f
                val longEdge = maxOf(rawWidth, rawHeight).coerceAtLeast(16).toFloat()
                val scale = if (longEdge > maxLongEdge) maxLongEdge / longEdge else 1f
                val nextW = (((rawWidth * scale).toInt().coerceAtLeast(16) + 1) / 2) * 2
                val nextH = (((rawHeight * scale).toInt().coerceAtLeast(16) + 1) / 2) * 2
                if (nextW == lastCaptureDisplayW && nextH == lastCaptureDisplayH) return
                Log.i(TAG, "Recreating local Test/Preview capture for orientation change: ${rawWidth}x${rawHeight} -> ${nextW}x${nextH}")
                startLocalScreenFrameCapture(proj, rawWidth, rawHeight)
                return
            }
        }
        val (capW, capH) = computeCaptureVirtualDisplaySize(rawWidth, rawHeight, outW, outH)
        if (capW == lastCaptureDisplayW && capH == lastCaptureDisplayH) return
        lastCaptureDisplayW = capW
        lastCaptureDisplayH = capH
        val dpi = resolveDensityDpi(capW, capH)
        Log.i(
            TAG,
            "Synchronized capture resize: raw=${rawWidth}x${rawHeight} -> vd+gl=${capW}x${capH}@${dpi}dpi " +
                "(out=${outW}x${outH}, deviceDpi=${resources.displayMetrics.densityDpi})"
        )
        runCatching { virtualDisplay?.resize(capW, capH, dpi) }
            .onFailure { Log.w(TAG, "VirtualDisplay.resize(${capW}x${capH}) failed: ${it.message}") }
        glCompositor?.updateSourceDimensions(capW, capH)
        ZroStreamCoordinator.updateTelemetry {
            it.copy(capturedWidth = capW, capturedHeight = capH)
        }
    }

    private fun scheduleDelayedReaderClose() {
        pendingReaderCloseRunnable?.let { mainLooperHandler.removeCallbacks(it) }
        val r = Runnable {
            pendingReaderCloseRunnable = null
            streamingEngine.postOnEngineThread {
                stopLocalScreenFrameCaptureReaderOnly()
            }
        }
        pendingReaderCloseRunnable = r
        mainLooperHandler.postDelayed(r, 250L)
    }

    /**
     * Phone 1 Ultra-Low-Latency Mirror Sender:
     * - Single 1:1 `VirtualDisplay` (1920x1080 @ 60fps default) -> Hardware H.264 `MediaCodec` (`AVCProfileHigh`, CBR, GOP=1s, KEY_LATENCY=0)
     * - 16 Mbps default over USB Cable (12–20 Mbps), 12 Mbps default over Wi-Fi Direct / QR (8–15 Mbps)
     * - Monotonic `System.nanoTime()` synced 48 kHz stereo AAC audio feed (Game Audio + Mic) straight to Phone 2!
     */
    private fun startPhone1HardwareMirrorPipeline(
        projection: MediaProjection,
        width: Int,
        height: Int,
        fps: Int,
        bitrateKbps: Int
    ) {
        stopDualPhoneMirrorCapture()
        val (safeW, safeH) = ZroStreamingEngine.resolveSharpNativeDimensions(width, height)
        val safeFps = ZroStreamingEngine.clampTargetFpsForResolution(safeW, safeH, fps)
        val mirrorStarted = runCatching {
            val (enc, label) = DualMirrorCodecConfig.createAvcEncoderWithFallback(
                width = safeW,
                height = safeH,
                fps = safeFps,
                bitrateKbps = bitrateKbps
            )
            val inputSurf = enc.createInputSurface()
            enc.start()
            mirrorVideoEncoder = enc
            mirrorVideoInputSurface = inputSurf

            activeStreamWidth = safeW
            activeStreamHeight = safeH
            activeSessionFps = safeFps
            startStudioCompositorLoop(
                projection = projection,
                width = safeW,
                height = safeH,
                lockLandscape16x9 = safeW >= safeH,
                primarySurface = inputSurf
            )
            DualMirrorCodecConfig.requestKeyFrame(enc)
            DualPhoneEngine.shared.sendScreenPermissionStatus(granted = true)
            Log.i(TAG, "Phone 1 HW mirror active via GL compositor: ${safeW}x${safeH}@${safeFps}fps ${bitrateKbps}kbps via $label")

            // Observe instant keyframe requests from Phone 2
            mirrorKeyframeObserverJob = serviceScope.launch {
                DualPhoneEngine.shared.keyframeRequests.collect {
                    DualMirrorCodecConfig.requestKeyFrame(mirrorVideoEncoder)
                }
            }

            // Drain H.264 encoded mirror video packets immediately onto tcpNoDelay socket
            mirrorVideoDrainJob = serviceScope.launch(Dispatchers.IO) {
                val info = MediaCodec.BufferInfo()
                var reusableBuf = ByteArray(128 * 1024)
                var originPtsUs = -1L
                while (isActive && mirrorVideoEncoder === enc && !projectionStopped.get()) {
                    try {
                        val outIdx = enc.dequeueOutputBuffer(info, 12_000L)
                        when {
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val fmt = enc.outputFormat
                                val csd0 = fmt.getByteBuffer("csd-0")?.let { duplicateToBytes(it) }
                                val csd1 = fmt.getByteBuffer("csd-1")?.let { duplicateToBytes(it) }
                                val spsBytes: ByteArray?
                                val ppsBytes: ByteArray?
                                if (csd0 != null && csd1 != null) {
                                    spsBytes = csd0
                                    ppsBytes = csd1
                                } else if (csd0 != null) {
                                    val (s, p) = RtmpPublisher.extractSpsPpsFromBuffer(csd0, csd0.size)
                                    spsBytes = s?.let { byteArrayOf(0, 0, 0, 1) + it }
                                    ppsBytes = p?.let { byteArrayOf(0, 0, 0, 1) + it }
                                } else {
                                    spsBytes = null
                                    ppsBytes = null
                                }
                                if (spsBytes != null && ppsBytes != null) {
                                    DualPhoneEngine.shared.pushMirroredVideoConfig(safeW, safeH, safeFps, spsBytes, ppsBytes)
                                }
                            }
                            outIdx >= 0 -> {
                                val buf = enc.getOutputBuffer(outIdx)
                                val sz = info.size
                                if (buf != null && sz > 0) {
                                    if (reusableBuf.size < sz) reusableBuf = ByteArray(maxOf(sz, reusableBuf.size * 2))
                                    buf.position(info.offset)
                                    buf.limit(info.offset + sz)
                                    buf.get(reusableBuf, 0, sz)
                                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                    if (isConfig) {
                                        // Some OEM encoders send SPS/PPS in-band via BUFFER_FLAG_CODEC_CONFIG
                                        // instead of INFO_OUTPUT_FORMAT_CHANGED — extract and forward immediately!
                                        val (s, p) = RtmpPublisher.extractSpsPpsFromBuffer(reusableBuf, sz)
                                        if (s != null && p != null) {
                                            val spsAnnexB = byteArrayOf(0, 0, 0, 1) + s
                                            val ppsAnnexB = byteArrayOf(0, 0, 0, 1) + p
                                            DualPhoneEngine.shared.pushMirroredVideoConfig(safeW, safeH, safeFps, spsAnnexB, ppsAnnexB)
                                            DualMirrorCodecConfig.requestKeyFrame(enc)
                                        }
                                    } else {
                                        if (originPtsUs < 0L) originPtsUs = System.nanoTime() / 1_000L
                                        val monotonicPtsUs = (System.nanoTime() / 1_000L - originPtsUs).coerceAtLeast(0L)
                                        val isKey = DualMirrorCodecConfig.isAnnexBKeyFrame(info.flags)
                                        DualPhoneEngine.shared.pushMirroredVideoFrame(monotonicPtsUs, isKey, reusableBuf, sz)
                                    }
                                }
                                enc.releaseOutputBuffer(outIdx, false)
                            }
                        }
                    } catch (_: Exception) {
                        if (mirrorVideoEncoder === enc) delay(15L) else break
                    }
                }
            }

            // Start 48 kHz AAC mirror audio pipeline (Game Audio + Mic synced to monotonic System.nanoTime())
            val aacCodec = streamingEngine.createAudioEncoder(
                sampleRate = DualMirrorCodecConfig.MIRROR_AUDIO_SAMPLE_RATE,
                stereo = true,
                audioBitrateKbps = DualMirrorCodecConfig.MIRROR_AUDIO_BITRATE_KBPS
            )
            mirrorAudioEncoder = aacCodec
            ZroAudioEngine.startStreamingAudio(
                context = this@StreamingForegroundService,
                mediaProjection = projection,
                forceStereo = true
            )
            ZroAudioEngine.setBroadcastPcmConsumer { pcmBytes, length, ptsUs ->
                if (mirrorAudioEncoder === aacCodec && !projectionStopped.get()) {
                    runCatching {
                        val inIdx = aacCodec.dequeueInputBuffer(2_000L)
                        if (inIdx >= 0) {
                            val inBuf = aacCodec.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                inBuf.clear()
                                val safeLen = length.coerceAtMost(inBuf.remaining())
                                inBuf.put(pcmBytes, 0, safeLen)
                                aacCodec.queueInputBuffer(inIdx, 0, safeLen, ptsUs, 0)
                            }
                        }
                    }
                }
            }
            mirrorAudioDrainJob = serviceScope.launch(Dispatchers.IO) {
                val info = MediaCodec.BufferInfo()
                var reusableAudio = ByteArray(8192)
                while (isActive && mirrorAudioEncoder === aacCodec && !projectionStopped.get()) {
                    try {
                        val outIdx = aacCodec.dequeueOutputBuffer(info, 10_000L)
                        when {
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val asc = aacCodec.outputFormat.getByteBuffer("csd-0")?.let { duplicateToBytes(it) }
                                if (asc != null && asc.isNotEmpty()) {
                                    DualPhoneEngine.shared.pushMirroredAudioConfig(
                                        DualMirrorCodecConfig.MIRROR_AUDIO_SAMPLE_RATE,
                                        DualMirrorCodecConfig.MIRROR_AUDIO_CHANNELS,
                                        asc
                                    )
                                }
                            }
                            outIdx >= 0 -> {
                                val buf = aacCodec.getOutputBuffer(outIdx)
                                val sz = info.size
                                if (buf != null && sz > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                    if (reusableAudio.size < sz) reusableAudio = ByteArray(maxOf(sz, reusableAudio.size * 2))
                                    buf.position(info.offset)
                                    buf.limit(info.offset + sz)
                                    buf.get(reusableAudio, 0, sz)
                                    DualPhoneEngine.shared.pushMirroredAudioFrame(info.presentationTimeUs, reusableAudio, sz)
                                }
                                aacCodec.releaseOutputBuffer(outIdx, false)
                            }
                        }
                    } catch (_: Exception) {
                        if (mirrorAudioEncoder === aacCodec) delay(15L) else break
                    }
                }
            }
            true
        }.onFailure { err ->
            Log.w(TAG, "HW H.264 mirror init failed, falling back to ImageReader preview: ${err.message}")
            stopDualPhoneMirrorCapture()
        }.getOrDefault(false)

        if (!mirrorStarted) {
            startLocalScreenFrameCapture(projection, safeW, safeH)
        }
    }

    private fun stopDualPhoneMirrorCapture() {
        mirrorKeyframeObserverJob?.cancel(); mirrorKeyframeObserverJob = null
        mirrorVideoDrainJob?.cancel(); mirrorVideoDrainJob = null
        mirrorAudioDrainJob?.cancel(); mirrorAudioDrainJob = null
        if (mirrorAudioEncoder != null && !isStreaming.get()) {
            ZroAudioEngine.setBroadcastPcmConsumer(null)
            ZroAudioEngine.stopStreamingAudio()
        }
        runCatching { mirrorVideoEncoder?.stop() }
        runCatching { mirrorVideoEncoder?.release() }
        mirrorVideoEncoder = null
        runCatching { mirrorVideoInputSurface?.release() }
        mirrorVideoInputSurface = null
        runCatching { mirrorAudioEncoder?.stop() }
        runCatching { mirrorAudioEncoder?.release() }
        mirrorAudioEncoder = null
        DualPhoneEngine.shared.clearCachedMirrorCodecHeaders()
        runCatching { mirrorImageReader?.close() }; mirrorImageReader = null
        runCatching { mirrorHandlerThread?.quitSafely() }; mirrorHandlerThread = null
        if (!isStreaming.get() && glCompositor != null) {
            stopStudioCompositorLoop()
        }
    }

    private fun releaseCaptureOnly() {
        unregisterCaptureDisplayListener()
        stopLocalScreenFrameCapture()
        stopDualPhoneMirrorCapture()
        lastCaptureDisplayW = 0
        lastCaptureDisplayH = 0
        runCatching { virtualDisplay?.release() }; virtualDisplay = null
        runCatching { mediaProjection?.stop() }; mediaProjection = null
        projectionStopped.set(true)
        ZroStreamCoordinator.updateLocalCapturedFrame(null)
        ZroStreamCoordinator.releaseCaptureLock()
        notifyFloatingOverlayRefresh()
    }

    private fun notifyFloatingOverlayRefresh() {
        if (ZroStreamCoordinator.overlayVisible.value) {
            runCatching {
                startService(
                    Intent(this, com.example.overlay.FloatingOverlayService::class.java).apply {
                        action = com.example.overlay.FloatingOverlayService.ACTION_REFRESH
                    }
                )
            }
        }
    }

    private fun stopAllCaptureAndBroadcast(error: String?) {
        val wasStreaming = isStreaming.getAndSet(false)
        val wasConfirmedLive = isLiveConfirmed.getAndSet(false)
        isPaused.set(false)
        isPrivacyShieldActive.set(false)

        val finalDuration = StreamStateManager.state.value.elapsedSeconds.takeIf { it > 0L }
            ?: if (streamStartElapsedRealtime > 0L) (SystemClock.elapsedRealtime() - streamStartElapsedRealtime) / 1000L else 0L
        val finalDropped = droppedVideoFrames.get() + (rtmpPublisher?.queueDroppedPFrames ?: 0L)
        val finalPeak = peakBitrateKbps.get()
        val finishedSessionId = activeSessionId
        val finishedUrl = activeRtmpUrlUsed
        val finishedPlatform = activePlatformLabel
        activeSessionId = null
        streamStartEpochMs = 0L
        streamStartElapsedRealtime = 0L
        streamClockOriginNs = 0L

        isDualLiveActive.set(false)
        instantIdrBoosterJob?.cancel(); instantIdrBoosterJob = null
        unregisterThermalStatusListenerIfSupported()
        liveTimerJob?.cancel(); liveTimerJob = null
        StreamStateManager.resetToStopped()
        videoDrainJob?.cancel(); videoDrainJob = null
        secondaryVideoDrainJob?.cancel(); secondaryVideoDrainJob = null
        audioDrainJob?.cancel(); audioDrainJob = null
        silentAudioFallbackJob?.cancel(); silentAudioFallbackJob = null
        monitorJob?.cancel(); monitorJob = null
        unregisterCaptureDisplayListener()
        stopStudioCompositorLoop()
        stopLocalScreenFrameCapture()
        lastCaptureDisplayW = 0
        lastCaptureDisplayH = 0
        releaseBroadcastWakeLock()

        stopDualPhoneMirrorCapture()
        ZroAudioEngine.stopStreamingAudio()
        runCatching { rtmpPublisher?.close() }; rtmpPublisher = null
        runCatching { secondaryRtmpPublisher?.close() }; secondaryRtmpPublisher = null
        runCatching { virtualDisplay?.release() }; virtualDisplay = null
        runCatching { secondaryVirtualDisplay?.release() }; secondaryVirtualDisplay = null
        runCatching { videoInputSurface?.release() }; videoInputSurface = null
        runCatching { secondaryVideoInputSurface?.release() }; secondaryVideoInputSurface = null
        runCatching { videoEncoder?.stop() }; runCatching { videoEncoder?.release() }; videoEncoder = null
        runCatching { secondaryVideoEncoder?.stop() }; runCatching { secondaryVideoEncoder?.release() }; secondaryVideoEncoder = null
        runCatching { audioEncoder?.stop() }; runCatching { audioEncoder?.release() }; audioEncoder = null
        runCatching { mediaProjection?.stop() }; mediaProjection = null
        projectionStopped.set(true)

        val wasCleanStop = error == null
        if (wasCleanStop) {
            serviceScope.launch { runCatching { settingsStore.markActiveLiveCleanlyEnded() } }
        } else if (finishedSessionId != null) {
            val sanitizedErr = CrashRecoveryStore.scrubSecrets(error)
            CrashRecoveryStore.recordEvent(applicationContext, "NETWORK", "Interrupted live ($finishedSessionId): $sanitizedErr")
            serviceScope.launch {
                val cfg = ZroStreamCoordinator.currentStreamSettings
                runCatching {
                    settingsStore.saveActiveLiveSnapshot(
                        ActiveLiveSessionSnapshot(
                            sessionId = finishedSessionId,
                            title = activeSessionTitle,
                            rtmpUrl = finishedUrl.ifBlank { cfg.effectivePrimaryServerUrl() },
                            platformLabel = finishedPlatform,
                            resolutionName = activeSessionResolutionName.ifBlank { cfg.resolution.name },
                            resolutionLabel = activeSessionResolutionLabel.ifBlank { cfg.resolution.shortLabel },
                            fps = activeSessionFps,
                            bitrateKbps = activeBitrateKbps,
                            activeSceneSlotName = ZroStreamCoordinator.activeSceneSlotName,
                            startedAtEpochMs = System.currentTimeMillis() - (finalDuration * 1000L),
                            lastUpdatedEpochMs = System.currentTimeMillis(),
                            durationSec = finalDuration,
                            cleanlyEnded = false,
                            lastError = sanitizedErr
                        )
                    )
                }
            }
        }

        ZroStreamCoordinator.resetToIdle(error = error)
        if (wasCleanStop) {
            // RTMP encoder & socket are now closed cleanly — transition YouTube broadcast to "complete" if active
            ZroStreamCoordinator.completeActiveYouTubeBroadcastIfNeeded(applicationContext)
        }
        if (wasStreaming || finishedSessionId != null) {
            ZroStreamCoordinator.notifyStreamFinalized(
                ZroStreamCoordinator.StreamFinalStats(
                    sessionId = finishedSessionId,
                    title = activeSessionTitle,
                    visibility = activeSessionVisibility,
                    resolutionLabel = activeSessionResolutionLabel,
                    fps = activeSessionFps,
                    bitrateKbps = activeBitrateKbps,
                    durationSec = finalDuration,
                    droppedFrames = finalDropped,
                    peakBitrateKbps = finalPeak,
                    platformLabel = finishedPlatform,
                    rtmpUrl = finishedUrl,
                    sceneSlotName = ZroStreamCoordinator.activeSceneSlotName,
                    wasCleanStop = wasCleanStop,
                    errorMessage = error
                )
            )
        }

        val finishServiceLifecycle: () -> Unit = {
            if (isVoiceForeground.get()) {
                promoteForeground(includeMediaProjection = false)
            } else {
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                runCatching { stopSelf() }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            finishServiceLifecycle()
        } else {
            mainLooperHandler.post(finishServiceLifecycle)
        }
    }

    private fun refreshNotification() {
        val update = {
            if (::notifManager.isInitialized) {
                notifManager.updateNotification(
                    telemetry = ZroStreamCoordinator.telemetry.value,
                    micMuted = !ZroStreamCoordinator.currentAudioSettings.micEnabled,
                    voiceRoomName = ZroStreamCoordinator.activeVoiceRoomName.value
                )
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            update()
        } else {
            mainLooperHandler.post(update)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAllCaptureAndBroadcast(error = null)
        if (::liveCompositor.isInitialized) {
            liveCompositor.release()
        }
        if (::streamingEngine.isInitialized) {
            streamingEngine.shutdown()
        }
        serviceScope.cancel()
    }
}
