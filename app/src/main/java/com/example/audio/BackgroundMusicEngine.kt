package com.example.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.util.Log
import com.example.studio.SceneSlot
import com.example.studio.StudioWorkspaceState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Per-screen seamless infinite-loop background music engine for Zro live:
 * - Decodes `.mp3`, `.m4a`, `.wav`, `.aac`, `.ogg` audio files via MediaExtractor + MediaCodec.
 * - Resamples smoothly to 48 kHz Stereo 16-bit PCM for exact match with ZroAudioEngine & AAC-LC RTMP.
 * - Loops seamlessly forever (`seekTo(0)` on EOF) until Music OFF is tapped or the active scene changes.
 * - Enforces exclusive active-screen playback: ONLY the active scene's track plays; switching screens
 *   (Screen 1 / 2 / 3 / 4) immediately stops the old track and starts the new screen's track.
 * - Outputs synchronized stereo PCM to BOTH local playback (AudioTrack with ALLOW_CAPTURE_BY_NONE on API 29+
 *   so AudioPlaybackCapture never double-captures it) AND the live RTMP broadcast mixer ring buffer.
 * - Supports real-time Music Volume gain changes (`0.0f..1.0f`) without interrupting playback.
 */
object BackgroundMusicEngine {

    private const val TAG = "BackgroundMusicEngine"
    const val OUTPUT_SAMPLE_RATE = ZroAudioEngine.SAMPLE_RATE // 48_000 Hz
    const val OUTPUT_CHANNELS = 2 // Stereo interleaved L/R
    private const val RING_STEREO_FRAMES = OUTPUT_SAMPLE_RATE * 2 // 2 seconds of stereo buffer
    private const val RING_SHORTS_CAPACITY = RING_STEREO_FRAMES * OUTPUT_CHANNELS

