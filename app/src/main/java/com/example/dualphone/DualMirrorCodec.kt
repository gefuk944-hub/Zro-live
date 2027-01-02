package com.example.dualphone

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Log
import android.view.Surface
import com.example.streaming.ZroStreamingEngine
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Ultra-low-latency hardware H.264 + AAC codec & framing helpers for Dual-Phone offline mirroring:
 * - Video: 1920x1080 @ 60fps default (1:1 native pixel mapping, NO downscaling),
 *   AVCProfileHigh (fallback Main/Baseline), BITRATE_MODE_CBR, KEY_I_FRAME_INTERVAL = 1,
 *   KEY_LATENCY = 0, KEY_MAX_B_FRAMES = 0, KEY_PRIORITY = 0.
 * - Bitrate defaults: 16 Mbps over USB Cable (12–20 Mbps), 12 Mbps over Wi-Fi Direct / QR (8–15 Mbps).
 * - Decoder renders directly onto Phone 2's Surface / GL OES texture (zero CPU Bitmap copies)
 *   with drop-oldest frame recovery if brief jitter creates any queue backlog.
 * - Audio: 48 kHz stereo AAC with monotonic System.nanoTime() timestamps and low-latency AudioTrack.
 */
object DualMirrorCodecConfig {
    const val DEFAULT_USB_BITRATE_KBPS = 16_000
    const val MIN_USB_BITRATE_KBPS = 12_000
    const val MAX_USB_BITRATE_KBPS = 20_000

    const val DEFAULT_WIFI_DIRECT_BITRATE_KBPS = 12_000
    const val MIN_WIFI_DIRECT_BITRATE_KBPS = 8_000
    const val MAX_WIFI_DIRECT_BITRATE_KBPS = 15_000

    const val MIRROR_AUDIO_SAMPLE_RATE = 48_000
    const val MIRROR_AUDIO_CHANNELS = 2
    const val MIRROR_AUDIO_BITRATE_KBPS = 192
    const val MIRROR_KEYFRAME_INTERVAL_SEC = 1
    const val MAX_VIDEO_PACKET_BYTES = 4 * 1024 * 1024
    const val MAX_AUDIO_PACKET_BYTES = 128 * 1024
    const val SOCKET_BUFFER_BYTES = 512 * 1024

    fun recommendedMirrorBitrateKbps(isUsbCable: Boolean, requestedKbps: Int = 0): Int {
        return if (isUsbCable) {
            if (requestedKbps > 0) requestedKbps.coerceIn(MIN_USB_BITRATE_KBPS, MAX_USB_BITRATE_KBPS)
            else DEFAULT_USB_BITRATE_KBPS
        } else {
            if (requestedKbps > 0) requestedKbps.coerceIn(MIN_WIFI_DIRECT_BITRATE_KBPS, MAX_WIFI_DIRECT_BITRATE_KBPS)
            else DEFAULT_WIFI_DIRECT_BITRATE_KBPS
        }
    }

