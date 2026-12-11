package com.doublesymmetry.trackplayer.service

/**
 * Decides which parts of the Android media surface (session metadata, notification) a publish
 * must really send.
 *
 * Why: one track start published the surface up to 9 times on the main thread, each time
 * parcelling the artwork bitmap into the media session and rebuilding the notification
 * (time to sound, 2026-12-07: 50-130 ms of main thread per play, up to ~500 ms on the first change
 * of track, which delayed the "playing" event). Most of those publishes carried the same
 * metadata and the same notification; only the playback state (position, state) moved.
 *
 * Each part is described by a key that holds everything it shows. A part is sent only when its
 * key differs from the one last sent. `forget` makes the next publish send everything (a new
 * configuration, a hidden surface). Plain JVM class so it is tested without Android.
 */
internal class MediaSurfacePublishPlan {
    private var lastMetadata: Any? = NOTHING_SENT
    private var lastNotification: Any? = NOTHING_SENT

    /** Whether metadata described by [key] must be sent; records it as sent when it must. */
    fun metadataChanged(key: Any?): Boolean {
        if (key == lastMetadata) return false
        lastMetadata = key
        return true
    }

    /** Whether a notification described by [key] must be posted; records it when it must. */
    fun notificationChanged(key: Any?): Boolean {
        if (key == lastNotification) return false
        lastNotification = key
        return true
    }

    /** The next publish sends every part again. */
    fun forget() {
        lastMetadata = NOTHING_SENT
        lastNotification = NOTHING_SENT
    }

    private companion object {
        /** Differs from any key, `null` included, so the first publish always sends. */
        val NOTHING_SENT = Any()
    }
}