    data class PlaybackState(
        val musicEnabled: Boolean = false,
        val activeSlot: SceneSlot? = null,
        val activeTrackUri: String? = null,
        val activeTrackName: String? = null,
        val isPlaying: Boolean = false,
        val volume: Float = 0.65f,
        val lastError: String? = null
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    @Volatile
    private var musicEnabledFlag: Boolean = false

    @Volatile
    private var currentVolume: Float = 0.65f

    private val currentTrackKeyRef = AtomicReference<String?>(null)
    private val activePlaybackJob = AtomicReference<Job?>(null)
    private val activeTrackRef = AtomicReference<AudioTrack?>(null)
    private val hasPendingPcm = AtomicBoolean(false)

    // Synchronized stereo interleaved ring buffer (48 kHz, L/R shorts) for live RTMP AAC mixing
    private val ringLock = Any()
    private val ringBuffer = ShortArray(RING_SHORTS_CAPACITY)
    private var ringReadPos = 0
    private var ringWritePos = 0
    private var ringAvailableShorts = 0

    /**
     * Pure exclusive active-screen resolver:
     * Returns `(activeSceneSlot, uri, trackName)` ONLY when `musicEnabled == true` AND the
     * currently active scene has a valid non-blank `backgroundMusicUri`. Otherwise returns `null`
     * so all other screens stay strictly stopped.
     */
    fun resolveExclusiveActiveTrack(
        workspace: StudioWorkspaceState,
        musicEnabled: Boolean
    ): Triple<SceneSlot, String, String>? {
        if (!musicEnabled) return null
        val scene = workspace.activeScene
        val uri = scene.backgroundMusicUri?.trim().orEmpty()
        if (uri.isBlank()) return null
        val name = scene.backgroundMusicName?.takeIf { it.isNotBlank() } ?: "Screen ${scene.slot.index + 1} Music"
        return Triple(scene.slot, uri, name)
    }

    /**
     * Pure PCM stereo resampling helper converting decoded PCM (`srcChannels` @ `srcSampleRate`)
     * into exact 48 kHz Stereo interleaved 16-bit PCM (`OUTPUT_SAMPLE_RATE`, `OUTPUT_CHANNELS`).
     */
    fun resampleTo48kStereo(
        srcPcm: ShortArray,
        srcShortCount: Int,
        srcSampleRate: Int,
        srcChannels: Int
    ): ShortArray {
        val safeChannels = srcChannels.coerceIn(1, 2)
        val safeRate = srcSampleRate.coerceAtLeast(8_000)
        val srcFrames = srcShortCount / safeChannels
        if (srcFrames <= 0) return ShortArray(0)

        if (safeRate == OUTPUT_SAMPLE_RATE && safeChannels == OUTPUT_CHANNELS) {
            return srcPcm.copyOf(srcFrames * 2)
        }

        val ratio = safeRate.toDouble() / OUTPUT_SAMPLE_RATE.toDouble()
        val outFrames = (srcFrames / ratio).roundToInt().coerceAtLeast(1)
        val out = ShortArray(outFrames * 2)

        for (outIdx in 0 until outFrames) {
            val srcPos = outIdx * ratio
            val idx0 = srcPos.toInt().coerceIn(0, srcFrames - 1)
            val idx1 = (idx0 + 1).coerceIn(0, srcFrames - 1)
            val frac = (srcPos - idx0).toFloat()

            if (safeChannels == 1) {
                val s0 = srcPcm[idx0].toFloat()
                val s1 = srcPcm[idx1].toFloat()
                val sample = (s0 + (s1 - s0) * frac).roundToInt().coerceIn(-32768, 32767).toShort()
                out[outIdx * 2] = sample
                out[outIdx * 2 + 1] = sample
            } else {
                val l0 = srcPcm[idx0 * 2].toFloat()
                val r0 = srcPcm[idx0 * 2 + 1].toFloat()
                val l1 = srcPcm[idx1 * 2].toFloat()
                val r1 = srcPcm[idx1 * 2 + 1].toFloat()
                val left = (l0 + (l1 - l0) * frac).roundToInt().coerceIn(-32768, 32767).toShort()
                val right = (r0 + (r1 - r0) * frac).roundToInt().coerceIn(-32768, 32767).toShort()
                out[outIdx * 2] = left
                out[outIdx * 2 + 1] = right
            }
        }
        return out
    }

    /**
     * Smoothly updates Music Volume gain (`0.0f..1.0f`) in real time for both local AudioTrack
     * monitoring and the live RTMP AAC broadcast mix without interrupting the looping track.
     */
    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        currentVolume = clamped
        runCatching {
            activeTrackRef.get()?.setVolume(clamped)
        }
        _state.value = _state.value.copy(volume = clamped)
    }

    /**
     * Synchronizes exclusive playback with the current [StudioWorkspaceState], `musicEnabled`,
     * and `musicVolume`. Calling this on scene switches, Music ON/OFF taps, or track selection
     * immediately stops any non-active screen's song and seamlessly loops only the active screen's track.
     */
    fun syncWithWorkspace(
        context: Context,
        workspace: StudioWorkspaceState,
        musicEnabled: Boolean,
        musicVolume: Float
    ) {
        musicEnabledFlag = musicEnabled
        setVolume(musicVolume)

        val resolved = resolveExclusiveActiveTrack(workspace, musicEnabled)
        if (resolved == null) {
            stopInternal(musicEnabled = musicEnabled)
            return
        }

        val (slot, uriString, trackName) = resolved
        val nextKey = "${slot.name}|$uriString"
        if (currentTrackKeyRef.get() == nextKey && activePlaybackJob.get()?.isActive == true) {
            // Already seamlessly looping this exact screen's track; keep playing uninterrupted
            _state.value = _state.value.copy(
                musicEnabled = true,
                activeSlot = slot,
                activeTrackUri = uriString,
                activeTrackName = trackName,
                isPlaying = true,
                volume = currentVolume
            )
            return
        }

        // Stop previous screen's song cleanly before starting the newly active screen's track
        stopInternal(musicEnabled = true)
        currentTrackKeyRef.set(nextKey)
        _state.value = PlaybackState(
            musicEnabled = true,
            activeSlot = slot,
            activeTrackUri = uriString,
            activeTrackName = trackName,
            isPlaying = true,
            volume = currentVolume,
            lastError = null
        )

        val appCtx = context.applicationContext
        val job = scope.launch {
            runInfiniteLoopDecodeAndPlay(appCtx, slot, uriString, trackName, nextKey)
        }
        activePlaybackJob.set(job)
    }