    /**
     * Configures a low-latency CBR H.264 encoder MediaFormat preserving exact native width/height (1:1).
     */
    fun buildLowLatencyEncoderFormat(
        width: Int,
        height: Int,
        fps: Int,
        bitrateKbps: Int,
        profile: Int = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
        bitrateMode: Int = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
    ): MediaFormat {
        val (safeW, safeH) = ZroStreamingEngine.resolveSharpNativeDimensions(width, height)
        val safeFps = ZroStreamingEngine.clampTargetFpsForResolution(safeW, safeH, fps)
        val bps = bitrateKbps.coerceIn(MIN_WIFI_DIRECT_BITRATE_KBPS, MAX_USB_BITRATE_KBPS) * 1000
        return MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, safeW, safeH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bps)
            setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
            setInteger(MediaFormat.KEY_FRAME_RATE, safeFps)
            setInteger(MediaFormat.KEY_CAPTURE_RATE, safeFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, MIRROR_KEYFRAME_INTERVAL_SEC)
            setInteger(MediaFormat.KEY_PROFILE, profile)
            if (profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh) {
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime priority
                setInteger(MediaFormat.KEY_OPERATING_RATE, safeFps)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) // Zero reordering latency
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LATENCY, 0)
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }
    }

    /**
     * Configures a low-latency H.264 decoder MediaFormat targeting zero-copy Surface rendering.
     */
    fun buildLowLatencyDecoderFormat(
        width: Int,
        height: Int,
        sps: ByteArray,
        pps: ByteArray,
        includeOperatingRate: Boolean = true
    ): MediaFormat {
        val (safeW, safeH) = ZroStreamingEngine.resolveSharpNativeDimensions(width, height)
        return MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, safeW, safeH).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(sps))
            setByteBuffer("csd-1", ByteBuffer.wrap(pps))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (includeOperatingRate) {
                    setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                setInteger(MediaFormat.KEY_LATENCY, 0)
            }
        }
    }

    /**
     * Computes a [android.graphics.Matrix] mapping decoded mirrored video ([videoW]x[videoH] with
     * [rotationDeg]) onto a [viewW]x[viewH] `TextureView` using either aspect-fit (`FIT_CENTER`,
     * [fillCrop] = false) or fill/crop (`CENTER_CROP`, [fillCrop] = true) with zero stretching.
     */
    fun computeTextureViewTransformMatrix(
        viewW: Int,
        viewH: Int,
        videoW: Int,
        videoH: Int,
        rotationDeg: Int = 0,
        fillCrop: Boolean = false
    ): android.graphics.Matrix {
        val matrix = android.graphics.Matrix()
        if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) return matrix
        val normRot = ((rotationDeg % 360) + 360) % 360
        val rotated = normRot == 90 || normRot == 270
        val effVideoW = if (rotated) videoH.toFloat() else videoW.toFloat()
        val effVideoH = if (rotated) videoW.toFloat() else videoH.toFloat()
        val viewAspect = viewW.toFloat() / viewH.toFloat()
        val videoAspect = effVideoW / effVideoH
        val scaleX: Float
        val scaleY: Float
        if (fillCrop) {
            if (videoAspect > viewAspect) {
                scaleX = videoAspect / viewAspect
                scaleY = 1f
            } else {
                scaleX = 1f
                scaleY = viewAspect / videoAspect
            }
        } else {
            if (videoAspect > viewAspect) {
                scaleX = 1f
                scaleY = viewAspect / videoAspect
            } else {
                scaleX = videoAspect / viewAspect
                scaleY = 1f
            }
        }
        val cx = viewW * 0.5f
        val cy = viewH * 0.5f
        if (normRot != 0) {
            matrix.postRotate(normRot.toFloat(), cx, cy)
        }
        matrix.postScale(scaleX, scaleY, cx, cy)
        return matrix
    }

    /** Extracts displayable (width, height, rotation) respecting MediaFormat crop rect and KEY_ROTATION. */
    fun extractEffectiveVideoGeometry(fmt: MediaFormat): Triple<Int, Int, Int> {
        val rawW = runCatching { fmt.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
        val rawH = runCatching { fmt.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
        val cropW = if (fmt.containsKey("crop-left") && fmt.containsKey("crop-right")) {
            runCatching { fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1 }.getOrDefault(rawW)
        } else rawW
        val cropH = if (fmt.containsKey("crop-top") && fmt.containsKey("crop-bottom")) {
            runCatching { fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1 }.getOrDefault(rawH)
        } else rawH
        val rot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && fmt.containsKey(MediaFormat.KEY_ROTATION)) {
            runCatching { fmt.getInteger(MediaFormat.KEY_ROTATION) }.getOrDefault(0)
        } else 0
        val effW = if (cropW in 1..rawW) cropW else rawW
        val effH = if (cropH in 1..rawH) cropH else rawH
        return Triple(effW.coerceAtLeast(0), effH.coerceAtLeast(0), rot)
    }

    fun selectHardwareAvcEncoderName(): String? {
        return runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            list.codecInfos.firstOrNull { info ->
                info.isEncoder &&
                    info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) } &&
                    !info.name.lowercase().startsWith("omx.google.") &&
                    !info.name.lowercase().startsWith("c2.android.")
            }?.name
        }.getOrNull()
    }

    fun writeVideoConfig(out: DataOutputStream, width: Int, height: Int, fps: Int, sps: ByteArray, pps: ByteArray) {
        synchronized(out) {
            out.writeByte(DualPhoneProtocol.PKT_VIDEO_CONFIG.toInt())
            out.writeInt(width)
            out.writeInt(height)
            out.writeInt(fps)
            out.writeInt(sps.size)
            out.write(sps)
            out.writeInt(pps.size)
            out.write(pps)
            out.flush()
        }
    }

    fun writeVideoFrame(out: DataOutputStream, ptsUs: Long, isKeyFrame: Boolean, data: ByteArray, length: Int) {
        synchronized(out) {
            out.writeByte(DualPhoneProtocol.PKT_VIDEO_FRAME.toInt())
            out.writeLong(ptsUs)
            out.writeByte(if (isKeyFrame) 1 else 0)
            out.writeInt(length)
            out.write(data, 0, length)
            out.flush()
        }
    }

    fun writeAudioConfig(out: DataOutputStream, sampleRate: Int, channels: Int, asc: ByteArray) {
        synchronized(out) {
            out.writeByte(DualPhoneProtocol.PKT_AUDIO_CONFIG.toInt())
            out.writeInt(sampleRate)
            out.writeInt(channels)
            out.writeInt(asc.size)
            out.write(asc)
            out.flush()
        }
    }

    fun writeAudioFrame(out: DataOutputStream, ptsUs: Long, data: ByteArray, length: Int) {
        synchronized(out) {
            out.writeByte(DualPhoneProtocol.PKT_AUDIO_FRAME.toInt())
            out.writeLong(ptsUs)
            out.writeInt(length)
            out.write(data, 0, length)
            out.flush()
        }
    }

    fun isAnnexBKeyFrame(flags: Int): Boolean =
        (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

    /**
     * Extracts SPS (NAL type 7) and PPS (NAL type 8) from an Annex-B buffer or concatenated csd-0/csd-1.
     */
    fun createAvcEncoderWithFallback(
        width: Int,
        height: Int,
        fps: Int,
        bitrateKbps: Int
    ): Pair<MediaCodec, String> {
        val profiles = listOf(
            MediaCodecInfo.CodecProfileLevel.AVCProfileHigh to "High",
            MediaCodecInfo.CodecProfileLevel.AVCProfileMain to "Main",
            MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline to "Baseline"
        )
        val bitrateModes = listOf(
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR to "CBR",
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR to "VBR"
        )
        val preferredName = selectHardwareAvcEncoderName()
        var lastError: Throwable? = null
        for ((profile, label) in profiles) {
            for ((brMode, brLabel) in bitrateModes) {
                val fmt = buildLowLatencyEncoderFormat(width, height, fps, bitrateKbps, profile, brMode)
                val codec = runCatching {
                    val c = if (preferredName != null) {
                        MediaCodec.createByCodecName(preferredName)
                    } else {
                        MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    }
                    c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    c
                }.onFailure { err ->
                    lastError = err
                }.getOrNull()
                if (codec != null) {
                    return codec to "${preferredName ?: "H.264"} ($label $brLabel)"
                }
            }
        }
        // Final generic fallback without explicit profile constraint
        val fallbackFormat = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            ((width + 1) / 2) * 2,
            ((height + 1) / 2) * 2
        ).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps.coerceIn(8_000, 20_000) * 1000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps.coerceIn(15, 60))
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, MIRROR_KEYFRAME_INTERVAL_SEC)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(fallbackFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        return codec to "H.264 Fallback (${lastError?.javaClass?.simpleName ?: "default"})"
    }

    fun requestKeyFrame(codec: MediaCodec?) {
        codec ?: return
        runCatching {
            val b = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            codec.setParameters(b)
        }
    }
}

