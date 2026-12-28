package com.doublesymmetry.trackplayer.service

import com.doublesymmetry.kotlinaudio.models.AudioPlayerState

/**
 * Keeps the media service in the foreground while a short audio interruption (a call, an alarm)
 * holds the music paused and may still give it back, for at most [limitMs].
 *
 * Why: the library pauses on a short focus loss (`remote-duck` with `paused`) and plays again
 * when it ends. A pause took the service out of the foreground (at once in crossfade mode, after
 * `stopForegroundGracePeriod` in standard mode), and from Android 12 an app in the background may
 * not bring it back: the resume then ran without a foreground service (Djeeloo, 2026-12-28,
 * Android 13 emulator, app in the background and screen locked: `startForeground() not allowed`),
 * which the system may freeze, and Android 17 silences. Android's guidance is to keep the
 * `mediaPlayback` service active through a transient loss such as `AUDIOFOCUS_LOSS_TRANSIENT`:
 * https://developer.android.com/about/versions/17/changes/bg-audio
 *
 * What it does:
 * - a short loss while the player means to play starts the hold, which ends [limitMs] after
 *   that start at the latest, whatever comes next (another loss, the focus back and its grace). A loss while it is already
 *   paused starts nothing: the hold keeps a foreground the player had, it never starts one;
 * - while it lasts, [interruptionKeepsForeground] keeps the paused player in the foreground;
 * - a real play (the rising edge of play-when-ready: the resume, or the fan's play), a stop, a
 *   loss for good, or [limitMs] going by ends it, and [ended] runs so the service re-reads its
 *   foreground state (a pause left in place then leaves the foreground);
 * - the focus coming back does not end it at once: the library's resume comes a moment later, and
 *   leaving the foreground before it would bring back the refused start. It then lasts
 *   [resumeGraceMs] more, at least [MIN_RESUME_GRACE_MS];
 * - a fan who seeks or skips during the call keeps the hold until the focus comes back plus the
 *   grace (bounded by [limitMs]); accepted, the service only stays in the foreground a little longer.
 * [limitMs] is read when a hold starts: a changed option applies to the next call, as the output
 * warm-up's limit does (OutputWarmUp).
 *
 * Pure logic behind [Scheduler], tested on the JVM (InterruptionForegroundHoldTest). Main thread.
 */
internal class InterruptionForegroundHold(
    private val limitMs: () -> Long,
    private val resumeGraceMs: () -> Long,
    /** A monotonic clock in milliseconds (SystemClock.elapsedRealtime on the phone). */
    private val nowMs: () -> Long,
    private val scheduler: Scheduler,
    private val ended: () -> Unit
) {
    /** Runs a task later on the main thread; [cancel] drops it if it has not run. */
    interface Scheduler {
        fun schedule(delayMs: Long, task: () -> Unit)
        fun cancel()
    }

    var active = false
        private set
    private var lastPlayWhenReady = false
    /** When the hold must end at the latest: its start plus [limitMs], kept through the call. */
    private var deadlineMs = 0L

    /**
     * A `remote-duck` report. [playing]: whether the player meant to play when it came. A short
     * loss starts the hold (or a fresh one), the focus coming back leaves [resumeGraceMs] for the
     * resume, a loss for good ends it.
     */
    fun onRemoteDuck(paused: Boolean, permanent: Boolean, playing: Boolean) {
        when {
            permanent -> end()
            paused -> if (playing || active) start(playing)
            active -> {
                // The grace never carries the hold past its limit (Greptile, PR 36).
                val leftMs = deadlineMs - nowMs()
                scheduler.cancel()
                scheduler.schedule(minOf(maxOf(MIN_RESUME_GRACE_MS, resumeGraceMs()), maxOf(0L, leftMs))) { end() }
            }
        }
    }

    /**
     * The player's latest state, on every snapshot or state change. A rising edge of
     * [playWhenReady] (paused, then playing) or a [releasing] state (stopped, ended, idle, failed)
     * ends the hold; a snapshot that still plays before the library's pause does not.
     */
    fun onPlayback(playWhenReady: Boolean, releasing: Boolean) {
        val rising = playWhenReady && !lastPlayWhenReady
        lastPlayWhenReady = playWhenReady
        if (releasing || rising) end()
    }

    /** The service goes, or the backend hands over: the hold is over. */
    fun end() {
        scheduler.cancel()
        if (!active) return
        active = false
        ended()
    }

    private fun start(playing: Boolean) {
        scheduler.cancel()
        // A loss reported again during a hold (a second call, a "may duck" loss turned short) keeps
        // the first deadline: the whole hold stays within [limitMs] (Greptile, PR 36).
        if (!active) deadlineMs = nowMs() + limitMs()
        active = true
        if (playing) lastPlayWhenReady = true
        scheduler.schedule(maxOf(0L, deadlineMs - nowMs())) { end() }
    }

    companion object {
        /**
         * The shortest wait for the library's resume after the focus comes back, whatever
         * `stopForegroundGracePeriod` says (0 would end the hold before the resume arrives). The
         * resume took 53 ms after the focus on the emulator (2026-12-28); 2 s leaves a slow bridge room.
         */
        const val MIN_RESUME_GRACE_MS = 2_000L

        private val RELEASED_STATES = setOf(
            AudioPlayerState.STOPPED, AudioPlayerState.ENDED, AudioPlayerState.IDLE, AudioPlayerState.ERROR
        )

        /** Whether [state] gives the foreground up whatever the hold says (stopped, ended, idle, failed). */
        fun releases(state: AudioPlayerState?): Boolean = state in RELEASED_STATES
    }
}

/**
 * Whether a player that does not mean to play stays in the foreground for an interruption hold:
 * paused, or loading a seek or skip made while paused, never stopped, ended, idle or failed.
 * Read by the crossfade media surface and the standard backend's foreground rules.
 */
internal fun interruptionKeepsForeground(
    holdActive: Boolean,
    playWhenReady: Boolean,
    state: AudioPlayerState?
): Boolean = holdActive && !playWhenReady && state != null && !InterruptionForegroundHold.releases(state)

/**
 * Android's background audio guidance names transient interruptions "under 10 minutes"
 * (https://developer.android.com/about/versions/17/changes/bg-audio). After that the service
 * leaves the foreground; the library's resume at the call's end still plays, but Android refuses
 * the foreground from the background (Android 17 then silences it). Raise the option for longer calls.
 */
internal const val DEFAULT_INTERRUPTION_FOREGROUND_HOLD_MS = 600_000L
internal const val INTERRUPTION_FOREGROUND_HOLD_KEY = "interruptionForegroundHoldMs"
