package com.babatts.overlay

import com.babatts.overlay.capture.TtsCaptureIssue
import com.babatts.overlay.capture.TtsCaptureMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt
import kotlin.random.Random

class TtsCaptureMonitorTest {

    private fun encodePcm16(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = samples[i].toInt()
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun pcm16RmsComputesSilenceAndConstantSignal() {
        val silence = ByteArray(200)
        assertEquals(0.0, TtsCaptureMonitor.calculatePcm16Rms(silence, silence.size), 0.001)
        assertEquals(0.0, TtsCaptureMonitor.calculatePcm16Rms(silence, 0), 0.001)

        val tone = encodePcm16(ShortArray(100) { if (it % 2 == 0) 500 else -500 })
        assertEquals(500.0, TtsCaptureMonitor.calculatePcm16Rms(tone, tone.size), 0.001)

        // Odd byte count is safely aligned down to complete 16-bit samples.
        assertEquals(500.0, TtsCaptureMonitor.calculatePcm16Rms(tone, 11), 0.001)
    }

    @Test
    fun loudConstantGameWithBlockedTtsReportsNotCapturedOnce() {
        val monitor = TtsCaptureMonitor()

        // Establish a loud constant game baseline (~1000 RMS) over 6 seconds of idle game play.
        repeat(300) {
            assertNull(monitor.onChunk(isTtsSpeaking = false, ttsRms = 0.0, gameRms = 1000.0, chunkDurationMs = 20.0))
        }
        assertTrue(monitor.gameBaseline > 900.0)

        // TTS speaks but is blocked; game stays at constant 1000 RMS (no rise above baseline * 1.8 + 50).
        // 149 * 20ms = 2980ms < 3000ms -> no conclusion yet.
        repeat(149) {
            assertNull(monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 1000.0, chunkDurationMs = 20.0))
            assertFalse(monitor.reportedNotCaptured)
            assertFalse(monitor.duckingDisabled)
        }

        // 150th chunk hits 3000ms -> reports TTS_NOT_CAPTURED and disables ducking.
        val issue = monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 1000.0, chunkDurationMs = 20.0)
        assertEquals(TtsCaptureIssue.TTS_NOT_CAPTURED, issue)
        assertTrue(monitor.reportedNotCaptured)
        assertTrue(monitor.duckingDisabled)
        assertFalse(monitor.reportedInGameFeed)