/**
 * Pure drop-oldest queue guard for ultra-low-latency mirroring.
 * Drops stale non-keyframe packets whenever the backlog exceeds [maxQueuedFrames] so playback never drifts behind.
 */
class DropOldestFrameQueue<T>(
    private val maxQueuedFrames: Int = 3
) {
    private val queue = LinkedBlockingQueue<Pair<Boolean, T>>(maxQueuedFrames.coerceAtLeast(1) * 4)
    val droppedCount = AtomicInteger(0)

    fun offer(isKeyFrame: Boolean, item: T): Boolean {
        if (queue.size >= maxQueuedFrames) {
            if (isKeyFrame) {
                // On a fresh keyframe, clear everything stale immediately so latency snaps back to 0ms!
                while (queue.poll() != null) {
                    droppedCount.incrementAndGet()
                }
            } else {
                // Drop oldest queued frame to prevent latency buildup
                val polled = queue.poll()
                if (polled != null) droppedCount.incrementAndGet()
            }
        }
        return queue.offer(isKeyFrame to item)
    }

    fun poll(timeoutMs: Long): Pair<Boolean, T>? = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)

    fun clear() {
        queue.clear()
    }

    val size: Int get() = queue.size
}

/**
 * Hardware H.264 Surface Decoder (ZERO CPU Bitmap copies) for Phone 2 Studio Preview & GL Compositor.
 */