    fun stopAll() {
        musicEnabledFlag = false
        stopInternal(musicEnabled = false)
    }

    private fun stopInternal(musicEnabled: Boolean) {
        currentTrackKeyRef.set(null)
        activePlaybackJob.getAndSet(null)?.cancel()
        releaseActiveAudioTrack()
        clearRingBuffer()
        _state.value = PlaybackState(
            musicEnabled = musicEnabled,
            activeSlot = null,
            activeTrackUri = null,
            activeTrackName = null,
            isPlaying = false,
            volume = currentVolume,
            lastError = null
        )
    }

    /**
     * Reads [stereoFrameCount] stereo frames (`stereoFrameCount * 2` shorts, interleaved L/R)
     * into [outStereo] for ZroAudioEngine's 48 kHz live RTMP broadcast bus.
     * Returns true if active music samples were supplied, false if silent.
     */
    fun readBroadcastStereoFrame(outStereo: ShortArray, stereoFrameCount: Int): Boolean {
        if (!musicEnabledFlag || !hasPendingPcm.get()) {
            return false
        }
        val neededShorts = minOf(stereoFrameCount * OUTPUT_CHANNELS, outStereo.size)
        synchronized(ringLock) {
            if (ringAvailableShorts <= 0) {
                hasPendingPcm.set(false)
                return false
            }
            val toRead = minOf(neededShorts, ringAvailableShorts)
            var idx = 0
            while (idx < toRead) {
                outStereo[idx++] = ringBuffer[ringReadPos]
                ringReadPos++
                if (ringReadPos >= RING_SHORTS_CAPACITY) ringReadPos = 0
            }
            ringAvailableShorts -= toRead
            if (toRead < neededShorts) {
                outStereo.fill(0, toRead, neededShorts)
            }
            hasPendingPcm.set(ringAvailableShorts > 0)
            return true
        }
    }

    internal fun enqueueBroadcastStereoPcm(pcm48kStereo: ShortArray, shortCount: Int = pcm48kStereo.size) {
        if (shortCount <= 0) return
        synchronized(ringLock) {
            val count = minOf(shortCount, pcm48kStereo.size)
            for (i in 0 until count) {
                ringBuffer[ringWritePos] = pcm48kStereo[i]
                ringWritePos++
                if (ringWritePos >= RING_SHORTS_CAPACITY) ringWritePos = 0
                if (ringAvailableShorts < RING_SHORTS_CAPACITY) {
                    ringAvailableShorts++
                } else {
                    // Overwrite oldest sample if consumer is paused/offline so ring never stalls
                    ringReadPos++
                    if (ringReadPos >= RING_SHORTS_CAPACITY) ringReadPos = 0
                }
            }
            hasPendingPcm.set(ringAvailableShorts > 0)
        }
    }

    internal fun clearRingBuffer() {
        synchronized(ringLock) {
            ringReadPos = 0
            ringWritePos = 0
            ringAvailableShorts = 0
            hasPendingPcm.set(false)
        }
    }

    private fun createLocalMusicTrack(): AudioTrack? {
        return try {
            val minBuf = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(ZroAudioEngine.FRAME_SAMPLES * 4 * 2)

            val attrBuilder = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Prevent Android 10+ AudioPlaybackCapture from double-capturing local music monitoring
                // because we already mix the clean 48 kHz stereo PCM directly into ZroAudioEngine!
                attrBuilder.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(attrBuilder.build())
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OUTPUT_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                track.setVolume(currentVolume.coerceIn(0f, 1f))
                track.play()
                track
            } else {
                track.release()
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Local music AudioTrack init warning: ${e.message}")
            null
        }
    }

    private fun releaseActiveAudioTrack() {
        val old = activeTrackRef.getAndSet(null) ?: return
        runCatching { old.pause() }
        runCatching { old.flush() }
        runCatching { old.stop() }
        runCatching { old.release() }
    }

