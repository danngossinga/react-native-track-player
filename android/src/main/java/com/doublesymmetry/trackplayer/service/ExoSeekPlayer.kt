package com.doublesymmetry.trackplayer.service

import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.Timeline

/**
 * The [StandardSeekPlayer] of the standard backend: ExoPlayer itself. A class of its own (not
 * inside the backend, which needs a KotlinAudio player) so tests run it on a real ExoPlayer.
 */
internal class ExoSeekPlayer(
    private val exoPlayer: ExoPlayer,
    /** KotlinAudio's prepare: it does nothing on an empty queue. */
    private val prepare: () -> Unit
) : StandardSeekPlayer {
    private var listener: Player.Listener? = null

    // ExoPlayer's item tag: one object per queued track. KotlinAudio's own item is replaced by a
    // metadata update, which must not cancel a seek (on iOS the track is the same).
    override val currentTrack: Any?
        get() = exoPlayer.currentMediaItem?.let { it.localConfiguration?.tag ?: it }

    override val state: StandardSeekPlayerState
        get() = when {
            exoPlayer.playerError != null -> StandardSeekPlayerState.FAILED
            exoPlayer.playbackState == Player.STATE_BUFFERING -> StandardSeekPlayerState.BUFFERING
            exoPlayer.playbackState == Player.STATE_IDLE -> StandardSeekPlayerState.STOPPED
            else -> StandardSeekPlayerState.SETTLED
        }

    override fun reloadPaused() {
        exoPlayer.playWhenReady = false
        prepare()
    }

    override fun seekTo(positionMs: Long) = exoPlayer.seekTo(positionMs)

    /**
     * Calls [onChanged] at each change that can end a seek or let the next one start. ExoPlayer
     * has fully updated itself before it tells its listeners.
     */
    fun watch(onChanged: () -> Unit) {
        unwatch()
        listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) = onChanged()
            override fun onPlayerError(error: PlaybackException) = onChanged()
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = onChanged()
            override fun onTimelineChanged(timeline: Timeline, reason: Int) = onChanged()
        }.also(exoPlayer::addListener)
    }

    fun unwatch() {
        listener?.let(exoPlayer::removeListener)
        listener = null
    }
}
