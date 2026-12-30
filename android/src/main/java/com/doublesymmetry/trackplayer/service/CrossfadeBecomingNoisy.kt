package com.doublesymmetry.trackplayer.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import com.doublesymmetry.kotlinaudio.models.AudioPlayerState

/**
 * Pauses the crossfade (ping-pong) backend when the sound is about to come out of the phone's
 * speaker: headphones unplugged, a Bluetooth headset gone (Android's "becoming noisy" broadcast).
 *
 * Why: the standard player pauses then by itself (KotlinAudio's `handleAudioBecomingNoisy`, which
 * ExoPlayer handles), but the two crossfade engines do not (an engine pausing itself would leave
 * the other one and the orchestrator believing it plays). So in the fade mode, unplugging the
 * headphones went on playing out loud. Owner's rule (2026-12-30): one player for every transition
 * mode, behaving the same; iOS pauses on a lost route already (RNTrackPlayer's route change).
 *
 * What it does: listens to the broadcast only while the player means to play (as ExoPlayer
 * does), and on it asks MusicService to pause, as the fan's own pause would, so JS sees the
 * paused state and play-when-ready false, as with the standard player (no other event).
 *
 * Pure logic behind [Port], tested on the JVM (CrossfadeBecomingNoisyTest); [AndroidPort]
 * registers the receiver. Main thread only.
 */
internal class CrossfadeBecomingNoisy(
    private val port: Port,
    private val onNoisy: () -> Unit
) {
    /** Starts and stops receiving the broadcast. */
    interface Port {
        fun register(onNoisy: () -> Unit)
        fun unregister()
    }

    /** Whether the broadcast is being received. */
    var listening = false
        private set

    /** The player's latest intent, from every snapshot: listen only while it means to play. */
    fun onPlayback(wantsToPlay: Boolean) {
        if (wantsToPlay) start() else stop()
    }

    /** The backend hands over, goes, or the service ends: stop listening. */
    fun stop() {
        if (!listening) return
        listening = false
        port.unregister()
    }

    private fun start() {
        if (listening) return
        listening = true
        // A broadcast already on its way when we stopped listening does nothing.
        port.register { if (listening) onNoisy() }
    }

    companion object {
        /**
         * Whether an unplug pauses the crossfade player: only while it means to play, so an
         * ended queue or a stop keeps its state (and a paused load keeps running). The same rule
         * as iOS's (`crossfadePausesOnUnplug`, PlaybackBackend.swift) except for ERROR: here a
         * fade whose incoming song failed sets it while the outgoing song still sounds (see
         * MusicService's FOCUS_RELEASING_STATES), so it pauses; on iOS the system silences the
         * engines anyway, and its error state is kept.
         */
        fun pausesOnUnplug(playWhenReady: Boolean, state: AudioPlayerState): Boolean =
            playWhenReady && state !in KEEPS_STATE

        private val KEEPS_STATE = setOf(
            AudioPlayerState.IDLE,
            AudioPlayerState.STOPPED,
            AudioPlayerState.ENDED
        )
    }

    /** Registers a receiver of AudioManager.ACTION_AUDIO_BECOMING_NOISY on [context]. */
    class AndroidPort(private val context: Context) : Port {
        private var receiver: BroadcastReceiver? = null

        override fun register(onNoisy: () -> Unit) {
            if (receiver != null) return
            val created = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) onNoisy()
                }
            }
            receiver = created
            // A protected system broadcast, registered as ExoPlayer's AudioBecomingNoisyManager
            // does (no export flag is needed for system broadcasts on Android 14).
            context.registerReceiver(created, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        }

        override fun unregister() {
            val current = receiver ?: return
            receiver = null
            context.unregisterReceiver(current)
        }
    }
}
