package com.doublesymmetry.trackplayer.service

import com.doublesymmetry.trackplayer.utils.RejectionException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The standard backend's seeks (`standardSeekTimeoutMs`), with iOS's rules (`enqueueSeek`). */
@OptIn(ExperimentalCoroutinesApi::class)
class StandardSeekGateTest {
    private class FakePlayer : StandardSeekPlayer {
        override var currentTrack: Any? = Any()
        override var state = StandardSeekPlayerState.SETTLED
        val calls = mutableListOf<String>()
        lateinit var gate: StandardSeekGate

        override fun reloadPaused() {
            calls += "reload"
            change(StandardSeekPlayerState.BUFFERING)
        }

        override fun seekTo(positionMs: Long) {
            calls += "seek $positionMs"
            // As ExoPlayer: buffering at once, told to its listeners before seekTo returns.
            change(StandardSeekPlayerState.BUFFERING)
        }

        fun change(value: StandardSeekPlayerState) {
            state = value
            gate.onPlayerChanged()
        }
    }

    private var limitMs = 25_000L
    private val player = FakePlayer()
    private val gate = StandardSeekGate(player) { limitMs }.also { player.gate = it }

    private fun CoroutineScope.seek(positionMs: Long): Deferred<String> = async {
        try {
            gate.seek(positionMs)
            "ok"
        } catch (error: RejectionException) {
            error.code
        }
    }

    @Test
    fun aSeekEndsWhenThePlayerNoLongerBuffers() = runTest {
        val seek = seek(4_000L)
        runCurrent()
        assertEquals(listOf("seek 4000"), player.calls)
        assertFalse(seek.isCompleted)
        player.change(StandardSeekPlayerState.SETTLED)
        assertEquals("ok", seek.await())
    }

    @Test
    fun aNegativePositionIsTheStart() = runTest {
        val seek = seek(-4_000L)
        runCurrent()
        assertEquals(listOf("seek 0"), player.calls)
        player.change(StandardSeekPlayerState.SETTLED)
        assertEquals("ok", seek.await())
    }

    @Test
    fun aSeekThatNeverCompletesFailsAtTheLimitAndLeavesThePlayerAlone() = runTest {
        limitMs = 3_000L
        val seek = seek(4_000L)
        advanceTimeBy(2_999L)
        runCurrent()
        assertFalse(seek.isCompleted)
        advanceTimeBy(1L)
        runCurrent()
        assertTrue(seek.isCompleted)
        assertEquals("standard_seek_timeout", seek.await())
        assertEquals(listOf("seek 4000"), player.calls)
    }

    @Test
    fun theNextSeekUsesTheChangedValueAndTheOneUnderWayKeepsItsOwn() = runTest {
        limitMs = 3_000L
        val first = seek(1_000L)
        runCurrent()
        limitMs = 500L
        advanceTimeBy(1_000L)
        runCurrent()
        assertFalse(first.isCompleted)
        player.change(StandardSeekPlayerState.SETTLED)
        assertEquals("ok", first.await())
        val second = seek(2_000L)
        advanceTimeBy(500L)
        runCurrent()
        assertTrue(second.isCompleted)
        assertEquals("standard_seek_timeout", second.await())
    }

    @Test
    fun aNewerSeekWaitsItsTurnAsOnIOS() = runTest {
        val first = seek(1_000L)
        val second = seek(2_000L)
        runCurrent()
        assertEquals(listOf("seek 1000"), player.calls)
        player.change(StandardSeekPlayerState.SETTLED)
        runCurrent()
        assertEquals("ok", first.await())
        assertEquals(listOf("seek 1000", "seek 2000"), player.calls)
        assertFalse(second.isCompleted)
        player.change(StandardSeekPlayerState.SETTLED)
        assertEquals("ok", second.await())
    }

    @Test
    fun theLimitIncludesTheTimeBehindAnotherSeek() = runTest {
        limitMs = 3_000L
        val first = seek(1_000L)
        advanceTimeBy(2_000L)
        limitMs = 2_000L
        val second = seek(2_000L)
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("standard_seek_timeout", first.await())
        // The first keeps its turn until the player is done with it: the second never starts.
        advanceTimeBy(1_000L)
        runCurrent()
        assertTrue(second.isCompleted)
        assertEquals("standard_seek_timeout", second.await())
        player.change(StandardSeekPlayerState.SETTLED)
        assertEquals(listOf("seek 1000"), player.calls)
        // A seek given up does not block the next one once the player is done.
        val third = seek(3_000L)
        runCurrent()
        player.change(StandardSeekPlayerState.SETTLED)
        assertEquals("ok", third.await())
    }

