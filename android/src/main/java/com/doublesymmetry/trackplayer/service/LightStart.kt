// Every new preparation of an adaptive (HLS) track starts on its lightest quality, then the player
// chooses by the measured network: the same rule as the iOS player (IOSLightStart.swift), in both
// playback modes (DJE-268, owner's choices of 2026-12-10: "light then climb", then "every start
// that is not preloaded starts light, not only the first").
//
// Why: the start segments the proxy prepares during the press are the lightest quality (96k).
// Once a player has measured a good network it starts the next track straight in 192k: it then
// waits for two heavy segments and throws the prepared light ones away, about +1 s to the sound
// on a weak 4G link without a ceiling (both phones, 2026-12-10).
//
// The rule ("light start"): a selection made for a track that has loaded nothing yet sees a network
// of 1 bit/s, so it takes the lowest quality. A track being started (its player is asked to play)
// stays light until it plays (its position moves): ending earlier made ExoPlayer re-plan before
// the first sound, about +60 ms on the emulator (2026-12-11). A preloaded track (its player is not
// asked to play yet, or a next track loading early in the standard mode's playlist) stays light
// until it plays or has loaded `startSegments` segments (the setupPlayer option
// `lightStartSegments`, 2 by default: the segments the proxy predicts), so it does not fill its
// whole buffer with them. Then the selection sees the real estimate and climbs at ExoPlayer's usual
// pace (10 s of buffer before an increase).
//
// Root cause of a second problem fixed here (ExoPlayer 2.19.0, read on the Mac): Media's master
// lists each quality with BANDWIDTH and CODECS only, so the formats ExoPlayer derives have no
// channel count and no sample rate (-1). DefaultTrackSelector then refuses to group them for
// adaptation (`AudioTrackInfo.isCompatibleForAdaptationWith`) unless
// `allowAudioMixedChannelCountAdaptiveness` / `allowAudioMixedSampleRateAdaptiveness`, and makes
// each quality a fixed selection of its own: the best one, whatever the network. The qualities
// really are alike (AAC-LC, same layout, one aligned timeline: R-MED-345).
//
// Choices a reader could not guess:
// - The crossfade engines build their own DefaultTrackSelector with the light start factory. The
//   standard mode's ExoPlayer is built inside KotlinAudio with ExoPlayer's default factory, which
//   has no hook: RNTP swaps the factory field of that selector (found by its type, so a release
//   build that renames fields still finds it) right after construction, before any track is
//   prepared. If the swap fails, a log line says so (the bench checks for it) and the standard
//   mode keeps ExoPlayer's own choice.
// - Not a quality cap: lifting `maxAudioBitrate` or `forceLowestBitrate` after the start makes a
//   new selection whose first pick differs from the loaded chunks, and ExoPlayer's HLS period then
//   drops its buffer (HlsSampleStreamWrapper's reset), an audible gap. A selection that sees a low
//   estimate switches at a segment boundary like any adaptive step.
// - A selection made while chunks are already loaded (a reselection mid-track) is never light, so
//   it behaves as before.
// - The selection keeps ExoPlayer's default adaptive settings (the ones KotlinAudio and the engines
//   used before), passed explicitly because the factory's own copies are private.
package com.doublesymmetry.trackplayer.service

import android.content.Context
import android.os.Handler
import android.util.Log
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.source.TrackGroup
import com.google.android.exoplayer2.source.chunk.MediaChunk
import com.google.android.exoplayer2.source.chunk.MediaChunkIterator
import com.google.android.exoplayer2.trackselection.AdaptiveTrackSelection
import com.google.android.exoplayer2.trackselection.DefaultTrackSelector
import com.google.android.exoplayer2.trackselection.ExoTrackSelection
import com.google.android.exoplayer2.upstream.BandwidthMeter
import com.google.android.exoplayer2.upstream.TransferListener
import com.google.android.exoplayer2.util.Clock
import com.google.common.collect.ImmutableList
import java.lang.reflect.Modifier

