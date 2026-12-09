package com.doublesymmetry.trackplayer.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Output warm-up (time to first sound, step 5b): silence on the output while a finger is on a
// song, on until stop(), the player's own start (MusicService stops it), or the maximum hold;
// request() and release() queue that work on the warm-up's own thread.
// iOS: OutputWarmUpTests (same cases).
class OutputWarmUpTest {
    private class FakeOutput : SilentOutput {
        var starts = 0
        var stops = 0
        var refuses = false
        override fun start(): Boolean {
            if (refuses) return false
            starts += 1
            return true
        }
        override fun stop() { stops += 1 }
        var holdsFocus = false
        var focusTaken = 0
        var focusGivenBack = 0
        override fun takeFocus() {
            if (holdsFocus) return
            holdsFocus = true
            focusTaken += 1
        }
        override fun giveFocusBack() {
            if (!holdsFocus) return
            holdsFocus = false
            focusGivenBack += 1
        }
    }

    /** A scheduler the test runs by hand: the latest action still armed, with its delay. */
    private class ManualScheduler {
        var pending: Pair<Long, () -> Unit>? = null
        val scheduler: WarmUpScheduler = { delayMs, action ->
            val entry = delayMs to action
            pending = entry
            ({ if (pending === entry) pending = null })
        }
        fun fire() { pending?.also { pending = null }?.second?.invoke() }
    }

    /** The warm-up's thread, run by hand: queued actions run in order on [drain]. */
    private class ManualExecutor {
        val queued = ArrayDeque<() -> Unit>()
        val executor: WarmUpExecutor = { action -> queued.addLast(action) }
        fun drain() { while (queued.isNotEmpty()) queued.removeFirst().invoke() }
    }

    @Test
    fun aPressWarmsOnlyWhenThePlayerNeitherMeansToPlayNorPlays() {
        assertTrue(outputWarmUpWanted(playWhenReady = false, playing = false, settling = false))
        assertTrue("paused on a loaded track", outputWarmUpWanted(playWhenReady = false, playing = false, settling = true))
        assertFalse("loading or buffering to play", outputWarmUpWanted(playWhenReady = true, playing = false, settling = true))
        assertTrue(
            "play intent left after the queue ended",
            outputWarmUpWanted(playWhenReady = true, playing = false, settling = false)
        )
        assertFalse(outputWarmUpWanted(playWhenReady = false, playing = true, settling = false))
        assertFalse(outputWarmUpWanted(playWhenReady = true, playing = true, settling = false))
    }

    @Test
    fun startsOnceAndStopsOnce() {
        val output = FakeOutput()
        val warmUp = OutputWarmUp(output, ManualScheduler().scheduler)
        assertTrue(warmUp.start(60_000))
        assertTrue("a second press keeps it on", warmUp.start(60_000))
        assertTrue(warmUp.isOn)
        assertEquals(1, output.starts)
        warmUp.stop()
        warmUp.stop()
        assertFalse(warmUp.isOn)
        assertEquals(1, output.stops)
    }

    @Test
    fun anOutputThatCannotStartLeavesItOff() {
        val output = FakeOutput().apply { refuses = true }
        val warmUp = OutputWarmUp(output, ManualScheduler().scheduler)
        assertFalse(warmUp.start(60_000))
        assertFalse(warmUp.isOn)
        warmUp.stop()
        assertEquals(0, output.stops)
    }

    @Test
    fun theMaximumHoldEndsItAndTellsTheService() {
        val output = FakeOutput()
        val clock = ManualScheduler()
        var expired = 0
        val warmUp = OutputWarmUp(output, clock.scheduler, onExpired = { expired += 1 })
        warmUp.start(20)
        assertEquals(20L, clock.pending?.first)
        clock.fire()
        assertFalse(warmUp.isOn)
        assertEquals(1, output.stops)
        assertEquals(1, expired)
    }

    @Test
    fun aStopBeforeTheMaximumHoldCancelsTheExpiry() {
        val output = FakeOutput()
        val clock = ManualScheduler()
        var expired = 0
        val warmUp = OutputWarmUp(output, clock.scheduler, onExpired = { expired += 1 })
        warmUp.start(50)
        warmUp.stop()
        assertEquals(null, clock.pending)
        assertEquals(0, expired)
        assertEquals(1, output.stops)
    }

