package com.doublesymmetry.trackplayer.service

import com.doublesymmetry.kotlinaudio.models.AudioPlayerState
import com.doublesymmetry.kotlinaudio.models.MediaType
import com.doublesymmetry.kotlinaudio.models.RepeatMode
import com.doublesymmetry.trackplayer.model.Track
import com.doublesymmetry.trackplayer.model.TrackAudioItem
import com.doublesymmetry.trackplayer.utils.RejectionException
import com.google.android.exoplayer2.Player
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The wait for playback to start (`playStartTimeoutMs`): the real orchestrator and the real
 * [PlayStartGate], on a fake player that starts only when the test says so.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayStartWaitTest {
    /** The result of a command that must be over by now (awaiting it would move the time on). */
    private suspend fun TestScope.code(command: Deferred<Unit>): String {
        runCurrent()
        assertTrue("The command is still waiting.", command.isCompleted)
        return try {
            command.await()
            "ok"
        } catch (error: RejectionException) {
            error.code
        }
    }

    @Test
    fun keysAndDefaultsAreThoseOfIOS() {
        assertEquals("playStartTimeoutMs", PLAY_START_TIMEOUT_KEY)
        assertEquals(8_000L, DEFAULT_PLAY_START_TIMEOUT_MS)
        assertEquals("standardSeekTimeoutMs", STANDARD_SEEK_TIMEOUT_KEY)
        assertEquals(25_000L, DEFAULT_STANDARD_SEEK_TIMEOUT_MS)
        for (default in listOf(DEFAULT_PLAY_START_TIMEOUT_MS, DEFAULT_STANDARD_SEEK_TIMEOUT_MS)) {
            val setting = TimeoutSetting(default)
            for (invalid in listOf(null, "9000", true, 0.0, -1.0, 0.5, Double.NaN, 2_147_483_647.0)) {
                assertFalse("$invalid", setting.apply(invalid))
                assertEquals(default, setting.milliseconds)
            }
            assertTrue(setting.apply(1_500.0))
            assertFalse(setting.apply("9000"))
            assertEquals(1_500L, setting.milliseconds)
        }
    }

    @Test
    fun aPlayThatNeverStartsFailsAtItsTotalLimitPaused() = runTest {
        val rig = Rig(this)
        rig.orchestrator.playStartTimeoutMs = { 3_000L }
        rig.pausedOnFirstTrack()
        rig.a.starts = false
        rig.delegate.states.clear()
        supervisorScope {
            val play = async { rig.orchestrator.play() }
            runCurrent()
            assertEquals(AndroidPlaybackOrchestratorState.LOADING, rig.orchestrator.state)
            assertTrue(rig.orchestrator.playWhenReady)
            advanceTimeBy(2_999L)
            runCurrent()
            assertFalse(play.isCompleted)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals("crossfade_play_start_timeout", this@runTest.code(play))
        }
        assertEquals(AndroidPlaybackOrchestratorState.PAUSED, rig.orchestrator.state)
        assertFalse(rig.orchestrator.playWhenReady)
        assertFalse(rig.a.playWhenReady)
        assertTrue(rig.a.failed)
        assertEquals(listOf(AudioPlayerState.LOADING, AudioPlayerState.PAUSED), rig.delegate.states)
        rig.orchestrator.release()
    }

    @Test
    fun theDefaultLimitIsEightSeconds() = runTest {
        val rig = Rig(this)
        rig.pausedOnFirstTrack()
        rig.a.starts = false
        supervisorScope {
            val play = async { rig.orchestrator.play() }
            advanceTimeBy(7_999L)
            runCurrent()
            assertFalse(play.isCompleted)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals("crossfade_play_start_timeout", this@runTest.code(play))
        }
        rig.orchestrator.release()
    }

    @Test
    fun aSlowStartPlaysAndTheNextWaitUsesTheChangedValue() = runTest {
        val rig = Rig(this)
        var setting = 5_000L
        rig.orchestrator.playStartTimeoutMs = { setting }
        rig.pausedOnFirstTrack()
        rig.a.starts = false
        supervisorScope {
            val play = async { rig.orchestrator.play() }
            runCurrent()
            // As on iOS, the wait under way keeps the limit it started with.
            setting = 1_000L
            advanceTimeBy(4_000L)
            runCurrent()
            assertFalse(play.isCompleted)
            rig.a.starts = true
            advanceTimeBy(100L)
            assertEquals("ok", this@runTest.code(play))
            assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
            rig.orchestrator.pause()
            rig.a.starts = false
            val next = async { rig.orchestrator.play() }
            advanceTimeBy(999L)
            runCurrent()
            assertFalse(next.isCompleted)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals("crossfade_play_start_timeout", this@runTest.code(next))
        }
        rig.orchestrator.release()
    }

    @Test
    fun aPlayerErrorDuringTheWaitFailsAtOnce() = runTest {
        val rig = Rig(this)
        rig.delegate.errorsExpected = true
        rig.pausedOnFirstTrack()
        rig.a.starts = false
        supervisorScope {
            val play = async { rig.orchestrator.play() }
            advanceTimeBy(500L)
            rig.a.error = "no network"
            advanceTimeBy(25L)
            runCurrent()
            assertTrue(play.isCompleted)
            assertEquals("crossfade_engine_error", this@runTest.code(play))
        }
        assertEquals(AndroidPlaybackOrchestratorState.PAUSED, rig.orchestrator.state)
        assertFalse(rig.orchestrator.playWhenReady)
        assertFalse(rig.a.playWhenReady)
        // The failure itself is told to JS once (an expired link gets renewed), as on the
        // standard player.
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(listOf(AndroidPlaybackOrchestrator.GENERIC_ENGINE_ERROR_CODE to "no network"), rig.delegate.errors)
        rig.orchestrator.release()
    }

    @Test
    fun aPauseOrStopDuringTheWaitCancelsIt() = runTest {
        for (stop in listOf(false, true)) {
            val rig = Rig(this)
            rig.pausedOnFirstTrack()
            rig.a.starts = false
            supervisorScope {
                val play = async { rig.orchestrator.play() }
                advanceTimeBy(1_000L)
                if (stop) rig.orchestrator.stop() else rig.orchestrator.pause()
                runCurrent()
                assertEquals("cancelled", this@runTest.code(play))
            }
            advanceTimeBy(20_000L)
            runCurrent()
            assertEquals(
                if (stop) AndroidPlaybackOrchestratorState.STOPPED else AndroidPlaybackOrchestratorState.PAUSED,
                rig.orchestrator.state
            )
            assertFalse(rig.orchestrator.playWhenReady)
            assertFalse(rig.a.failed)
            rig.orchestrator.release()
        }
    }

    @Test
    fun aSkipOrLoadDuringTheWaitCancelsItAndPlaysTheNewTrack() = runTest {
        for (load in listOf(false, true)) {
            val rig = Rig(this)
            rig.pausedOnFirstTrack()
            // Neither player starts: a skip to the next song plays it on the standby player, which
            // already holds it (time to sound, 2026-12-07).
            rig.a.starts = false
            rig.b.starts = false
            supervisorScope {
                val play = async { rig.orchestrator.play() }
                advanceTimeBy(1_000L)
                val newer = async {
                    if (load) rig.orchestrator.load(rig.items(1)[0]) else rig.orchestrator.skip(1)
                }
                runCurrent()
                assertEquals("cancelled", this@runTest.code(play))
                // The newer command waits for its own start, on its own limit.
                assertEquals(AndroidPlaybackOrchestratorState.LOADING, rig.orchestrator.state)
                advanceTimeBy(7_500L)
                runCurrent()
                assertFalse(newer.isCompleted)
                rig.a.starts = true
                rig.b.starts = true
                advanceTimeBy(25L)
                assertEquals("ok", this@runTest.code(newer))
            }
            assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
            assertTrue(rig.orchestrator.playWhenReady)
            rig.orchestrator.release()
        }
    }

    @Test
    fun aSkipOrLoadThatNeverStartsEndsPausedOnTheNewTrack() = runTest {
        for (load in listOf(false, true)) {
            val rig = Rig(this)
            rig.orchestrator.setQueue(rig.items(3))
            rig.orchestrator.play()
            runCurrent()
            // Neither player starts: the skip plays the next song on the standby player, which
            // already holds it (time to sound, 2026-12-07).
            rig.a.starts = false
            rig.b.starts = false
            supervisorScope {
                val command = async {
                    if (load) rig.orchestrator.load(rig.items(1)[0]) else rig.orchestrator.skip(1)
                }
                advanceTimeBy(8_000L)
                runCurrent()
                assertTrue(command.isCompleted)
                assertEquals("crossfade_play_start_timeout", this@runTest.code(command))
            }
            assertEquals(if (load) 0 else 1, rig.orchestrator.currentIndex)
            assertEquals(AndroidPlaybackOrchestratorState.PAUSED, rig.orchestrator.state)
            assertFalse(rig.orchestrator.playWhenReady)
            rig.orchestrator.release()
        }
    }

    @Test
    fun aPlayWhileAlreadyPlayingWaitsForNothing() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(1))
        rig.orchestrator.play()
        runCurrent()
        // The song buffers halfway: a second play must neither wait nor pause it.
        rig.a.starts = false
        val play = async { rig.orchestrator.play() }
        runCurrent()
        assertTrue(play.isCompleted)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
        assertTrue(rig.a.playWhenReady)
        rig.orchestrator.release()
    }

    @Test
    fun aSeekWaitsForNoStart() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(1))
        rig.orchestrator.play()
        runCurrent()
        rig.a.starts = false
        val seek = async { rig.orchestrator.seekTo(5_000L) }
        runCurrent()
        assertTrue(seek.isCompleted)
        assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
        rig.orchestrator.release()
    }

    @Test
    fun aQueueChangeOrBackendSwitchDuringTheWaitPausesTheLoadedTrack() = runTest {
        for (switch in listOf(false, true)) {
            val rig = Rig(this)
            rig.orchestrator.setQueue(rig.items(2))
            rig.orchestrator.play()
            rig.orchestrator.seekTo(5_000L)
            rig.orchestrator.pause()
            rig.a.starts = false
            supervisorScope {
                val play = async { rig.orchestrator.play() }
                advanceTimeBy(100L)
                if (switch) rig.orchestrator.settleActiveTransition()
                else rig.orchestrator.setQueue(rig.lastItems + rig.items(1))
                runCurrent()
                assertEquals("cancelled", this@runTest.code(play))
            }
            assertEquals(AndroidPlaybackOrchestratorState.PAUSED, rig.orchestrator.state)
            assertFalse(rig.orchestrator.playWhenReady)
            assertFalse(rig.a.playWhenReady)
            assertEquals(5_000L, rig.orchestrator.positionMs)
            rig.orchestrator.release()
        }
    }

    @Test
    fun aLostAudioFocusIsAPauseNotATimeout() = runTest {
        val rig = Rig(this)
        rig.pausedOnFirstTrack()
        rig.a.starts = false
        supervisorScope {
            val play = async { rig.orchestrator.play() }
            advanceTimeBy(100L)
            rig.a.playWhenReady = false // ExoPlayer itself, on a permanent loss.
            advanceTimeBy(25L)
            runCurrent()
            assertTrue(play.isCompleted)
            assertEquals("cancelled", this@runTest.code(play))
        }
        assertEquals(AndroidPlaybackOrchestratorState.PAUSED, rig.orchestrator.state)
        assertFalse(rig.orchestrator.playWhenReady)
        assertFalse(rig.a.failed)
        rig.orchestrator.release()
    }

    @Test
    fun aMomentaryFocusLossKeepsThePlayRequest() = runTest {
        val rig = Rig(this)
        rig.pausedOnFirstTrack()
        rig.a.starts = false
        val play = async { rig.orchestrator.play() }
        advanceTimeBy(100L)
        rig.a.suppressed = true
        advanceTimeBy(25L)
        runCurrent()
        assertTrue(play.isCompleted)
        advanceTimeBy(20_000L)
        assertTrue(rig.orchestrator.playWhenReady)
        assertTrue(rig.a.playWhenReady)
        rig.orchestrator.release()
    }

    @Test
    fun aTrackThatAlreadyEndedDidStart() = runTest {
        val rig = Rig(this)
        rig.pausedOnFirstTrack()
        rig.a.starts = false
        val play = async { rig.orchestrator.play() }
        advanceTimeBy(100L)
        rig.a.ended = true
        advanceTimeBy(25L)
        runCurrent()
        assertTrue(play.isCompleted)
        assertFalse(rig.a.failed)
        rig.orchestrator.release()
    }

    @Test
    fun aPauseThenPlayDuringANaturalAdvanceIsNotUndoneByItsLateTimeout() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(2))
        rig.orchestrator.play()
        runCurrent()
        // The song ends; the next one loads but does not start.
        rig.a.ended = true
        rig.a.starts = false
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1, rig.orchestrator.currentIndex)
        assertEquals(AndroidPlaybackOrchestratorState.LOADING, rig.orchestrator.state)

        // Between two looks of the wait (25 ms): only its own cancellation can tell it.
        rig.orchestrator.pause()
        val play = async { rig.orchestrator.play() }
        runCurrent()
        // Past the first wait's limit, within the new one's.
        advanceTimeBy(7_500L)
        rig.a.starts = true
        advanceTimeBy(25L)
        runCurrent()
        assertTrue(play.isCompleted)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
        assertTrue(rig.orchestrator.playWhenReady)
        assertFalse(rig.a.failed)
        rig.orchestrator.release()
    }

    @Test
    fun theEndOfTheQueueNoLongerMeansToPlay() = runTest {
        // Same as the standard player and iOS: at the end of the last song the player is ended and
        // playWhenReady is false (smart-music-player e2e ORDER-REPEAT-OFF).
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(1))
        rig.orchestrator.play()
        runCurrent()
        rig.a.ended = true
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(AndroidPlaybackOrchestratorState.ENDED, rig.orchestrator.state)
        assertFalse(rig.orchestrator.playWhenReady)
        rig.orchestrator.release()
    }

    @Test
    fun repeatOneStartsTheSameSongAgainAtItsEnd() = runTest {
        // As the standard player: with repeat one the end of a song starts it again from 0
        // instead of moving on (smart-music-player e2e ORDER-REPEAT-ONE).
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(2))
        rig.orchestrator.setRepeatMode(RepeatMode.ONE)
        rig.orchestrator.play()
        runCurrent()
        val preparesBefore = rig.a.prepares + rig.b.prepares
        rig.a.ended = true
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(0, rig.orchestrator.currentIndex)
        assertTrue(rig.orchestrator.playWhenReady)
        assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
        // The song was loaded again on the active engine, rather than left ended.
        assertTrue(rig.a.prepares + rig.b.prepares > preparesBefore)
        rig.orchestrator.release()
    }

    @Test
    fun aNaturalAdvanceThatNeverStartsEndsPaused() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(2))
        rig.orchestrator.play()
        runCurrent()
        rig.a.ended = true
        rig.a.starts = false
        advanceTimeBy(9_000L)
        runCurrent()
        assertEquals(1, rig.orchestrator.currentIndex)
        assertEquals(AndroidPlaybackOrchestratorState.PAUSED, rig.orchestrator.state)
        assertFalse(rig.orchestrator.playWhenReady)
        rig.orchestrator.release()
    }

    @Test
    fun anIncomingSongThatNeverPlaysLeavesTheOutgoingOneAlone() = runTest {
        val rig = Rig(this)
        rig.orchestrator.playStartTimeoutMs = { 2_000L }
        rig.orchestrator.setQueue(rig.items(2))
        rig.orchestrator.play()
        runCurrent()
        rig.delegate.reset()
        rig.b.starts = false
        supervisorScope {
            val fade = async { rig.orchestrator.crossFade(1_000.0, 20.0, 1.0, 0.0) }
            advanceTimeBy(1_999L)
            runCurrent()
            assertFalse(fade.isCompleted)
            // Nothing is announced before the incoming song plays.
            assertEquals(0, rig.orchestrator.currentIndex)
            assertEquals(listOf("scheduled" to null), rig.delegate.crossfades)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals("crossfade_play_start_timeout", this@runTest.code(fade))
        }
        assertEquals(listOf("scheduled" to null, "error" to "crossfade_start_failed"), rig.delegate.crossfades)
        assertEquals(0, rig.orchestrator.currentIndex)
        assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
        assertTrue(rig.orchestrator.playWhenReady)
        assertTrue(rig.a.playWhenReady)
        assertEquals(1f, rig.a.currentVolume)
        assertFalse(rig.b.playWhenReady)
        // No fade is left behind: a pause keeps the song, and a new fade can be armed.
        rig.b.starts = true
        val again = async { rig.orchestrator.crossFade(1_000.0, 20.0, 1.0, 0.0) }
        runCurrent()
        assertEquals(1, rig.orchestrator.currentIndex)
        advanceTimeBy(3_000L)
        assertEquals("ok", this@runTest.code(again))
        rig.orchestrator.release()
    }

    @Test
    fun aFailedIncomingSongDoesNotMovePauseToTheOtherPlayer() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(3))
        rig.orchestrator.play()
        runCurrent()
        rig.b.starts = false
        supervisorScope {
            val fade = async { rig.orchestrator.crossFade(1_000.0, 20.0, 1.0, 0.0) }
            advanceTimeBy(100L)
            rig.b.error = "gone"
            advanceTimeBy(25L)
            runCurrent()
            assertEquals("crossfade_engine_error", this@runTest.code(fade))
        }
        rig.b.error = null
        // The outgoing song reaches its end and the next one starts alone on the same player.
        rig.a.ended = true
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(1, rig.orchestrator.currentIndex)
        rig.a.position = 7_000L
        rig.orchestrator.pause()
        assertEquals(7_000L, rig.orchestrator.positionMs)
        rig.orchestrator.release()
    }

    @Test
    fun aPauseOrSkipDuringTheIncomingWaitCancelsTheFade() = runTest {
        for (skip in listOf(false, true)) {
            val rig = Rig(this)
            rig.orchestrator.setQueue(rig.items(3))
            rig.orchestrator.play()
            runCurrent()
            rig.delegate.reset()
            rig.b.starts = false
            supervisorScope {
                val fade = async { rig.orchestrator.crossFade(1_000.0, 20.0, 1.0, 0.0) }
                advanceTimeBy(500L)
                if (skip) rig.orchestrator.skip(2) else rig.orchestrator.pause()
                runCurrent()
                assertEquals("cancelled", this@runTest.code(fade))
            }
            advanceTimeBy(20_000L)
            runCurrent()
            assertEquals(
                listOf("scheduled" to null, "cancelled" to if (skip) "superseded" else "pause"),
                rig.delegate.crossfades
            )
            assertEquals(if (skip) 2 else 0, rig.orchestrator.currentIndex)
            assertEquals(
                if (skip) AndroidPlaybackOrchestratorState.PLAYING_SINGLE else AndroidPlaybackOrchestratorState.PAUSED,
                rig.orchestrator.state
            )
            assertEquals(skip, rig.orchestrator.playWhenReady)
            rig.orchestrator.release()
        }
    }

    @Test
    fun anOutgoingSongThatEndsDuringTheIncomingWaitCancelsTheFade() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(3))
        rig.orchestrator.play()
        runCurrent()
        rig.delegate.reset()
        rig.b.starts = false
        supervisorScope {
            val fade = async { rig.orchestrator.crossFade(1_000.0, 20.0, 1.0, 0.0) }
            advanceTimeBy(100L)
            rig.a.ended = true
            // The next song starts alone, which resets the incoming player.
            advanceTimeBy(500L)
            assertEquals("cancelled", this@runTest.code(fade))
        }
        assertEquals(listOf("scheduled" to null, "cancelled" to "engine_reset"), rig.delegate.crossfades)
        assertEquals(1, rig.orchestrator.currentIndex)
        assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
        rig.orchestrator.release()
    }

    @Test
    fun theFallbackOfAStalledFadeThatNeverStartsEndsPausedWithOneError() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(2))
        rig.orchestrator.play()
        runCurrent()
        rig.delegate.reset()
        supervisorScope {
            // The fake's position never moves: the fade falls back to the target alone.
            val fade = async { rig.orchestrator.crossFade(5_000.0, 20.0, 1.0, 0.0) }
            advanceTimeBy(1_000L)
            rig.a.starts = false
            advanceTimeBy(11_000L)
            runCurrent()
            assertEquals("crossfade_play_start_timeout", this@runTest.code(fade))
        }
        assertEquals(listOf("incoming_stalled"), rig.delegate.crossfades.filter { it.first == "error" }.map { it.second })
        assertEquals(AndroidPlaybackOrchestratorState.PAUSED, rig.orchestrator.state)
        assertFalse(rig.orchestrator.playWhenReady)
        rig.orchestrator.release()
    }

    // updateMetadataForTrack: the backend replaces the item, then sets the queue.
    @Test
    fun aMetadataUpdateDuringAStartKeepsPlaying() = runTest {
        val rig = Rig(this)
        rig.pausedOnFirstTrack()
        val items = rig.lastItems
        rig.a.starts = false
        supervisorScope {
            val play = async { rig.orchestrator.play() }
            advanceTimeBy(100L)
            val replaced = TrackAudioItem(track = items[1].track, type = MediaType.DEFAULT, audioUrl = items[1].audioUrl, title = "New title", duration = 60_000L)
            rig.orchestrator.setQueue(listOf(items[0], replaced, items[2]))
            rig.a.starts = true
            advanceTimeBy(100L)
            assertEquals("ok", this@runTest.code(play))
        }
        assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
        assertTrue(rig.orchestrator.playWhenReady)
        rig.orchestrator.release()
    }

    @Test
    fun theSameQueueDuringAStartKeepsPlaying() = runTest {
        val rig = Rig(this)
        rig.pausedOnFirstTrack()
        rig.a.starts = false
        supervisorScope {
            val play = async { rig.orchestrator.play() }
            advanceTimeBy(100L)
            rig.orchestrator.setQueue(rig.lastItems)
            rig.a.starts = true
            advanceTimeBy(100L)
            assertEquals("ok", this@runTest.code(play))
        }
        rig.orchestrator.release()
    }

    @Test
    fun aMovedOrReplacedTrackDuringAStartPausesAsOnIOS() = runTest {
        for (move in listOf(false, true)) {
            val rig = Rig(this)
            rig.pausedOnFirstTrack()
            val items = rig.lastItems
            rig.a.starts = false
            supervisorScope {
                val play = async { rig.orchestrator.play() }
                advanceTimeBy(100L)
                rig.orchestrator.setQueue(
                    if (move) listOf(items[0], items[2], items[1]) else listOf(items[0], items[1], rig.items(1)[0])
                )
                assertEquals("cancelled", this@runTest.code(play))
            }
            assertEquals(AndroidPlaybackOrchestratorState.PAUSED, rig.orchestrator.state)
            rig.orchestrator.release()
        }
    }

    @Test
    fun aMetadataUpdateDuringTheIncomingWaitKeepsTheFade() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(3))
        rig.orchestrator.play()
        runCurrent()
        val items = rig.lastItems
        rig.b.starts = false
        supervisorScope {
            val fade = async { rig.orchestrator.crossFade(1_000.0, 20.0, 1.0, 0.0) }
            advanceTimeBy(100L)
            rig.orchestrator.setQueue(listOf(items[0], items[1].copy(title = "New title"), items[2]))
            rig.b.starts = true
            advanceTimeBy(100L)
            runCurrent()
            assertEquals(1, rig.orchestrator.currentIndex)
            assertEquals(AndroidPlaybackOrchestratorState.CROSSFADING, rig.orchestrator.state)
            advanceTimeBy(2_000L)
            assertEquals("ok", this@runTest.code(fade))
        }
        rig.orchestrator.release()
    }

    @Test
    fun aMetadataUpdateDuringAStartShowsTheNewTitle() = runTest {
        val rig = Rig(this)
        rig.pausedOnFirstTrack()
        val items = rig.lastItems
        rig.a.starts = false
        supervisorScope {
            val play = async { rig.orchestrator.play() }
            advanceTimeBy(100L)
            rig.orchestrator.setQueue(listOf(items[0].copy(title = "New title"), items[1], items[2]))
            assertEquals("New title", rig.delegate.lastTitle)
            rig.a.starts = true
            advanceTimeBy(100L)
            assertEquals("ok", this@runTest.code(play))
        }
        assertEquals("New title", rig.orchestrator.snapshot().currentItem?.title)
        rig.orchestrator.release()
    }

    // Djeeloo (2026-12-28, parity row XF-META-01): a change of metadata alone no longer loads the
    // next song again (iOS never did); it stays the prepared one, with its new title.
    @Test
    fun onceTheIncomingWaitIsOverAMetadataUpdateKeepsTheNextSong() = runTest {
        val rig = Rig(this)
        rig.orchestrator.playStartTimeoutMs = { 2_000L }
        rig.orchestrator.setQueue(rig.items(3))
        rig.orchestrator.play()
        runCurrent()
        val items = rig.lastItems
        rig.b.starts = false
        supervisorScope {
            val fade = async { rig.orchestrator.crossFade(1_000.0, 20.0, 1.0, 0.0) }
            advanceTimeBy(2_000L)
            assertEquals("crossfade_play_start_timeout", this@runTest.code(fade))
        }
        val preparesBefore = rig.b.prepares
        val renamed = items[1].copy(title = "New title")
        rig.orchestrator.setQueue(listOf(items[0], renamed, items[2]))
        runCurrent()
        assertTrue(rig.b.isPreparedFor(renamed))
        assertEquals(preparesBefore, rig.b.prepares)
        rig.orchestrator.release()
    }

    @Test
    fun aFadeFromASongWhosePlayerFailedGoesToTheNextSong() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(3))
        rig.orchestrator.play()
        runCurrent()
        // The failed outgoing song is not loaded again: that could only delay or stop the fade.
        rig.a.error = "no network"
        val loadsOnA = rig.a.prepares
        rig.orchestrator.crossFadePrepare()
        val fade = async { rig.orchestrator.crossFade(1_000.0, 20.0, 1.0, 0.0) }
        advanceTimeBy(3_000L)
        assertEquals("ok", this@runTest.code(fade))
        // Counted, not only read from the error left set: a real engine's load clears its error
        // (Greptile on PR 29, after play started reloading a failed song).
        assertEquals(loadsOnA, rig.a.prepares)
        assertEquals(1, rig.orchestrator.currentIndex)
        assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
        assertTrue(rig.b.isPlaying)
        assertEquals("no network", rig.a.error)
        rig.orchestrator.release()
    }

    @Test
    fun aFadeFromAFailedSongWhoseNextSongNeverPlaysEndsInErrorNotLoading() = runTest {
        val rig = Rig(this)
        rig.delegate.errorsExpected = true
        rig.orchestrator.setQueue(rig.items(3))
        rig.orchestrator.play()
        runCurrent()
        rig.a.error = "no network"
        rig.b.starts = false
        rig.delegate.reset()
        supervisorScope {
            val fade = async { rig.orchestrator.crossFade(1_000.0, 20.0, 1.0, 0.0) }
            advanceTimeBy(9_000L)
            assertEquals("crossfade_play_start_timeout", this@runTest.code(fade))
        }
        // The fade never leaves the player loading, which would stop it for good.
        assertFalse(rig.delegate.states.contains(AudioPlayerState.LOADING))
        // Not left loading by the fade. Once the fade is over, the song's own failure is
        // reported and the player stops in error, as the standard player does (Dan 2026-12-30:
        // one player for every mode); before, it stayed "playing" in silence.
        assertEquals(AndroidPlaybackOrchestratorState.ERROR, rig.orchestrator.state)
        assertEquals(listOf(AndroidPlaybackOrchestrator.GENERIC_ENGINE_ERROR_CODE to "no network"), rig.delegate.errors)
        // A play loads the failed song again (the engine's error stays set until then) and it
        // plays on.
        val loadsOnA = rig.a.prepares
        rig.a.clearErrorOnPrepare = true
        rig.orchestrator.play()
        runCurrent()
        assertEquals(loadsOnA + 1, rig.a.prepares)
        assertEquals(0, rig.orchestrator.currentIndex)
        assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
        rig.orchestrator.release()
    }

    // One player for every mode (Dan 2026-12-30): the crossfade player now reports a song that
    // cannot play, as the standard player does, from every path.
    @Test
    fun aNaturalAdvanceIntoASongThatFailsReportsItAsTheCurrentSong() = runTest {
        val rig = Rig(this)
        rig.delegate.errorsExpected = true
        rig.orchestrator.setQueue(rig.items(3))
        rig.orchestrator.play()
        runCurrent()
        rig.a.failNextPrepare = "Response code: 403"
        rig.b.failNextPrepare = "Response code: 403"
        rig.a.ended = true
        advanceTimeBy(1_000L)
        runCurrent()
        // The failing song is the current one, so the app renews its link, not the ended one's.
        assertEquals(1, rig.orchestrator.currentIndex)
        assertEquals(AndroidPlaybackOrchestratorState.ERROR, rig.orchestrator.state)
        assertEquals(listOf(AndroidPlaybackOrchestrator.GENERIC_ENGINE_ERROR_CODE to "Response code: 403"), rig.delegate.errors)
        rig.orchestrator.release()
    }

    @Test
    fun aSeekOnASongThatFailedEndsInErrorAgainWithoutASecondReport() = runTest {
        val rig = Rig(this)
        rig.delegate.errorsExpected = true
        rig.orchestrator.setQueue(rig.items(2))
        rig.orchestrator.play()
        runCurrent()
        rig.a.error = "Response code: 403"
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(AndroidPlaybackOrchestratorState.ERROR, rig.orchestrator.state)

        rig.orchestrator.seekTo(10_000L)
        advanceTimeBy(300L)
        runCurrent()

        assertEquals(AndroidPlaybackOrchestratorState.ERROR, rig.orchestrator.state)
        assertEquals(1, rig.delegate.errors.size)
        rig.orchestrator.release()
    }

    @Test
    fun aSongFailingWhilePausedIsReportedAndStaysPaused() = runTest {
        val rig = Rig(this)
        rig.delegate.errorsExpected = true
        rig.pausedOnFirstTrack()
        rig.a.error = "Response code: 403"
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(AndroidPlaybackOrchestratorState.PAUSED, rig.orchestrator.state)
        assertEquals(1, rig.delegate.errors.size)
        rig.orchestrator.release()
    }

    @Test
    fun aSongFailingDuringAnArmedFadeEndsTheFadeInErrorAndIsReportedOnce() = runTest {
        val rig = Rig(this)
        rig.delegate.errorsExpected = true
        rig.orchestrator.setQueue(rig.items(3))
        rig.orchestrator.play()
        runCurrent()
        rig.delegate.reset()
        supervisorScope {
            // Armed for a position the song never reaches here (the fake's position stands still).
            val fade = async { rig.orchestrator.crossFade(8_000.0, 20.0, 1.0, 50_000.0) }
            advanceTimeBy(1_000L)
            rig.a.error = "Response code: 403"
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals("crossfade_engine_error", this@runTest.code(fade))
        }
        assertEquals(listOf("error" to "crossfade_engine_error"), rig.delegate.crossfades.filter { it.first != "scheduled" && it.first != "preparing" })
        assertEquals(AndroidPlaybackOrchestratorState.ERROR, rig.orchestrator.state)
        assertEquals(1, rig.delegate.errors.size)
        rig.orchestrator.release()
    }

    @Test
    fun anExoPlayerErrorCodeReadsAsTheStandardPlayerSendsIt() {
        assertEquals("android-io-bad-http-status", playbackErrorCode("ERROR_CODE_IO_BAD_HTTP_STATUS"))
        assertEquals("android-unspecified", playbackErrorCode("ERROR_CODE_UNSPECIFIED"))
    }

    // One player for every mode (Dan 2026-12-30): with no fade armed, the next song, already
    // loaded on the other engine, starts right at the end of this one, with no reload.
    @Test
    fun theNextSongStartsOnItsLoadedEngineRightAtTheEndWithNoFadeArmed() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(3))
        rig.orchestrator.play()
        runCurrent()
        assertEquals(1, rig.b.prepares)
        val loadsOnB = rig.b.prepares

        rig.a.position = 59_500L
        advanceTimeBy(300L)
        runCurrent()
        assertEquals("armed, not started yet", 0, rig.orchestrator.currentIndex)
        rig.delegate.reset()
        rig.a.position = 59_970L
        advanceTimeBy(60L)
        runCurrent()

        assertEquals(1, rig.orchestrator.currentIndex)
        assertTrue(rig.b.playWhenReady)
        assertEquals("no reload", loadsOnB, rig.b.prepares)
        assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
        // The song that ends is not cut: it keeps playing its last ms on the other engine.
        assertTrue(rig.a.playWhenReady)
        // The end the monitor sees afterwards does not move on a second time.
        rig.a.ended = true
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(1, rig.orchestrator.currentIndex)
        assertEquals("one track change, from the first song", 1, rig.delegate.trackChanges.count { it == (1 to 0) })
        assertFalse("no loading state at the handover", AudioPlayerState.LOADING in rig.delegate.states)
        rig.orchestrator.release()
    }

    // Codex (PR #39): the song after next loads once the outgoing song is over, not near the end
    // as after a fade (that wait was media time on a wall clock: too late at a higher rate).
    @Test
    fun theSongAfterNextLoadsSoonAfterASeamlessAdvance() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(3))
        rig.orchestrator.play()
        runCurrent()
        rig.a.position = 59_500L
        advanceTimeBy(300L)
        runCurrent()
        rig.a.position = 59_970L
        advanceTimeBy(60L)
        runCurrent()
        assertEquals(1, rig.orchestrator.currentIndex)

        advanceTimeBy(2_000L)
        runCurrent()

        assertTrue(rig.a.isPreparedFor(rig.lastItems[2]))
        rig.orchestrator.release()
    }

    // Codex (PR #39): repeat turned off during the last second of the last song ends the queue;
    // the advance armed while repeat was on does not start the first song.
    @Test
    fun repeatTurnedOffDuringTheWaitDropsTheSeamlessAdvance() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setRepeatMode(RepeatMode.ALL)
        rig.orchestrator.setQueue(rig.items(2))
        rig.orchestrator.play()
        runCurrent()
        rig.orchestrator.skip(1)
        runCurrent()
        val active = if (rig.a.playWhenReady) rig.a else rig.b
        val standby = if (active === rig.a) rig.b else rig.a
        advanceTimeBy(2_000L)
        runCurrent()
        assertTrue("first song loaded as the next one", standby.isPreparedFor(rig.lastItems[0]))
        active.position = 59_500L
        advanceTimeBy(300L)
        runCurrent()

        rig.orchestrator.setRepeatMode(RepeatMode.OFF)
        active.position = 59_990L
        advanceTimeBy(100L)
        runCurrent()

        assertEquals(1, rig.orchestrator.currentIndex)
        assertFalse(standby.playWhenReady)
        rig.orchestrator.release()
    }

    @Test
    fun repeatOneChosenDuringTheWaitDropsTheSeamlessAdvance() = runTest {
        // An advance armed for the next song must not run once repeat one is chosen: the end then
        // restarts this song (review of fork PR 42).
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(2))
        rig.orchestrator.play()
        runCurrent()
        advanceTimeBy(2_000L)
        runCurrent()
        assertTrue("second song loaded as the next one", rig.b.isPreparedFor(rig.lastItems[1]))
        rig.a.position = 59_500L
        advanceTimeBy(300L)
        runCurrent()

        rig.orchestrator.setRepeatMode(RepeatMode.ONE)
        rig.a.position = 59_990L
        advanceTimeBy(100L)
        runCurrent()

        assertEquals(0, rig.orchestrator.currentIndex)
        assertFalse(rig.b.playWhenReady)
        rig.orchestrator.release()
    }

    @Test
    fun aSeekBackBeforeTheEndDropsTheSeamlessAdvance() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(3))
        rig.orchestrator.play()
        runCurrent()
        rig.a.position = 59_500L
        advanceTimeBy(300L)
        runCurrent()

        rig.orchestrator.seekTo(10_000L)
        advanceTimeBy(2_000L)
        runCurrent()

        assertEquals(0, rig.orchestrator.currentIndex)
        assertFalse(rig.b.playWhenReady)
        rig.orchestrator.release()
    }

    @Test
    fun aLeadAboveItsBoundDoesNotStartTheNextSongEarly() = runTest {
        val rig = Rig(this)
        rig.orchestrator.seamlessStartLeadMs = { 5_000L }
        rig.orchestrator.setQueue(rig.items(3))
        rig.orchestrator.play()
        runCurrent()
        rig.a.position = 59_100L
        advanceTimeBy(300L)
        runCurrent()
        assertEquals("900 ms left, lead bounded to 500 ms", 0, rig.orchestrator.currentIndex)

        rig.a.position = 59_550L
        advanceTimeBy(60L)
        runCurrent()
        assertEquals(1, rig.orchestrator.currentIndex)
        rig.orchestrator.release()
    }

    @Test
    fun aPauseBeforeTheEndDropsTheSeamlessAdvance() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(3))
        rig.orchestrator.play()
        runCurrent()
        rig.a.position = 59_500L
        advanceTimeBy(300L)
        runCurrent()

        rig.orchestrator.pause()
        rig.a.position = 59_990L
        advanceTimeBy(500L)
        runCurrent()

        assertEquals(0, rig.orchestrator.currentIndex)
        assertFalse(rig.b.playWhenReady)
        rig.orchestrator.release()
    }

    @Test
    fun anArmedFadeOwnsTheEndOfTheSong() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(3))
        rig.orchestrator.play()
        runCurrent()
        supervisorScope {
            val fade = async { rig.orchestrator.crossFade(8_000.0, 20.0, 1.0, 59_990.0) }
            advanceTimeBy(100L)
            rig.a.position = 59_970L
            advanceTimeBy(600L)
            runCurrent()
            assertEquals(0, rig.orchestrator.currentIndex)
            assertFalse(rig.b.playWhenReady)
            fade.cancel()
        }
        rig.orchestrator.release()
    }

    // Time to sound (2026-12-07): a tap on the next song, already preloaded on the standby
    // player, reset both players and loaded it again (about 100 ms on the emulator). The ready
    // standby now becomes the active player, as at the end of a crossfade, with no new load.
    @Test
    fun aSkipToThePreloadedSongPlaysItWithoutLoadingItAgain() = runTest {
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(3))
        rig.orchestrator.play()
        runCurrent()
        assertTrue("The next song is preloaded.", rig.b.isPreparedFor(rig.lastItems[1]))
        val loadsBefore = rig.a.prepares + rig.b.prepares
        rig.orchestrator.skip(1)
        runCurrent()
        // One load only: the outgoing player (a) preloading song 2, nothing for song 1.
        assertEquals(loadsBefore + 1, rig.a.prepares + rig.b.prepares)
        assertTrue("The preloaded player plays the song.", rig.b.isPlaying)
        assertFalse(rig.a.playWhenReady)
        assertEquals(1, rig.orchestrator.currentIndex)
        assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
        // The outgoing player now preloads the song after it.
        assertTrue(rig.a.isPreparedFor(rig.lastItems[2]))

        // A song the standby does not hold (it now holds the song after the new one) loads.
        val loadsOnA = rig.a.prepares
        val loadsOnB = rig.b.prepares
        rig.orchestrator.skip(0)
        runCurrent()
        // The active player (b) loads song 0, then the standby (a) preloads song 1.
        assertEquals(loadsOnB + 1, rig.b.prepares)
        assertTrue(rig.b.isPreparedFor(rig.lastItems[0]))
        assertTrue(rig.b.isPlaying)
        assertEquals(loadsOnA + 1, rig.a.prepares)
        assertEquals(0, rig.orchestrator.currentIndex)
        rig.orchestrator.release()
    }

    @Test
    fun aSkipToTheSongAlreadyPlayingGoesBackToItsStartWithoutLoadingItAgain() = runTest {
        // Time to sound (2026-12-07): replaying the same song used to reset both players and load
        // it again; the active player already holds it, so going back to the start is enough.
        for (paused in listOf(false, true)) {
            val rig = Rig(this)
            rig.orchestrator.setQueue(rig.items(3))
            rig.orchestrator.play()
            runCurrent()
            if (paused) rig.orchestrator.pause()
            rig.a.seekTo(4_000L, 0L, null)
            val loadsBefore = rig.a.prepares + rig.b.prepares
            rig.orchestrator.skip(0)
            runCurrent()
            assertEquals("No load for the song already held, nor for the next one", loadsBefore, rig.a.prepares + rig.b.prepares)
            assertEquals(0L, rig.a.positionMs)
            assertTrue(rig.a.isPreparedFor(rig.lastItems[0]))
            assertTrue("The next song stays preloaded.", rig.b.isPreparedFor(rig.lastItems[1]))
            assertEquals(0, rig.orchestrator.currentIndex)
            if (paused) {
                assertFalse(rig.a.playWhenReady)
                assertEquals(AndroidPlaybackOrchestratorState.PAUSED, rig.orchestrator.state)
            } else {
                assertTrue(rig.a.isPlaying)
                assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
            }
            rig.orchestrator.release()
        }
    }

    @Test
    fun aSkipAskedToPlayStartsTheSongWithoutASeparatePlay() = runTest {
        // Time to sound (2026-12-07): the app skipped, waited, then called play(); the skip now
        // carries the play intent, so the song starts as soon as it is ready.
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(3))
        runCurrent()
        assertFalse(rig.orchestrator.playWhenReady)
        rig.orchestrator.skip(1, requestedPlay = true)
        runCurrent()
        assertTrue(rig.orchestrator.playWhenReady)
        assertEquals(1, rig.orchestrator.currentIndex)
        assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
        assertTrue(rig.a.isPlaying || rig.b.isPlaying)

        // Asked to load paused: the song already playing stops, at the asked song.
        rig.orchestrator.skip(1, requestedPlay = false)
        runCurrent()
        assertFalse(rig.orchestrator.playWhenReady)
        assertEquals(AndroidPlaybackOrchestratorState.PAUSED, rig.orchestrator.state)
        assertFalse(rig.a.isPlaying || rig.b.isPlaying)
        rig.orchestrator.release()
    }

    @Test
    fun aSkipAskedToPlaySetsTheIntentFromItsStartAndKeepsItWhenTheLoadIsSuperseded() = runTest {
        // Same rule as iOS: the intent is published during the load and a later skip without an
        // intent (lock-screen next) keeps it.
        val rig = Rig(this)
        rig.pausedOnFirstTrack()
        runCurrent()
        rig.a.starts = false
        rig.b.starts = false
        supervisorScope {
            val first = async { rig.orchestrator.skip(1, requestedPlay = true) }
            runCurrent()
            assertTrue(rig.orchestrator.playWhenReady)
            rig.a.starts = true
            rig.b.starts = true
            val second = async { rig.orchestrator.skip(2) }
            runCurrent()
            advanceTimeBy(25L)
            runCurrent()
            runCatching { first.await() }
            second.await()
        }
        assertTrue(rig.orchestrator.playWhenReady)
        assertEquals(2, rig.orchestrator.currentIndex)
        assertEquals(AndroidPlaybackOrchestratorState.PLAYING_SINGLE, rig.orchestrator.state)
        rig.orchestrator.release()
    }

    @Test
    fun theLockScreenFollowsAStallAndItsEnd() = runTest {
        // Same as iOS (IOSCrossfadeEngine.onPlayingChange): a stall mid-song and its end reach the
        // media surface without any orchestrator event, so the lock screen stops its clock, then
        // runs it again.
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(2))
        rig.orchestrator.play()
        runCurrent()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(AudioPlayerState.PLAYING, rig.delegate.snapshotStates.last())

        rig.a.buffering = true
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(AudioPlayerState.BUFFERING, rig.delegate.snapshotStates.last())

        rig.a.buffering = false
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(AudioPlayerState.PLAYING, rig.delegate.snapshotStates.last())
        rig.orchestrator.release()
    }

    @Test
    fun duringAFadeTheLockScreenFollowsTheIncomingSong() = runTest {
        // Like positionMs, the state shown during a fade is the incoming song's: a stall of the
        // outgoing song leaves the clock running, a stall of the incoming one stops it (as on iOS).
        val rig = Rig(this)
        rig.orchestrator.setQueue(rig.items(2))
        rig.orchestrator.play()
        runCurrent()
        supervisorScope {
            val fade = async { rig.orchestrator.crossFade(5_000.0, 20.0, 1.0, 0.0) }
            advanceTimeBy(200L)
            runCurrent()
            assertEquals(AndroidPlaybackOrchestratorState.CROSSFADING, rig.orchestrator.state)

            rig.a.buffering = true
            advanceTimeBy(500L)
            runCurrent()
            assertEquals(AudioPlayerState.PLAYING, rig.orchestrator.playbackState)

            rig.a.buffering = false
            rig.b.buffering = true
            advanceTimeBy(500L)
            runCurrent()
            assertEquals(AudioPlayerState.BUFFERING, rig.orchestrator.playbackState)
            assertEquals(AudioPlayerState.BUFFERING, rig.delegate.snapshotStates.last())

            rig.b.buffering = false
            advanceTimeBy(10_000L)
            this@runTest.code(fade)
        }
        rig.orchestrator.release()
    }

    private class Rig(private val scope: TestScope) {
        val delegate = Recorder()
        val a = Engine("engineA") { scope.currentTime }
        val b = Engine("engineB") { scope.currentTime }
        val orchestrator = AndroidPlaybackOrchestrator.forTesting(scope.backgroundScope, delegate, a, b)
        var lastItems: List<TrackAudioItem> = emptyList()

        suspend fun pausedOnFirstTrack() {
            orchestrator.setQueue(items(3))
            orchestrator.play()
            orchestrator.pause()
        }

        fun items(count: Int) = (0 until count).map { index ->
            TrackAudioItem(
                track = allocateTrack(),
                type = MediaType.DEFAULT,
                audioUrl = "https://example.invalid/$index.mp3",
                title = "Track $index",
                duration = 60_000L
            )
        }.also { lastItems = it }

        private fun allocateTrack(): Track {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val field = unsafeClass.getDeclaredField("theUnsafe")
            field.isAccessible = true
            val track = unsafeClass.getMethod("allocateInstance", Class::class.java)
                .invoke(field.get(null), Track::class.java) as Track
            // A queue id of its own, as a real track has.
            Track::class.java.getDeclaredField("queueId").apply { isAccessible = true }.setLong(track, nextQueueId++)
            return track
        }
    }

    private class Engine(override val name: String, nowMs: () -> Long) : AndroidCrossfadeEnginePort {
        private val gate = PlayStartGate(nowMs)
        private var preparedItem: TrackAudioItem? = null
        private var generation = 0
        var position = 0L
        private var volume = 0f

        /** Whether a player told to play does. */
        var starts = true
        var playWhenReady = false
        var suppressed = false
        var ended = false
        /** The player waits for data mid-song (a stall). */
        var buffering = false
        var error: String? = null
        var failed = false
        /** The next load fails with this error, as ExoPlayer does on an expired link. */
        var failNextPrepare: String? = null
        /** A load clears the error, as a real engine's does (off: tests keep a set error). */
        var clearErrorOnPrepare = false
        /** How many times this player loaded a song. */
        var prepares = 0

        override val positionMs get() = position
        override val durationMs get() = preparedItem?.duration ?: 0L
        override val bufferedMs get() = position
        override val isReady get() = preparedItem != null && error == null
        override val isPlaying get() = isReady && starts && playWhenReady && !ended
        override val playbackState
            get() = when {
                ended -> Player.STATE_ENDED
                preparedItem == null -> Player.STATE_IDLE
                buffering -> Player.STATE_BUFFERING
                else -> Player.STATE_READY
            }
        override val currentVolume get() = volume
        override val playerErrorMessage get() = error
        // By address, as the real engine compares its track key (the app's id, else the address).
        override fun isPreparedFor(item: TrackAudioItem) = preparedItem?.audioUrl == item.audioUrl
        override suspend fun prepare(item: TrackAudioItem, positionMs: Long, timeoutMs: Long, ticket: PlaybackOperationTicket?) {
            generation += 1
            prepares += 1
            ended = false
            playWhenReady = false
            preparedItem = item
            position = positionMs
            if (clearErrorOnPrepare) error = null
            failNextPrepare?.let { message ->
                failNextPrepare = null
                error = message
                throw RejectionException(message, "crossfade_engine_error")
            }
        }
        override fun play(rate: Float) { playWhenReady = true }
        override suspend fun awaitPlaying(timeoutMs: Long, ticket: PlaybackOperationTicket) {
            val started = generation
            gate.await(
                timeoutMs,
                ticket,
                observe = {
                    PlayStartObservation(
                        isCurrent = generation == started,
                        isPlaying = isPlaying,
                        hasEnded = ended,
                        playWhenReady = playWhenReady,
                        isSuppressed = suppressed,
                        errorMessage = error,
                        hasError = error != null
                    )
                },
                onFailed = {
                    playWhenReady = false
                    failed = true
                }
            )
        }
        override fun pause() { playWhenReady = false }
        override fun reset() {
            generation += 1
            preparedItem = null
            ended = false
            playWhenReady = false
            position = 0L
            volume = 0f
        }
        override fun release() = reset()
        override suspend fun seekTo(positionMs: Long, timeoutMs: Long, ticket: PlaybackOperationTicket?) { position = positionMs }
        override fun setVolume(value: Float) { volume = value }
        override fun setRate(value: Float) = Unit
    }

    private class Recorder : AndroidPlaybackOrchestratorDelegate {
        val states = mutableListOf<AudioPlayerState>()
        var lastTitle: String? = null
        val crossfades = mutableListOf<Pair<String, String?>>()
        fun reset() { states.clear(); crossfades.clear() }
        override fun onPlaybackStateChanged(state: AudioPlayerState) { states += state }
        /** Track changes told to JS, as (new index, previous index). */
        val trackChanges = mutableListOf<Pair<Int?, Int?>>()
        override fun onActiveTrackChanged(index: Int?, previousIndex: Int?, oldPositionMs: Long, previousItem: TrackAudioItem?) {
            trackChanges += index to previousIndex
        }
        override fun onQueueEnded(index: Int, positionMs: Long) = Unit
        override fun onCrossfadeState(
            state: String, fromIndex: Int, toIndex: Int, elapsedMs: Int?, fromVolume: Float?, toVolume: Float?, errorCode: String?
        ) { crossfades += state to errorCode }
        override fun onNowPlayingChanged(index: Int) = Unit
        /** Failures of the playing song reported to JS (reportActiveEngineFailure). */
        val errors = mutableListOf<Pair<String, String?>>()
        /**
         * Off by default: a timeout, a cancellation or a lost focus is not a failure of the song
         * and sends no playback-error. A test of a song that fails turns it on.
         */
        var errorsExpected = false
        override fun onPlaybackError(code: String, message: String?) {
            if (!errorsExpected) fail("Unexpected playback error: $code")
            errors += code to message
        }
        /** The playback state of each snapshot the media surface got, in order. */
        val snapshotStates = mutableListOf<AudioPlayerState>()
        override fun onSnapshotChanged(snapshot: AndroidPlaybackSnapshot) {
            lastTitle = snapshot.currentItem?.title
            snapshotStates += snapshot.playbackState
        }
    }

    private companion object {
        var nextQueueId = 1L
    }
}
