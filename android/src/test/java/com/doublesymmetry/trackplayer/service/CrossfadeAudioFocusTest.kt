package com.doublesymmetry.trackplayer.service

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The crossfade backend's single audio focus (CrossfadeAudioFocus.kt): asked when the player starts
 * meaning to play, kept across a pause, given back when playback stops; its losses and returns are
 * reported like iOS's interruptions (paused / paused for good / may resume), and [interrupted]
 * follows them for the stall watchdog. Each case below mirrors the order MusicService feeds it
 * (one onPlayback per orchestrator snapshot).
 */
class CrossfadeAudioFocusTest {
    private class FakePort(var grant: Boolean = true) : CrossfadeAudioFocus.Port {
        var requests = 0
        var abandons = 0
        val listeners = mutableListOf<(Int) -> Unit>()
        val onChange get() = listeners.last()
        override fun request(onChange: (Int) -> Unit): Boolean {
            requests++
            listeners += onChange
            return grant
        }
        override fun abandon() { abandons++ }
    }

    private val reports = mutableListOf<Pair<Boolean, Boolean>>()
    private var interrupted = false
    private fun focus(port: FakePort, systemDucks: Boolean = true) =
        CrossfadeAudioFocus(port, { paused, permanent -> reports += paused to permanent }, { interrupted = it }, systemDucks)

    @Test
    fun asksOnceWhenThePlayerStartsToPlay() {
        val port = FakePort()
        val focus = focus(port)
        focus.onPlayback(wantsToPlay = false, releasing = false)
        focus.onPlayback(wantsToPlay = true, releasing = false)
        focus.onPlayback(wantsToPlay = true, releasing = false)
        assertEquals(1, port.requests)
        assertTrue(focus.held)
        assertTrue(reports.isEmpty())
    }

    @Test
    fun keepsTheFocusAcrossAPauseAndDoesNotAskAgainOnPlay() {
        val port = FakePort()
        val focus = focus(port)
        focus.onPlayback(true, false)
        focus.onPlayback(false, false)
        focus.onPlayback(true, false)
        assertEquals(1, port.requests)
        assertEquals(0, port.abandons)
    }

    @Test
    fun aShortLossPausesAndItsEndMayResume() {
        val port = FakePort()
        val focus = focus(port)
        focus.onPlayback(true, false)
        port.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertTrue(interrupted)
        port.onChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(listOf(true to false, false to false), reports)
        assertFalse(interrupted)
        assertTrue(focus.held)
    }

    @Test
    fun aLossForGoodGivesTheFocusBackAndLaterSnapshotsDoNotTakeItBack() {
        val port = FakePort()
        val focus = focus(port)
        focus.onPlayback(true, false)
        port.onChange(AudioManager.AUDIOFOCUS_LOSS)
        // Snapshots before JS's pause arrives (a fade's progress, a preload) still say "playing".
        focus.onPlayback(true, false)
        focus.onPlayback(true, false)
        assertEquals(listOf(true to true), reports)
        assertEquals(1, port.requests)
        assertFalse(focus.held)
        assertTrue(interrupted)
        // JS pauses, then the listener plays again: asked again, and no longer interrupted.
        focus.onPlayback(false, false)
        focus.onPlayback(true, false)
        assertEquals(2, port.requests)
        assertTrue(focus.held)
        assertFalse(interrupted)
    }

    @Test
    fun aRefusedRequestIsReportedOnceAndNotRepeatedBySnapshots() {
        val port = FakePort(grant = false)
        val focus = focus(port)
        focus.onPlayback(true, false)
        focus.onPlayback(true, false)
        focus.onPlayback(true, false)
        assertEquals(1, port.requests)
        assertEquals(listOf(true to true), reports)
        assertFalse(focus.held)
        assertTrue(interrupted)
    }

    @Test
    fun aPlayDuringAShortLossAsksAgain() {
        val port = FakePort()
        val focus = focus(port)
        focus.onPlayback(true, false)
        port.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        focus.onPlayback(false, false)
        focus.onPlayback(true, false)
        assertEquals(2, port.requests)
        assertEquals(1, port.abandons)
        assertFalse(interrupted)
    }