    @Test
    fun aTrackChangeCancelsTheSeeks() = runTest {
        val first = seek(1_000L)
        val second = seek(2_000L)
        runCurrent()
        player.currentTrack = Any()
        gate.onPlayerChanged()
        assertEquals("standard_seek_cancelled", first.await())
        assertEquals("standard_seek_cancelled", second.await())
        assertEquals(listOf("seek 1000"), player.calls)
    }

    @Test
    fun aPauseOrOtherNewCommandCancelsTheSeeksAtOnce() = runTest {
        val first = seek(1_000L)
        val second = seek(2_000L)
        runCurrent()
        gate.cancel()
        runCurrent()
        assertTrue(first.isCompleted && second.isCompleted)
        assertEquals("standard_seek_cancelled", first.await())
        assertEquals("standard_seek_cancelled", second.await())
        // The player is still busy with the first: the next seek waits for it.
        val third = seek(3_000L)
        runCurrent()
        assertEquals(listOf("seek 1000"), player.calls)
        player.change(StandardSeekPlayerState.SETTLED)
        runCurrent()
        assertEquals(listOf("seek 1000", "seek 3000"), player.calls)
        player.change(StandardSeekPlayerState.SETTLED)
        assertEquals("ok", third.await())
    }

    @Test
    fun aSeekRightAfterASkipIsNotHeldByTheOldTracksSeek() = runTest {
        val first = seek(1_000L)
        runCurrent()
        gate.cancel()
        player.currentTrack = Any()
        val second = seek(2_000L)
        runCurrent()
        assertEquals("standard_seek_cancelled", first.await())
        assertEquals(listOf("seek 1000", "seek 2000"), player.calls)
        player.change(StandardSeekPlayerState.SETTLED)
        assertEquals("ok", second.await())
    }

    @Test
    fun withoutATrackOrWithAFailedOneASeekIsUnavailable() = runTest {
        player.currentTrack = null
        assertEquals("standard_seek_unavailable", seek(1_000L).await())
        player.currentTrack = Any()
        player.state = StandardSeekPlayerState.FAILED
        assertEquals("standard_seek_unavailable", seek(1_000L).await())
        assertEquals(emptyList<String>(), player.calls)
    }

    @Test
    fun aTrackThatFailsWhileSeekingIsUnavailable() = runTest {
        val seek = seek(1_000L)
        runCurrent()
        player.change(StandardSeekPlayerState.FAILED)
        assertEquals("standard_seek_unavailable", seek.await())
    }

    @Test
    fun aStoppedTrackIsLoadedAgainPausedThenSought() = runTest {
        player.state = StandardSeekPlayerState.STOPPED
        val seek = seek(1_000L)
        runCurrent()
        assertEquals(listOf("reload", "seek 1000"), player.calls)
        player.change(StandardSeekPlayerState.SETTLED)
        assertEquals("ok", seek.await())
    }

    @Test
    fun aPlayerStoppedDuringASeekCancelsIt() = runTest {
        val seek = seek(1_000L)
        runCurrent()
        player.change(StandardSeekPlayerState.STOPPED)
        assertEquals("standard_seek_cancelled", seek.await())
    }

    @Test
    fun aReloadDoesNotLetALaterSeekOvertake() = runTest {
        seek(1_000L)
        val second = seek(2_000L)
        val third = seek(3_000L)
        runCurrent()
        // The second seek reloads the stopped track; the player reports it at once.
        player.change(StandardSeekPlayerState.STOPPED)
        runCurrent()
        assertEquals(listOf("seek 1000", "reload", "seek 2000"), player.calls)
        player.change(StandardSeekPlayerState.SETTLED)
        assertEquals("ok", second.await())
        player.change(StandardSeekPlayerState.SETTLED)
        assertEquals("ok", third.await())
    }

    @Test
    fun aCallerThatLeavesGivesUpItsTurn() = runTest {
        supervisorScope {
            val first = seek(1_000L)
            val second = seek(2_000L)
            val third = seek(3_000L)
            runCurrent()
            second.cancel()
            runCurrent()
            player.change(StandardSeekPlayerState.SETTLED)
            assertEquals("ok", first.await())
            assertEquals(listOf("seek 1000", "seek 3000"), player.calls)
            player.change(StandardSeekPlayerState.SETTLED)
            assertEquals("ok", third.await())
        }
    }
}
