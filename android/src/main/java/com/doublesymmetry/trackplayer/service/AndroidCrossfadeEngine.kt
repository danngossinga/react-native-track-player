package com.doublesymmetry.trackplayer.service

import com.doublesymmetry.kotlinaudio.models.MediaType

import android.content.Context
import android.net.Uri
import android.util.Log
import android.os.SystemClock
import com.doublesymmetry.trackplayer.model.TrackAudioItem
import com.doublesymmetry.trackplayer.utils.RejectionException
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.DefaultLoadControl
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.MediaMetadata
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.analytics.AnalyticsListener
import com.google.android.exoplayer2.audio.AudioAttributes
import com.google.android.exoplayer2.source.DefaultMediaSourceFactory
import com.google.android.exoplayer2.upstream.DefaultDataSource
import com.google.android.exoplayer2.upstream.DefaultHttpDataSource
import java.util.Locale
import kotlinx.coroutines.delay
import timber.log.Timber
import kotlin.math.max

internal enum class AndroidCrossfadeEngineState {
    IDLE,
    LOADING,
    READY,
    PLAYING,
    PAUSED,
    ENDED,
    FAILED
}

internal fun androidXfadeLog(message: String) {
    val timestamp = runCatching { SystemClock.elapsedRealtimeNanos() }
        .getOrElse { System.nanoTime() }
    val formatted = "[XF-ORCH][$timestamp] $message"
    runCatching { Log.i("RNTP-Crossfade", formatted) }
    runCatching { Timber.tag("RNTP-Crossfade").d(formatted) }
}

/**
 * The `playback-error` code of an ExoPlayer error, as the standard player sends it: KotlinAudio
 * turns ERROR_CODE_IO_BAD_HTTP_STATUS into io-bad-http-status and MusicService adds "android-".
 * The same text here, so an expired link reads the same whichever player plays.
 */
internal fun playbackErrorCode(errorCodeName: String): String =
    "android-" + errorCodeName.removePrefix("ERROR_CODE_").lowercase(Locale.ROOT).replace('_', '-')

internal interface AndroidCrossfadeEnginePort {
    val name: String
    /**
     * The system holds this engine's sound back (ExoPlayer's playback suppression, e.g. a call
     * took audio focus): silence is expected, so the stall watchdog does not count it. Test
     * engines are never suppressed.
     */
    val audioSuppressed: Boolean get() = false
    val positionMs: Long
    val durationMs: Long
    val bufferedMs: Long
    val isReady: Boolean
    /** Sound is coming out (or about to): ready, told to play and not held back by the system. */
    val isPlaying: Boolean
    val playbackState: Int
    val currentVolume: Float
    val playerErrorMessage: String?
    /**
     * The failure's code in the form the standard player sends it to JS (`playback-error`), so
     * the app reads the same code whichever player plays. Null while nothing failed. Test
     * engines leave it null; the orchestrator then sends a generic code.
     */
    val playerErrorCode: String? get() = null

    fun isPreparedFor(item: TrackAudioItem): Boolean
    suspend fun prepare(
        item: TrackAudioItem,
        positionMs: Long = 0L,
        // No default: every call passes the app's setting (prepareTimeoutMs).
        timeoutMs: Long,
        ticket: PlaybackOperationTicket? = null
    )
    fun play(rate: Float = 1f)

    /**
     * Waits for the player to play after [play], at most [timeoutMs] in all (no default: every
     * call passes the app's playStartTimeoutMs). Throws `crossfade_play_start_timeout` or
     * `crossfade_engine_error` with the player paused, and a cancellation when [ticket] is
     * cancelled, the engine is reset or the audio focus is lost (see [PlayStartGate]).
     */
    suspend fun awaitPlaying(timeoutMs: Long, ticket: PlaybackOperationTicket)
    fun pause()
    fun reset()
    fun release()
    suspend fun seekTo(
        positionMs: Long,
        timeoutMs: Long,
        ticket: PlaybackOperationTicket? = null
    )
    fun setVolume(value: Float)
    fun setRate(value: Float)
}

/** The four buffer durations (ms) a crossfade engine's ExoPlayer is built with. */
internal data class CrossfadeBufferDurations(
    val minBufferMs: Int,
    val maxBufferMs: Int,
    val bufferForPlaybackMs: Int,
    val bufferForPlaybackAfterRebufferMs: Int
)

/**
 * The start rule, same as the iOS engine: a track starts once [playBufferMs] of audio has arrived
 * (the `playBuffer` option, ExoPlayer's 2.5 s by default; with 4 s segments, the first segment).
 * Only that start threshold is the app's: the other buffers keep ExoPlayer's defaults, raised to
 * the start buffer when it is larger, since ExoPlayer requires min >= start and max >= min.
 */