    @Test
    fun aRefusedPlayDuringAShortLossLeavesNoRequestBehind() {
        val port = FakePort()
        val focus = focus(port)
        focus.onPlayback(true, false)
        port.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        focus.onPlayback(false, false)
        port.grant = false
        focus.onPlayback(true, false)
        // The first request and the refused one are both given back.
        assertEquals(2, port.abandons)
        assertFalse(focus.held)
        assertEquals(listOf(true to false, true to true), reports)
    }

    @Test
    fun aLossForGoodAfterAShortLossPausesForGood() {
        val port = FakePort()
        val focus = focus(port)
        focus.onPlayback(true, false)
        port.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        port.onChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(listOf(true to false, true to true), reports)
        assertFalse(focus.held)
        assertEquals(1, port.abandons)
    }

    @Test
    fun aMayDuckLossReportsNothing() {
        val port = FakePort()
        val focus = focus(port)
        focus.onPlayback(true, false)
        port.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        port.onChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(reports.isEmpty())
    }

    @Test
    fun queueEndGivesTheFocusBackEvenWhilePlayWhenReadyStaysTrue() {
        val port = FakePort()
        val focus = focus(port)
        focus.onPlayback(true, false)
        // ENDED keeps playWhenReady true: no new request in the same snapshot.
        focus.onPlayback(true, true)
        focus.onPlayback(true, true)
        assertEquals(1, port.requests)
        assertEquals(1, port.abandons)
        assertFalse(focus.held)
        // A new queue that starts playing asks again.
        focus.onPlayback(true, false)
        assertEquals(2, port.requests)
    }

    @Test
    fun aPlayWithNothingToPlayDoesNotAsk() {
        val port = FakePort()
        val focus = focus(port)
        focus.onPlayback(true, true)
        assertEquals(0, port.requests)
    }

    @Test
    fun aChangeLeftFromAnOlderRequestIsDropped() {
        val port = FakePort()
        val focus = focus(port)
        focus.onPlayback(true, false)
        val old = port.onChange
        focus.stopped()
        focus.onPlayback(true, false)
        old(AudioManager.AUDIOFOCUS_LOSS)
        assertTrue(focus.held)
        assertEquals(1, port.abandons)
        assertTrue(reports.isEmpty())
    }

    @Test
    fun stoppingDuringAShortLossClearsTheInterruptionAndSaysNothing() {
        val port = FakePort()
        val focus = focus(port)
        focus.onPlayback(true, false)
        port.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        focus.stopped()
        focus.stopped()
        assertFalse(interrupted)
        assertEquals(1, port.abandons)
        port.onChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(listOf(true to false), reports)
    }

    @Test
    fun aHandoverGivesTheFocusBackAndARollbackTakesItAgain() {
        val port = FakePort()
        val focus = focus(port)
        focus.onPlayback(true, false)
        // suspendControlSurface (handing over to the standard player).
        focus.stopped()
        assertFalse(focus.held)
        // resumeControlSurface (rollback): the sync sees a play again.
        focus.onPlayback(true, false)
        assertEquals(2, port.requests)
        assertTrue(focus.held)
    }

    @Test
    fun aMayDuckLossPausesWhereTheSystemDoesNotDuck() {
        val port = FakePort()
        val focus = focus(port, systemDucks = false)
        focus.onPlayback(true, false)
        port.onChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue(interrupted)
        port.onChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(listOf(true to false, false to false), reports)
        assertFalse(interrupted)
    }

    @Test
    fun theSystemDucksOnAndroid8AndLaterExceptSpeech() {
        assertTrue(CrossfadeAudioFocus.systemDucks(26, 2))
        assertFalse(CrossfadeAudioFocus.systemDucks(25, 2))
        assertFalse(CrossfadeAudioFocus.systemDucks(34, 1))
    }
}
