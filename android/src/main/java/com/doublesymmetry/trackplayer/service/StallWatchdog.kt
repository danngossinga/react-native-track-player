package com.doublesymmetry.trackplayer.service

import kotlin.math.abs

/**
 * Stops a play that has gone too long without sound (`stallStopMs`), on the native side.
 *
 * Why: the phone can have a network while our servers stop answering. The player then waits
 * with nothing to play, and the fan hears silence with no message. Dan chose "stop and tell"
 * (DJE-268, 2026-12-26): after the configured wait the player pauses and reports
 * [STALL_STOP_ERROR_CODE], which the app shows as "Connectez-vous à Internet".
 *
 * Why native: in the Android background, React Native's JS timers are paused, so a JS watchdog
 * would never fire while the screen is off. MusicService samples the player on its main looper.
 *
 * Choices a reader could not guess (review round 1 of the first, state-based version):
 * - It watches PROGRESS, not published states. A crossfade player stalling mid-song can keep
 *   publishing "playing" (iOS) or publish nothing new (Android), and a paused player can publish
 *   "loading". So MusicService samples (wants to play, state, track index, position) every
 *   [sampleEveryMs] and the wait is "the fan wants to play, a track is active, and the position
 *   has not moved". Sound moves the position, a seek or a skip moves it or the index, and a pause
 *   ends the wait: each starts the count again.
 * - A pause in the middle ends the wait, so a play at 7.9 s of a paused wait gets its own full
 *   delay.
 * - A sample also carries MusicService's count of backend commands run, so a new queue started
 *   at the same index and position (round 2: album X stuck at 0 s, then album Y played) or a
 *   pause then play between two samples is another play with its own full delay.
 * - While a call or another app holds the audio (remote-duck with paused), silence is expected
 *   and is not a stall (round 2: the iOS crossfade player keeps "playing" during a call).
 * - Before stopping, the caller checks [isStillStuck] inside the same backend step as the pause,
 *   so a skip, a seek or a start that came after the last sample is never paused.
 * - Off until the app sets `stallStopMs` ([DEFAULT_STALL_STOP_MS] = 0). The delay is read at
 *   every sample, so a new value applies at once (reactivity rule 13).
 *
 * Not thread-safe: MusicService uses it on its main thread only. The iOS twin (PlaybackBackend.swift)
 * follows the same rules with the same numbers.
 */
internal class StallWatchdog(private val stallStopMs: () -> Long) {
    /** One look at the player. */
    data class Sample(
        val wantsToPlay: Boolean,
        /** model.State value of the player's own state. */
        val state: String,
        val index: Int,
        val positionMs: Long,
        /** MusicService's count of backend commands run: any command (a new queue, a play, a
         *  skip...) makes it another play, even at the same index and position. */
        val commandGeneration: Long,
        /** A call or another app holds the audio (remote-duck paused): silence is expected. */
        val interrupted: Boolean
    )

    private var stuckSince: Long? = null
    private var stuckAt: Sample? = null

    /** Whether a wait is being timed (for tests and logs). */
    val isTiming: Boolean get() = stuckSince != null

    /** How often MusicService samples: often enough to stop within a quarter of the delay. */
    fun sampleEveryMs(): Long = (stallStopMs() / 4).coerceIn(MIN_SAMPLE_MS, MAX_SAMPLE_MS)

    /**
     * Takes one sample at [nowMs]. Returns true when the play has been stuck for the whole delay:
     * the caller then stops it (after [isStillStuck]). The wait starts again after a stop.
     */
    fun onSample(nowMs: Long, sample: Sample): Boolean {
        val delayMs = stallStopMs()
        if (delayMs <= 0L || !waits(sample)) {
            reset()
            return false
        }
        val previous = stuckAt
        if (previous == null || moved(previous, sample)) {
            stuckSince = nowMs
            stuckAt = sample
            return false
        }
        val since = stuckSince ?: nowMs
        if (nowMs - since < delayMs) return false
        reset()
        return true
    }

    /** Whether [now] is still the stuck play that [onSample] reported (same track, same place). */
    fun isStillStuck(stuck: Sample, now: Sample): Boolean = waits(now) && !moved(stuck, now)

    fun reset() {
        stuckSince = null
        stuckAt = null
    }

    private fun waits(sample: Sample) =
        sample.wantsToPlay && !sample.interrupted && sample.state in ACTIVE_STATES

    private fun moved(from: Sample, to: Sample) =
        from.commandGeneration != to.commandGeneration || from.index != to.index ||
            abs(to.positionMs - from.positionMs) >= MOVE_TOLERANCE_MS

    companion object {
        /**
         * States in which a fan who wants to play should hear sound (model.State values).
         * "error" is one of them: a play that failed while the fan still wants it is silence with
         * no message. The crossfade engines used to report a source failure (servers that stop
         * answering) only as "error" with no playback-error event, so without it the fan heard
         * nothing and saw nothing (Djeeloo device check 2, 2026-12-27). They now send
         * playback-error at once (reportActiveEngineFailure, 2026-12-30); a play still in error
         * after the delay is paused and reported like any stall, a second notice the app may get
         * when it did nothing about the first.
         */
        val ACTIVE_STATES = setOf("loading", "buffering", "ready", "playing", "error")
        /**
         * Less than this between two samples is not sound (rounding of a still player). Small, so
         * slow playback still counts: at rate 0.1 a 250 ms sample moves 25 ms (Codex on PR 28).
         */
        const val MOVE_TOLERANCE_MS = 10L
        const val MIN_SAMPLE_MS = 250L
        const val MAX_SAMPLE_MS = 1_000L
    }
}

internal const val STALL_STOP_KEY = "stallStopMs"

/** Off: the app turns the watchdog on with `stallStopMs` (Djeeloo's app sends 8000). */
internal const val DEFAULT_STALL_STOP_MS = 0L

/** The playback-error code sent when the watchdog stopped a play; the same string on iOS. */
internal const val STALL_STOP_ERROR_CODE = "playback_stalled"
