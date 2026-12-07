// setupPlayer validates the buffer options as the players will read them: a key the app left out
// takes its default. Before, a missing minBuffer read as 0, so `playBuffer` alone was refused on
// Android while iOS accepts it (the crossfade start rule, CrossfadeStartBufferTest).
package com.doublesymmetry.trackplayer.service

import com.doublesymmetry.trackplayer.module.bufferOptionMs
import com.google.android.exoplayer2.DefaultLoadControl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BufferOptionValidationTest {
    @Test
    fun aMissingKeyTakesItsDefault() {
        assertEquals(
            DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
            bufferOptionMs(present = false, seconds = 0.0, defaultMs = DefaultLoadControl.DEFAULT_MIN_BUFFER_MS)
        )
    }

    @Test
    fun aGivenKeyTakesTheSecondsTheAppGave() {
        assertEquals(1_500, bufferOptionMs(present = true, seconds = 1.5, defaultMs = 2_500))
        assertEquals(0, bufferOptionMs(present = true, seconds = 0.0, defaultMs = 2_500))
    }

    @Test
    fun playBufferAloneIsNotLargerThanTheDefaultMinBuffer() {
        // The check setupPlayer makes (minBuffer >= playBuffer) with only playBuffer given.
        val minBuffer = bufferOptionMs(false, 0.0, DefaultLoadControl.DEFAULT_MIN_BUFFER_MS)
        val playBuffer = bufferOptionMs(true, 1.5, DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS)
        assertTrue(minBuffer >= playBuffer)
    }
}