internal fun crossfadeBufferDurations(playBufferMs: Int): CrossfadeBufferDurations {
    val startMs = max(0, playBufferMs)
    val rebufferMs = DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
    val minMs = max(DefaultLoadControl.DEFAULT_MIN_BUFFER_MS, max(startMs, rebufferMs))
    return CrossfadeBufferDurations(
        minBufferMs = minMs,
        maxBufferMs = max(DefaultLoadControl.DEFAULT_MAX_BUFFER_MS, minMs),
        bufferForPlaybackMs = startMs,
        bufferForPlaybackAfterRebufferMs = rebufferMs
    )
}

internal fun crossfadeLoadControl(playBufferMs: Int): DefaultLoadControl {
    val durations = crossfadeBufferDurations(playBufferMs)
    return DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            durations.minBufferMs,
            durations.maxBufferMs,
            durations.bufferForPlaybackMs,
            durations.bufferForPlaybackAfterRebufferMs
        )
        .build()
}

internal class AndroidCrossfadeEngine(
    context: Context,
    override val name: String,
    audioContentType: Int,
    handleAudioFocus: Boolean,
    playBufferMs: Int = DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
    lightStartSegments: Int = LightStart.DEFAULT_START_SEGMENTS
) : AndroidCrossfadeEnginePort {
    override val audioSuppressed: Boolean
        get() = player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
    private val httpDataSourceFactory = DefaultHttpDataSource.Factory()
    private val dataSourceFactory = DefaultDataSource.Factory(context, httpDataSourceFactory)
    // A direct file the server refuses fails at once, as on iOS; a load with no answer still
    // tries again (CrossfadeLoadErrorPolicy). Set before each load, read on ExoPlayer's thread.
    @Volatile private var refusalEndsLoad = false
    private val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        .setLoadErrorHandlingPolicy(CrossfadeLoadErrorPolicy { refusalEndsLoad })
    private var preparedItem: TrackAudioItem? = null
    private var preparedTrackKey: String? = null
    private var operationGeneration = 0L
    private val playStartGate = PlayStartGate(nowMs = { SystemClock.elapsedRealtime() })
    // Tells this engine's light start whether its track is being started or preloaded (LightStart.kt).
    private val lightStartPlayIntent = LightStart.PlayIntent()

    val player: ExoPlayer = ExoPlayer.Builder(context)
        .setMediaSourceFactory(mediaSourceFactory)
        .setLoadControl(crossfadeLoadControl(playBufferMs))
        // Every new track starts on its lightest quality, then climbs (LightStart.kt).
        .setTrackSelector(LightStart.trackSelector(context, lightStartSegments, lightStartPlayIntent))
        .build()
        .apply {
            LightStart.watch(this, lightStartPlayIntent)
            volume = 0f
            playWhenReady = false
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(audioContentType)
                    .build(),
                handleAudioFocus
            )
            // Time to first sound (DJE-268): on Android the first audible sample leaves about
            // 120 ms after the "playing" state (emulator bench, 2026-12-09), so the bench times
            // the real sound from ExoPlayer's own estimate (which can lie a few ms in the future). One
            // line per start, resume or seek, plus one per underrun (more on a bad network). iOS
            // logs the same marker at its first .playing (IOSCrossfadeEngine), where the sound
            // follows within a few ms. Ping-pong engines only, on both platforms: the standard
            // backend has no marker on either.
            addAnalyticsListener(object : AnalyticsListener {
                override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime, playoutStartSystemTimeMs: Long) {
                    androidXfadeLog("audio_playout_start engine=$name startMs=$playoutStartSystemTimeMs")
                }

                override fun onAudioUnderrun(
                    eventTime: AnalyticsListener.EventTime,
                    bufferSize: Int,
                    bufferSizeMs: Long,
                    elapsedSinceLastFeedMs: Long
                ) {
                    androidXfadeLog("audio_underrun engine=$name bufferMs=$bufferSizeMs sinceFeedMs=$elapsedSinceLastFeedMs")
                }
            })
        }

    var state: AndroidCrossfadeEngineState = AndroidCrossfadeEngineState.IDLE
        private set

    val preparedQueueId: Long?
        get() = preparedItem?.track?.queueId

    override fun isPreparedFor(item: TrackAudioItem): Boolean = preparedTrackKey == trackKeyFor(item)

    override val positionMs: Long
        get() = max(0L, player.currentPosition)

    override val durationMs: Long
        get() = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0L

    override val bufferedMs: Long
        get() = max(positionMs, player.bufferedPosition)

    override val isReady: Boolean
        get() = player.playbackState == Player.STATE_READY

    override val isPlaying: Boolean
        get() = player.isPlaying

    override val playbackState: Int
        get() = player.playbackState

    override val currentVolume: Float
        get() = player.volume

    override val playerErrorMessage: String?
        get() = player.playerError?.message

    override val playerErrorCode: String?
        get() = player.playerError?.errorCodeName?.let(::playbackErrorCode)

    override suspend fun prepare(
        item: TrackAudioItem,
        positionMs: Long,
        timeoutMs: Long,
        ticket: PlaybackOperationTicket?
    ) {
        operationGeneration += 1
        val generation = operationGeneration
        ticket?.ensureActive()
        val trackKey = trackKeyFor(item)
        androidXfadeLog("$name prepare start trackKey=$trackKey positionMs=$positionMs")
        state = AndroidCrossfadeEngineState.LOADING
        configureRequestOptions(item)
        player.playWhenReady = false
        player.pause()
        player.stop()
        player.clearMediaItems()
        player.setMediaItem(buildMediaItem(item))
        player.prepare()
        player.seekTo(max(0L, positionMs))
        preparedItem = item
        preparedTrackKey = trackKey

        val startedAt = SystemClock.elapsedRealtime()
        while (player.playbackState != Player.STATE_READY) {
            if (player.playbackState == Player.STATE_ENDED) {
                if (operationGeneration == generation) state = AndroidCrossfadeEngineState.ENDED
                throw RejectionException("$name ended before it was ready.", "crossfade_engine_ended")
            }
            if (player.playerError != null) {
                if (operationGeneration == generation) state = AndroidCrossfadeEngineState.FAILED
                throw RejectionException(player.playerError?.message ?: "$name failed to prepare.", "crossfade_engine_error")
            }
            if (SystemClock.elapsedRealtime() - startedAt > timeoutMs) {
                if (operationGeneration == generation) state = AndroidCrossfadeEngineState.FAILED
                throw RejectionException("$name did not become ready.", "crossfade_prepare_timeout")
            }
            if (ticket == null) delay(25) else ticket.delayOrThrow(25)
        }

        ticket?.ensureActive()
        if (operationGeneration != generation) {
            throw PlaybackOperationCancelledException("engine_reset")
        }
        state = AndroidCrossfadeEngineState.READY
        androidXfadeLog("$name prepare end ready=true durationMs=$durationMs bufferedMs=$bufferedMs")
    }

    override fun play(rate: Float) {
        androidXfadeLog("$name play positionMs=$positionMs volume=${player.volume} rate=$rate")
        player.setPlaybackSpeed(max(0.1f, rate))
        player.playWhenReady = true
        player.play()
        state = AndroidCrossfadeEngineState.PLAYING
    }

    override suspend fun awaitPlaying(timeoutMs: Long, ticket: PlaybackOperationTicket) {
        val generation = operationGeneration
        playStartGate.await(
            timeoutMs = timeoutMs,
            ticket = ticket,
            observe = { playStartObservationOf(player, isCurrent = operationGeneration == generation) },
            onFailed = {
                androidXfadeLog("$name play start failed playbackState=${player.playbackState}")
                // Silent: a player that becomes ready later must not start by itself.
                player.playWhenReady = false
                player.pause()
                state = AndroidCrossfadeEngineState.FAILED
            }
        )
    }

    override fun pause() {
        androidXfadeLog("$name pause positionMs=$positionMs")
        player.playWhenReady = false
        player.pause()
        state = AndroidCrossfadeEngineState.PAUSED
    }

    fun stop() {
        androidXfadeLog("$name stop positionMs=$positionMs")
        player.playWhenReady = false
        player.pause()
        player.stop()
        state = AndroidCrossfadeEngineState.IDLE
    }

    override fun reset() {
        operationGeneration += 1
        androidXfadeLog("$name reset")
        player.playWhenReady = false
        player.pause()
        player.stop()
        player.clearMediaItems()
        player.volume = 0f
        preparedItem = null
        preparedTrackKey = null
        state = AndroidCrossfadeEngineState.IDLE
    }

    override fun release() {
        operationGeneration += 1
        androidXfadeLog("$name release")
        player.release()
        preparedItem = null
        preparedTrackKey = null
        state = AndroidCrossfadeEngineState.IDLE
    }

    override suspend fun seekTo(
        positionMs: Long,
        timeoutMs: Long,
        ticket: PlaybackOperationTicket?
    ) {
        val generation = operationGeneration
        ticket?.ensureActive()
        val target = max(0L, positionMs)
        androidXfadeLog("$name seek start positionMs=$target")
        player.seekTo(target)
        val startedAt = SystemClock.elapsedRealtime()
        while (player.playbackState == Player.STATE_BUFFERING) {
            if (SystemClock.elapsedRealtime() - startedAt > timeoutMs) {
                throw RejectionException("$name did not finish seeking.", "crossfade_seek_timeout")
            }
            if (ticket == null) delay(25) else ticket.delayOrThrow(25)
        }
        ticket?.ensureActive()
        if (operationGeneration != generation) {
            throw PlaybackOperationCancelledException("engine_reset")
        }
        androidXfadeLog("$name seek end positionMs=${this.positionMs} state=${player.playbackState}")
    }

    override fun setVolume(value: Float) {
        player.volume = value
    }

    override fun setRate(value: Float) {
        player.setPlaybackSpeed(max(0.1f, value))
    }

    private fun configureRequestOptions(item: TrackAudioItem) {
        // HLS goes through the app's local proxy, which already tries the server again itself
        // (smart-music-player maps bought songs to `hls`, 30 s previews to direct files).
        refusalEndsLoad = item.type != MediaType.HLS
        val options = item.options
        httpDataSourceFactory.setDefaultRequestProperties(options?.headers ?: emptyMap())
        options?.userAgent?.takeIf { it.isNotBlank() }?.let {
            httpDataSourceFactory.setUserAgent(it)
        }
    }

    private fun buildMediaItem(item: TrackAudioItem): MediaItem {
        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtist(item.artist)
            .setAlbumTitle(item.albumTitle)
        item.artwork?.takeIf { it.isNotBlank() && it != "null" }?.let {
            metadataBuilder.setArtworkUri(Uri.parse(it))
        }
        return MediaItem.Builder()
            .setUri(Uri.parse(item.audioUrl))
            .setMediaMetadata(metadataBuilder.build())
            .build()
    }

    private fun trackKeyFor(item: TrackAudioItem): String {
        return item.track.originalItem?.getString("id")?.takeIf { it.isNotBlank() }
            ?: item.audioUrl
    }

}

