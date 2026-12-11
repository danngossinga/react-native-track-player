package com.doublesymmetry.trackplayer.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler

// Time to first sound, step 5b: keeps the audio output running with silence while the fan's
// finger is on a song, so the player's first sound does not wait for the output to start.
//
// Why: when nothing plays, ExoPlayer's first AudioTrack also wakes the output. Measured on the
// emulator bench (2026-12-09, alternated series, real sound from onAudioPositionAdvancing): the
// first real sound came about 40 ms earlier with a silent track already running. iOS does the
// same with a silent AVAudioEngine (IOSOutputWarmUp.swift), where the gain is about 90 ms.
//
// Choices a reader could not guess:
// - A silent AudioTrack fed by its own thread: nothing to load, it starts at once.
// - It takes a TRANSIENT audio focus (only when the app lets the player handle it,
//   `autoHandleInterruptions`, which Djeeloo does not set), so then another app's audio pauses
//   on press-in, and resumes when the finger leaves without playing (the focus is given back).
//   Without it (Djeeloo), another app keeps playing during the press, as on iOS, whose warm-up
//   session then mixes with other apps; with it, iOS does not mix either, so both pause the
//   other app on press-in (app owner, 2026-12-09: warm even when another app plays).
//   Transient, not permanent: an app that loses a permanent focus stops for good, ours included.
// - It never runs while the app's player means to play (play intent on a loading, buffering or
//   ready track, or playing; [outputWarmUpWanted]): its focus would pause the player. When the
//   player takes the focus (it plays), the warm-up gives the focus back at once but keeps its
//   silence running until the player's own output plays (MusicService.emit): the player's
//   AudioTrack opens a little after its focus request, and the output must not go cold between.
// - It ends on stop() (the finger left without playing), when the player itself plays (its own
//   AudioTrack now runs; MusicService.emit), or after the app's maximum hold
//   (`outputWarmUpMaxMs`), so a forgotten warm-up never keeps the output on.
// - Off the main thread: its own thread (MusicService's HandlerThread) starts and stops the
//   track and ends it on expiry; doing that on main delayed the play command (iOS bench e2a).
//   Only the focus is taken on main, at the press, so a later play command takes it after us.
//   A lock guards only its flags. Logs go through androidXfadeLog (safe in the
//   JVM tests, where android.util.Log is not available).

/** The `outputWarmUpMaxMs` option. */
internal const val OUTPUT_WARM_UP_MAX_KEY = "outputWarmUpMaxMs"

/**
 * How long the output stays warm when nobody stops it, unless the app sets `outputWarmUpMaxMs`.
 * Longer than a long press; short enough not to keep the output on for nothing. Same as iOS.
 */
internal const val DEFAULT_OUTPUT_WARM_UP_MAX_MS = 10_000L

/**
 * Whether a press may warm the output: not while the player plays, nor while it means to play
 * ([playWhenReady]) a track it is still settling ([settling]: loading, buffering or ready), since
 * its output already runs or is about to. A play intent left over after the queue ended, failed or
 * stopped ([settling] false) does not count: nothing is about to play then. Same rule as iOS
 * (outputWarmUpWanted).
 */
internal fun outputWarmUpWanted(playWhenReady: Boolean, playing: Boolean, settling: Boolean): Boolean =
    !playing && !(playWhenReady && settling)

/** What keeps the output running; the real one is [AudioTrackSilentOutput], tests use a fake. */
internal interface SilentOutput {
    /** Starts playing silence; false when the output could not start (the warm-up is then off). */
    fun start(): Boolean
    /** Stops the silence; the focus stays until [giveFocusBack]. */
    fun stop()
    /**
     * Takes the audio focus at once, on the caller's thread (main), before the start is queued:
     * a play command that follows can then only take it after us, never before (taking it after
     * the player would pause the player). Cheap: one system call. Nothing when still held.
     */
    fun takeFocus() {}
    /** Gives the focus back; nothing when not held. */
    fun giveFocusBack() {}
}

/** Runs [action] after [delayMs]; the returned function cancels it. */
internal typealias WarmUpScheduler = (delayMs: Long, action: () -> Unit) -> () -> Unit

/** Runs an action later, in order, on the warm-up's own thread. */
internal typealias WarmUpExecutor = (action: () -> Unit) -> Unit

/**
 * Off, or on until [stop], the player's own start, or the maximum hold.
 *
 * MusicService asks with [request] and [release]: both return at once and the work (focus, track
 * start or stop) runs in order through [execute], on the warm-up's own thread. Opening an
 * AudioTrack and taking the focus take tens of milliseconds; on the main thread they would delay
 * the play command that follows a short tap (iOS bench e2a, 2026-12-09: about 73 ms; same design
 * on both platforms). [start] and [stop] are the synchronous steps that thread runs (tests call
 * them directly). [schedule] must run its actions on that same thread.
 */
