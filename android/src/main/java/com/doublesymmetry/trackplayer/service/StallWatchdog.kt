package com.doublesymmetry.trackplayer.service

/**
 * Stops a play that has waited too long without sound (`stallStopMs`), on the native side.
 *
 * Why: the phone can have a network while our servers stop answering. The player then waits
 * ("loading" or "buffering") with nothing to play, and the fan hears silence with no message.
 * Dan chose "stop and tell" (DJE-268, 2026-12-26): after the configured wait the player pauses
 * and reports [STALL_STOP_ERROR_CODE], which the app shows as "Connectez-vous à Internet".
 *
 * Why native: in the Android background, React Native's JS timers are paused, so a JS watchdog
 * would never fire while the screen is off. The service's main looper keeps running.
 *
 * Choices a reader could not guess:
 * - It follows the published playback states only (every one passes through MusicService.emit),
 *   so the standard and the crossfade players are watched the same way, as on iOS.
 * - A new waiting state while the timer runs does not restart it: "loading" then "buffering" is
 *   one wait. Any other state (playing, paused, ready, ended, error...) ends the wait.
 * - When the timer fires, [onStall] still checks that the fan wants to play (playWhenReady):
 *   a player waiting while paused is not stopped and reports nothing.
 * - Off until the app sets `stallStopMs` ([DEFAULT_STALL_STOP_MS] = 0), so apps that never ask
 *   keep the old behaviour. The wait is read when it starts, so a new value applies to the next
 *   wait; the running one keeps its deadline.
 *
 * Main thread only, like MusicService.emit.
 */
internal class StallWatchdog(
    private val stallStopMs: () -> Long,
    /** Runs `action` after `delayMs` and returns a function that cancels it. */
    private val schedule: (delayMs: Long, action: () -> Unit) -> () -> Unit,
    private val onStall: () -> Unit
) {
    private var cancelTimer: (() -> Unit)? = null

    /** Whether a wait is being timed (for tests and logs). */
    val isTiming: Boolean get() = cancelTimer != null

    fun onPlaybackState(state: String?) {
        if (state != null && state in WAITING_STATES) {
            if (cancelTimer != null) return
            val delayMs = stallStopMs()
            if (delayMs <= 0L) return
            cancelTimer = schedule(delayMs) {
                cancelTimer = null
                onStall()
            }
        } else {
            cancelTimer?.invoke()
            cancelTimer = null
        }
    }

    companion object {
        /** The published states in which the player waits for sound (model.State values). */
        val WAITING_STATES = setOf("loading", "buffering")
    }
}

internal const val STALL_STOP_KEY = "stallStopMs"

/** Off: the app turns the watchdog on with `stallStopMs` (Djeeloo's app sends 8000). */
internal const val DEFAULT_STALL_STOP_MS = 0L

/** The playback-error code sent when the watchdog stopped a play; the same string on iOS. */
internal const val STALL_STOP_ERROR_CODE = "playback_stalled"