internal object LightStart {
    /** What a starting selection sees: below every quality, so the lowest one is taken. */
    const val START_BITRATE_ESTIMATE = 1L

    /** The `lightStartSegments` default: the two start segments the proxy predicts (ADR 0069). */
    const val DEFAULT_START_SEGMENTS = 2

    private const val TAG = "RNTP-LightStart"

    /**
     * [builder] with audio qualities that differ only by bitrate allowed to adapt. Takes a builder,
     * not parameters, so the JVM tests can check it without `buildUpon`, which needs Android's
     * SparseArray.
     */
    fun adaptiveAudio(builder: DefaultTrackSelector.Parameters.Builder): DefaultTrackSelector.Parameters.Builder =
        builder
            .setAllowAudioMixedChannelCountAdaptiveness(true)
            .setAllowAudioMixedSampleRateAdaptiveness(true)

    /**
     * A track selector for a player this library builds (the crossfade engines). Call [watch] with
     * the same [playIntent] once the player exists.
     */
    fun trackSelector(context: Context, startSegments: Int, playIntent: PlayIntent): DefaultTrackSelector =
        DefaultTrackSelector(context.applicationContext, SelectionFactory(startSegments, playIntent)).apply {
            setParameters(adaptiveAudio(parameters.buildUpon()).build())
        }

    /**
     * Whether the player is asked to play (its playWhenReady), readable from ExoPlayer's loading
     * thread, where selections are updated. Kept current by [watch] on the player's own thread.
     */
    class PlayIntent {
        @Volatile
        var asked = false
            internal set
    }

