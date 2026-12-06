// The crossfade engines' start rule on Android (playBuffer): a track starts once that much audio
// has arrived, 2.5 s by default as on iOS (IOSCrossfadeEngine). These tests pin the durations the
// engines' ExoPlayer is built with, so the start threshold stays the app's and the other buffers
// keep ExoPlayer's defaults.
package com.doublesymmetry.trackplayer.service

import com.google.android.exoplayer2.DefaultLoadControl
import org.junit.Assert.assertEquals
import org.junit.Test

class CrossfadeStartBufferTest {
    @Test
    fun startsAfterTwoAndAHalfSecondsByDefaultLikeIOS() {
        // iOS: playBufferDefaultSeconds = 2.5 (PlaybackBackend.swift).
        assertEquals(2_500, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS)
        val durations = crossfadeBufferDurations(DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS)
        assertEquals(2_500, durations.bufferForPlaybackMs)
        assertEquals(DefaultLoadControl.DEFAULT_MIN_BUFFER_MS, durations.minBufferMs)
        assertEquals(DefaultLoadControl.DEFAULT_MAX_BUFFER_MS, durations.maxBufferMs)
        assertEquals(
            DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            durations.bufferForPlaybackAfterRebufferMs
        )
    }

    @Test
    fun takesTheStartBufferTheAppGives() {
        assertEquals(1_000, crossfadeBufferDurations(1_000).bufferForPlaybackMs)
        assertEquals(0, crossfadeBufferDurations(0).bufferForPlaybackMs)
        // A negative value (MusicModule already refuses it) starts at once rather than failing.
        assertEquals(0, crossfadeBufferDurations(-5).bufferForPlaybackMs)
    }

    @Test
    fun raisesTheOtherBuffersWhenTheStartBufferIsLarger() {
        // ExoPlayer refuses min < start or max < min: a large start buffer lifts both.
        val durations = crossfadeBufferDurations(70_000)
        assertEquals(70_000, durations.bufferForPlaybackMs)
        assertEquals(70_000, durations.minBufferMs)
        assertEquals(70_000, durations.maxBufferMs)
        // The builder accepts them.
        crossfadeLoadControl(70_000)
    }
}
