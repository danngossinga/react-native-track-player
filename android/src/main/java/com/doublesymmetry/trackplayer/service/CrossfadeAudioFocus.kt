package com.doublesymmetry.trackplayer.service

import android.media.AudioManager

/**
 * The audio focus of the crossfade (ping-pong) backend, held once for both engines.
 *
 * Why: without the app's `autoHandleInterruptions`, the two ExoPlayer engines take no audio focus
 * (they would fight each other for it during a fade), so a call or another music app played over
 * the app and the app never knew; on iOS the system interrupts the session and the player reports
 * `remote-duck`. Owner's rule (2026-12-27): when another app or a call takes the audio, the player
 * pauses, on both platforms, and when the app starts playing, the other app stops.
 *
 * What it does, the same as iOS reports its interruptions (RNTrackPlayer `handleInterruption`):
 * - asks for the focus (`AUDIOFOCUS_GAIN`) when the player STARTS meaning to play (the rising
 *   edge of playWhenReady outside a stopped, ended, idle or failed state), so another music app
 *   pauses. Only on that edge: after a loss, the snapshots that follow until JS pauses must not
 *   take the focus back from the app that just started, nor repeat a refused request;
 * - a play during a short loss asks again (the listener chose to play over it);
 * - keeps it across a pause (a pause after a short loss must still hear the focus come back);
 *   gives it back when playback stops, ends, fails or the backend hands over;
 * - a short loss (call, alarm) reports `paused` (the library pauses), its end reports `paused:
 *   false` (the library may resume); a loss for good (another music app) reports `paused` and
 *   `permanent`, and gives the focus back;
 * - a "may duck" loss (a navigation prompt) reports nothing when the system lowers our volume by
 *   itself (Android 8+ automatic ducking), as iOS mixes such short sounds. Where it does not
 *   (Android 7, or speech content, which Android never ducks), it is a short loss: paused, then
 *   may resume, so two voices never play at full volume (Codex review, PR 31).
 * A refused request reports a loss for good: the system is busy (a call), so JS pauses (the engines
 * have already started; they play until that pause arrives).
 * [interrupted] follows whether the audio is held by someone else, for the stall watchdog: set by
 * a loss or a refusal, cleared when the focus is granted or comes back, or playback stops.
 * Each request has its own generation: a change already posted for an older request is dropped
 * (as OutputWarmUp's focusGeneration does).
 *
 * Pure logic behind [Port], so it is tested on the JVM (CrossfadeAudioFocusTest); [AndroidPort]
 * talks to AudioManager. Main thread only.
 */
internal class CrossfadeAudioFocus(
    private val port: Port,
    private val report: (paused: Boolean, permanent: Boolean) -> Unit,
    private val interrupted: (Boolean) -> Unit,
    /** Whether the system lowers our volume itself on a "may duck" loss ([systemDucks]). */
    private val systemDucks: Boolean = true
) {
    /** Asks and gives back the focus; `onChange` receives AudioManager's focus changes. */
    interface Port {
        fun request(onChange: (Int) -> Unit): Boolean
        fun abandon()
    }

    var held = false
        private set
    private var lostForAWhile = false
    private var meantToPlay = false
    private var generation = 0

    /**
     * The player's latest state: whether it means to play, and whether it is in a state that
     * gives the focus back (stopped, ended, idle, failed). Called on every snapshot.
     */
    fun onPlayback(wantsToPlay: Boolean, releasing: Boolean) {
        if (releasing) {
            meantToPlay = false
            stopped()
            return
        }
        val rising = wantsToPlay && !meantToPlay
        meantToPlay = wantsToPlay
        if (!rising) return
        if (held && !lostForAWhile) return
        request()
    }

    /** Playback stopped, or the backend hands over or goes: give the focus back, say nothing. */
    fun stopped() {
        meantToPlay = false
        generation++
        lostForAWhile = false
        interrupted(false)
        if (!held) return
        held = false
        port.abandon()
    }

    private fun request() {
        // Asked again during a short loss: give the first request back, or a refused second one
        // would leave the system thinking we still hold the first.
        if (held) { held = false; port.abandon() }
        val mine = ++generation
        lostForAWhile = false
        if (port.request { change -> if (mine == generation) onChange(change) }) {
            held = true
            interrupted(false)
        } else {
            held = false
            port.abandon()
            interrupted(true)
            report(true, true)
        }
    }

    private fun onChange(change: Int) {
        if (!held) return
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                held = false
                lostForAWhile = false
                generation++
                port.abandon()
                interrupted(true)
                report(true, true)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (systemDucks) return
                lostForAWhile = true
                interrupted(true)
                report(true, false)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                lostForAWhile = true
                interrupted(true)
                report(true, false)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (!lostForAWhile) return
                lostForAWhile = false
                interrupted(false)
                report(false, false)
            }
            else -> Unit
        }
    }

    companion object {
        /** ExoPlayer's C.AUDIO_CONTENT_TYPE_SPEECH (equal to AudioAttributes.CONTENT_TYPE_SPEECH). */
        private const val CONTENT_TYPE_SPEECH = 1

        /**
         * Whether Android lowers the volume itself on a "may duck" loss: Android 8+ (API 26), and
         * not for speech, which it never ducks
         * (https://developer.android.com/media/optimize/audio-focus#automatic-ducking).
         */
        fun systemDucks(sdkInt: Int, contentType: Int): Boolean = sdkInt >= 26 && contentType != CONTENT_TYPE_SPEECH
    }

    /** AudioManager behind [Port]; Android 8+ uses a request object, older phones the stream call. */
    class AndroidPort(private val audioManager: AudioManager, private val contentType: Int) : Port {
        private var focusRequest: Any? = null
        private var listener: AudioManager.OnAudioFocusChangeListener? = null

        override fun request(onChange: (Int) -> Unit): Boolean {
            val changeListener = AudioManager.OnAudioFocusChangeListener { onChange(it) }
            listener = changeListener
            val result = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val attributes = android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    // An ExoPlayer C.AUDIO_CONTENT_TYPE_* value: the ints equal AudioAttributes' own.
                    .setContentType(contentType)
                    .build()
                val request = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attributes)
                    // Lets the system duck us for a short sound instead of telling us to pause.
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener(changeListener, android.os.Handler(android.os.Looper.getMainLooper()))
                    .build()
                focusRequest = request
                audioManager.requestAudioFocus(request)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(changeListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }
            return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }

        override fun abandon() {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                (focusRequest as? android.media.AudioFocusRequest)?.let { audioManager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                listener?.let { audioManager.abandonAudioFocus(it) }
            }
            focusRequest = null
            listener = null
        }
    }
}
