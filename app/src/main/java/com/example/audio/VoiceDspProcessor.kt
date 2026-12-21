package com.example.audio

import com.example.data.model.AudioSettings
import com.example.data.model.NoiseCancellationLevel
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Low-latency, CPU-optimized on-device PCM 16-bit microphone DSP processor for mobile gaming speech.
 *
 * Strictly operates ONLY on the user's microphone channel — game audio and teammate audio are never altered here.
 * Features:
 * - Zero heap allocations inside processInPlace()
 * - Adaptive soft-Wiener noise cancellation (OFF / LOW / MEDIUM / HIGH / VOICE_ONLY / AI_DSP)
 * - Adjustable Wind Noise Reduction high-pass filter (variable cutoff 75Hz..220Hz via windReductionStrength)
 * - Close Voice Focus preset (~0.5 ft preference): tuned direct-voice emphasis + smooth attack/hold/release
 *   voice gate with hysteresis so word starts and endings stay natural without harsh clipping
 * - Adjustable Microphone Sensitivity, Voice Isolation Strength, Ambient Noise Reduction & Voice Gate threshold
 */
class VoiceDspProcessor(private val sampleRate: Int = 48_000) {

    // 1st-order high-pass filter state (80 Hz baseline broadcast rumble cut, rising up to 220 Hz for wind cut)
    private var hpfPrevInput = 0f
    private var hpfPrevOutput = 0f

    // Warm vocal body low-pass state (~260 Hz) + presence pre-emphasis state (~3.5 kHz)
    private var warmthLpState = 0f
    private var clarityPrev = 0f

    // Adaptive noise floor (RMS in 0..1 linear scale)
    private var noiseFloorRms = 0.008f
    private var gateGain = 1f
    private var gateHoldFrames = 0
    private var gateIsOpen = false
    private var smoothedLevel = 0f
    private var peakHold = 0f
    private var peakHoldFrames = 0

    data class FrameMetrics(
        val normalizedLevel: Float,
        val peakLevel: Float,
        val dbFs: Float,
        val speakingDetected: Boolean,
        val gateOpen: Boolean = speakingDetected
    )

