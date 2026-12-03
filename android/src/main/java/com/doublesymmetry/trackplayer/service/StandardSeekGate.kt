package com.doublesymmetry.trackplayer.service

import com.doublesymmetry.trackplayer.utils.RejectionException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.max

/** What the standard backend's player is doing, for [StandardSeekGate]. */
internal enum class StandardSeekPlayerState {
    /** Not buffering: ExoPlayer is READY or ENDED. */
    SETTLED,
    BUFFERING,

    /** Nothing is loaded (ExoPlayer is IDLE without an error: after a stop). */
    STOPPED,

    /** The track failed to load (ExoPlayer has an error). */
    FAILED
}

/** The player [StandardSeekGate] drives. An interface so the rules are tested without ExoPlayer. */
internal interface StandardSeekPlayer {
    /** Identifies the active track (compared with `===`); null without a track. */
    val currentTrack: Any?
    val state: StandardSeekPlayerState

    /** Loads the stopped track again, paused. */
    fun reloadPaused()
    fun seekTo(positionMs: Long)
}

/**
 * The standard backend's seeks, with the rules of iOS's `enqueueSeek`/`pumpSeeks`
 * (StandardPlaybackBackend.swift):
 * - a seek ends when the player no longer buffers at its target;
 * - seeks run one after the other: a newer one waits for the one under way, it does not cancel it;
 * - the limit (`standardSeekTimeoutMs`) is a total: it starts when the seek is asked, so it includes
 *   the time spent behind other seeks. It is read once per seek, as on iOS: a new value applies to
 *   the next one;
 * - a timeout only rejects: the player is not paused, stopped or put in error;
 * - a seek already given to the player (timed out or cancelled) keeps its turn until the player
 *   is done with it.
 *
 * Main thread only, like the player. The backend calls [onPlayerChanged] at each player event.
 */
internal class StandardSeekGate(
    private val player: StandardSeekPlayer,
    /** The app's `standardSeekTimeoutMs` (no default: the caller passes it). */
    private val timeoutMs: () -> Long
) {
    private class Request(val track: Any, val positionMs: Long) {
        /** Null when the seek succeeded, else why it did not. The first result wins. */
        val result = CompletableDeferred<RejectionException?>()
    }

    private val waiting = ArrayDeque<Request>()
    private var issued: Request? = null
    private var pumping = false

    /** Seeks and waits for the result; throws a [RejectionException] when the seek fails. */
    suspend fun seek(positionMs: Long) {
        val track = player.currentTrack ?: throw RejectionException(
            "No active track is available for seeking.",
            UNAVAILABLE_CODE
        )
        val limitMs = timeoutMs()
        val request = Request(track, max(0L, positionMs))
        waiting.addLast(request)
        var finished = false
        try {
            pump()
            val failure = withTimeoutOrNull(limitMs) {
                val result = request.result.await()
                finished = true
                result
            }
            if (!finished) {
                throw RejectionException("The native seek did not complete in time.", TIMEOUT_CODE)
            }
            if (failure != null) throw failure
        } finally {
            // Timed out (or its caller is gone) before its turn: the next seek must not wait for it.
            if (waiting.remove(request)) pump()
        }
    }

    /** Ends every seek (pause, stop, skip, new queue...): a newer command took over. */
    fun cancel() {
        val error = cancelled("Playback changed before the native seek completed.")
        // Emptied first: no seek may start while the others are told.
        val ended = waiting.toList()
        waiting.clear()
        issued?.result?.complete(error)
        ended.forEach { it.result.complete(error) }
    }

    fun onPlayerChanged() = pump()

    private fun pump() {
        // The player reports its changes while it is being told to seek or reload.
        if (pumping) return
        pumping = true
        try {
            finishIssued()
            while (issued == null) {
                val request = waiting.removeFirstOrNull() ?: return
                start(request)
                // The player may already be done (a seek with nothing to load).
                finishIssued()
            }
        } finally {
            pumping = false
        }
    }

    private fun start(request: Request) {
        if (player.currentTrack !== request.track) {
            request.result.complete(cancelled("The active track changed before seeking."))
            return
        }
        when (player.state) {
            StandardSeekPlayerState.FAILED -> {
                request.result.complete(trackFailed())
                return
            }
            // As iOS: a stop keeps the queue but unloads the track, which would never be ready.
            StandardSeekPlayerState.STOPPED -> player.reloadPaused()
            else -> Unit
        }
        issued = request
        player.seekTo(request.positionMs)
    }

    /** Ends the seek the player was given, once the player is done with it. */
    private fun finishIssued() {
        val request = issued ?: return
        val failure: RejectionException? = when {
            player.currentTrack !== request.track -> cancelled("The native seek was interrupted.")
            player.state == StandardSeekPlayerState.BUFFERING -> return
            player.state == StandardSeekPlayerState.FAILED -> trackFailed()
            player.state == StandardSeekPlayerState.STOPPED -> cancelled("The native seek was interrupted.")
            else -> null
        }
        issued = null
        request.result.complete(failure)
    }

    private fun trackFailed() = RejectionException("The active track failed to load.", UNAVAILABLE_CODE)

    private fun cancelled(message: String) = RejectionException(message, CANCELLED_CODE)

    companion object {
        // The same codes as iOS's.
        const val UNAVAILABLE_CODE = "standard_seek_unavailable"
        const val CANCELLED_CODE = "standard_seek_cancelled"
        const val TIMEOUT_CODE = "standard_seek_timeout"
    }
}
