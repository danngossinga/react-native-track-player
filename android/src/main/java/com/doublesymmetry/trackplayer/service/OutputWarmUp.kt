package com.doublesymmetry.trackplayer.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper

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
// - It takes the audio focus as playing would (only when the app lets the player handle it,
//   `autoHandleInterruptions`), so another app's audio may pause on press-in, as on iOS, where
//   the warm-up activates the audio session (app owner, 2026-12-09: warm even when another app
//   plays). The player takes its own focus when it plays; this one is given back when the
//   warm-up ends.
// - It ends on stop() (the finger left without playing), when the player itself plays (its own
//   AudioTrack now runs; MusicService.emit), or after the app's maximum hold
//   (`outputWarmUpMaxMs`), so a forgotten warm-up never keeps the output on.
// - Main thread only, like the rest of MusicService. Logs go through androidXfadeLog (safe in
//   the JVM tests, where android.util.Log is not available).

/** The `outputWarmUpMaxMs` option. */
internal const val OUTPUT_WARM_UP_MAX_KEY = "outputWarmUpMaxMs"

/**
 * How long the output stays warm when nobody stops it, unless the app sets `outputWarmUpMaxMs`.
 * Longer than a long press; short enough not to keep the output on for nothing. Same as iOS.
 */
internal const val DEFAULT_OUTPUT_WARM_UP_MAX_MS = 10_000L

/** What keeps the output running; the real one is [AudioTrackSilentOutput], tests use a fake. */
internal interface SilentOutput {
    /** Starts playing silence; false when the output could not start (the warm-up is then off). */
    fun start(): Boolean
    fun stop()
}

/** Runs [action] after [delayMs]; the returned function cancels it. */
internal typealias WarmUpScheduler = (delayMs: Long, action: () -> Unit) -> () -> Unit

/** Off, or on until [stop], the player's own start, or the maximum hold. */
internal class OutputWarmUp(
    private val output: SilentOutput,
    private val schedule: WarmUpScheduler,
    /** Called when the maximum hold ended the warm-up. */
    private val onExpired: () -> Unit = {}
) {
    var isOn = false
        private set
    private var cancelExpiry: (() -> Unit)? = null

    /** Starts the silent output, or keeps it on, for at most [maxHoldMs] from now. */
    fun start(maxHoldMs: Long): Boolean {
        if (!isOn) {
            if (!output.start()) return false
            isOn = true
            androidXfadeLog("output_warm_up started")
        }
        cancelExpiry?.invoke()
        cancelExpiry = schedule(maxHoldMs) {
            cancelExpiry = null
            if (end("expired")) onExpired()
        }
        return true
    }

    /** Ends the warm-up; nothing when it is off. */
    fun stop(reason: String = "stopped") {
        end(reason)
    }

    private fun end(reason: String): Boolean {
        cancelExpiry?.invoke()
        cancelExpiry = null
        if (!isOn) return false
        isOn = false
        output.stop()
        androidXfadeLog("output_warm_up ended reason=$reason")
        return true
    }

    companion object {
        /** The scheduler on the main thread's looper. */
        fun mainScheduler(): WarmUpScheduler {
            val handler = Handler(Looper.getMainLooper())
            return { delayMs, action ->
                val runnable = Runnable(action)
                handler.postDelayed(runnable, delayMs)
                ({ handler.removeCallbacks(runnable) })
            }
        }
    }
}

/**
 * Plays silence on a stream AudioTrack with the player's usage (media, music), fed by its own
 * thread, and holds the audio focus meanwhile when [takesFocus] says so.
 */
internal class AudioTrackSilentOutput(
    context: Context,
    private val takesFocus: () -> Boolean
) : SilentOutput {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()
    private var track: AudioTrack? = null
    private var feeder: Thread? = null
    private var focus: Any? = null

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
        if (takesFocus()) requestFocus()
        try {
            created.play()
        } catch (error: IllegalStateException) {
            created.release()
            abandonFocus()
            return false
        }
        track = created
        // A thread of its own: a blocking write of silence, until stop() interrupts it.
        feeder = Thread({
            val silence = ByteArray(size)
            while (!Thread.currentThread().isInterrupted) {
                if (created.write(silence, 0, silence.size) < 0) break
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
        abandonFocus()
    }

    private fun requestFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes)
                .setOnAudioFocusChangeListener { }
                .build()
            audioManager.requestAudioFocus(request)
            focus = request
        } else {
            val listener = AudioManager.OnAudioFocusChangeListener { }
            @Suppress("DEPRECATION") // -- the request API before Android 8
            audioManager.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            focus = listener
        }
    }

    private fun abandonFocus() {
        when (val held = focus) {
            null -> return
            is AudioFocusRequest -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioManager.abandonAudioFocusRequest(held)
            }
            is AudioManager.OnAudioFocusChangeListener -> {
                @Suppress("DEPRECATION") // -- the abandon API before Android 8
                audioManager.abandonAudioFocus(held)
            }
        }
        focus = null
    }

    private companion object {
        // An output format every Android device takes; silence, so quality does not matter.
        const val SAMPLE_RATE = 48_000
        const val CHANNELS = AudioFormat.CHANNEL_OUT_STEREO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    }
}
