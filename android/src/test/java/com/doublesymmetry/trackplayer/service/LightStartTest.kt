// Every new track starts on its lightest quality, then climbs (LightStart.kt). These tests pin the
// parts that run without a device: when a selection is "starting", what it then reads from the
// meter, that the audio qualities may adapt as one group, and that the standard mode's selector
// has exactly one factory field RNTP can swap.
package com.doublesymmetry.trackplayer.service

import android.os.Handler
import com.google.android.exoplayer2.trackselection.DefaultTrackSelector
import com.google.android.exoplayer2.trackselection.ExoTrackSelection
import com.google.android.exoplayer2.upstream.BandwidthMeter
import com.google.android.exoplayer2.upstream.TransferListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LightStartTest {
    private class FixedMeter(private val estimate: Long) : BandwidthMeter {
        override fun getBitrateEstimate(): Long = estimate
        override fun getTransferListener(): TransferListener? = null
        override fun addEventListener(eventHandler: Handler, eventListener: BandwidthMeter.EventListener) = Unit
        override fun removeEventListener(eventListener: BandwidthMeter.EventListener) = Unit
    }

    private class OneSlot(var factory: CharSequence = "old", val other: Int = 0)

    private class TwoSlots(var first: CharSequence = "a", var second: CharSequence = "b")

    @Test
    fun startsBelowTheLightestDjeelooQuality() {
        // Media's lightest rendition is 96 kbit/s (R-MED-345); any estimate under it picks it.
        assertTrue(LightStart.START_BITRATE_ESTIMATE < 96_000L)
    }

    @Test
    fun aNewTrackReadsTheLightEstimateUntilItPlays() {
        val start = LightStart.StartPhase(2)
        val meter = LightStart.StartMeter(FixedMeter(5_000_000L), start)
        start.update(playbackPositionUs = 0L, loadedSegments = 0, playAsked = true)
        assertEquals(LightStart.START_BITRATE_ESTIMATE, meter.bitrateEstimate)
        start.update(playbackPositionUs = 0L, loadedSegments = 1, playAsked = true)
        assertEquals(LightStart.START_BITRATE_ESTIMATE, meter.bitrateEstimate)
        // The position moved: the track plays, the real estimate applies from now on.
        start.update(playbackPositionUs = 40_000L, loadedSegments = 1, playAsked = true)
        assertEquals(5_000_000L, meter.bitrateEstimate)
        start.update(playbackPositionUs = 40_000L, loadedSegments = 0, playAsked = true)
        assertEquals(5_000_000L, meter.bitrateEstimate)
    }

    @Test
    fun aTrackBeingStartedStaysLightUntilItPlaysWhateverItLoaded() {
        // Ending earlier made ExoPlayer re-plan before the first sound (+60 ms, emulator).
        val start = LightStart.StartPhase(2)
        start.update(playbackPositionUs = 0L, loadedSegments = 0, playAsked = true)
        assertNull(start.update(playbackPositionUs = 0L, loadedSegments = 3, playAsked = true))
        assertTrue(start.light)
        assertEquals("playing", start.update(playbackPositionUs = 50_000L, loadedSegments = 3, playAsked = true))
        assertFalse(start.light)
    }

    @Test
    fun aPreloadThatIsAskedToPlayKeepsWaitingForItsSound() {
        // A preloaded engine told to play before its start segments are in: now a start.
        val start = LightStart.StartPhase(2)
        start.update(playbackPositionUs = 0L, loadedSegments = 0, playAsked = false)
        assertNull(start.update(playbackPositionUs = 0L, loadedSegments = 2, playAsked = true))
        assertTrue(start.light)
    }

    @Test
    fun aPreloadedTrackStopsBeingLightAfterItsStartSegments() {
        // A preloaded engine never plays (position stays), so only the count ends the start.
        val start = LightStart.StartPhase(2)
        start.update(playbackPositionUs = 0L, loadedSegments = 0, playAsked = false)
        start.update(playbackPositionUs = 0L, loadedSegments = 1, playAsked = false)
        assertTrue(start.light)
        start.update(playbackPositionUs = 0L, loadedSegments = 2, playAsked = false)
        assertFalse(start.light)
    }

    @Test
    fun aGaplessNextTrackLoadingWhileTheCurrentPlaysIsAPreload() {
        // Standard mode: the next period loads with a negative position that rises while the
        // current track plays; only its segment count, or its own start, ends the light start.
        val start = LightStart.StartPhase(2)
        start.update(playbackPositionUs = -50_000_000L, loadedSegments = 0, playAsked = true)
        start.update(playbackPositionUs = -49_500_000L, loadedSegments = 1, playAsked = true)
        assertTrue(start.light)
        start.update(playbackPositionUs = -49_000_000L, loadedSegments = 2, playAsked = true)
        assertFalse(start.light)
    }

    @Test
    fun aGaplessNextTrackThatStartsPlayingEndsItsLightStart() {
        val start = LightStart.StartPhase(3)
        start.update(playbackPositionUs = -2_000_000L, loadedSegments = 0, playAsked = true)
        start.update(playbackPositionUs = -1_000_000L, loadedSegments = 1, playAsked = true)
        assertTrue(start.light)
        start.update(playbackPositionUs = 40_000L, loadedSegments = 1, playAsked = true)
        assertFalse(start.light)
    }

    @Test
    fun theStartSegmentCountIsTheOption() {
        val start = LightStart.StartPhase(3)
        start.update(playbackPositionUs = 0L, loadedSegments = 0, playAsked = false)
        start.update(playbackPositionUs = 0L, loadedSegments = 2, playAsked = false)
        assertTrue(start.light)
        start.update(playbackPositionUs = 0L, loadedSegments = 3, playAsked = false)
        assertFalse(start.light)
    }

    @Test
    fun aReselectionMidTrackIsNeverLight() {
        // Chunks already loaded at the first update: the track is not starting.
        val start = LightStart.StartPhase(2)
        val meter = LightStart.StartMeter(FixedMeter(5_000_000L), start)
        start.update(playbackPositionUs = 12_000_000L, loadedSegments = 3, playAsked = true)
        assertFalse(start.light)
        assertEquals(5_000_000L, meter.bitrateEstimate)
    }

    @Test
    fun letsQualitiesWithoutChannelsOrSampleRateAdapt() {
        // Media's master gives neither, so without these ExoPlayer makes each quality a fixed
        // selection and takes 192k (ExoPlayer 2.19.0 AudioTrackInfo.isCompatibleForAdaptationWith).
        @Suppress("DEPRECATION") // the context-free builder is enough to check the flags on the JVM
        val base = DefaultTrackSelector.Parameters.Builder().build()
        assertFalse(base.allowAudioMixedChannelCountAdaptiveness)
        assertFalse(base.allowAudioMixedSampleRateAdaptiveness)
        @Suppress("DEPRECATION")
        val adapted = LightStart.adaptiveAudio(DefaultTrackSelector.Parameters.Builder()).build()
        assertTrue(adapted.allowAudioMixedChannelCountAdaptiveness)
        assertTrue(adapted.allowAudioMixedSampleRateAdaptiveness)
        // Nothing else moves: no forced bitrate, mime types still must match.
        assertFalse(adapted.forceLowestBitrate)
        assertFalse(adapted.forceHighestSupportedBitrate)
        assertEquals(base.allowAudioMixedMimeTypeAdaptiveness, adapted.allowAudioMixedMimeTypeAdaptiveness)
    }

    @Test
    fun setsTheOneFieldOfTheGivenType() {
        val target = OneSlot()
        assertTrue(LightStart.replaceFieldOfType(target, CharSequence::class.java, "new"))
        assertEquals("new", target.factory)
    }

    @Test
    fun refusesWhenTheFieldIsAmbiguous() {
        val target = TwoSlots()
        assertFalse(LightStart.replaceFieldOfType(target, CharSequence::class.java, "new"))
        assertSame("a", target.first)
    }

    @Test
    fun exoPlayersSelectorHasExactlyOneFactoryField() {
        // The standard mode depends on this: KotlinAudio's ExoPlayer builds its own selector.
        val slots = DefaultTrackSelector::class.java.declaredFields.filter {
            !java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == ExoTrackSelection.Factory::class.java
        }
        assertEquals(1, slots.size)
    }
}