/**
 * How long a crossfade engine waits for a track to become ready (`crossfade_prepare_timeout`), or
 * for a seek to finish buffering (`crossfade_seek_timeout`), unless the app sets `prepareTimeoutMs`.
 */
internal const val DEFAULT_PREPARE_TIMEOUT_MS = 5000L

/** How long the standard backend waits for a restored track to be ready (`standardReadyTimeoutMs`). */
internal const val DEFAULT_STANDARD_READY_TIMEOUT_MS = 5000L
internal const val STANDARD_READY_TIMEOUT_KEY = "standardReadyTimeoutMs"

/** How long a crossfade engine waits for playback to start after a play (`playStartTimeoutMs`). Same as iOS. */
internal const val DEFAULT_PLAY_START_TIMEOUT_MS = 8000L
internal const val PLAY_START_TIMEOUT_KEY = "playStartTimeoutMs"

/**
 * How early, before the end of a song, the next song (already loaded on the other engine) is told
 * to play at a seamless advance (`seamlessStartLeadMs`), so its first sound meets the last one of
 * the song that ends: a ready player takes a few tens of ms to make sound. Same as iOS. A value
 * to tune by ear on phones (an overlap is heard less than a gap).
 */
internal const val DEFAULT_SEAMLESS_START_LEAD_MS = 40L
internal const val SEAMLESS_START_LEAD_KEY = "seamlessStartLeadMs"

