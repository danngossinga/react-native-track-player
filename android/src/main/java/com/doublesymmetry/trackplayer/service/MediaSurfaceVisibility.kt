package com.doublesymmetry.trackplayer.service

import com.doublesymmetry.trackplayer.model.TrackAudioItem

/**
 * Whether the orchestrated (PingPong) backend shows its media card (notification and active
 * media session) at all.
 *
 * The app sets the player up before the fan picks anything (a warm-up at sign-in, so the first
 * play starts fast). With an empty queue there is nothing to show, and publishing anyway put an
 * empty card in the shade (no title, just a play button). iOS shows nothing in that state: its
 * Now Playing info is only set when a track loads. To keep both platforms the same, the card
 * appears with the first current track and goes away when there is none.
 */
internal object MediaSurfaceVisibility {
    /** True when [currentItem] exists, so the card has a track to describe. */
    fun shows(currentItem: TrackAudioItem?): Boolean = currentItem != null
}
