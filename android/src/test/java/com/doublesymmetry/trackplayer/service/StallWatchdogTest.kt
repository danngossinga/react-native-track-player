package com.doublesymmetry.trackplayer.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The stall watchdog (StallWatchdog.kt): times a wait for sound from the published states and
 * stops the play once it lasts `stallStopMs`. A fake clock stands in for the main looper. The
 * iOS twin is PlaybackBackendTransactionTests' stall tests: same cases, same answers.
 */
class StallWatchdogTest {
    private class FakeTimers {
        var now = 0L
        private val timers = mutableListOf<Pair<Long, () -> Unit>>()
        fun schedule(delayMs: Long, action: () -> Unit): () -> Unit {
            val timer = (now + delayMs) to action
            timers += timer
            return { timers.remove(timer) }
        }
        fun advance(ms: Long) {
            now += ms
            timers.filter { it.first <= now }.forEach { timers.remove(it); it.second() }
        }
    }

    private fun watchdog(stallStopMs: Long, timers: FakeTimers, onStall: () -> Unit) =
        StallWatchdog({ stallStopMs }, timers::schedule, onStall)

    @Test
    fun stopsAPlayThatWaitsTheWholeDelay() {
        val timers = FakeTimers()
        var stalls = 0
        val dog = watchdog(8_000, timers) { stalls++ }
        dog.onPlaybackState("loading")
        timers.advance(3_000)
        // Loading then buffering is one wait: the deadline does not move.
        dog.onPlaybackState("buffering")
        timers.advance(4_999)
        assertEquals(0, stalls)
        timers.advance(1)
        assertEquals(1, stalls)
        assertFalse(dog.isTiming)
    }

    @Test
    fun soundOrAnyOtherStateEndsTheWait() {
        for (state in listOf("playing", "paused", "ready", "stopped", "ended", "error", "none", null)) {
            val timers = FakeTimers()
            var stalls = 0
            val dog = watchdog(8_000, timers) { stalls++ }
            dog.onPlaybackState("buffering")
            timers.advance(7_000)
            dog.onPlaybackState(state)
            timers.advance(10_000)
            assertEquals("after $state", 0, stalls)
        }
    }

    @Test
    fun aNewWaitGetsTheWholeDelayAgain() {
        val timers = FakeTimers()
        var stalls = 0
        val dog = watchdog(8_000, timers) { stalls++ }
        dog.onPlaybackState("buffering")
        timers.advance(7_000)
        dog.onPlaybackState("playing")
        dog.onPlaybackState("buffering")
        timers.advance(7_999)
        assertEquals(0, stalls)
        timers.advance(1)
        assertEquals(1, stalls)
    }

    @Test
    fun staysOffUntilTheAppSetsADelay() {
        val timers = FakeTimers()
        var stalls = 0
        val dog = watchdog(DEFAULT_STALL_STOP_MS, timers) { stalls++ }
        dog.onPlaybackState("buffering")
        assertFalse(dog.isTiming)
        timers.advance(1_000_000)
        assertEquals(0, stalls)
    }

    @Test
    fun readsTheDelayWhenAWaitStarts() {
        val timers = FakeTimers()
        var delayMs = 8_000L
        var stalls = 0
        val dog = StallWatchdog({ delayMs }, timers::schedule) { stalls++ }
        dog.onPlaybackState("buffering")
        assertTrue(dog.isTiming)
        delayMs = 2_000L
        timers.advance(2_000)
        assertEquals(0, stalls)
        timers.advance(6_000)
        assertEquals(1, stalls)
    }

    @Test
    fun usesTheSameOptionAndErrorCodeAsIOS() {
        assertEquals("stallStopMs", STALL_STOP_KEY)
        assertEquals("playback_stalled", STALL_STOP_ERROR_CODE)
    }
}