    fun processInPlace(
        samples: ShortArray,
        count: Int,
        settings: AudioSettings,
        lightweightMode: Boolean = false
    ): FrameMetrics {
        if (count <= 0) return FrameMetrics(0f, 0f, -60f, speakingDetected = false, gateOpen = false)

        // Fast path when muted: zero buffer immediately with minimal CPU
        if (!settings.micEnabled) {
            samples.fill(0, 0, count)
            gateGain = 0f
            gateIsOpen = false
            gateHoldFrames = 0
            smoothedLevel *= 0.6f
            peakHold = max(0f, peakHold - 0.06f)
            return FrameMetrics(smoothedLevel, peakHold, -60f, speakingDetected = false, gateOpen = false)
        }

        val sensitivity = settings.micSensitivity.coerceIn(0.4f, 2.0f)

        // 1. Compute raw frame RMS (stride 2 in lightweightMode halves loop ops on 4GB devices)
        val stride = if (lightweightMode) 2 else 1
        var sumSq = 0f
        var sampledCount = 0
        var idx = 0
        while (idx < count) {
            val s = samples[idx] * INV_32768 * sensitivity
            sumSq += s * s
            sampledCount++
            idx += stride
        }
        val frameRms = sqrt(sumSq / max(1, sampledCount))

        // 2. Adaptive noise floor tracker (tracks quiet background slowly, freezes during speech)
        noiseFloorRms = if (frameRms < noiseFloorRms * 1.55f) {
            noiseFloorRms * 0.96f + frameRms * 0.04f
        } else {
            noiseFloorRms * 0.998f + frameRms * 0.002f
        }.coerceIn(0.0015f, 0.08f)

        val snrRatio = if (noiseFloorRms > 1e-5f) frameRms / noiseFloorRms else 10f
        val ambientStrength = settings.ambientNoiseReduction.coerceIn(0f, 1f)
        val isolationStrength = settings.voiceIsolationStrength.coerceIn(0f, 1f)

        // 3. Soft Wiener-like attenuation based on selected Noise Cancellation level + ambient/isolation sliders
        val ncAttenuation = when (settings.noiseCancellationLevel) {
            NoiseCancellationLevel.OFF -> 1.0f
            NoiseCancellationLevel.LOW -> computeSoftWienerGain(
                snr = snrRatio,
                floorGain = (0.55f - ambientStrength * 0.18f).coerceIn(0.25f, 0.70f),
                kneeSnr = 1.5f + isolationStrength * 0.35f
            )
            NoiseCancellationLevel.MEDIUM -> computeSoftWienerGain(
                snr = snrRatio,
                floorGain = (0.35f - ambientStrength * 0.18f).coerceIn(0.12f, 0.45f),
                kneeSnr = 1.9f + isolationStrength * 0.45f
            )
            NoiseCancellationLevel.HIGH -> computeSoftWienerGain(
                snr = snrRatio,
                floorGain = (0.18f - ambientStrength * 0.10f).coerceIn(0.05f, 0.25f),
                kneeSnr = 2.4f + isolationStrength * 0.55f
            )
            NoiseCancellationLevel.VOICE_ONLY -> computeSoftWienerGain(
                snr = snrRatio,
                floorGain = (0.07f - ambientStrength * 0.04f).coerceIn(0.02f, 0.10f),
                kneeSnr = 2.9f + isolationStrength * 0.85f
            )
            NoiseCancellationLevel.AI_DSP -> computeSoftWienerGain(
                snr = snrRatio,
                floorGain = (0.12f - ambientStrength * 0.06f).coerceIn(0.04f, 0.18f),
                kneeSnr = 2.1f + isolationStrength * 0.50f
            )
        }

        // 4. Smooth Attack / Hold / Release Adaptive Voice Gate (with Close Voice Focus tuning)
        val frameDb = linearToDb(frameRms)
        val closeFocus = settings.closeVoiceFocusEnabled
        val adaptiveFloorDb = linearToDb(noiseFloorRms)
        val baseOpenThresholdDb = if (closeFocus) {
            (settings.noiseGateThresholdDb + 5f).coerceIn(-44f, -18f)
        } else {
            settings.noiseGateThresholdDb
        }
        // Adaptive threshold rises slightly above steady room/fan floor so constant fan noise stays gated
        val openThresholdDb = max(baseOpenThresholdDb, (adaptiveFloorDb + 6f).coerceAtMost(-22f))
        val closeThresholdDb = openThresholdDb - 4.5f // Hysteresis prevents rapid chatter on syllables

        val gateActive = settings.noiseGateEnabled || closeFocus || settings.noiseCancellationLevel == NoiseCancellationLevel.VOICE_ONLY
        val gateTarget = if (!gateActive) {
            gateIsOpen = true
            1.0f
        } else {
            if (frameDb >= openThresholdDb) {
                gateIsOpen = true
                gateHoldFrames = if (closeFocus) 8 else 6
            } else if (gateIsOpen && frameDb >= closeThresholdDb) {
                gateHoldFrames = max(gateHoldFrames, 4)
            } else if (gateHoldFrames > 0) {
                gateHoldFrames--
            } else {
                gateIsOpen = false
            }
            when {
                gateIsOpen -> 1.0f
                closeFocus || settings.noiseCancellationLevel == NoiseCancellationLevel.VOICE_ONLY -> 0.02f
                settings.noiseCancellationLevel == NoiseCancellationLevel.HIGH ||
                    settings.noiseCancellationLevel == NoiseCancellationLevel.AI_DSP -> 0.03f
                else -> 0.05f
            }
        }

        val targetCombinedGain = (ncAttenuation * gateTarget).coerceIn(0f, 1.0f)
        val micDrive = settings.micVolume.coerceIn(0f, 1.5f) * sensitivity * 1.15f

        // Engage at least a 95 Hz broadcast high-pass rumble cut (scales up to 240 Hz with wind/fan reduction)
        val windStrength = if (settings.windNoiseReduction) settings.windReductionStrength.coerceIn(0f, 1f) else 0f
        val cutoffHz = (95f + windStrength * 145f).coerceIn(95f, 240f)
        val hpfAlpha = run {
            val rc = 1f / (2f * Math.PI.toFloat() * cutoffHz)
            val dt = 1f / sampleRate.coerceAtLeast(8000)
            rc / (rc + dt)
        }

        // Warm broadcast vocal clarity boost (gentle ~240 Hz warmth body + ~3.5 kHz presence; zero-alloc)
        val applyClarity = (settings.voiceClarityEnhancement || closeFocus) && !lightweightMode
        val presenceMix = if (closeFocus) 0.22f else 0.16f
        val warmthMix = if (closeFocus) 0.14f else 0.10f
        val warmthAlpha = run {
            val rc = 1f / (2f * Math.PI.toFloat() * 240f)
            val dt = 1f / sampleRate.coerceAtLeast(8000)
            dt / (rc + dt)
        }

        var outSumSq = 0f
        var localHpfIn = hpfPrevInput
        var localHpfOut = hpfPrevOutput
        var localWarmth = warmthLpState
        var localClarity = clarityPrev
        var localGate = gateGain

        // Fast attack (32 samples) so word starts are never clipped; smooth release (96 samples) to avoid pumping
        val rampSamples = min(
            if (targetCombinedGain > localGate) 32 else 96,
            count
        )
        val gainStep = (targetCombinedGain - localGate) / max(1, rampSamples)

        for (i in 0 until count) {
            var x = samples[i] * INV_32768

            // 1. 80 Hz+ High-Pass Rumble Cut (removes handling thumps, AC hum, fan low-end)
            val y = hpfAlpha * (localHpfOut + x - localHpfIn)
            localHpfIn = x
            localHpfOut = y
            x = y

            // 2. Warm Broadcast Vocal Clarity Boost (body warmth + crisp consonant presence)
            if (applyClarity) {
                localWarmth += warmthAlpha * (x - localWarmth)
                val high = x - 0.72f * localClarity
                localClarity = x
                x += warmthMix * localWarmth + presenceMix * high
            }

            // 3. Adaptive Gate & Noise Suppression Ramp
            if (i < rampSamples) {
                localGate += gainStep
            }

            // 4. Gain Stage + Soft Limiter
            val driven = x * localGate * micDrive
            val limited = fastSoftClip(driven)
            samples[i] = (limited * 32767f).toInt().toShort()

            if (!lightweightMode || (i and 1) == 0) {
                outSumSq += limited * limited
            }
        }

        hpfPrevInput = localHpfIn
        hpfPrevOutput = localHpfOut
        warmthLpState = localWarmth
        clarityPrev = localClarity
        gateGain = targetCombinedGain

        val rmsDenom = if (lightweightMode) max(1, (count + 1) / 2) else count
        val outRms = sqrt(outSumSq / rmsDenom)
        val outDb = linearToDb(outRms)
        val normLevel = ((outDb + 60f) / 60f).coerceIn(0f, 1f)

        smoothedLevel = smoothedLevel * 0.65f + normLevel * 0.35f
        if (normLevel >= peakHold) {
            peakHold = normLevel
            peakHoldFrames = 14
        } else if (peakHoldFrames > 0) {
            peakHoldFrames--
        } else {
            peakHold = max(0f, peakHold - 0.04f)
        }

        val speaking = gateIsOpen && outDb > (openThresholdDb - 2f).coerceAtLeast(-48f)
        return FrameMetrics(
            normalizedLevel = smoothedLevel,
            peakLevel = peakHold,
            dbFs = outDb,
            speakingDetected = speaking,
            gateOpen = gateIsOpen
        )
    }

