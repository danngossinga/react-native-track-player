package com.doublesymmetry.trackplayer.service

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
 * - a short loss starts the hold (`remote-duck` paused, not for good); the service's foreground
 *   rules keep a PAUSED player in the foreground while it lasts;
 * - a play, a stop, a loss for good or [limitMs] going by ends it; the foreground rules then
 *   apply as before (a pause left in place leaves the foreground);
 * - the focus coming back does not end it at once: the library's resume comes a moment later,
 *   and leaving the foreground before it would bring back the refused start. The hold then lasts
 *   [resumeGraceMs] more (the service's `stopForegroundGracePeriod`), or until the play;
 * - [changed] runs on every start and end, so the service re-reads its foreground state.
 * A new short loss starts a fresh hold with a fresh limit. [limitMs] is read at each start
 * (option `interruptionForegroundHoldMs`, default [DEFAULT_INTERRUPTION_FOREGROUND_HOLD_MS]).
 *
 * Pure logic behind [Scheduler], tested on the JVM (InterruptionForegroundHoldTest). Main thread.
 */
internal class InterruptionForegroundHold(
    private val limitMs: () -> Long,
    private val resumeGraceMs: () -> Long,
    private val scheduler: Scheduler,
    private val changed: () -> Unit
) {
    /** Runs a task later on the main thread; [cancel] drops it if it has not run. */
    interface Scheduler {
        fun schedule(delayMs: Long, task: () -> Unit)
        fun cancel()
    }

    var active = false
        private set

    /**
     * A `remote-duck` report: a short loss starts the hold, the focus coming back leaves it
     * [resumeGraceMs] for the resume, a loss for good ends it.
     */
    fun onRemoteDuck(paused: Boolean, permanent: Boolean) {
        when {
            permanent -> end()
            paused -> start()
            active -> {
                scheduler.cancel()
                scheduler.schedule(resumeGraceMs()) { end() }
            }
        }
    }

    /** The player plays again, stops, or the service goes: the hold is over. */
    fun end() {
        scheduler.cancel()
        if (!active) return
        active = false
        changed()
    }

    private fun start() {
        scheduler.cancel()
        active = true
        scheduler.schedule(limitMs()) { end() }
        changed()
    }
}

/**
 * Android's background audio guidance names transient interruptions "under 10 minutes"
 * (https://developer.android.com/about/versions/17/changes/bg-audio): a call longer than that
 * leaves the foreground, and its end no longer resumes in the background.
 */
internal const val DEFAULT_INTERRUPTION_FOREGROUND_HOLD_MS = 600_000L
internal const val INTERRUPTION_FOREGROUND_HOLD_KEY = "interruptionForegroundHoldMs"