    private fun runInfiniteLoopDecodeAndPlay(
        context: Context,
        slot: SceneSlot,
        uriString: String,
        trackName: String,
        expectedKey: String
    ) {
        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        val localTrack = createLocalMusicTrack()
        activeTrackRef.set(localTrack)

        try {
            val uri = Uri.parse(uriString)
            extractor = MediaExtractor()
            extractor.setDataSource(context, uri, null)

            var audioTrackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/", ignoreCase = true)) {
                    audioTrackIndex = i
                    inputFormat = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || inputFormat == null) {
                Log.w(TAG, "No audio track found in $uriString")
                _state.value = _state.value.copy(isPlaying = false, lastError = "Unsupported audio file")
                return
            }

            extractor.selectTrack(audioTrackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return
            var decodedSampleRate = if (inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                OUTPUT_SAMPLE_RATE
            }
            var decodedChannels = if (inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                2
            }

            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var scratchPcm = ShortArray(8192)
            var inputEof = false

            // Continuous infinite loop until Music OFF or active screen changes
            while (musicEnabledFlag && currentTrackKeyRef.get() == expectedKey && !Thread.currentThread().isInterrupted) {
                if (!inputEof) {
                    val inIdx = decoder.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                // Seamless infinite loop: seek back to 0 immediately for REPEAT_MODE_ONE behavior!
                                extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                                val retrySize = extractor.readSampleData(inBuf, 0)
                                if (retrySize > 0) {
                                    decoder.queueInputBuffer(inIdx, 0, retrySize, extractor.sampleTime.coerceAtLeast(0L), 0)
                                    extractor.advance()
                                } else {
                                    decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputEof = true
                                }
                            } else {
                                val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = decoder.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            decodedSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            decodedChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = decoder.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val shortCount = bufferInfo.size / 2
                            if (scratchPcm.size < shortCount) {
                                scratchPcm = ShortArray(shortCount)
                            }
                            outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(scratchPcm, 0, shortCount)

                            val stereo48k = resampleTo48kStereo(
                                srcPcm = scratchPcm,
                                srcShortCount = shortCount,
                                srcSampleRate = decodedSampleRate,
                                srcChannels = decodedChannels
                            )
                            if (stereo48k.isNotEmpty() && musicEnabledFlag && currentTrackKeyRef.get() == expectedKey) {
                                // 1. Feed un-scaled stereo PCM into live RTMP AAC broadcast ring buffer
                                //    (ZroAudioEngine applies exact live musicVolume during RTMP mix)
                                enqueueBroadcastStereoPcm(stereo48k)

                                // 2. Write to local monitoring AudioTrack (paced naturally at 48 kHz real time)
                                val track = activeTrackRef.get()
                                if (track != null && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                                    track.setVolume(currentVolume.coerceIn(0f, 1f))
                                    track.write(stereo48k, 0, stereo48k.size, AudioTrack.WRITE_BLOCKING)
                                } else {
                                    // Real-time fallback pacing if AudioTrack unavailable (e.g., headless unit test)
                                    val frames = stereo48k.size / OUTPUT_CHANNELS
                                    val sleepMs = ((frames * 1000L) / OUTPUT_SAMPLE_RATE).coerceAtLeast(1L)
                                    Thread.sleep(sleepMs)
                                }
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            // Restart seamlessly from 0 if codec emitted EOS
                            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                            decoder.flush()
                            inputEof = false
                        }
                    }
                }
            }
        } catch (_: InterruptedException) {
            // Normal cancellation on Music OFF or scene switch
        } catch (e: Exception) {
            if (currentTrackKeyRef.get() == expectedKey && musicEnabledFlag) {
                Log.w(TAG, "Background music playback error for $trackName (${slot.shortLabel}): ${e.message}")
                _state.value = _state.value.copy(
                    isPlaying = false,
                    lastError = "Unable to play $trackName"
                )
            }
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor?.release() }
            if (currentTrackKeyRef.get() == expectedKey) {
                releaseActiveAudioTrack()
                clearRingBuffer()
            }
        }
    }
}