    private fun computeSoftWienerGain(snr: Float, floorGain: Float, kneeSnr: Float): Float {
        if (snr >= kneeSnr) return 1.0f
        if (snr <= 1.05f) return floorGain
        val t = ((snr - 1.05f) / (kneeSnr - 1.05f)).coerceIn(0f, 1f)
        val smooth = t * t * (3f - 2f * t)
        return floorGain + (1f - floorGain) * smooth
    }

    companion object {
        private const val INV_32768 = 1f / 32768f

        fun linearToDb(rms: Float): Float {
            if (rms <= 1e-4f) return -60f
            return (20f * log10(rms.toDouble()).toFloat()).coerceIn(-60f, 0f)
        }

        /**
         * Fast rational soft-clipper: linear up to +/-0.85, smoothly saturates toward +/-1.0
         * with zero transcendental tanh() overhead on mobile CPUs.
         */
        fun fastSoftClip(x: Float): Float {
            val ax = abs(x)
            if (ax <= 0.85f) return x
            val excess = ax - 0.85f
            val compressed = 0.85f + 0.15f * (excess / (excess + 0.15f))
            return if (x >= 0f) compressed.coerceAtMost(1f) else (-compressed).coerceAtLeast(-1f)
        }

        fun softClipMix(sum: Float): Short {
            return (fastSoftClip(sum) * 32767f).toInt().toShort()
        }

        fun computeRmsNormalized(samples: ShortArray, count: Int, stride: Int = 1): Pair<Float, Float> {
            if (count <= 0) return 0f to -60f
            var sumSq = 0f
            var n = 0
            var i = 0
            while (i < count) {
                val v = samples[i] * INV_32768
                sumSq += v * v
                n++
                i += stride
            }
            val rms = sqrt(sumSq / max(1, n))
            val db = linearToDb(rms)
            val norm = min(1f, max(0f, (db + 60f) / 60f))
            return norm to db
        }
    }
}
