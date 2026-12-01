package com.babatts.overlay.capture

import kotlin.math.exp
import kotlin.math.sqrt

enum class TtsCaptureIssue {
    /** TTS audio landed in the game feed while the dedicated TTS feed stayed silent (UID mismatch). */
    TTS_IN_GAME_FEED,

    /** TTS audio is not reaching playback capture at all (e.g. engine disallows capture or reader died). */
    TTS_NOT_CAPTURED,

    /**
     * Plain mode only: the single feed carries game audio, but TTS never measurably raised it.
     * One loudness feed can't tell quiet-but-present TTS from blocked TTS over a game, so the
     * user is told it can't be confirmed rather than that it is missing.
     */
    TTS_UNVERIFIED
}

/**
 * Pure per-chunk runtime monitor for [DuckingAudioSource] playback capture in both dual-stream
 * (`plainMode = false`) and single unfiltered stream (`plainMode = true`) modes.
 *
 * Maintains an exponential moving average [gameBaseline] of `gameRms` across chunks where
 * `!isTtsSpeaking` (time constant ~[baselineTauMs]). A `rise` in the game/main feed is defined as
 * `gameRms >= silenceRmsThreshold && gameRms >= gameBaseline * riseMultiplier + silenceRmsThreshold`.
 *
 * While TTS is speaking:
 * - Dual mode and `ttsRms >= silenceRmsThreshold`: TTS confirmed in its own feed; reset both accumulators.
 * - Plain mode and `rise`: TTS confirmed in the main feed; reset the not-captured accumulator.
 * - Dual mode, `ttsRms < silenceRmsThreshold`, and `rise`: accumulate [inGameMs]; at >=
 *   [inGameThresholdMs] report [TtsCaptureIssue.TTS_IN_GAME_FEED] once and disable ducking.
 * - Otherwise (TTS feed silent and no rise): accumulate [notCapturedMs]; at >=
 *   [notCapturedThresholdMs] report [TtsCaptureIssue.TTS_NOT_CAPTURED] once and disable ducking.
 */
