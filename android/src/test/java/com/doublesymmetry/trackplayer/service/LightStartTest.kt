// Android starts an adaptive track on its lightest quality like AVPlayer (LightStart.kt). These
// tests pin the parts that run without a device: the first estimate is below any quality, the
// audio qualities may adapt as one group, and the singleton slot of ExoPlayer's meter is found
// by type and set, which the standard mode needs.
package com.doublesymmetry.trackplayer.service

import com.google.android.exoplayer2.trackselection.DefaultTrackSelector
import com.google.android.exoplayer2.upstream.DefaultBandwidthMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LightStartTest {
    class OneSlot {
        companion object {
            @JvmStatic
            var instance: OneSlot? = null
        }
    }

    class TwoSlots {
        companion object {
            @JvmStatic
            var first: TwoSlots? = null

            @JvmStatic
            var second: TwoSlots? = null
        }
    }

    @Test
    fun startsBelowTheLightestDjeelooQuality() {
        // Media's lightest rendition is 96 kbit/s (R-MED-345); any estimate under it picks it.
        assertTrue(LightStart.INITIAL_BITRATE_ESTIMATE < 96_000L)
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
    fun setsTheOneStaticSlotOfItsOwnType() {
        val value = OneSlot()
        assertTrue(LightStart.installStaticOfType(OneSlot::class.java, value))
        assertSame(value, OneSlot.instance)
    }

    @Test
    fun refusesWhenTheSlotIsAmbiguous() {
        assertFalse(LightStart.installStaticOfType(TwoSlots::class.java, TwoSlots()))
    }

    @Test
    fun exoPlayersMeterHasExactlyOneSingletonSlot() {
        // The standard mode depends on this: KotlinAudio's ExoPlayer reads the singleton.
        val slots = DefaultBandwidthMeter::class.java.declaredFields.filter {
            java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == DefaultBandwidthMeter::class.java
        }
        assertEquals(1, slots.size)
    }
}
