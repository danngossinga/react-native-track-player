// Android starts an adaptive track on its lightest quality like AVPlayer (LightStart.kt). These
// tests pin the two parts that run without a device: the first estimate is below any quality, and
// the singleton slot of ExoPlayer's meter is found by type and set, which the standard mode needs.
package com.doublesymmetry.trackplayer.service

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
