package com.doublesymmetry.trackplayer.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The stall watchdog (StallWatchdog.kt): a play the fan wants, on an active track, whose position
 * does not move for `stallStopMs` is reported stuck; sound, a seek, a skip or a pause start the
 * count again. The iOS twin (PlaybackBackendTransactionTests, "StallWatchdog") has the same cases
 * and answers.
 */
class StallWatchdogTest {
    private fun sample(
        wantsToPlay: Boolean = true,
        state: String = "buffering",
        index: Int = 0,
        positionMs: Long = 30_000,
        commandGeneration: Long = 1,
        interrupted: Boolean = false
    ) = StallWatchdog.Sample(wantsToPlay, state, index, positionMs, commandGeneration, interrupted)

    /** Samples every second from [fromMs] to [toMs] included, and counts the stops asked. */
    private fun StallWatchdog.run(fromMs: Long, toMs: Long, at: (Long) -> StallWatchdog.Sample): Int {
        var stops = 0
        var now = fromMs
        while (now <= toMs) {
            if (onSample(now, at(now))) stops++
            now += 1_000
        }
        return stops
    }

    @Test
    fun stopsAPlayStuckForTheWholeDelay() {
        val dog = StallWatchdog { 8_000 }
        assertEquals(0, dog.run(0, 7_000) { sample() })
        assertTrue(dog.isTiming)
        assertTrue(dog.onSample(8_000, sample()))
        assertFalse(dog.isTiming)
    }

    @Test
    fun aCrossfadePlayerStuckWhilePublishingPlayingIsStoppedToo() {
        // iOS crossfade maps a stalled single engine to "playing": progress decides, not the state.
        val dog = StallWatchdog { 8_000 }
        assertEquals(1, dog.run(0, 8_000) { sample(state = "playing") })
    }

    @Test
    fun slowPlaybackIsSoundToo() {
        // Rate 0.1 with a 100 ms delay: samples every 250 ms, each moving 25 ms.
        val dog = StallWatchdog { 100 }
        var now = 0L
        while (now <= 10_000) {
            assertFalse(dog.onSample(now, sample(state = "playing", positionMs = 30_000 + now / 10)))
            now += 250
        }
    }

    @Test
    fun soundKeepsThePlayGoing() {
        val dog = StallWatchdog { 8_000 }
        assertEquals(0, dog.run(0, 60_000) { now -> sample(state = "playing", positionMs = 30_000 + now) })
    }

    @Test
    fun aPauseEndsTheWaitAndALaterPlayGetsTheWholeDelay() {
        val dog = StallWatchdog { 8_000 }
        assertEquals(0, dog.run(0, 7_000) { sample(wantsToPlay = false, state = "loading") })
        assertFalse(dog.isTiming)
        // Played at 7.9 s of a paused wait: not stopped 0.1 s later, its own 8 s count.
        assertEquals(0, dog.run(8_000, 15_000) { sample() })
        assertTrue(dog.onSample(16_000, sample()))
    }

    @Test
    fun aSkipOrASeekStartsTheCountAgain() {
        val dog = StallWatchdog { 8_000 }
        assertEquals(0, dog.run(0, 7_000) { sample() })
        assertFalse(dog.onSample(7_500, sample(index = 1, positionMs = 0)))
        assertEquals(0, dog.run(8_500, 15_000) { sample(index = 1, positionMs = 0) })
        // A seek: past where the first wait would have ended, still no stop.
        assertFalse(dog.onSample(15_500, sample(index = 1, positionMs = 90_000)))
        assertFalse(dog.onSample(16_000, sample(index = 1, positionMs = 90_000)))
    }

    @Test
    fun aNewQueueAtTheSameIndexAndPositionIsAnotherPlay() {
        // Album X stuck at 0 s, then album Y played at 7 s: Y gets its own whole delay.
        val dog = StallWatchdog { 8_000 }
        assertEquals(0, dog.run(0, 7_000) { sample(index = 0, positionMs = 0) })
        assertEquals(0, dog.run(7_000, 14_000) { sample(index = 0, positionMs = 0, commandGeneration = 2) })
        assertTrue(dog.onSample(15_000, sample(index = 0, positionMs = 0, commandGeneration = 2)))
        assertFalse(dog.isStillStuck(sample(commandGeneration = 2), sample(commandGeneration = 3)))
    }

    @Test
    fun aCallIsNotAStall() {
        val dog = StallWatchdog { 8_000 }
        assertEquals(0, dog.run(0, 60_000) { sample(state = "playing", interrupted = true) })
        assertFalse(dog.isTiming)
        assertFalse(dog.isStillStuck(sample(), sample(interrupted = true)))
    }

    @Test
    fun aFinishedQueueIsNotAStall() {
        for (state in listOf("ended", "stopped", "none", "paused")) {
            val dog = StallWatchdog { 8_000 }
            assertEquals(state, 0, dog.run(0, 30_000) { sample(state = state) })
        }
    }

    @Test
    fun aPlayThatFailedWhileTheFanWantsToPlayIsStopped() {
        // Djeeloo device check 2 (2026-12-27): servers unreachable while the phone has a network.
        // The crossfade engine failed (source timeout), the player went to "error" and the fan
        // heard silence with no message: "error" with the fan wanting to play is a stall too.
        val dog = StallWatchdog { 8_000 }
        assertEquals(1, dog.run(0, 8_000) { sample(state = "error") })
        // A failed play the fan no longer wants (paused) is not.
        assertEquals(0, StallWatchdog { 8_000 }.run(0, 30_000) { sample(wantsToPlay = false, state = "error") })
    }

    @Test
    fun staysOffUntilTheAppSetsADelayAndTakesANewOneAtOnce() {
        var delayMs = DEFAULT_STALL_STOP_MS
        val dog = StallWatchdog { delayMs }
        assertEquals(0, dog.run(0, 60_000) { sample() })
        assertFalse(dog.isTiming)
        delayMs = 8_000
        assertEquals(0, dog.run(61_000, 65_000) { sample() })
        delayMs = 3_000
        assertTrue(dog.onSample(66_000, sample()))
    }

    @Test
    fun theStopIsCancelledWhenThePlayMovedSinceTheSample() {
        val dog = StallWatchdog { 8_000 }
        val stuck = sample()
        assertTrue(dog.isStillStuck(stuck, sample(positionMs = 30_005)))
        assertFalse(dog.isStillStuck(stuck, sample(positionMs = 30_400)))
        assertFalse(dog.isStillStuck(stuck, sample(index = 1)))
        assertFalse(dog.isStillStuck(stuck, sample(wantsToPlay = false)))
    }

    @Test
    fun samplesOftenEnoughForTheDelay() {
        assertEquals(1_000L, StallWatchdog { 8_000 }.sampleEveryMs())
        assertEquals(500L, StallWatchdog { 2_000 }.sampleEveryMs())
        assertEquals(250L, StallWatchdog { 100 }.sampleEveryMs())
    }

    @Test
    fun usesTheSameOptionAndErrorCodeAsIOS() {
        assertEquals("stallStopMs", STALL_STOP_KEY)
        assertEquals("playback_stalled", STALL_STOP_ERROR_CODE)
        val setting = TimeoutSetting(DEFAULT_STALL_STOP_MS)
        assertEquals(0L, setting.milliseconds)
        assertTrue(setting.apply(8_000))
        assertEquals(8_000L, setting.milliseconds)
    }
}
