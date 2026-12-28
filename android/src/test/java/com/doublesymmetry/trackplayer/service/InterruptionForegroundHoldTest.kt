package com.doublesymmetry.trackplayer.service

import com.doublesymmetry.kotlinaudio.models.AudioPlayerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * InterruptionForegroundHold and interruptionKeepsForeground: a short interruption keeps a player
 * that was playing in the foreground until a real play, a stop, a loss for good, the focus back
 * plus the grace, or the limit (Djeeloo 2026-12-28: the resume after a call ran without a
 * foreground service when the app was in the background).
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
    private var ends = 0
    private var limit = 600_000L
    private var grace = 5_000L
    private var now = 0L
    private val hold = InterruptionForegroundHold({ limit }, { grace }, { now }, scheduler) { ends++ }

    /** A call while playing, then the library's pause. */
    private fun callWhilePlaying() {
        hold.onPlayback(playWhenReady = true, releasing = false)
        hold.onRemoteDuck(paused = true, permanent = false, playing = true)
        hold.onPlayback(playWhenReady = false, releasing = false)
    }

    @Test
    fun aShortLossHoldsUntilTheResumeThatFollowsTheFocus() {
        callWhilePlaying()
        assertTrue(hold.active)
        // The focus comes back: still held, so the library's resume runs in the foreground.
        hold.onRemoteDuck(paused = false, permanent = false, playing = false)
        assertTrue(hold.active)
        assertEquals(5_000L, scheduler.delayMs)
        hold.onPlayback(playWhenReady = true, releasing = false)
        assertFalse(hold.active)
        assertEquals(null, scheduler.task)
        assertEquals(1, ends)
    }

    @Test
    fun snapshotsThatStillPlayBeforeThePauseKeepTheHold() {
        hold.onPlayback(playWhenReady = true, releasing = false)
        hold.onRemoteDuck(paused = true, permanent = false, playing = true)
        hold.onPlayback(playWhenReady = true, releasing = false)
        hold.onPlayback(playWhenReady = true, releasing = false)
        assertTrue(hold.active)
        assertEquals(0, ends)
    }

    @Test
    fun theFirstCallAfterTheServiceStartsIsHeldThroughSnapshotsThatStillPlay() {
        // The hold is made at the first call: it has seen no snapshot before the loss.
        hold.onRemoteDuck(paused = true, permanent = false, playing = true)
        hold.onPlayback(playWhenReady = true, releasing = false)
        assertTrue(hold.active)
        assertEquals(0, ends)
    }

    @Test
    fun aLossWhileAlreadyPausedStartsNothing() {
        hold.onRemoteDuck(paused = true, permanent = false, playing = false)
        assertFalse(hold.active)
        assertEquals(null, scheduler.task)
    }

    @Test
    fun noResumeAfterTheFocusCameBackEndsTheHoldAfterTheGrace() {
        callWhilePlaying()
        hold.onRemoteDuck(paused = false, permanent = false, playing = false)
        scheduler.fire()
        assertFalse(hold.active)
        assertEquals(1, ends)
    }

    @Test
    fun aGraceOfZeroStillLeavesTheResumeItsFloor() {
        grace = 0L
        callWhilePlaying()
        hold.onRemoteDuck(paused = false, permanent = false, playing = false)
        assertEquals(InterruptionForegroundHold.MIN_RESUME_GRACE_MS, scheduler.delayMs)
    }

    @Test
    fun aNewLossDuringTheHoldKeepsItButNotPastItsFirstDeadline() {
        callWhilePlaying()
        now = 200_000L
        hold.onRemoteDuck(paused = false, permanent = false, playing = false)
        // The player is still paused (no resume yet), but the hold carries on, to the same deadline.
        hold.onRemoteDuck(paused = true, permanent = false, playing = false)
        assertTrue(hold.active)
        assertEquals(400_000L, scheduler.delayMs)
        assertEquals(0, ends)
    }

    @Test
    fun theGraceNeverCarriesTheHoldPastItsLimit() {
        limit = 1_000L
        callWhilePlaying()
        now = 900L
        hold.onRemoteDuck(paused = false, permanent = false, playing = false)
        assertEquals(100L, scheduler.delayMs)
    }

    @Test
    fun aSecondFocusReturnRestartsTheGrace() {
        callWhilePlaying()
        hold.onRemoteDuck(paused = false, permanent = false, playing = false)
        val first = scheduler.task
        hold.onRemoteDuck(paused = false, permanent = false, playing = false)
        assertTrue(scheduler.task !== first)
        assertTrue(hold.active)
    }

    @Test
    fun theFocusComingBackWithoutAHoldDoesNothing() {
        hold.onRemoteDuck(paused = false, permanent = false, playing = false)
        assertFalse(hold.active)
        assertEquals(null, scheduler.task)
        assertEquals(0, ends)
    }

    @Test
    fun aLossForGoodEndsTheHold() {
        callWhilePlaying()
        hold.onRemoteDuck(paused = true, permanent = true, playing = false)
        assertFalse(hold.active)
        assertEquals(1, ends)
    }

    @Test
    fun theLimitEndsTheHoldAndIsReadAtEachStart() {
        callWhilePlaying()
        assertEquals(600_000L, scheduler.delayMs)
        scheduler.fire()
        assertFalse(hold.active)
        assertEquals(1, ends)
        limit = 30_000L
        hold.onPlayback(playWhenReady = true, releasing = false)
        hold.onRemoteDuck(paused = true, permanent = false, playing = true)
        assertEquals(30_000L, scheduler.delayMs)
    }

    @Test
    fun aStopEndsItAndAnEndWithoutAHoldSaysNothing() {
        hold.end()
        assertEquals(0, ends)
        callWhilePlaying()
        hold.onPlayback(playWhenReady = false, releasing = true)
        assertFalse(hold.active)
        assertEquals(null, scheduler.task)
        assertEquals(1, ends)
    }

    @Test
    fun thePausedPlayerStaysInTheForegroundOnlyWhileHeld() {
        assertTrue(interruptionKeepsForeground(true, false, AudioPlayerState.PAUSED))
        // A seek or skip made while paused loads with play-when-ready false: still held.
        assertTrue(interruptionKeepsForeground(true, false, AudioPlayerState.LOADING))
        assertFalse(interruptionKeepsForeground(false, false, AudioPlayerState.PAUSED))
        // Playing: the usual rules decide.
        assertFalse(interruptionKeepsForeground(true, true, AudioPlayerState.PLAYING))
        for (state in listOf(AudioPlayerState.STOPPED, AudioPlayerState.ENDED, AudioPlayerState.IDLE, AudioPlayerState.ERROR)) {
            assertFalse(interruptionKeepsForeground(true, false, state))
        }
        assertFalse(interruptionKeepsForeground(true, false, null))
    }
}