class DualMirrorH264Decoder(
    private val onDecodedSizeChanged: (width: Int, height: Int, rotationDeg: Int) -> Unit = { _, _, _ -> },
    private val onRequestKeyframe: () -> Unit = {}
) {
    companion object {
        private const val TAG = "DualMirrorH264Dec"
    }

    private val running = AtomicBoolean(false)
    private val frameQueue = DropOldestFrameQueue<EncodedVideoPacket>(maxQueuedFrames = 2)
    private var workerThread: Thread? = null

    @Volatile private var targetSurface: Surface? = null
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var configuredWidth = 0
    @Volatile private var configuredHeight = 0
    @Volatile private var lastSps: ByteArray? = null
    @Volatile private var lastPps: ByteArray? = null
    @Volatile private var waitingForKeyFrame = true
    private var surfaceDirty = AtomicBoolean(false)

    data class EncodedVideoPacket(val ptsUs: Long, val isKeyFrame: Boolean, val data: ByteArray)

    fun setOutputSurface(surface: Surface?) {
        val valid = surface?.takeIf { it.isValid }
        if (targetSurface === valid) return
        targetSurface = valid
        if (valid == null) {
            // Keep warm decoder alive briefly if surface detaches during layout/tab churn
            return
        }
        val activeCodec = codec
        if (activeCodec != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val swappedInPlace = runCatching {
                activeCodec.setOutputSurface(valid)
                true
            }.getOrDefault(false)
            if (swappedInPlace) {
                Log.i(TAG, "HW H.264 decoder surface swapped in-place (zero flash)")
                return
            }
        }
        surfaceDirty.set(true)
        waitingForKeyFrame = true
        if (lastSps != null && lastPps != null) {
            onRequestKeyframe()
        }
    }

    fun configure(width: Int, height: Int, sps: ByteArray, pps: ByteArray) {
        configuredWidth = width
        configuredHeight = height
        lastSps = sps.copyOf()
        lastPps = pps.copyOf()
        surfaceDirty.set(true)
        waitingForKeyFrame = true
        frameQueue.clear()
        startWorkerIfNeeded()
        onDecodedSizeChanged(width, height, 0)
    }

    fun enqueueFrame(ptsUs: Long, isKeyFrame: Boolean, data: ByteArray) {
        if (!running.get()) startWorkerIfNeeded()
        if (waitingForKeyFrame && !isKeyFrame) {
            return
        }
        if (isKeyFrame) waitingForKeyFrame = false
        frameQueue.offer(isKeyFrame, EncodedVideoPacket(ptsUs, isKeyFrame, data))
    }

    val droppedFrames: Int get() = frameQueue.droppedCount.get()

    private fun startWorkerIfNeeded() {
        if (running.getAndSet(true)) return
        workerThread = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            val info = MediaCodec.BufferInfo()
            while (running.get()) {
                if (surfaceDirty.compareAndSet(true, false)) {
                    rebuildDecoder()
                }
                val dec = codec
                if (dec == null) {
                    runCatching { Thread.sleep(6L) }
                    continue
                }
                val pkt = runCatching { frameQueue.poll(4L) }.getOrNull()
                if (pkt != null) {
                    val (_, frame) = pkt
                    try {
                        val inIdx = dec.dequeueInputBuffer(6_000L)
                        if (inIdx >= 0) {
                            val inBuf = dec.getInputBuffer(inIdx)
                            if (inBuf != null && inBuf.capacity() >= frame.data.size) {
                                inBuf.clear()
                                inBuf.put(frame.data)
                                val flags = if (frame.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                dec.queueInputBuffer(inIdx, 0, frame.data.size, frame.ptsUs, flags)
                            } else {
                                dec.queueInputBuffer(inIdx, 0, 0, frame.ptsUs, 0)
                                frameQueue.droppedCount.incrementAndGet()
                            }
                        } else {
                            // Input buffers full -> drop & request fresh IDR if stalled
                            frameQueue.droppedCount.incrementAndGet()
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Decoder input warning: ${e.message}")
                        surfaceDirty.set(true)
                        waitingForKeyFrame = true
                        onRequestKeyframe()
                    }
                }
                try {
                    val hasValidSurface = targetSurface?.isValid == true
                    var outIdx = dec.dequeueOutputBuffer(info, 0L)
                    while (outIdx >= 0) {
                        // Render immediately to Surface with zero presentation delay!
                        dec.releaseOutputBuffer(outIdx, hasValidSurface)
                        outIdx = dec.dequeueOutputBuffer(info, 0L)
                    }
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val (w, h, rot) = DualMirrorCodecConfig.extractEffectiveVideoGeometry(dec.outputFormat)
                        if (w > 0 && h > 0) onDecodedSizeChanged(w, h, rot)
                    }
                } catch (_: Exception) {
                    surfaceDirty.set(true)
                }
            }
            releaseDecoderOnly()
        }, "ZroMirrorH264Decoder").apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
    }

    private fun rebuildDecoder() {
        releaseDecoderOnly()
        val sps = lastSps ?: return
        val pps = lastPps ?: return
        val surf = targetSurface?.takeIf { it.isValid } ?: return
        if (configuredWidth <= 0 || configuredHeight <= 0) return
        val startedCodec = listOf(true, false).firstNotNullOfOrNull { withOpRate ->
            runCatching {
                val fmt = DualMirrorCodecConfig.buildLowLatencyDecoderFormat(
                    configuredWidth, configuredHeight, sps, pps, includeOperatingRate = withOpRate
                )
                val dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                dec.configure(fmt, surf, null, 0)
                dec.start()
                dec
            }.onFailure { err ->
                Log.w(TAG, "H.264 decoder start attempt (opRate=$withOpRate) failed: ${err.message}")
            }.getOrNull()
        }
        if (startedCodec != null) {
            codec = startedCodec
            waitingForKeyFrame = true
            Log.i(TAG, "HW H.264 mirror decoder active: ${configuredWidth}x${configuredHeight} -> zero-copy Surface")
        }
    }

    private fun releaseDecoderOnly() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
    }

    fun release() {
        running.set(false)
        frameQueue.clear()
        runCatching { workerThread?.interrupt() }
        workerThread = null
        releaseDecoderOnly()
        targetSurface = null
        lastSps = null
        lastPps = null
    }
}