internal class OutputWarmUp(
    private val output: SilentOutput,
    private val schedule: WarmUpScheduler,
    /** Called on the warm-up's thread when the maximum hold ended the warm-up. */
    private val onExpired: () -> Unit = {},
    private val execute: WarmUpExecutor = { it() }
) {
    // Guards the flags only, never the output's slow calls, so a read from the main thread never
    // waits for a track start.
    private val lock = Any()
    private var on = false
    /** The latest ask was [request] (not [release]); [generation] numbers the asks. */
    private var requested = false
    private var generation = 0
    private var cancelExpiry: (() -> Unit)? = null

    /** Whether the silence runs now. */
    val isOn: Boolean
        get() = synchronized(lock) { on }

    /** Whether it is asked for (its start may still be queued) or running. */
    val isHeld: Boolean
        get() = synchronized(lock) { requested || on }

    /** Asks for the warm-up for at most [maxHoldMs], without waiting; skipped if [release] comes first. */
    fun request(maxHoldMs: Long) {
        // Marked first, so a cancel still queued sees this press and keeps the focus for it.
        val mine = synchronized(lock) {
            requested = true
            generation += 1
            generation
        }
        output.takeFocus()
        execute {
            val latest = synchronized(lock) { requested && generation == mine }
            if (latest && !start(maxHoldMs, mine)) {
                dropRequest(mine)
                giveFocusBackIfUnwanted()
            }
        }
    }

    /** Ends the warm-up without waiting: on the warm-up's thread, after any queued start. */
    fun release(reason: String = "stopped") {
        synchronized(lock) {
            requested = false
            generation += 1
        }
        execute {
            stop(reason)
            // Also when nothing started (released before its queued start ran).
            giveFocusBackIfUnwanted()
        }
    }

    /** Starts the silent output, or keeps it on, for at most [maxHoldMs] from now. Synchronous. */
    fun start(maxHoldMs: Long): Boolean = start(maxHoldMs, synchronized(lock) { generation })

    private fun start(maxHoldMs: Long, armedBy: Int): Boolean {
        if (!isOn) {
            if (!output.start()) return false
            synchronized(lock) { on = true }
            androidXfadeLog("output_warm_up started")
        }
        val previous = synchronized(lock) { cancelExpiry.also { cancelExpiry = null } }
        previous?.invoke()
        val cancel = schedule(maxHoldMs) {
            synchronized(lock) { cancelExpiry = null }
            // Dropped first, so end() gives the focus back unless a newer press wants it.
            dropRequest(armedBy)
            if (end("expired")) onExpired()
        }
        synchronized(lock) { cancelExpiry = cancel }
        return true
    }

    /** Ends the warm-up; nothing when it is off. Synchronous. */
    fun stop(reason: String = "stopped") {
        end(reason)
    }

    /** True when this call ended it. The output stops outside the lock. */
    private fun end(reason: String): Boolean {
        val cancel: (() -> Unit)?
        synchronized(lock) {
            cancel = cancelExpiry
            cancelExpiry = null
            if (!on) {
                cancel?.invoke()
                return false
            }
            on = false
        }
        cancel?.invoke()
        output.stop()
        giveFocusBackIfUnwanted()
        androidXfadeLog("output_warm_up ended reason=$reason")
        return true
    }

    /**
     * The focus taken at a press goes back once nothing wants it: no newer press asked since (its
     * focus, taken on main before its start was queued, is the same one and must stay).
     */
    private fun giveFocusBackIfUnwanted() {
        if (!synchronized(lock) { requested }) output.giveFocusBack()
    }

    /** The ask numbered [mine] is over (its start failed or its hold expired), unless a newer one came. */
    private fun dropRequest(mine: Int) {
        synchronized(lock) { if (generation == mine) requested = false }
    }

    companion object {
        /** The scheduler on [handler]'s looper. */
        fun handlerScheduler(handler: Handler): WarmUpScheduler = { delayMs, action ->
            val runnable = Runnable(action)
            handler.postDelayed(runnable, delayMs)
            ({ handler.removeCallbacks(runnable) })
        }

        /** The executor on [handler]'s looper. */
        fun handlerExecutor(handler: Handler): WarmUpExecutor = { action -> handler.post(action) }
    }
}

/**
 * Plays silence on a stream AudioTrack with the player's usage (media, music), fed by its own
 * thread. With [takesFocus], it holds a transient audio focus from the press (takeFocus, main
 * thread) until OutputWarmUp gives it back (nothing wants the warm-up any more). When another player, ours included, takes the focus, it gives the focus
 * back, keeps the silence running and tells [onFocusLost] (on the warm-up's thread).
 */