class TtsCaptureMonitor(
    val silenceRmsThreshold: Double = DEFAULT_SILENCE_RMS_THRESHOLD,
    val inGameThresholdMs: Double = DEFAULT_IN_GAME_THRESHOLD_MS,
    val notCapturedThresholdMs: Double = DEFAULT_NOT_CAPTURED_THRESHOLD_MS,
    initialDuckingDisabled: Boolean = false,
    plainMode: Boolean = false,
    val baselineTauMs: Double = DEFAULT_BASELINE_TAU_MS,
    val riseMultiplier: Double = DEFAULT_RISE_MULTIPLIER,
    val plainEnergyRise: Double = DEFAULT_PLAIN_ENERGY_RISE,
    val plainSpeakingTauMs: Double = DEFAULT_PLAIN_SPEAKING_TAU_MS
) {
    companion object {
        const val DEFAULT_SILENCE_RMS_THRESHOLD = 50.0
        const val DEFAULT_IN_GAME_THRESHOLD_MS = 1_500.0
        const val DEFAULT_NOT_CAPTURED_THRESHOLD_MS = 3_000.0
        const val DEFAULT_BASELINE_TAU_MS = 2_000.0
        const val DEFAULT_RISE_MULTIPLIER = 1.8

        /**
         * Plain mode hears game + TTS in one feed. Uncorrelated sounds add by energy (RMS^2), so
         * TTS as loud as the game doubles the energy. A rise is judged on energy smoothed over
         * [DEFAULT_PLAIN_SPEAKING_TAU_MS], not on single chunks: normal game swings must not keep
         * clearing the not-captured count, or a blocked TTS would never be reported.
         */
        const val DEFAULT_PLAIN_ENERGY_RISE = 1.3
        const val DEFAULT_PLAIN_SPEAKING_TAU_MS = 400.0

        /** Computes 16-bit signed little-endian PCM RMS over [byteCount] bytes. */
        fun calculatePcm16Rms(buf: ByteArray, byteCount: Int): Double {
            val usableBytes = minOf(byteCount, buf.size) and 1.inv()
            if (usableBytes <= 0) return 0.0
            var sumSq = 0.0
            var sampleCount = 0
            var offset = 0
            while (offset < usableBytes) {
                val lo = buf[offset].toInt() and 0xFF
                val hi = buf[offset + 1].toInt()
                val sample = ((hi shl 8) or lo).toDouble()
                sumSq += sample * sample
                sampleCount++
                offset += 2
            }
            return if (sampleCount > 0) sqrt(sumSq / sampleCount) else 0.0
        }
    }

    var plainMode: Boolean = plainMode
        private set

    var duckingDisabled: Boolean = initialDuckingDisabled
        private set

    var reportedInGameFeed: Boolean = false
        private set

    var reportedNotCaptured: Boolean = false
        private set

    var gameBaseline: Double = 0.0
        private set

    private var inGameMs: Double = 0.0
    private var notCapturedMs: Double = 0.0

    // Plain mode: idle game energy (EMA over baselineTauMs) and smoothed energy while speaking.
    private var baselineEnergy: Double = 0.0
    private var speakingEnergy: Double = 0.0
    private var wasSpeaking: Boolean = false

    @Synchronized
    fun reset(initialDuckingDisabled: Boolean = false, plainMode: Boolean = this.plainMode) {
        this.plainMode = plainMode
        duckingDisabled = initialDuckingDisabled
        reportedInGameFeed = false
        reportedNotCaptured = false
        gameBaseline = 0.0
        inGameMs = 0.0
        notCapturedMs = 0.0
        baselineEnergy = 0.0
        speakingEnergy = 0.0
        wasSpeaking = false
    }

    /**
     * Marks TTS as not captured immediately (e.g., when the dual-mode TTS reader dies while the
     * game feed excludes TTS). Disables ducking and returns [TtsCaptureIssue.TTS_NOT_CAPTURED]
     * at most once per session.
     */
    @Synchronized
    fun markNotCaptured(): TtsCaptureIssue? {
        duckingDisabled = true
        if (reportedNotCaptured) return null
        reportedNotCaptured = true
        return TtsCaptureIssue.TTS_NOT_CAPTURED
    }

    @Synchronized
    fun onChunk(
        isTtsSpeaking: Boolean,
        ttsRms: Double,
        gameRms: Double,
        chunkDurationMs: Double
    ): TtsCaptureIssue? {
        if (chunkDurationMs <= 0.0) return null

        val energy = gameRms * gameRms
        if (!isTtsSpeaking) {
            wasSpeaking = false
            if (baselineTauMs > 0.0) {
                val alpha = (1.0 - exp(-chunkDurationMs / baselineTauMs)).coerceIn(0.0, 1.0)
                gameBaseline += (gameRms - gameBaseline) * alpha
                baselineEnergy += (energy - baselineEnergy) * alpha
            } else {
                gameBaseline = gameRms
                baselineEnergy = energy
            }
            return null
        }

        if (plainMode) {
            if (!wasSpeaking) speakingEnergy = baselineEnergy
            wasSpeaking = true
            if (plainSpeakingTauMs > 0.0) {
                val alpha = (1.0 - exp(-chunkDurationMs / plainSpeakingTauMs)).coerceIn(0.0, 1.0)
                speakingEnergy += (energy - speakingEnergy) * alpha
            } else {
                speakingEnergy = energy
            }
            val silenceEnergy = silenceRmsThreshold * silenceRmsThreshold
            if (energy >= silenceEnergy && speakingEnergy >= baselineEnergy * plainEnergyRise + silenceEnergy) {
                notCapturedMs = 0.0
                return null
            }
            val issue = accumulateNotCaptured(chunkDurationMs)
            // A silent feed while speaking is a clear miss; over game audio it is only unproven.
            return if (issue == TtsCaptureIssue.TTS_NOT_CAPTURED && speakingEnergy >= silenceEnergy) {
                TtsCaptureIssue.TTS_UNVERIFIED
            } else {
                issue
            }
        }

        // In dual mode, any genuine signal on the TTS feed confirms TTS capture is working.
        if (!plainMode && ttsRms >= silenceRmsThreshold) {
            inGameMs = 0.0
            notCapturedMs = 0.0
            return null
        }

        val rise = gameRms >= silenceRmsThreshold &&
            gameRms >= gameBaseline * riseMultiplier + silenceRmsThreshold

        if (rise) {
            // Once TTS is confirmed in the game feed, a rise is proof it is reaching the stream,
            // so onset delays and pauses must not slowly add up to a false "not captured".
            if (reportedInGameFeed) notCapturedMs = 0.0
            if (!duckingDisabled && !reportedInGameFeed) {
                inGameMs += chunkDurationMs
                if (inGameMs >= inGameThresholdMs) {
                    duckingDisabled = true
                    reportedInGameFeed = true
                    notCapturedMs = 0.0
                    return TtsCaptureIssue.TTS_IN_GAME_FEED
                }
            }
            return null
        }

        return accumulateNotCaptured(chunkDurationMs)
    }

    private fun accumulateNotCaptured(chunkDurationMs: Double): TtsCaptureIssue? {
        if (!reportedNotCaptured) {
            notCapturedMs += chunkDurationMs
            if (notCapturedMs >= notCapturedThresholdMs) {
                duckingDisabled = true
                reportedNotCaptured = true
                return TtsCaptureIssue.TTS_NOT_CAPTURED
            }
        }
        return null
    }
}