/** How long the standard backend waits for a seek to complete (`standardSeekTimeoutMs`). Same as iOS. */
internal const val DEFAULT_STANDARD_SEEK_TIMEOUT_MS = 25000L
internal const val STANDARD_SEEK_TIMEOUT_KEY = "standardSeekTimeoutMs"

/**
 * A timeout option (`prepareTimeoutMs`, `playStartTimeoutMs`...), in milliseconds, read from setup
 * or update options: null when it is absent or not a number from 1 to 2147483646, so the current
 * value is kept.
 */
internal fun timeoutOptionFrom(value: Any?): Long? {
    val ms = (value as? Number)?.toDouble() ?: return null
    // Same bounds as iOS: 1 ms to 2^31 - 2 ms.
    if (!ms.isFinite() || ms < 1.0 || ms >= Int.MAX_VALUE.toDouble()) return null
    return ms.toLong()
}

internal const val PREPARE_TIMEOUT_KEY = "prepareTimeoutMs"

/** One of the app's timeouts: one value, kept until a valid new one comes (main thread only). */
internal class TimeoutSetting(defaultMs: Long) {
    var milliseconds: Long = defaultMs
        private set

    /**
     * Takes a valid value (the option's raw value). Returns false when the value is ignored and
     * the current one kept.
     */
    fun apply(value: Any?): Boolean {
        val timeout = timeoutOptionFrom(value) ?: return false
        milliseconds = timeout
        return true
    }
}