        // Subsequent chunks do not repeat the report.
        repeat(200) {
            assertNull(monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 1000.0, chunkDurationMs = 20.0))
        }
    }

    @Test
    fun ttsInGameFeedWhenGameRisesWhileSpeakingReportsOnceAndDisablesDucking() {
        val monitor = TtsCaptureMonitor()

        // Moderate baseline game audio (~200 RMS) for 6 seconds.
        repeat(300) {
            assertNull(monitor.onChunk(isTtsSpeaking = false, ttsRms = 0.0, gameRms = 200.0, chunkDurationMs = 20.0))
        }

        // When TTS speaks, it lands in the game feed so game RMS rises well above 200 * 1.8 + 50 = 410.
        // 74 * 20ms = 1480ms < 1500ms -> no conclusion yet.
        repeat(74) {
            assertNull(monitor.onChunk(isTtsSpeaking = true, ttsRms = 10.0, gameRms = 600.0, chunkDurationMs = 20.0))
            assertFalse(monitor.duckingDisabled)
        }

        // 75th chunk hits 1500ms -> concludes TTS_IN_GAME_FEED and disables ducking.
        val issue = monitor.onChunk(isTtsSpeaking = true, ttsRms = 10.0, gameRms = 600.0, chunkDurationMs = 20.0)
        assertEquals(TtsCaptureIssue.TTS_IN_GAME_FEED, issue)
        assertTrue(monitor.duckingDisabled)
        assertTrue(monitor.reportedInGameFeed)
        assertFalse(monitor.reportedNotCaptured)

        // Subsequent chunks with TTS still rising in game feed must neither re-report TTS_IN_GAME_FEED
        // nor fall through into TTS_NOT_CAPTURED.
        repeat(200) {
            assertNull(monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 800.0, chunkDurationMs = 20.0))
        }
        assertFalse(monitor.reportedNotCaptured)
    }

    @Test
    fun ttsInGameFeedWithOnsetGapsAcrossManyUtterancesNeverReportsNotCaptured() {
        val monitor = TtsCaptureMonitor()
        // Establish a quiet game baseline, then TTS lands in the game feed until confirmed.
        repeat(100) { monitor.onChunk(isTtsSpeaking = false, ttsRms = 0.0, gameRms = 0.0, chunkDurationMs = 20.0) }
        var confirmed = false
        repeat(100) {
            if (monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 600.0, chunkDurationMs = 20.0) ==
                TtsCaptureIssue.TTS_IN_GAME_FEED
            ) confirmed = true
        }
        assertTrue(confirmed)
        // 30 utterances, each with 300 ms of onset silence then 1 s of TTS in the game feed:
        // 9 s of total onset silence must not add up to a false TTS_NOT_CAPTURED.
        repeat(30) {
            repeat(15) {
                assertNull(monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 0.0, chunkDurationMs = 20.0))
            }
            repeat(50) {
                assertNull(monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 600.0, chunkDurationMs = 20.0))
            }
            repeat(25) { monitor.onChunk(isTtsSpeaking = false, ttsRms = 0.0, gameRms = 0.0, chunkDurationMs = 20.0) }
        }
        assertFalse(monitor.reportedNotCaptured)
    }

    @Test
    fun inGameConfirmationClearsSilenceBuiltUpBeforeIt() {
        val monitor = TtsCaptureMonitor()
        repeat(100) { monitor.onChunk(isTtsSpeaking = false, ttsRms = 0.0, gameRms = 0.0, chunkDurationMs = 20.0) }
        // 2.8 s of silent speaking (just under the 3 s not-captured limit)...
        repeat(140) { monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 0.0, chunkDurationMs = 20.0) }
        // ...then TTS shows up in the game feed until confirmed.
        var confirmed = false
        repeat(100) {
            if (monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 600.0, chunkDurationMs = 20.0) ==
                TtsCaptureIssue.TTS_IN_GAME_FEED
            ) confirmed = true
        }
        assertTrue(confirmed)
        // A normal 300 ms onset gap on the next utterance must not trip a false warning.
        repeat(15) {
            assertNull(monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 0.0, chunkDurationMs = 20.0))
        }
        assertFalse(monitor.reportedNotCaptured)
    }

    @Test
    fun detectsTtsNotCapturedWhenBothFeedsStaySilentAndReportsOnce() {
        val monitor = TtsCaptureMonitor()

        // 149 * 20ms = 2980ms < 3000ms -> no conclusion yet
        repeat(149) {
            assertNull(monitor.onChunk(isTtsSpeaking = true, ttsRms = 49.9, gameRms = 49.9, chunkDurationMs = 20.0))
            assertFalse(monitor.reportedNotCaptured)
        }

        // 150th chunk hits 3000ms -> concludes TTS_NOT_CAPTURED and disables ducking
        val issue = monitor.onChunk(isTtsSpeaking = true, ttsRms = 5.0, gameRms = 0.0, chunkDurationMs = 20.0)
        assertEquals(TtsCaptureIssue.TTS_NOT_CAPTURED, issue)
        assertTrue(monitor.reportedNotCaptured)
        assertTrue(monitor.duckingDisabled)

        // Subsequent chunks must not repeat the warning
        repeat(200) {
            assertNull(monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 0.0, chunkDurationMs = 20.0))
        }
    }

    @Test
    fun normalDualCaptureWithOnsetLatencyReportsNothing() {
        val monitor = TtsCaptureMonitor()

        // Establish loud game baseline
        repeat(200) {
            assertNull(monitor.onChunk(false, ttsRms = 0.0, gameRms = 1000.0, chunkDurationMs = 20.0))
        }

        // Simulate 20 utterances each having 300ms onset silence before TTS audio arrives
        repeat(20) {
            repeat(15) { // 300ms onset silence while game plays
                assertNull(monitor.onChunk(true, ttsRms = 0.0, gameRms = 1000.0, chunkDurationMs = 20.0))
            }
            // TTS audio arrives on the TTS feed -> resets both accumulators
            assertNull(monitor.onChunk(true, ttsRms = 50.0, gameRms = 300.0, chunkDurationMs = 20.0))
            repeat(20) {
                assertNull(monitor.onChunk(true, ttsRms = 2500.0, gameRms = 300.0, chunkDurationMs = 20.0))
            }
            repeat(20) {
                assertNull(monitor.onChunk(false, ttsRms = 0.0, gameRms = 1000.0, chunkDurationMs = 20.0))
            }
        }

        assertFalse(monitor.duckingDisabled)
        assertFalse(monitor.reportedInGameFeed)
        assertFalse(monitor.reportedNotCaptured)
    }

    @Test
    fun plainModeWithTtsPresentRiseReportsNothing() {
        val monitor = TtsCaptureMonitor(initialDuckingDisabled = true, plainMode = true)
        assertTrue(monitor.plainMode)
        assertTrue(monitor.duckingDisabled)

        // Game baseline at ~300 RMS
        repeat(250) {
            assertNull(monitor.onChunk(isTtsSpeaking = false, ttsRms = 0.0, gameRms = 300.0, chunkDurationMs = 20.0))
        }

        // Repeated utterances where TTS clearly raises the feed's energy after 400ms onset silence
        repeat(15) {
            repeat(20) { // 400ms onset delay before TTS plays
                assertNull(monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 300.0, chunkDurationMs = 20.0))
            }
            // Main feed rises with TTS -> resets notCaptured accumulator
            repeat(30) {
                assertNull(monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 1200.0, chunkDurationMs = 20.0))
            }
            repeat(25) {
                assertNull(monitor.onChunk(isTtsSpeaking = false, ttsRms = 0.0, gameRms = 300.0, chunkDurationMs = 20.0))
            }
        }

        assertFalse(monitor.reportedNotCaptured)
        assertFalse(monitor.reportedInGameFeed)
    }

    @Test
    fun plainModeBlockedTtsNoRiseReportsNotCapturedOnce() {
        val monitor = TtsCaptureMonitor(initialDuckingDisabled = true, plainMode = true)

        // Loud constant game (~900 RMS) for 6 seconds
        repeat(300) {
            assertNull(monitor.onChunk(isTtsSpeaking = false, ttsRms = 0.0, gameRms = 900.0, chunkDurationMs = 20.0))
        }

        // Speaking, but main feed remains flat at 900 RMS (no rise)
        repeat(149) {
            assertNull(monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 900.0, chunkDurationMs = 20.0))
            assertFalse(monitor.reportedNotCaptured)
        }

        val issue = monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 900.0, chunkDurationMs = 20.0)
        // Plain mode over audible game audio can only say "unverified".
        assertEquals(TtsCaptureIssue.TTS_UNVERIFIED, issue)
        assertTrue(monitor.reportedNotCaptured)
        assertFalse(monitor.reportedInGameFeed)

        // No repeats
        repeat(200) {
            assertNull(monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 900.0, chunkDurationMs = 20.0))
        }
    }

    @Test
    fun accumulatesCumulativelyAcrossUtterancesAndPauses() {
        val monitorInGame = TtsCaptureMonitor()
        // Utterance 1: 800ms with rise (baseline starts at 0, 400 >= 50)
        repeat(40) {
            assertNull(monitorInGame.onChunk(true, ttsRms = 0.0, gameRms = 400.0, chunkDurationMs = 20.0))
        }
        // Gap while TTS is not speaking (muted/idle) must not reset cumulative counter
        repeat(50) {
            assertNull(monitorInGame.onChunk(false, ttsRms = 0.0, gameRms = 0.0, chunkDurationMs = 20.0))
        }
        // Utterance 2: 680ms -> total 1480ms
        repeat(34) {
            assertNull(monitorInGame.onChunk(true, ttsRms = 0.0, gameRms = 400.0, chunkDurationMs = 20.0))
        }
        assertEquals(
            TtsCaptureIssue.TTS_IN_GAME_FEED,
            monitorInGame.onChunk(true, ttsRms = 0.0, gameRms = 400.0, chunkDurationMs = 20.0)
        )

        val monitorPlainBlocked = TtsCaptureMonitor(initialDuckingDisabled = true, plainMode = true)
        repeat(200) {
            assertNull(monitorPlainBlocked.onChunk(false, ttsRms = 0.0, gameRms = 500.0, chunkDurationMs = 20.0))
        }
        // Two 1.0s utterances with no rise separated by idle pauses
        repeat(2) {
            repeat(50) {
                assertNull(monitorPlainBlocked.onChunk(true, ttsRms = 0.0, gameRms = 500.0, chunkDurationMs = 20.0))
            }
            repeat(30) {
                assertNull(monitorPlainBlocked.onChunk(false, ttsRms = 0.0, gameRms = 500.0, chunkDurationMs = 20.0))
            }
        }
        repeat(49) {
            assertNull(monitorPlainBlocked.onChunk(true, ttsRms = 0.0, gameRms = 500.0, chunkDurationMs = 20.0))
        }
        assertEquals(
            TtsCaptureIssue.TTS_UNVERIFIED,
            monitorPlainBlocked.onChunk(true, ttsRms = 0.0, gameRms = 500.0, chunkDurationMs = 20.0)
        )
    }

    @Test
    fun silentWhenNotSpeakingDoesNotTrigger() {
        val monitor = TtsCaptureMonitor()
        repeat(500) {
            assertNull(monitor.onChunk(isTtsSpeaking = false, ttsRms = 0.0, gameRms = 0.0, chunkDurationMs = 20.0))
            assertNull(monitor.onChunk(isTtsSpeaking = false, ttsRms = 0.0, gameRms = 5000.0, chunkDurationMs = 20.0))
        }
        assertFalse(monitor.duckingDisabled)
        assertFalse(monitor.reportedInGameFeed)
        assertFalse(monitor.reportedNotCaptured)
    }

    @Test
    fun initialDuckingDisabledSkipsInGameFeedCheckButAllowsNotCapturedCheck() {
        val monitor = TtsCaptureMonitor(initialDuckingDisabled = true)
        assertTrue(monitor.duckingDisabled)

        repeat(100) {
            assertNull(monitor.onChunk(true, ttsRms = 0.0, gameRms = 1000.0, chunkDurationMs = 20.0))
        }
        assertFalse(monitor.reportedInGameFeed)

        repeat(149) {
            assertNull(monitor.onChunk(true, ttsRms = 0.0, gameRms = 0.0, chunkDurationMs = 20.0))
        }
        assertEquals(
            TtsCaptureIssue.TTS_NOT_CAPTURED,
            monitor.onChunk(true, ttsRms = 0.0, gameRms = 0.0, chunkDurationMs = 20.0)
        )
    }

    @Test
    fun markNotCapturedDisablesDuckingAndReportsOnce() {
        val monitor = TtsCaptureMonitor()
        assertEquals(TtsCaptureIssue.TTS_NOT_CAPTURED, monitor.markNotCaptured())
        assertTrue(monitor.duckingDisabled)
        assertTrue(monitor.reportedNotCaptured)
        assertNull(monitor.markNotCaptured())
        assertNull(monitor.onChunk(true, ttsRms = 0.0, gameRms = 0.0, chunkDurationMs = 5_000.0))
    }

    @Test
    fun resetClearsBaselineAccumulatorsAndReportedFlags() {
        val monitor = TtsCaptureMonitor()
        repeat(100) {
            assertNull(monitor.onChunk(false, ttsRms = 0.0, gameRms = 1000.0, chunkDurationMs = 20.0))
        }
        assertTrue(monitor.gameBaseline > 0.0)
        assertEquals(
            TtsCaptureIssue.TTS_IN_GAME_FEED,
            monitor.onChunk(true, ttsRms = 0.0, gameRms = 5000.0, chunkDurationMs = 1_500.0)
        )
        assertEquals(
            TtsCaptureIssue.TTS_NOT_CAPTURED,
            monitor.onChunk(true, ttsRms = 0.0, gameRms = 0.0, chunkDurationMs = 3_000.0)
        )
        assertTrue(monitor.duckingDisabled)
        assertTrue(monitor.reportedInGameFeed)
        assertTrue(monitor.reportedNotCaptured)

        monitor.reset(initialDuckingDisabled = true, plainMode = true)
        assertTrue(monitor.plainMode)
        assertTrue(monitor.duckingDisabled)
        assertEquals(0.0, monitor.gameBaseline, 0.0001)
        assertFalse(monitor.reportedInGameFeed)
        assertFalse(monitor.reportedNotCaptured)
        assertNull(monitor.onChunk(true, ttsRms = 0.0, gameRms = 0.0, chunkDurationMs = 2_900.0))
        assertEquals(
            TtsCaptureIssue.TTS_NOT_CAPTURED,
            monitor.onChunk(true, ttsRms = 0.0, gameRms = 0.0, chunkDurationMs = 100.0)
        )
    }

    @Test
    fun plainModeLoudGamePlusEqualTtsCountsAsCaptured() {
        val monitor = TtsCaptureMonitor(initialDuckingDisabled = true, plainMode = true)
        repeat(300) {
            assertNull(monitor.onChunk(isTtsSpeaking = false, ttsRms = 0.0, gameRms = 4000.0, chunkDurationMs = 20.0))
        }
        // Game 4000 + TTS 4000 uncorrelated -> ~5657 RMS. Many utterances must never warn.
        repeat(20) {
            repeat(200) {
                assertNull(monitor.onChunk(isTtsSpeaking = true, ttsRms = 0.0, gameRms = 5657.0, chunkDurationMs = 20.0))
            }
            repeat(50) {
                assertNull(monitor.onChunk(isTtsSpeaking = false, ttsRms = 0.0, gameRms = 4000.0, chunkDurationMs = 20.0))
            }
        }
        assertFalse(monitor.reportedNotCaptured)
    }

    /** Game level that swings by up to +/-[swing] around [level] each chunk (fixed seed). */
    private fun varyingGame(random: Random, level: Double, swing: Double): Double =
        level * (1.0 + (random.nextDouble() * 2.0 - 1.0) * swing)

    @Test
    fun plainModeBlockedTtsOverVaryingGameIsStillReported() {
        for (swing in listOf(0.1, 0.2, 0.3, 0.5)) {
            val random = Random(42)
            val monitor = TtsCaptureMonitor(initialDuckingDisabled = true, plainMode = true)
            var reportedAtMs = -1.0
            var t = 0.0
            // 1.5 s idle, 3 s speaking with TTS blocked, for up to 2 minutes.
            while (t < 120_000.0 && reportedAtMs < 0) {
                repeat(75) { monitor.onChunk(false, 0.0, varyingGame(random, 2000.0, swing), 20.0); t += 20.0 }
                repeat(150) {
                    if (monitor.onChunk(true, 0.0, varyingGame(random, 2000.0, swing), 20.0) ==
                        TtsCaptureIssue.TTS_UNVERIFIED && reportedAtMs < 0
                    ) reportedAtMs = t
                    t += 20.0
                }
            }
            assertTrue("swing=$swing never reported", reportedAtMs >= 0)
        }
    }

    @Test
    fun plainModeEqualTtsOverVaryingGameNeverWarns() {
        val random = Random(7)
        val monitor = TtsCaptureMonitor(initialDuckingDisabled = true, plainMode = true)
        repeat(60) {
            repeat(75) { assertNull(monitor.onChunk(false, 0.0, varyingGame(random, 4000.0, 0.2), 20.0)) }
            repeat(150) {
                val game = varyingGame(random, 4000.0, 0.2)
                val mixed = sqrt(game * game + 4000.0 * 4000.0)
                assertNull(monitor.onChunk(true, 0.0, mixed, 20.0))
            }
        }
        assertFalse(monitor.reportedNotCaptured)
    }

    @Test
    fun plainModeQuietTtsOverSlowlySwingingGameSaysUnverifiedNotMissing() {
        // Game loudness drifts by ~3 dB over seconds; TTS is gapped speech about 3 dB under it.
        val random = Random(11)
        val monitor = TtsCaptureMonitor(initialDuckingDisabled = true, plainMode = true)
        var t = 0.0
        val issues = mutableListOf<TtsCaptureIssue>()
        fun game(): Double = 2000.0 * Math.pow(10.0, 3.0 / 20.0 * kotlin.math.sin(t / 2500.0))
        repeat(80) {
            repeat(75) { monitor.onChunk(false, 0.0, game(), 20.0)?.let(issues::add); t += 20.0 }
            repeat(150) { i ->
                val g = game()
                val word = (i / 10) % 3 != 2 && random.nextDouble() > 0.1
                val tts = if (word) g * 0.7 else 0.0
                monitor.onChunk(true, 0.0, sqrt(g * g + tts * tts), 20.0)?.let(issues::add)
                t += 20.0
            }
        }
        assertFalse(issues.contains(TtsCaptureIssue.TTS_NOT_CAPTURED))
    }

    @Test
    fun plainModeSilentFeedWhileSpeakingIsReportedAsNotCaptured() {
        val monitor = TtsCaptureMonitor(initialDuckingDisabled = true, plainMode = true)
        repeat(100) { monitor.onChunk(false, 0.0, 0.0, 20.0) }
        repeat(149) { assertNull(monitor.onChunk(true, 0.0, 0.0, 20.0)) }
        assertEquals(TtsCaptureIssue.TTS_NOT_CAPTURED, monitor.onChunk(true, 0.0, 0.0, 20.0))
    }
}
