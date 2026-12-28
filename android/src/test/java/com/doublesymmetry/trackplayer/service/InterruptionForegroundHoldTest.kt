package com.doublesymmetry.trackplayer.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * InterruptionForegroundHold: a short interruption keeps the media service in the foreground until
 * it ends, a loss for good, a play or the limit (Djeeloo 2026-12-28: the resume after a call ran
 * without a foreground service when the app was in the background).
 */
class InterruptionForegroundHoldTest {
    private class FakeScheduler : InterruptionForegroundHold.Scheduler {
        var delayMs: Long? = null
        var task: (() -> Unit)? = null
        override fun schedule(delayMs: Long, task: () -> Unit) {
            this.delayMs = delayMs
            this.task = task
        }
        override fun cancel() {
            delayMs = null
            task = null
        }
        fun fire() = task!!.also { task = null; delayMs = null }.invoke()
    }

    private val scheduler = FakeScheduler()
    private var changes = 0
    private var limit = 600_000L
    private val hold = InterruptionForegroundHold({ limit }, { 5_000L }, scheduler) { changes++ }

    @Test
    fun aShortLossHoldsUntilTheResumeThatFollowsTheFocus() {
        hold.onRemoteDuck(paused = true, permanent = false)
        assertTrue(hold.active)
        assertEquals(600_000L, scheduler.delayMs)
        // The focus comes back: still held, so the library's resume runs in the foreground.
        hold.onRemoteDuck(paused = false, permanent = false)
        assertTrue(hold.active)
        assertEquals(5_000L, scheduler.delayMs)
        hold.end()
        assertFalse(hold.active)
        assertEquals(null, scheduler.task)
        assertEquals(2, changes)
    }

    @Test
    fun noResumeAfterTheFocusCameBackEndsTheHoldAfterTheGrace() {
        hold.onRemoteDuck(paused = true, permanent = false)
        hold.onRemoteDuck(paused = false, permanent = false)
        scheduler.fire()
        assertFalse(hold.active)
        assertEquals(2, changes)
    }

    @Test
    fun theFocusComingBackWithoutAHoldDoesNothing() {
        hold.onRemoteDuck(paused = false, permanent = false)
        assertFalse(hold.active)
        assertEquals(null, scheduler.task)
        assertEquals(0, changes)
    }

    @Test
    fun aLossForGoodDoesNotHold() {
        hold.onRemoteDuck(paused = true, permanent = true)
        assertFalse(hold.active)
        assertEquals(0, changes)
    }

    @Test
    fun aLossForGoodAfterAShortOneEndsTheHold() {
        hold.onRemoteDuck(paused = true, permanent = false)
        hold.onRemoteDuck(paused = true, permanent = true)
        assertFalse(hold.active)
        assertEquals(2, changes)
    }

    @Test
    fun theLimitEndsTheHoldAndIsReadAtEachStart() {
        hold.onRemoteDuck(paused = true, permanent = false)
        scheduler.fire()
        assertFalse(hold.active)
        assertEquals(2, changes)
        limit = 30_000L
        hold.onRemoteDuck(paused = true, permanent = false)
        assertEquals(30_000L, scheduler.delayMs)
    }

    @Test
    fun aNewShortLossStartsAFreshLimit() {
        hold.onRemoteDuck(paused = true, permanent = false)
        val first = scheduler.task
        hold.onRemoteDuck(paused = true, permanent = false)
        assertTrue(hold.active)
        assertTrue(scheduler.task !== first)
    }

    @Test
    fun aPlayOrAStopEndsItAndAnEndWithoutAHoldSaysNothing() {
        hold.end()
        assertEquals(0, changes)
        hold.onRemoteDuck(paused = true, permanent = false)
        hold.end()
        assertFalse(hold.active)
        assertEquals(null, scheduler.task)
        assertEquals(2, changes)
    }
}
