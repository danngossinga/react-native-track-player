package com.doublesymmetry.trackplayer.service

import com.doublesymmetry.kotlinaudio.models.MediaType
import com.doublesymmetry.trackplayer.model.Track
import com.doublesymmetry.trackplayer.model.TrackAudioItem
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The orchestrated media card is shown only when there is a current track: a player set up
 * ahead of the first play (the app's warm-up) shows no empty card, like iOS.
 */
class MediaSurfaceVisibilityTest {

    @Test
    fun noCurrentTrack_showsNoCard() {
        assertFalse(MediaSurfaceVisibility.shows(null))
    }

    @Test
    fun aCurrentTrack_showsTheCard() {
        val item = TrackAudioItem(
            track = allocateTrack(),
            type = MediaType.DEFAULT,
            audioUrl = "https://example.invalid/0.mp3",
            title = "Track 0",
            duration = 60_000L
        )
        assertTrue(MediaSurfaceVisibility.shows(item))
    }

    // Track needs a React bundle to build; the visibility rule never reads it (same trick as
    // PlayWhenReadyWiringTest).
    private fun allocateTrack(): Track {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe")
        field.isAccessible = true
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(field.get(null), Track::class.java) as Track
    }
}