/**
 * Low-latency 48 kHz Stereo PCM_16BIT AAC Audio Decoder playing mirrored Game Audio + Mic on Phone 2.
 * Features:
 * - Dedicated `THREAD_PRIORITY_URGENT_AUDIO` decoder + output thread
 * - 4x `AudioTrack.getMinBufferSize` buffer + ~60 ms PCM jitter ring cushion before playback starts
 * - Zero per-packet heap allocation (reuses PCM byte/short arrays)
 * - Soft limiter (`VoiceDspProcessor.fastSoftClip`) to prevent clipping/crackling distortion
 * - `AudioTrack.WRITE_BLOCKING` so decoded PCM frames are never silently dropped
 */
class DualMirrorAacDecoder {
    companion object {
        private const val TAG = "DualMirrorAacDec"
        private const val TARGET_SAMPLE_RATE = DualMirrorCodecConfig.MIRROR_AUDIO_SAMPLE_RATE
        private const val PREBUFFER_FRAMES_MS = 64L
        private const val MAX_JITTER_MS = 180L
        private const val BYTES_PER_SAMPLE = 2
    }

    private val running = AtomicBoolean(false)
    private val audioQueue = LinkedBlockingQueue<Pair<Long, ByteArray>>(64)
    private var workerThread: Thread? = null
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var pendingConfig: Triple<Int, Int, ByteArray>? = null
    private val configDirty = AtomicBoolean(false)
    @Volatile private var activeSampleRate = TARGET_SAMPLE_RATE
    @Volatile private var activeChannels = DualMirrorCodecConfig.MIRROR_AUDIO_CHANNELS

