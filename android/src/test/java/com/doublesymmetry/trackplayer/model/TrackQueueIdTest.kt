package com.doublesymmetry.trackplayer.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Queue ids must never repeat: the orchestrator keeps the playing song across a queue change by
 * matching its queue id, and refuses a match shared by two tracks. Ids taken from the clock
 * repeated for tracks made in the same millisecond (a whole album set at once).
 */
class TrackQueueIdTest {
    @Test
    fun queueIdsMadeInTheSameMillisecondNeverRepeat() {
        val ids = (0 until 10_000).map { TrackQueueIds.next() }
        assertEquals(ids.size, ids.toSet().size)
    }

    @Test
    fun queueIdsMadeOnSeveralThreadsNeverRepeat() {
        val ids = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val threads = (0 until 8).map { Thread { repeat(2_000) { ids.add(TrackQueueIds.next()) } } }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(ids.size, ids.toSet().size)
    }
}
