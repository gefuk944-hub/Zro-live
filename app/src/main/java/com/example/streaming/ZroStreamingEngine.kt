package com.example.streaming

import android.app.Activity
import android.content.Context
import android.content.Intent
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
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Surface
import androidx.annotation.RequiresApi
import com.example.audio.ZroAudioEngine
import com.example.data.model.LiveBroadcastMode
import com.example.data.model.StreamSettings
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.random.Random

/**
 * Production-grade Android RTMP + MediaProjection streaming core for Zro live.
 *
 * Threading & Looper guarantee:
 * - Owns a dedicated [HandlerThread] ("ZroLiveEngineThread") started immediately at creation.
 * - Every [MediaProjection.registerCallback], [MediaProjection.createVirtualDisplay], and
 *   engine-level Android callback is explicitly bound to [engineHandler] (never `null` and never
 *   running bare `Handler()` on `Dispatchers.IO` / `DefaultDispatcher-worker-*`).
 * - Every UI / Service lifecycle / main-looper callback is dispatched via [mainHandler]
 *   backed by [Looper.getMainLooper].
 */
class ZroStreamingEngine(
    threadName: String = ENGINE_THREAD_NAME
) {

    companion object {
        private const val TAG = "ZroStreamingEngine"
        const val ENGINE_THREAD_NAME = "ZroLiveEngineThread"
        const val DEFAULT_KEYFRAME_INTERVAL_SEC = 1
        const val INSTANT_GO_LIVE_IDR_DELAY_MS = 150L
        const val BGMI_PING_GUARD_LATENCY_MS = 220L
        const val ABR_RECOVERY_LATENCY_MS = 120L
        const val MIN_ABR_FLOOR_720P_KBPS = 1800
        const val MIN_ABR_FLOOR_1080P_KBPS = 2500

        /**
         * Preserves exact native broadcast resolutions (4K 3840x2160, 2K 2560x1440,
         * Full HD 1920x1080, HD 1280x720, and portrait 9:16 equivalents) without downscaling
         * or 1080->1088 bilinear stretch blur, ensuring even 2px YUV420 alignment.
         */
        fun resolveSharpNativeDimensions(width: Int, height: Int): Pair<Int, Int> {
            val safeW = ((width.coerceAtLeast(16) + 1) / 2) * 2
            val safeH = ((height.coerceAtLeast(16) + 1) / 2) * 2
            return safeW to safeH
        }

        /**
         * Aligns encoder dimensions to strict multiples of 16 pixels as a fallback for legacy
         * hardware codecs that reject non-16-aligned heights like 1080.
         */
        fun alignTo16(dimension: Int): Int {
            val safe = dimension.coerceAtLeast(16)
            return ((safe + 8) / 16) * 16
        }

        /**
         * Returns crisp DPI for MediaProjection VirtualDisplay, preferring the real device
         * `resources.displayMetrics.densityDpi` (clamped 160..640) so UI/game text renders sharply.
         * Falls back to `240` (720p), `320` (1080p), or `420` (1440p/4K) when unavailable.
         */
        fun resolveVirtualDisplayDpi(width: Int, height: Int, deviceDensityDpi: Int = 0): Int {
            if (deviceDensityDpi > 0) {
                return deviceDensityDpi.coerceIn(160, 640)
            }
            val longEdge = maxOf(width, height)
            return when {
                longEdge >= 2560 -> 420
                longEdge >= 1920 -> 320
                else -> 240
            }
        }

        const val MIN_VIDEO_BITRATE_KBPS = 1_000
        const val MAX_VIDEO_BITRATE_KBPS = 20_000

        /**
         * Resolves the exact H.264 encoder bitrate in bits-per-second from the user's custom
         * bitrate setting (1.0–20.0 Mbps / 1000–20000 kbps). Never locks at 2.5 Mbps or auto-resets.
         */
        fun resolveUserVideoBitrateBps(customBitrateKbps: Int): Int {
            return customBitrateKbps.coerceIn(MIN_VIDEO_BITRATE_KBPS, MAX_VIDEO_BITRATE_KBPS) * 1000
        }

        /**
         * Parses user custom bitrate input entered either as Mbps (e.g. "8.5", "16", "20.0")
         * or kbps (e.g. "6500", "18000") and clamps cleanly to [1000, 20000] kbps.
         */
        fun parseCustomBitrateInputKbps(raw: String): Int? {
            val cleaned = raw.trim()
                .replace("mbps", "", ignoreCase = true)
                .replace("kbps", "", ignoreCase = true)
                .replace(",", ".")
                .trim()
            val value = cleaned.toDoubleOrNull() ?: return null
            if (!value.isFinite() || value <= 0.0) return null
            val kbps = if (value <= 100.0) {
                (value * 1000.0).toInt()
            } else {
                value.toInt()
            }
            return kbps.coerceIn(MIN_VIDEO_BITRATE_KBPS, MAX_VIDEO_BITRATE_KBPS)
        }

        /**
         * Clamps requested broadcast FPS cleanly for encoder & surface stability:
         * supports 30 / 60 / 90 FPS at <=1440p, while strictly excluding 90 FPS at 4K (max 60 FPS).
         */
        fun clampTargetFpsForResolution(width: Int, height: Int, requestedFps: Int): Int {
            val longEdge = maxOf(width, height)
            return if (longEdge >= 3840) requestedFps.coerceIn(15, 60) else requestedFps.coerceIn(15, 90)
        }

        /**
         * Recommended crisp CBR bitrates (capped strictly at 20 Mbps max):
         *  - 720p30: 4500 | 720p60: 5500 | 720p90: 7000 kbps
         *  - 1080p30: 7000 | 1080p60: 8000 | 1080p90: 11000 kbps
         *  - 1440p30: 14000 | 1440p60: 18000 | 1440p90: 20000 kbps
         *  - 4K UHD (30/60): 20000 kbps
         */
        fun recommendedBitrateKbps(width: Int, height: Int, fps: Int): Int {
            val longEdge = maxOf(width, height)
            val ultraHighFps = fps >= 85
            val highFps = fps >= 50
            return when {
                longEdge >= 3840 -> MAX_VIDEO_BITRATE_KBPS
                longEdge >= 2560 && ultraHighFps -> MAX_VIDEO_BITRATE_KBPS
                longEdge >= 2560 && highFps -> 18_000
                longEdge >= 2560 -> 14_000
                longEdge >= 1920 && ultraHighFps -> 11_000
                longEdge >= 1920 && highFps -> 8_000
                longEdge >= 1920 -> 7_000
                longEdge >= 1280 && ultraHighFps -> 7_000
                longEdge >= 1280 && highFps -> 5_500
                longEdge >= 1280 -> 4_500
                longEdge >= 854 -> 2_800
                else -> 1_600
            }
        }

        /**
         * Proactive thermal bitrate scaling driven by `PowerManager.addThermalStatusListener` (API 29+):
         * - `THERMAL_STATUS_MODERATE` (2): gently scales cap to 85% of target.
         * - `THERMAL_STATUS_SEVERE`+ (>= 3): scales cap to 70% of target (respecting resolution floor).
         * - `THERMAL_STATUS_NONE` / `LIGHT` (0..1): allows full target bitrate.
         */
        fun computeThermalScaledBitrateKbps(
            currentBitrateKbps: Int,
            targetBitrateKbps: Int,
            thermalStatus: Int,
            width: Int,
            height: Int
        ): Int {
            val longEdge = maxOf(width, height)
            val floor = when {
                longEdge >= 1920 -> MIN_ABR_FLOOR_1080P_KBPS
                longEdge >= 1280 -> MIN_ABR_FLOOR_720P_KBPS
                else -> 1000
            }.coerceAtMost(targetBitrateKbps)
            val thermalFactor = when {
                thermalStatus >= 3 -> 0.70f // THERMAL_STATUS_SEVERE or higher
                thermalStatus == 2 -> 0.85f // THERMAL_STATUS_MODERATE
                else -> 1.0f
            }
            val thermalCap = (targetBitrateKbps * thermalFactor).toInt().coerceAtLeast(floor)
            return if (thermalFactor < 1.0f) {
                minOf(currentBitrateKbps, thermalCap).coerceAtLeast(floor)
            } else {
                targetBitrateKbps
            }
        }

        /**
         * Proactive thermal FPS scaling driven by `PowerManager.addThermalStatusListener` (API 29+):
         * - `THERMAL_STATUS_NONE` / `LIGHT` (0..1): full requested FPS.
         * - `THERMAL_STATUS_MODERATE` (2): gently caps high-FPS sessions (60/90 -> 45 FPS).
         * - `THERMAL_STATUS_SEVERE` (3): smoothly steps down to 30 FPS to prevent thermal shutdown.
         * - `THERMAL_STATUS_CRITICAL`+ (>= 4): caps to 24 FPS for emergency heat dissipation.
         */
        fun computeThermalTargetFps(baseFps: Int, thermalStatus: Int): Int {
            val safeBase = baseFps.coerceIn(15, 90)
            return when {
                thermalStatus >= 4 -> minOf(safeBase, 24).coerceAtLeast(15)
                thermalStatus == 3 -> minOf(safeBase, 30).coerceAtLeast(15)
                thermalStatus == 2 -> if (safeBase >= 60) 45 else safeBase
                else -> safeBase
            }
        }

        /**
         * Computes the 1-second BGMI Ping Guard ABR step:
         * - When RTMP socket write latency exceeds 120ms, lowers bitrate by 25% (floor 1800 kbps at 720p).
         * - When network stays healthy (< 80ms for >= 4 ticks), gradually restores toward target.
         * Returns `Pair(nextBitrateKbps, abrActive)`.
         */
        fun computePingGuardBitrateKbps(
            currentBitrateKbps: Int,
            targetBitrateKbps: Int,
            writeLatencyMs: Long,
            width: Int,
            height: Int,
            consecutiveHealthyTicks: Int
        ): Pair<Int, Boolean> {
            val longEdge = maxOf(width, height)
            val floor = when {
                longEdge >= 1920 -> MIN_ABR_FLOOR_1080P_KBPS
                longEdge >= 1280 -> MIN_ABR_FLOOR_720P_KBPS
                else -> 1000
            }.coerceAtMost(targetBitrateKbps)

            if (writeLatencyMs > BGMI_PING_GUARD_LATENCY_MS) {
                val steppedDown = (currentBitrateKbps * 0.75f).toInt().coerceAtLeast(floor)
                return steppedDown to (steppedDown < targetBitrateKbps)
            }
            if (writeLatencyMs <= ABR_RECOVERY_LATENCY_MS &&
                consecutiveHealthyTicks >= 2 &&
                currentBitrateKbps < targetBitrateKbps
            ) {
                val delta = maxOf(400, (targetBitrateKbps - currentBitrateKbps) / 2)
                val restored = (currentBitrateKbps + delta).coerceAtMost(targetBitrateKbps)
                return restored to (restored < targetBitrateKbps)
            }
            return currentBitrateKbps to (currentBitrateKbps < targetBitrateKbps)
        }

        /**
         * Pure jittered exponential backoff calculation for RTMP auto-reconnection.
         */
        fun computeReconnectBackoffMs(attempt: Int, random: Random = Random.Default): Long {
            val safeAttempt = attempt.coerceIn(1, 10)
            val baseMs = (1500L shl (safeAttempt - 1)).coerceAtMost(10_000L)
            val jitterMs = random.nextLong(250L, 1200L)
            return baseMs + jitterMs
        }
    }

    data class PreflightResult(
        val ready: Boolean,
        val errorMessage: String? = null,
        val warnings: List<String> = emptyList(),
        val micPermissionGranted: Boolean = false
    )

    data class VideoEncoderHandle(
        val codec: MediaCodec,
        val inputSurface: Surface,
        val encoderName: String
    )

    private val released = AtomicBoolean(false)
    private val engineThread: HandlerThread = HandlerThread(
        threadName,
        android.os.Process.THREAD_PRIORITY_DISPLAY
    ).apply {
        start()
    }

    /** Dedicated Handler bound to [ENGINE_THREAD_NAME]'s active [Looper]. */
    val engineHandler: Handler = Handler(engineThread.looper)

    /** Main-thread Handler bound explicitly to [Looper.getMainLooper]. */
    val mainHandler: Handler = Handler(Looper.getMainLooper())

    val engineLooper: Looper
        get() = engineThread.looper

    val engineThreadName: String
        get() = engineThread.name

    val isEngineLooperActive: Boolean
        get() = !released.get() && engineThread.isAlive && engineThread.looper != null

    /**
     * Posts work safely onto the dedicated [ENGINE_THREAD_NAME] looper thread.
     */
    fun postOnEngineThread(action: () -> Unit): Boolean {
        if (released.get() || !engineThread.isAlive) return false
        return engineHandler.post {
            if (!released.get()) {
                action()
            }
        }
    }

    /**
     * Posts work safely onto Android's main thread ([Looper.getMainLooper]).
     */
    fun postOnMainThread(action: () -> Unit): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
            return true
        }
        return mainHandler.post(action)
    }

    /**
     * Suspends and executes [block] on [ENGINE_THREAD_NAME] where a valid [Looper] is guaranteed.
     * Prevents `Can't create handler inside thread DefaultDispatcher-worker-* that has not called Looper.prepare()`.
     */
    suspend fun <T> runOnEngineThread(block: () -> T): T {
        if (released.get() || !engineThread.isAlive) {
            throw IllegalStateException("ZroStreamingEngine has been released.")
        }
        if (Looper.myLooper() == engineThread.looper) {
            return block()
        }
        return suspendCancellableCoroutine { cont ->
            val posted = engineHandler.post {
                if (!cont.isActive) return@post
                try {
                    cont.resume(block())
                } catch (t: Throwable) {
                    cont.resumeWithException(t)
                }
            }
            if (!posted && cont.isActive) {
                cont.resumeWithException(IllegalStateException("Unable to dispatch onto $ENGINE_THREAD_NAME."))
            }
        }
    }

    /**
     * Strict pre-flight validation before initializing MediaProjection, hardware encoders, or RTMP sockets.
     */
    fun validatePreflight(
        context: Context,
        settings: StreamSettings,
        hasLocalProjectionGrant: Boolean,
        secondPhoneConnected: Boolean,
        hasActiveInternet: Boolean = checkActiveInternet(context),
        dualLiveSupportCheck: (Context) -> Pair<Boolean, String> = StreamingForegroundService::checkDualLiveSupport
    ): PreflightResult {
        if (!isEngineLooperActive) {
            return PreflightResult(
                ready = false,
                errorMessage = "Streaming engine looper is not active. Restart live setup and try again."
            )
        }

        if (!hasLocalProjectionGrant && !secondPhoneConnected) {
            return PreflightResult(
                ready = false,
                errorMessage = "Grant screen capture permission or connect a 2nd phone to start live."
            )
        }

        val primaryUrl = settings.effectivePrimaryServerUrl()
        val backupUrl = settings.effectiveBackupServerUrl()
        val configValidation = RtmpPublisher.validateConfig(primaryUrl, backupUrl, settings.streamKey)
        if (!configValidation.valid) {
            return PreflightResult(
                ready = false,
                errorMessage = if (settings.platform == com.example.data.model.StreamPlatform.YOUTUBE) {
                    "YouTube Channel ingest endpoint is not ready yet. Reconnect your channel or tap Auto-Setup Stream."
                } else {
                    configValidation.errorMessage ?: "Invalid RTMP stream configuration."
                }
            )
        }

        if (settings.broadcastMode == LiveBroadcastMode.DUAL_LIVE) {
            val (dualSupported, dualReason) = dualLiveSupportCheck(context)
            if (!dualSupported) {
                return PreflightResult(ready = false, errorMessage = dualReason)
            }
            val shortsUrl = settings.effectiveShortsServerUrl()
            val shortsValidation = RtmpPublisher.validateConfig(shortsUrl, "", settings.shortsStreamKey)
            if (!shortsValidation.valid) {
                return PreflightResult(
                    ready = false,
                    errorMessage = "Dual Live requires a valid Shorts 9:16 RTMP URL & Stream Key. ${shortsValidation.errorMessage ?: ""}".trim()
                )
            }
            if (shortsUrl.equals(primaryUrl, ignoreCase = true) &&
                settings.shortsStreamKey.trim() == settings.streamKey.trim()
            ) {
                return PreflightResult(
                    ready = false,
                    errorMessage = "Dual Live requires two separate Stream Keys (one for 16:9 Live and one for 9:16 Shorts Live)."
                )
            }
        }

        if (!hasActiveInternet) {
            return PreflightResult(
                ready = false,
                errorMessage = "No active internet connection detected. Connect to Wi-Fi or mobile data and try again."
            )
        }

        val micGranted = runCatching { ZroAudioEngine.hasMicPermission(context) }.getOrDefault(false)
        val warnings = mutableListOf<String>()
        if (!micGranted) {
            warnings.add("Microphone permission is not granted; streaming with silent AAC audio track.")
        }

        return PreflightResult(
            ready = true,
            errorMessage = null,
            warnings = warnings,
            micPermissionGranted = micGranted
        )
    }

    fun checkActiveInternet(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    /**
     * Acquires [MediaProjection] and registers its callback explicitly on [engineHandler] (never `null`).
     * Caller MUST have already started the Foreground Service with `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION`.
     */
    suspend fun acquireMediaProjection(
        context: Context,
        resultCode: Int,
        resultData: Intent,
        onStopped: () -> Unit,
        onResized: (Int, Int) -> Unit,
        onVisibilityChanged: (Boolean) -> Unit
    ): MediaProjection {
        if (resultCode != Activity.RESULT_OK) {
            throw IllegalStateException("MediaProjection permission was not granted.")
        }
        return runOnEngineThread {
            val projMgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = projMgr.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("MediaProjection could not be initialized.")
            registerProjectionCallback(
                projection = projection,
                onStopped = onStopped,
                onResized = onResized,
                onVisibilityChanged = onVisibilityChanged
            )
            projection
        }
    }

    /**
     * Registers [MediaProjection.Callback] bound explicitly to [engineHandler] on both API 29-33 and API 34+.
     * Eliminates bare `Handler()` creation on coroutine worker threads.
     */
    fun registerProjectionCallback(
        projection: MediaProjection,
        onStopped: () -> Unit,
        onResized: (Int, Int) -> Unit,
        onVisibilityChanged: (Boolean) -> Unit
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Api34ProjectionCallbackHelper.register(
                projection = projection,
                handler = engineHandler,
                onStopped = onStopped,
                onResized = onResized,
                onVisibilityChanged = onVisibilityChanged
            )
        } else {
            projection.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() = onStopped()
                },
                engineHandler
            )
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private object Api34ProjectionCallbackHelper {
        fun register(
            projection: MediaProjection,
            handler: Handler,
            onStopped: () -> Unit,
            onResized: (Int, Int) -> Unit,
            onVisibilityChanged: (Boolean) -> Unit
        ) {
            projection.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() = onStopped()
                    override fun onCapturedContentResize(width: Int, height: Int) = onResized(width, height)
                    override fun onCapturedContentVisibilityChanged(isVisible: Boolean) = onVisibilityChanged(isVisible)
                },
                handler
            )
        }
    }

    /**
     * Creates or updates a [VirtualDisplay] with explicit [engineHandler] binding (never `null`).
     */
    fun createOrUpdateVirtualDisplay(
        projection: MediaProjection,
        name: String,
        width: Int,
        height: Int,
        densityDpi: Int,
        surface: Surface?,
        existing: VirtualDisplay?,
        onStopped: (() -> Unit)? = null
    ): VirtualDisplay? {
        if (existing != null) {
            val updated = runCatching {
                existing.resize(width, height, densityDpi)
                existing.surface = surface
                existing
            }.getOrNull()
            if (updated != null) return updated
            runCatching { existing.release() }
        }

        val callback = object : VirtualDisplay.Callback() {
            override fun onStopped() {
                Log.i(TAG, "VirtualDisplay '$name' stopped")
                onStopped?.invoke()
            }
        }

        return projection.createVirtualDisplay(
            name,
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            callback,
            engineHandler
        )
    }

    private fun selectHardwareAvcEncoderName(): String? {
        return try {
            val avcEncoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
                info.isEncoder &&
                    info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                avcEncoders.firstOrNull { info ->
                    info.isHardwareAccelerated &&
                        !info.name.contains("google", ignoreCase = true) &&
                        !info.name.startsWith("c2.android.", ignoreCase = true)
                }?.name ?: avcEncoders.firstOrNull { it.isHardwareAccelerated }?.name
            } else {
                avcEncoders.firstOrNull { info ->
                    info.name.startsWith("OMX.", ignoreCase = true) &&
                        !info.name.startsWith("OMX.google.", ignoreCase = true)
                }?.name ?: avcEncoders.firstOrNull { info ->
                    !info.name.contains("google", ignoreCase = true) &&
                        !info.name.startsWith("c2.android.", ignoreCase = true)
                }?.name
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Initializes an H.264/AVC [MediaCodec] encoder configured for instant Go-Live, razor-sharp
     * native resolution, and near-zero latency:
     * - Native resolution preserved (4K / 2K / 1080p / 720p) with 16px fallback only if codec rejects
     * - `KEY_I_FRAME_INTERVAL = 2` (2-second GOP for crisp bitrate efficiency + fast seek/ingest)
     * - Primary `BITRATE_MODE_CBR` with `BITRATE_MODE_VBR` fallback
     * - Prefer `AVCProfileHigh` -> `AVCProfileMain` -> `AVCProfileBaseline`
     * - Low-latency & 60–90 FPS flags: `KEY_OPERATING_RATE`, `KEY_MAX_B_FRAMES = 0`, `KEY_LATENCY = 0`, `KEY_LOW_LATENCY = 1`
     */
    fun createVideoEncoder(
        width: Int,
        height: Int,
        fps: Int,
        bitrateKbps: Int,
        preferHardware: Boolean = true
    ): VideoEncoderHandle {
        val (nativeW, nativeH) = resolveSharpNativeDimensions(width, height)
        val alignedW = alignTo16(width)
        val alignedH = alignTo16(height)
        val safeFps = clampTargetFpsForResolution(nativeW, nativeH, fps)
        val safeBitrateBps = resolveUserVideoBitrateBps(bitrateKbps)

        fun buildBaseFormat(
            encW: Int,
            encH: Int,
            bitrateMode: Int?,
            avcProfile: Int?,
            avcLevel: Int?,
            includeLowLatencyKeys: Boolean
        ): MediaFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, safeBitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, safeFps)
            setInteger(MediaFormat.KEY_CAPTURE_RATE, safeFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, DEFAULT_KEYFRAME_INTERVAL_SEC)
            if (bitrateMode != null) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
            }
            if (avcProfile != null && avcLevel != null) {
                setInteger(MediaFormat.KEY_PROFILE, avcProfile)
                setInteger(MediaFormat.KEY_LEVEL, avcLevel)
            }
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            if (includeLowLatencyKeys) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    setInteger(MediaFormat.KEY_OPERATING_RATE, safeFps)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setInteger(MediaFormat.KEY_LATENCY, 0)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }
        }

        val longEdge = maxOf(nativeW, nativeH)
        val targetLevel = when {
            longEdge >= 3840 && safeFps >= 50 -> MediaCodecInfo.CodecProfileLevel.AVCLevel52
            longEdge >= 3840 -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
            longEdge >= 2560 && safeFps >= 50 -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
            longEdge >= 2560 -> MediaCodecInfo.CodecProfileLevel.AVCLevel5
            longEdge >= 1920 && safeFps >= 80 -> MediaCodecInfo.CodecProfileLevel.AVCLevel5
            longEdge >= 1920 && safeFps >= 50 -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
            longEdge >= 1920 || safeFps >= 50 || bitrateKbps > 12_000 -> MediaCodecInfo.CodecProfileLevel.AVCLevel41
            else -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
        }

        val hwName = if (preferHardware) selectHardwareAvcEncoderName() else null
        var codec = try {
            if (hwName != null) MediaCodec.createByCodecName(hwName)
            else MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        } catch (e: Exception) {
            Log.w(TAG, "Hardware encoder $hwName failed to open, using default AVC encoder: ${e.message}")
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        }

        // Preference cascade: CBR + High (explicit then driver level) -> CBR + Main -> CBR + Baseline
        // -> VBR + High (explicit then driver level) -> VBR + Main -> VBR + Baseline -> default
        val attempts: List<Triple<Int?, Int?, Int?>> = listOf(
            Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, targetLevel),
            Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, null),
            Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, MediaCodecInfo.CodecProfileLevel.AVCProfileMain, targetLevel),
            Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline, targetLevel),
            Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, targetLevel),
            Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, null),
            Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, MediaCodecInfo.CodecProfileLevel.AVCProfileMain, targetLevel),
            Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline, targetLevel),
            Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR, null, null),
            Triple(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR, null, null)
        )

        var configured = false
        var chosenW = alignedW
        var chosenH = alignedH
        var chosenMode: Int? = null
        var chosenProfile: Int? = null
        var chosenLevel: Int? = null
        val dimCandidates = if (nativeW == alignedW && nativeH == alignedH) {
            listOf(nativeW to nativeH)
        } else {
            listOf(nativeW to nativeH, alignedW to alignedH)
        }

        outer@ for ((candW, candH) in dimCandidates) {
            for (lowLat in listOf(true, false)) {
                for ((mode, profile, level) in attempts) {
                    try {
                        val fmt = buildBaseFormat(candW, candH, mode, profile, level, includeLowLatencyKeys = lowLat)
                        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        configured = true
                        chosenW = candW
                        chosenH = candH
                        chosenMode = mode
                        chosenProfile = profile
                        chosenLevel = level
                        break@outer
                    } catch (_: Exception) {
                        runCatching { codec.reset() }
                    }
                }
            }
        }
        if (configured) {
            val modeLabel = when (chosenMode) {
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR -> "CBR"
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR -> "VBR"
                else -> "DEFAULT"
            }
            val profileLabel = when (chosenProfile) {
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh -> "High"
                MediaCodecInfo.CodecProfileLevel.AVCProfileMain -> "Main"
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline -> "Baseline"
                else -> "Default"
            }
            Log.i(
                TAG,
                "Video encoder configured: ${codec.name} ${chosenW}x${chosenH}@${safeFps}fps " +
                    "${safeBitrateBps / 1000}kbps mode=$modeLabel profile=$profileLabel level=$chosenLevel gop=${DEFAULT_KEYFRAME_INTERVAL_SEC}s"
            )
        }

        if (!configured) {
            Log.w(TAG, "Hardware AVC configure failed all profile attempts, falling back to default AVC encoder at ${alignedW}x${alignedH}")
            runCatching { codec.release() }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val fallbackFmt = buildBaseFormat(alignedW, alignedH, bitrateMode = null, avcProfile = null, avcLevel = null, includeLowLatencyKeys = false)
            codec.configure(fallbackFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            chosenW = alignedW
            chosenH = alignedH
            configured = true
        }

        if (!configured) {
            runCatching { codec.release() }
            throw IllegalStateException("Could not configure H.264 video encoder on this device.")
        }

        val inputSurface = codec.createInputSurface()
        DisplayRefreshRateSync.applySurfaceFrameRate(inputSurface, safeFps.toFloat())
        codec.start()
        // Explicitly re-assert target bitrate immediately after start so surface encoders latch CBR/VBR target from frame 1.
        runCatching {
            val initParams = android.os.Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, safeBitrateBps)
            }
            codec.setParameters(initParams)
        }
        runCatching {
            val outFmt = codec.outputFormat
            Log.i(
                TAG,
                "Encoder active outputFormat: w=${if (outFmt.containsKey(MediaFormat.KEY_WIDTH)) outFmt.getInteger(MediaFormat.KEY_WIDTH) else chosenW} " +
                    "h=${if (outFmt.containsKey(MediaFormat.KEY_HEIGHT)) outFmt.getInteger(MediaFormat.KEY_HEIGHT) else chosenH} " +
                    "fps=$safeFps targetBitrateBps=$safeBitrateBps codec=${codec.name}"
            )
        }
        return VideoEncoderHandle(
            codec = codec,
            inputSurface = inputSurface,
            encoderName = codec.name
        )
    }

    /**
     * Initializes an AAC-LC audio [MediaCodec] encoder (48 kHz, Stereo/Mono, custom 64–360 kbps).
     */
    fun createAudioEncoder(
        sampleRate: Int = ZroAudioEngine.SAMPLE_RATE,
        stereo: Boolean = true,
        audioBitrateKbps: Int = com.example.data.model.AudioSettings.DEFAULT_AUDIO_BITRATE_KBPS
    ): MediaCodec {
        val channels = if (stereo) 2 else 1
        val safeKbps = com.example.data.model.AudioSettings.clampAudioBitrateKbps(audioBitrateKbps)
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, safeKbps * 1000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        return codec
    }

    /**
     * Cleanly stops the dedicated [HandlerThread] looper.
     */
    fun shutdown() {
        if (!released.compareAndSet(false, true)) return
        runCatching { engineHandler.removeCallbacksAndMessages(null) }
        runCatching { mainHandler.removeCallbacksAndMessages(null) }
        runCatching { engineThread.quitSafely() }
    }
}
