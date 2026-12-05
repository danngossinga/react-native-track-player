package com.doublesymmetry.trackplayer.service

import com.doublesymmetry.trackplayer.utils.RejectionException
import com.google.android.exoplayer2.Player
import kotlin.math.min

/** What a crossfade engine's player is doing, for [PlayStartGate]. */
internal data class PlayStartObservation(
    /** False once the engine was reset, loaded again or released: this start is no longer its own. */
    val isCurrent: Boolean = true,
    val isPlaying: Boolean = false,
    /** The track already ended: it did start. */
    val hasEnded: Boolean = false,
    val playWhenReady: Boolean = true,
    /** The system holds the sound back for a moment (a call): the player resumes by itself. */
    val isSuppressed: Boolean = false,
    val errorMessage: String? = null,
    val hasError: Boolean = false
)

/** Reads a crossfade engine's player for [PlayStartGate]. */
internal fun playStartObservationOf(player: Player, isCurrent: Boolean) = PlayStartObservation(
    isCurrent = isCurrent,
    isPlaying = player.isPlaying,
    hasEnded = player.playbackState == Player.STATE_ENDED,
    playWhenReady = player.playWhenReady,
    isSuppressed = player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE,
    errorMessage = player.playerError?.message,
    hasError = player.playerError != null
)

/**
 * Waits for a crossfade engine to play after it was told to, as iOS's `waitForPlaying`
 * (IOSCrossfadeEngine.swift). The limit (`playStartTimeoutMs`) is a total.
 *
 * Only a slow or failed start is an error. A newer command (its ticket is cancelled, or the engine
 * was reset) ends the wait as a cancellation. So does a lost audio focus, which turns the player
 * off: nothing was slow. A momentary loss ends it as a start: ExoPlayer resumes by itself, and
 * giving up would pause it for good.
 */
internal class PlayStartGate(
    /** A clock in milliseconds. Injected so tests run on the test scheduler's time. */
    private val nowMs: () -> Long,
    private val pollIntervalMs: Long = 25L
) {
    suspend fun await(
        timeoutMs: Long,
        ticket: PlaybackOperationTicket,
        observe: () -> PlayStartObservation,
        /** Runs before a timeout or an error is thrown: the engine pauses and is marked failed. */
        onFailed: () -> Unit
    ) {
        val startedAt = nowMs()
        while (true) {
            ticket.ensureActive()
            val current = observe()
            if (!current.isCurrent) throw PlaybackOperationCancelledException("engine_reset")
            if (current.isPlaying || current.hasEnded) return
            if (current.hasError) {
                onFailed()
                throw RejectionException(
                    current.errorMessage ?: "Crossfade engine failed to start playing.",
                    ERROR_CODE
                )
            }
            if (!current.playWhenReady) throw PlaybackOperationCancelledException(AUDIO_FOCUS_LOST)
            if (current.isSuppressed) return
            val remainingMs = timeoutMs - (nowMs() - startedAt)
            if (remainingMs <= 0L) {
                onFailed()
                throw RejectionException("Crossfade engine did not start playing.", TIMEOUT_CODE)
            }
            ticket.delayOrThrow(min(pollIntervalMs, remainingMs))
        }
    }

    companion object {
        const val TIMEOUT_CODE = "crossfade_play_start_timeout"
        const val ERROR_CODE = "crossfade_engine_error"

        /** The cancellation reason of a start that the system's audio focus ended. */
        const val AUDIO_FOCUS_LOST = "audio_focus_lost"
    }
}