    fun configure(sampleRate: Int, channels: Int, asc: ByteArray) {
        val sr = if (sampleRate in 8_000..96_000) sampleRate else TARGET_SAMPLE_RATE
        val ch = channels.coerceIn(1, 2)
        pendingConfig = Triple(sr, ch, asc.copyOf())
        configDirty.set(true)
        audioQueue.clear()
        startWorkerIfNeeded()
    }

    fun enqueueAudio(ptsUs: Long, data: ByteArray) {
        if (!running.get()) startWorkerIfNeeded()
        // Keep queue bounded (~1s max) without dropping normal jitter bursts
        while (audioQueue.size >= 48) {
            audioQueue.poll()
        }
        audioQueue.offer(ptsUs to data)
    }

    private fun startWorkerIfNeeded() {
        if (running.getAndSet(true)) return
        workerThread = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val info = MediaCodec.BufferInfo()
            // Pre-allocated reusable PCM & jitter ring buffers (zero per-packet heap churn)
            var reusablePcm = ByteArray(16_384)
            var jitterRing = ByteArray(TARGET_SAMPLE_RATE * 2 * BYTES_PER_SAMPLE / 4) // ~250ms stereo @ 48kHz
            var ringRead = 0
            var ringWrite = 0
            var ringBytes = 0
            var prebuffering = true
            var writeChunk = ByteArray(4096)

            fun resetJitterRing(sr: Int, ch: Int) {
                val cap = (sr * ch * BYTES_PER_SAMPLE / 4).coerceAtLeast(16_384)
                if (jitterRing.size < cap) jitterRing = ByteArray(cap)
                ringRead = 0
                ringWrite = 0
                ringBytes = 0
                prebuffering = true
            }

            fun pushPcmWithSoftLimiter(src: ByteArray, length: Int, maxRingBytes: Int) {
                val cap = jitterRing.size
                // Apply in-place soft limiter on PCM_16BIT little-endian samples
                val evenLen = length and 1.inv()
                var i = 0
                while (i < evenLen) {
                    val lo = src[i].toInt() and 0xFF
                    val hi = src[i + 1].toInt()
                    val raw = ((hi shl 8) or lo).toShort().toFloat() / 32768f
                    val limited = com.example.audio.VoiceDspProcessor.fastSoftClip(raw)
                    val outS = (limited * 32767f).toInt().coerceIn(-32768, 32767)
                    if (ringBytes == cap) {
                        ringRead = (ringRead + 2) % cap
                        ringBytes -= 2
                    }
                    jitterRing[ringWrite] = (outS and 0xFF).toByte()
                    jitterRing[(ringWrite + 1) % cap] = ((outS ushr 8) and 0xFF).toByte()
                    ringWrite = (ringWrite + 2) % cap
                    ringBytes += 2
                    i += 2
                }
                // Trim stale excess so audio stays tightly synced (~<=180ms)
                val safeMax = maxRingBytes.coerceIn(4096, cap) and 1.inv()
                if (ringBytes > safeMax) {
                    val drop = (ringBytes - safeMax) and 1.inv()
                    ringRead = (ringRead + drop) % cap
                    ringBytes -= drop
                }
            }

            fun drainJitterToTrack(track: AudioTrack, targetBytesPerMs: Int) {
                val prebufferThreshold = (PREBUFFER_FRAMES_MS * targetBytesPerMs).toInt() and 1.inv()
                if (prebuffering) {
                    if (ringBytes < prebufferThreshold) return
                    prebuffering = false
                }
                if (ringBytes <= 0) {
                    prebuffering = true
                    return
                }
                val chunkBytes = ((20 * targetBytesPerMs).coerceAtLeast(1024)) and 1.inv()
                if (writeChunk.size < chunkBytes) writeChunk = ByteArray(chunkBytes)
                val cap = jitterRing.size
                while (ringBytes >= 1024) {
                    val toWrite = minOf(ringBytes, writeChunk.size) and 1.inv()
                    val firstPart = minOf(toWrite, cap - ringRead)
                    System.arraycopy(jitterRing, ringRead, writeChunk, 0, firstPart)
                    val secondPart = toWrite - firstPart
                    if (secondPart > 0) {
                        System.arraycopy(jitterRing, 0, writeChunk, firstPart, secondPart)
                    }
                    val written = runCatching {
                        track.write(writeChunk, 0, toWrite, AudioTrack.WRITE_BLOCKING)
                    }.getOrDefault(-1)
                    if (written <= 0) break
                    val consumed = written and 1.inv()
                    ringRead = (ringRead + consumed) % cap
                    ringBytes -= consumed
                    if (ringBytes < chunkBytes) break
                }
            }

            while (running.get()) {
                if (configDirty.compareAndSet(true, false)) {
                    rebuildAudioPipeline()
                    resetJitterRing(activeSampleRate, activeChannels)
                }
                val dec = codec
                val track = audioTrack
                if (dec == null || track == null) {
                    runCatching { Thread.sleep(8L) }
                    continue
                }
                val item = runCatching { audioQueue.poll(6L, TimeUnit.MILLISECONDS) }.getOrNull()
                if (item != null) {
                    val (ptsUs, bytes) = item
                    runCatching {
                        val inIdx = dec.dequeueInputBuffer(4_000L)
                        if (inIdx >= 0) {
                            val inBuf = dec.getInputBuffer(inIdx)
                            if (inBuf != null && inBuf.capacity() >= bytes.size) {
                                inBuf.clear()
                                inBuf.put(bytes)
                                dec.queueInputBuffer(inIdx, 0, bytes.size, ptsUs, 0)
                            } else {
                                dec.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                            }
                        }
                    }
                }
                val bytesPerMs = ((activeSampleRate * activeChannels * BYTES_PER_SAMPLE) / 1000).coerceAtLeast(96)
                val maxJitterBytes = (MAX_JITTER_MS * bytesPerMs).toInt()
                runCatching {
                    var outIdx = dec.dequeueOutputBuffer(info, 0L)
                    while (outIdx >= 0) {
                        val outBuf = dec.getOutputBuffer(outIdx)
                        val sz = info.size
                        if (outBuf != null && sz > 0) {
                            if (reusablePcm.size < sz) reusablePcm = ByteArray(maxOf(sz, reusablePcm.size * 2))
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + sz)
                            outBuf.get(reusablePcm, 0, sz)
                            pushPcmWithSoftLimiter(reusablePcm, sz, maxJitterBytes)
                        }
                        dec.releaseOutputBuffer(outIdx, false)
                        outIdx = dec.dequeueOutputBuffer(info, 0L)
                    }
                }
                drainJitterToTrack(track, bytesPerMs)
            }
            releaseResources()
        }, "ZroMirrorAacDecoder").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun rebuildAudioPipeline() {
        releaseResources()
        val (sr, ch, asc) = pendingConfig ?: return
        activeSampleRate = sr
        activeChannels = ch
        runCatching {
            val channelMask = if (ch >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val minBuf = AudioTrack.getMinBufferSize(sr, channelMask, AudioFormat.ENCODING_PCM_16BIT)
                .coerceAtLeast(4096)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sr)
                        .setChannelMask(channelMask)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 4)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    }
                }
                .build()
            track.play()
            audioTrack = track

            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sr, ch).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(asc))
            }
            val dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            dec.configure(fmt, null, null, 0)
            dec.start()
            codec = dec
        }.onFailure { err ->
            Log.w(TAG, "Failed to start AAC mirror decoder: ${err.message}")
        }
    }

    private fun releaseResources() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { audioTrack?.stop() }
        runCatching { audioTrack?.release() }
        audioTrack = null
    }

    fun release() {
        running.set(false)
        audioQueue.clear()
        runCatching { workerThread?.interrupt() }
        workerThread = null
        releaseResources()
    }
}
