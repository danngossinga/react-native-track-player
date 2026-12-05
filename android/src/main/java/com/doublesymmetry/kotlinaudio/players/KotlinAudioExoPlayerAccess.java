package com.doublesymmetry.kotlinaudio.players;

import com.google.android.exoplayer2.ExoPlayer;

/**
 * Gives the standard backend the ExoPlayer inside KotlinAudio v2.1.0, so a seek can wait for
 * ExoPlayer's own state: KotlinAudio's `playerState` is updated one message later (right after a
 * seek it still says READY) and mixes in pauses (PAUSED while ExoPlayer is buffering).
 *
 * `BaseAudioPlayer.getExoPlayer()` is protected. Java lets a class of the same package call it, so
 * this file is in KotlinAudio's package on purpose: no reflection, and a KotlinAudio that drops the
 * method fails the build instead of the app.
 */
public final class KotlinAudioExoPlayerAccess {
    private KotlinAudioExoPlayerAccess() {}

    public static ExoPlayer exoPlayerOf(BaseAudioPlayer player) {
        return player.getExoPlayer();
    }
}