internal class AudioTrackSilentOutput(
    context: Context,
    /** The warm-up's thread: start and stop come from it, and focus losses are handed to it. */
    private val handler: Handler,
    private val takesFocus: () -> Boolean,
    private val onFocusLost: () -> Unit
) : SilentOutput {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()
    private var track: AudioTrack? = null
    private var feeder: Thread? = null

    // The pre-API-23 AudioTrack constructor for old phones.
    @Suppress("DEPRECATION")
    override fun start(): Boolean {
        val size = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNELS, ENCODING)
        if (size <= 0) return false
        val created = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setEncoding(ENCODING)
                            .setChannelMask(CHANNELS)
                            .build()
                    )
                    .setBufferSizeInBytes(size)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } else {
                AudioTrack(AudioManager.STREAM_MUSIC, SAMPLE_RATE, CHANNELS, ENCODING, size, AudioTrack.MODE_STREAM)
            }
        } catch (error: RuntimeException) {
            androidXfadeLog("output_warm_up track_failed error=${error.javaClass.simpleName}")
            return false
        }
        if (created.state != AudioTrack.STATE_INITIALIZED) {
            created.release()
            return false
        }
        try {
            created.play()
        } catch (error: IllegalStateException) {
            created.release()
            return false
        }
        track = created
        // A thread of its own: a blocking write of silence, until stop() interrupts it. stop()
        // may release the track while a write is under way: that write's error ends the thread
        // quietly (an uncaught one would end the app).
        feeder = Thread({
            val silence = ByteArray(size)
            try {
                while (!Thread.currentThread().isInterrupted) {
                    if (created.write(silence, 0, silence.size) < 0) break
                }
            } catch (_: IllegalStateException) {
                // Released by stop().
            }
        }, "rntp-output-warm-up").apply {
            isDaemon = true
            start()
        }
        return true
    }

    override fun stop() {
        feeder?.interrupt()
        feeder = null
        track?.let { running ->
            // pause+flush unblocks a write in progress before the track is released.
            runCatching { running.pause() }
            runCatching { running.flush() }
            running.release()
        }
        track = null
    }

    // The focus is taken on the main thread and given back on the warm-up's thread: its fields
    // are read and written under this lock only.
    private val focusLock = Any()
    // The request object (Android 8+) is kept apart from the listener: AudioFocusRequest does not
    // exist before API 26, so it is never type-tested there.
    private var focusRequest: Any? = null
    private var focusListener: AudioManager.OnAudioFocusChangeListener? = null
    /** Numbers each focus taken, so a late loss of an older one leaves a newer one alone. */
    private var focusGeneration = 0

    // The request API before Android 8.
    @Suppress("DEPRECATION")
    override fun takeFocus() {
        if (!takesFocus()) return
        synchronized(focusLock) {
            if (focusListener != null) return // Still held from an earlier press.
            focusGeneration += 1
            val mine = focusGeneration
            // On any loss, only the focus is given back: the silence keeps the output warm until
            // the warm-up ends (the player plays, the finger leaves, or the maximum hold). Holding
            // a focus we lost would make the system think we still want it back. The system calls
            // it on the main thread (before Android 8) or on the handler: the work goes to the
            // warm-up's thread either way.
            val listener = AudioManager.OnAudioFocusChangeListener { change ->
                if (change < 0) {
                    handler.post {
                        if (giveFocusBack(onlyGeneration = mine)) onFocusLost()
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attributes)
                    .setOnAudioFocusChangeListener(listener, handler)
                    .build()
                audioManager.requestAudioFocus(request)
                focusRequest = request
            } else {
                audioManager.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            }
            focusListener = listener
        }
    }

    override fun giveFocusBack() {
        giveFocusBack(onlyGeneration = null)
    }

    /** True when a focus was given back; [onlyGeneration] limits it to that focus. */
    // The abandon API before Android 8.
    @Suppress("DEPRECATION")
    private fun giveFocusBack(onlyGeneration: Int?): Boolean = synchronized(focusLock) {
        val listener = focusListener ?: return false
        if (onlyGeneration != null && onlyGeneration != focusGeneration) return false
        focusListener = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            (focusRequest as? AudioFocusRequest)?.let { audioManager.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            audioManager.abandonAudioFocus(listener)
        }
        true
    }

    private companion object {
        // An output format every Android device takes; silence, so quality does not matter.
        const val SAMPLE_RATE = 48_000
        const val CHANNELS = AudioFormat.CHANNEL_OUT_STEREO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    }
}
