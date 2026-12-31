package com.doublesymmetry.trackplayer.service

import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.upstream.DefaultLoadErrorHandlingPolicy
import com.google.android.exoplayer2.upstream.HttpDataSource
import com.google.android.exoplayer2.upstream.LoadErrorHandlingPolicy
import java.io.IOException

/**
 * How the crossfade engines treat a failed load, so Android reports a refused file as soon as the
 * iPhone does.
 *
 * Seen on 2026-12-31 (Djeeloo PR 538, a 30 s preview answering 503): AVPlayer asks once and fails
 * in under 1 s; ExoPlayer's default policy asked 3 more times (1 s, 2 s, 3 s apart), so the app's
 * message came after about 4 s. When the server ANSWERED with an error status, asking again rarely
 * helps and the fan waits for nothing: the load fails at once, as on iOS.
 *
 * A load that got no answer (connection lost, timeout) keeps ExoPlayer's default retries: a short
 * network cut during a song stays tolerated, as AVPlayer waits for the network too. Files that
 * cannot be parsed already fail at once in the default policy.
 *
 * Only direct files (30 s previews): an HLS song is read through the app's local proxy, which
 * already asks the server again itself, so its error answer keeps the default policy.
 */
internal class CrossfadeLoadErrorPolicy(
    /** Whether the track being loaded is a direct file (HLS goes through the proxy's own retries). */
    private val refusalEndsLoad: () -> Boolean
) : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        if (refusalEndsLoad()) {
            retryDelayMsFor(loadErrorInfo.exception) { super.getRetryDelayMsFor(loadErrorInfo) }
        } else {
            super.getRetryDelayMsFor(loadErrorInfo)
        }

    companion object {
        /** [C.TIME_UNSET] (no new try) when a server answered with an error status, else [default]. */
        fun retryDelayMsFor(error: IOException, default: () -> Long): Long =
            if (serverRefused(error)) C.TIME_UNSET else default()

        /** The error, or one of its causes, is an HTTP answer with an error status. */
        fun serverRefused(error: Throwable): Boolean {
            var cause: Throwable? = error
            var depth = 0
            // The cause chain is short; the bound only guards against a cycle.
            while (cause != null && depth < 8) {
                if (cause is HttpDataSource.InvalidResponseCodeException) return true
                cause = cause.cause
                depth += 1
            }
            return false
        }
    }
}
