package com.doublesymmetry.trackplayer.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The media surface sends metadata and notification only when what they show changed
 * (time to sound, 2026-12-07: repeated identical publishes held the main thread).
 */
class MediaSurfacePublishPlanTest {
    @Test
    fun theFirstPublishSendsEverythingEvenANullKey() {
        val plan = MediaSurfacePublishPlan()
        assertTrue(plan.metadataChanged(null))
        assertTrue(plan.notificationChanged(null))
    }

    @Test
    fun anIdenticalPublishSendsNothingAndAChangeSendsOnlyThatPart() {
        val plan = MediaSurfacePublishPlan()
        val song = listOf("id-1", "Title", null)
        assertTrue(plan.metadataChanged(song))
        assertTrue(plan.notificationChanged(listOf(song, false)))
        assertFalse(plan.metadataChanged(listOf("id-1", "Title", null)))
        assertFalse(plan.notificationChanged(listOf(song, false)))
        // Play: the button changes, the metadata does not.
        assertFalse(plan.metadataChanged(song))
        assertTrue(plan.notificationChanged(listOf(song, true)))
        // A new song changes both.
        val next = listOf("id-2", "Other", null)
        assertTrue(plan.metadataChanged(next))
        assertTrue(plan.notificationChanged(listOf(next, true)))
    }

    @Test
    fun forgetMakesTheNextPublishSendEverythingAgain() {
        val plan = MediaSurfacePublishPlan()
        val song = listOf("id-1")
        plan.metadataChanged(song)
        plan.notificationChanged(song)
        plan.forget()
        assertTrue(plan.metadataChanged(song))
        assertTrue(plan.notificationChanged(song))
    }
}
