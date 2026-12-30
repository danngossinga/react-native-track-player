package com.doublesymmetry.trackplayer.service

import com.doublesymmetry.kotlinaudio.models.AudioPlayerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The crossfade backend's pause on an unplug (CrossfadeBecomingNoisy): it listens only while the
 * player means to play, and an unplug then asks for one pause.
 */
class CrossfadeBecomingNoisyTest {
    private class FakePort : CrossfadeBecomingNoisy.Port {
        var registrations = 0
        var unregistrations = 0
        var onNoisy: (() -> Unit)? = null
        override fun register(onNoisy: () -> Unit) {
            registrations += 1
            this.onNoisy = onNoisy
        }
        override fun unregister() {
            unregistrations += 1
        }
    }

    @Test
    fun anUnplugPausesOnlyWhileThePlayerMeansToPlay() {
        for (state in listOf(AudioPlayerState.PLAYING, AudioPlayerState.BUFFERING, AudioPlayerState.LOADING, AudioPlayerState.READY, AudioPlayerState.PAUSED)) {
            assertTrue(state.name, CrossfadeBecomingNoisy.pausesOnUnplug(playWhenReady = true, state = state))
        }
        for (state in listOf(AudioPlayerState.IDLE, AudioPlayerState.STOPPED, AudioPlayerState.ENDED, AudioPlayerState.ERROR)) {
            assertFalse(state.name, CrossfadeBecomingNoisy.pausesOnUnplug(playWhenReady = true, state = state))
        }
        assertFalse(CrossfadeBecomingNoisy.pausesOnUnplug(playWhenReady = false, state = AudioPlayerState.PAUSED))
    }

    @Test
    fun anUnplugWhilePlayingAsksForOnePause() {
        val port = FakePort()
        var pauses = 0
        val noisy = CrossfadeBecomingNoisy(port) { pauses += 1 }

        noisy.onPlayback(wantsToPlay = true)
        noisy.onPlayback(wantsToPlay = true)
        port.onNoisy?.invoke()

        assertEquals(1, port.registrations)
        assertEquals(1, pauses)
    }

    @Test
    fun itListensOnlyWhileThePlayerMeansToPlay() {
        val port = FakePort()
        val noisy = CrossfadeBecomingNoisy(port) {}

        noisy.onPlayback(wantsToPlay = false)
        assertEquals(0, port.registrations)
        assertFalse(noisy.listening)

        noisy.onPlayback(wantsToPlay = true)
        noisy.onPlayback(wantsToPlay = false)
        assertEquals(1, port.unregistrations)
        assertFalse(noisy.listening)

        noisy.onPlayback(wantsToPlay = true)
        assertEquals(2, port.registrations)
        assertTrue(noisy.listening)
    }

    @Test
    fun anUnplugArrivingAfterTheStopDoesNothing() {
        val port = FakePort()
        var pauses = 0
        val noisy = CrossfadeBecomingNoisy(port) { pauses += 1 }
        noisy.onPlayback(wantsToPlay = true)
        val late = port.onNoisy

        noisy.stop()
        noisy.stop()
        late?.invoke()

        assertEquals(1, port.unregistrations)
        assertEquals(0, pauses)
    }
}