    /** Keeps [intent] equal to [player]'s playWhenReady (call on the player's application thread). */
    fun watch(player: ExoPlayer, intent: PlayIntent) {
        intent.asked = player.playWhenReady
        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                intent.asked = playWhenReady
            }
        })
    }

    /**
     * For a player built elsewhere (KotlinAudio's, standard mode), before it prepares anything:
     * same parameters, and the light start factory put in its selector. Returns false, with a log
     * line, when either part cannot be done.
     */
    fun applyTo(player: ExoPlayer, startSegments: Int): Boolean {
        val selector = player.trackSelector as? DefaultTrackSelector
        if (selector == null) {
            Log.w(TAG, "light_start selector_unavailable")
            return false
        }
        selector.setParameters(adaptiveAudio(selector.parameters.buildUpon()).build())
        val intent = PlayIntent()
        watch(player, intent)
        val installed = replaceFieldOfType(selector, ExoTrackSelection.Factory::class.java, SelectionFactory(startSegments, intent))
        Log.i(TAG, if (installed) "light_start installed" else "light_start factory_unavailable")
        return installed
    }

    /**
     * Puts [value] in the one instance field of [target]'s own class whose declared type is [type].
     * Returns false when there is not exactly one such field or it cannot be set.
     */
    fun <T : Any> replaceFieldOfType(target: Any, type: Class<T>, value: T): Boolean {
        val slots = target.javaClass.declaredFields.filter { field ->
            !Modifier.isStatic(field.modifiers) && field.type == type
        }
        val slot = slots.singleOrNull() ?: return false
        return runCatching {
            slot.isAccessible = true
            slot.set(target, value)
            slot.get(target) === value
        }.getOrDefault(false)
    }

    /** ExoPlayer's default adaptive factory, whose selections start light. */
    class SelectionFactory(
        private val startSegments: Int,
        private val playIntent: PlayIntent
    ) : AdaptiveTrackSelection.Factory() {
        override fun createAdaptiveTrackSelection(
            group: TrackGroup,
            tracks: IntArray,
            type: Int,
            bandwidthMeter: BandwidthMeter,
            adaptationCheckpoints: ImmutableList<AdaptiveTrackSelection.AdaptationCheckpoint>
        ): AdaptiveTrackSelection {
            val start = StartPhase(startSegments)
            return Selection(group, tracks, type, StartMeter(bandwidthMeter, start), adaptationCheckpoints, start, playIntent)
        }
    }

    /**
     * Whether a selection is still starting. Decided at its first update (light only if nothing
     * was loaded yet) and ended for good once the track plays or holds [startSegments] segments.
     * ExoPlayer updates a selection on its loading thread only.
     *
     * "Plays" = the position moved and is not negative. In the standard mode one ExoPlayer holds the
     * whole queue, and a next track that loads while the current one plays gets a negative period
     * position that rises with the current track (MediaPeriodHolder.toPeriodTime): that is a
     * preload, as is a track whose player is not asked to play ([playAsked] false). Only a preload
     * ends by the segment count; a track being started ends when it plays.
     */
    class StartPhase(private val startSegments: Int) {
        @Volatile
        var light = true
            private set
        private var firstPositionUs: Long? = null

        /** Returns why this call ended the start ("playing" or "segments"), or null. */
        fun update(playbackPositionUs: Long, loadedSegments: Int, playAsked: Boolean): String? {
            if (!light) return null
            val first = firstPositionUs
            if (first == null) {
                firstPositionUs = playbackPositionUs
                if (loadedSegments > 0) light = false
                return null
            }
            val plays = playbackPositionUs > first && playbackPositionUs >= 0
            val preload = !playAsked || playbackPositionUs < 0
            if (!plays && !(preload && loadedSegments >= startSegments)) return null
            light = false
            return if (plays) "playing" else "segments"
        }
    }

    /** The player's meter, except that a starting selection reads [START_BITRATE_ESTIMATE]. */
    class StartMeter(private val meter: BandwidthMeter, private val start: StartPhase) : BandwidthMeter {
        override fun getBitrateEstimate(): Long =
            if (start.light) START_BITRATE_ESTIMATE else meter.bitrateEstimate

        override fun getTimeToFirstByteEstimateUs(): Long = meter.timeToFirstByteEstimateUs

        override fun getTransferListener(): TransferListener? = meter.transferListener

        override fun addEventListener(eventHandler: Handler, eventListener: BandwidthMeter.EventListener) =
            meter.addEventListener(eventHandler, eventListener)

        override fun removeEventListener(eventListener: BandwidthMeter.EventListener) =
            meter.removeEventListener(eventListener)
    }

    /** ExoPlayer's adaptive selection with its default settings, told where the start is. */
    class Selection(
        group: TrackGroup,
        tracks: IntArray,
        type: Int,
        meter: BandwidthMeter,
        adaptationCheckpoints: List<AdaptiveTrackSelection.AdaptationCheckpoint>,
        private val start: StartPhase,
        private val playIntent: PlayIntent
    ) : AdaptiveTrackSelection(
        group,
        tracks,
        type,
        meter,
        AdaptiveTrackSelection.DEFAULT_MIN_DURATION_FOR_QUALITY_INCREASE_MS.toLong(),
        AdaptiveTrackSelection.DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS.toLong(),
        AdaptiveTrackSelection.DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS.toLong(),
        AdaptiveTrackSelection.DEFAULT_MAX_WIDTH_TO_DISCARD,
        AdaptiveTrackSelection.DEFAULT_MAX_HEIGHT_TO_DISCARD,
        AdaptiveTrackSelection.DEFAULT_BANDWIDTH_FRACTION,
        AdaptiveTrackSelection.DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE,
        adaptationCheckpoints,
        Clock.DEFAULT
    ) {
        override fun updateSelectedTrack(
            playbackPositionUs: Long,
            bufferedDurationUs: Long,
            availableDurationUs: Long,
            queue: MutableList<out MediaChunk>,
            mediaChunkIterators: Array<out MediaChunkIterator>
        ) {
            start.update(playbackPositionUs, queue.size, playIntent.asked)?.let { reason ->
                // Same line as iOS's, so the bench can tell when each start ended.
                Log.i(TAG, "light_start lifted reason=$reason segments=${queue.size} positionUs=$playbackPositionUs")
            }
            super.updateSelectedTrack(playbackPositionUs, bufferedDurationUs, availableDurationUs, queue, mediaChunkIterators)
        }
    }
}