    @Test
    fun aNewPressPushesTheMaximumHoldBack() {
        val output = FakeOutput()
        val clock = ManualScheduler()
        val warmUp = OutputWarmUp(output, clock.scheduler)
        warmUp.start(100)
        warmUp.start(60_000)
        assertEquals("only the newest hold is armed", 60_000L, clock.pending?.first)
        assertTrue(warmUp.isOn)
        warmUp.stop()
    }

    @Test
    fun aRequestReturnsAtOnceAndStartsOnTheWarmUpThread() {
        val output = FakeOutput()
        val thread = ManualExecutor()
        val warmUp = OutputWarmUp(output, ManualScheduler().scheduler, execute = thread.executor)
        warmUp.request(60_000)
        // Only the focus was taken on the caller's thread, so a play command after it comes second.
        assertEquals(0, output.starts)
        assertTrue(output.holdsFocus)
        assertTrue(warmUp.isHeld)
        thread.drain()
        assertEquals(1, output.starts)
        assertTrue(warmUp.isOn)
        warmUp.release()
        // Still running until the warm-up's thread stops it (same contract as iOS).
        assertTrue(warmUp.isHeld)
        thread.drain()
        assertEquals(1, output.stops)
        assertFalse(warmUp.isOn)
        assertFalse(warmUp.isHeld)
        assertFalse("focus given back", output.holdsFocus)
    }

    @Test
    fun aNewPressRightAfterACancelKeepsItsFocus() {
        val output = FakeOutput()
        val thread = ManualExecutor()
        val warmUp = OutputWarmUp(output, ManualScheduler().scheduler, execute = thread.executor)
        warmUp.request(60_000)
        thread.drain()
        warmUp.release()
        warmUp.request(60_000)
        thread.drain()
        assertTrue(warmUp.isOn)
        assertTrue(output.holdsFocus)
        assertEquals("one focus, never given back in between", 1, output.focusTaken)
        assertEquals(0, output.focusGivenBack)
    }

    @Test
    fun aReleaseBeforeTheQueuedStartMeansItNeverStarts() {
        val output = FakeOutput()
        val thread = ManualExecutor()
        val warmUp = OutputWarmUp(output, ManualScheduler().scheduler, execute = thread.executor)
        warmUp.request(60_000)
        warmUp.release("player_playing")
        thread.drain()
        assertEquals(0, output.starts)
        assertFalse(warmUp.isHeld)
        assertFalse("focus given back", output.holdsFocus)
    }

    @Test
    fun aFailedQueuedStartLetsItGo() {
        val output = FakeOutput().apply { refuses = true }
        val thread = ManualExecutor()
        val warmUp = OutputWarmUp(output, ManualScheduler().scheduler, execute = thread.executor)
        warmUp.request(60_000)
        thread.drain()
        assertFalse(warmUp.isHeld)
        assertFalse("focus given back", output.holdsFocus)
    }

    @Test
    fun theMaximumHoldOfARequestLetsItGo() {
        val output = FakeOutput()
        val clock = ManualScheduler()
        val thread = ManualExecutor()
        var expired = 0
        val warmUp = OutputWarmUp(output, clock.scheduler, { expired += 1 }, thread.executor)
        warmUp.request(20)
        thread.drain()
        clock.fire()
        assertFalse(warmUp.isHeld)
        assertEquals(1, output.stops)
        assertEquals(1, expired)
        assertFalse("focus given back", output.holdsFocus)
    }

    @Test
    fun itsOptionKeepsTheDefaultUntilTheAppGivesAValidValue() {
        val setting = TimeoutSetting(DEFAULT_OUTPUT_WARM_UP_MAX_MS)
        assertEquals(10_000L, setting.milliseconds)
        assertTrue(setting.apply(4_000.0))
        assertEquals(4_000L, setting.milliseconds)
        assertFalse(setting.apply(0.0))
        assertEquals(4_000L, setting.milliseconds)
    }
}
