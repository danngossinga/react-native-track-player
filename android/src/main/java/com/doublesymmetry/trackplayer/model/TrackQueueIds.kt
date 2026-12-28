package com.doublesymmetry.trackplayer.model

import java.util.concurrent.atomic.AtomicLong

/**
 * Hands out each Track's queue id.
 *
 * The orchestrator finds the playing song again after a queue change by this id
 * (AndroidPlaybackOrchestrator.setQueue) and refuses an id shared by two tracks. Ids used to come
 * from System.currentTimeMillis(), so tracks made in the same millisecond (a whole album set at
 * once, or a song renamed in the store and set again) shared one: the match was refused and the
 * playing song was cut. A process-wide counter never repeats. It lives in its own file so a JVM
 * test can check it without an Android Context, which Track's constructor needs.
 */
internal object TrackQueueIds {
    private val last = AtomicLong(0L)

    fun next(): Long = last.incrementAndGet()
}
