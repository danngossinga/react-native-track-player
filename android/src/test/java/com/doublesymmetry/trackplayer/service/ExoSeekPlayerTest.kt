package com.doublesymmetry.trackplayer.service

import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.ExoPlaybackException
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.Timeline
import com.doublesymmetry.trackplayer.utils.RejectionException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * The parts that read and drive ExoPlayer: [ExoSeekPlayer] with the real [StandardSeekGate], and
 * [playStartObservationOf]. ExoPlayer is an interface: a fake of it runs on the plain JVM, with the
 * few members these parts use (any other call fails the test). Robolectric, for a real ExoPlayer,
 * is not a dependency of this module.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ExoSeekPlayerTest {
    private class FakeExo {
        var playbackState = Player.STATE_READY
        var playWhenReady = true
        var isPlaying = false
        var suppression = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        var error: ExoPlaybackException? = null
        val calls = mutableListOf<String>()
        val listeners = mutableListOf<Player.Listener>()

        val player: ExoPlayer = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader,
            arrayOf(ExoPlayer::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getPlaybackState" -> playbackState
                "getPlayWhenReady" -> playWhenReady
                "setPlayWhenReady" -> { playWhenReady = args[0] as Boolean; calls += "playWhenReady $playWhenReady"; null }
                "isPlaying" -> isPlaying
                "getPlaybackSuppressionReason" -> suppression
                "getPlayerError" -> error
                "getCurrentMediaItem" -> item
                "addListener" -> { listeners += args[0] as Player.Listener; null }
                "removeListener" -> { listeners -= args[0] as Player.Listener; null }
                "seekTo" -> { calls += "seek ${args[0]}"; tell(Player.STATE_BUFFERING); null }
                else -> throw AssertionError("Unexpected ExoPlayer call: ${method.name}")
            }
        } as ExoPlayer

        var item: MediaItem? = newItem()

        fun newItem(): MediaItem = MediaItem.Builder().setMediaId("track").build()

        fun tell(state: Int) {
            playbackState = state
            listeners.toList().forEach { it.onPlaybackStateChanged(state) }
        }
    }

    private val exo = FakeExo()
    private val seekPlayer = ExoSeekPlayer(exo.player) {
        exo.calls += "prepare"
        exo.tell(Player.STATE_BUFFERING)
    }
    private val gate = StandardSeekGate(seekPlayer) { 25_000L }.also { seekPlayer.watch(it::onPlayerChanged) }

    private fun CoroutineScope.seek(positionMs: Long) = async {
        try {
            gate.seek(positionMs)
            "ok"
        } catch (error: RejectionException) {
            error.code
        }
    }

    /** Built without its constructor, which reads Android's clock. */
    private fun failure(): ExoPlaybackException {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, ExoPlaybackException::class.java) as ExoPlaybackException
    }

    @Test
    fun aSeekReachesExoPlayerAndEndsWhenItIsReady() = runTest {
        for (end in listOf(Player.STATE_READY, Player.STATE_ENDED)) {
            exo.calls.clear()
            val seek = seek(4_000L)
            runCurrent()
            assertEquals(listOf("seek 4000"), exo.calls)
            assertFalse(seek.isCompleted)
            exo.tell(end)
            runCurrent()
            assertTrue(seek.isCompleted)
            assertEquals("ok", seek.await())
        }
    }

    @Test
    fun anExoPlayerErrorEndsTheSeekAsUnavailable() = runTest {
        val seek = seek(4_000L)
        runCurrent()
        exo.error = failure()
        exo.playbackState = Player.STATE_IDLE
        exo.listeners.toList().forEach { it.onPlayerError(exo.error!!) }
        runCurrent()
        assertTrue(seek.isCompleted)
        assertEquals("standard_seek_unavailable", seek.await())
        // The track stays failed: the next seek does not touch ExoPlayer.
        exo.calls.clear()
        assertEquals("standard_seek_unavailable", seek(5_000L).await())
        assertEquals(emptyList<String>(), exo.calls)
    }

    @Test
    fun aStoppedExoPlayerIsPreparedAgainPaused() = runTest {
        exo.playbackState = Player.STATE_IDLE
        val seek = seek(4_000L)
        runCurrent()
        assertEquals(listOf("playWhenReady false", "prepare", "seek 4000"), exo.calls)
        exo.tell(Player.STATE_READY)
        assertEquals("ok", seek.await())
    }

    @Test
    fun aTrackChangeEndsTheSeekOnItsOwnEventOrANewTimeline() = runTest {
        for (byTimeline in listOf(false, true)) {
            val seek = seek(4_000L)
            runCurrent()
            exo.item = exo.newItem()
            exo.listeners.toList().forEach {
                if (byTimeline) it.onTimelineChanged(Timeline.EMPTY, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED)
                else it.onMediaItemTransition(exo.item, Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
            }
            runCurrent()
            assertTrue(seek.isCompleted)
            assertEquals("standard_seek_cancelled", seek.await())
        }
    }

    @Test
    fun withoutAnItemASeekIsUnavailable() = runTest {
        exo.item = null
        assertEquals("standard_seek_unavailable", seek(1L).await())
    }

    @Test
    fun itStopsWatchingWhenReleased() {
        assertEquals(1, exo.listeners.size)
        seekPlayer.unwatch()
        assertEquals(0, exo.listeners.size)
    }

    @Test
    fun aPlayStartReadsExoPlayer() {
        exo.playWhenReady = true
        assertEquals(PlayStartObservation(), playStartObservationOf(exo.player, isCurrent = true))
        assertFalse(playStartObservationOf(exo.player, isCurrent = false).isCurrent)
        exo.isPlaying = true
        assertTrue(playStartObservationOf(exo.player, true).isPlaying)
        exo.playWhenReady = false
        assertFalse(playStartObservationOf(exo.player, true).playWhenReady)
        exo.suppression = Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        assertTrue(playStartObservationOf(exo.player, true).isSuppressed)
        exo.playbackState = Player.STATE_ENDED
        assertTrue(playStartObservationOf(exo.player, true).hasEnded)
        exo.error = failure()
        assertTrue(playStartObservationOf(exo.player, true).hasError)
    }
}
