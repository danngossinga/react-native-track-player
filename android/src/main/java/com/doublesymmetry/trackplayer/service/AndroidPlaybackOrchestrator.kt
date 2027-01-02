package com.doublesymmetry.trackplayer.service

import android.content.Context
import com.doublesymmetry.kotlinaudio.models.AudioPlayerState
import com.doublesymmetry.kotlinaudio.models.RepeatMode
import com.doublesymmetry.trackplayer.model.TrackAudioItem
import com.doublesymmetry.trackplayer.utils.RejectionException
import com.google.android.exoplayer2.Player
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal enum class AndroidPlaybackOrchestratorState {
    IDLE,
    LOADING,
    PLAYING_SINGLE,
    PRELOADING_NEXT,
    CROSSFADING,
    PAUSED,
    PAUSED_DURING_CROSSFADE,
    SEEKING,
    SKIPPING,
    STOPPED,
    ENDED,
    ERROR
}

internal data class AndroidPlaybackSnapshot(
    val currentIndex: Int,
    val queueSize: Int,
    val currentItem: TrackAudioItem?,
    val playbackState: AudioPlayerState,
    val orchestratorState: AndroidPlaybackOrchestratorState,
    val playWhenReady: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val bufferedMs: Long,
    val rate: Float,
    val hasPrevious: Boolean,
    val hasNext: Boolean
)

internal data class AndroidPlaybackHandoffQuiescence(
    val playWhenReady: Boolean,
    val volume: Float
)

internal interface AndroidPlaybackOrchestratorDelegate {
    fun onPlaybackStateChanged(state: AudioPlayerState)
    fun onActiveTrackChanged(
        index: Int?,
        previousIndex: Int?,
        oldPositionMs: Long,
        previousItem: TrackAudioItem? = null
    )
    fun onQueueEnded(index: Int, positionMs: Long)
    fun onCrossfadeState(
        state: String,
        fromIndex: Int,
        toIndex: Int,
        elapsedMs: Int? = null,
        fromVolume: Float? = null,
        toVolume: Float? = null,
        errorCode: String? = null
    )
    fun onNowPlayingChanged(index: Int)
    fun onPlaybackError(code: String, message: String?)
    fun onSnapshotChanged(snapshot: AndroidPlaybackSnapshot)
}

internal class AndroidPlaybackOrchestrator private constructor(
    private val scope: CoroutineScope,
    private val delegate: AndroidPlaybackOrchestratorDelegate,
    private val engineA: AndroidCrossfadeEnginePort,
    private val engineB: AndroidCrossfadeEnginePort
) {
    /**
     * How long an engine may take to load a track or finish a seek (ms). Read at every load and
     * seek, so a new value from the app applies to the next one at once; the service points it at
     * its own setting.
     */
    var prepareTimeoutMs: () -> Long = { DEFAULT_PREPARE_TIMEOUT_MS }

    /**
     * A monotonic clock (ms) the fade ramp reads to catch up when its ticks run late (see the ramp
     * loop in crossFade). Tests replace it: forTesting freezes it, so their ramps count ticks.
     */
    internal var monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L }

    /** How long playback may take in all to start after a play (ms), read at every wait like [prepareTimeoutMs]. */
    var playStartTimeoutMs: () -> Long = { DEFAULT_PLAY_START_TIMEOUT_MS }

    /** How early the next song starts at a seamless advance (ms), read at every advance. */
    var seamlessStartLeadMs: () -> Long = { DEFAULT_SEAMLESS_START_LEAD_MS }

    constructor(
        context: Context,
        scope: CoroutineScope,
        audioContentType: Int,
        handleAudioFocus: Boolean,
        playBufferMs: Int,
        lightStartSegments: Int,
        delegate: AndroidPlaybackOrchestratorDelegate
    ) : this(
        scope,
        delegate,
        AndroidCrossfadeEngine(context, "engineA", audioContentType, handleAudioFocus, playBufferMs, lightStartSegments),
        AndroidCrossfadeEngine(context, "engineB", audioContentType, handleAudioFocus, playBufferMs, lightStartSegments)
    )

    private var activeEngine = engineA

    /** Either engine's sound is held back by the system (a call...): not a stall (StallWatchdog). */
    val audioSuppressed: Boolean get() = engineA.audioSuppressed || engineB.audioSuppressed
    private var standbyEngine = engineB
    private var queue: List<TrackAudioItem> = emptyList()
    private var lastEmittedPlaybackState: AudioPlayerState? = null
    /** The playback state of the last snapshot published (media surface), see monitorActiveEngine. */
    private var lastSnapshotPlaybackState: AudioPlayerState? = null
    private var preloadJob: Job? = null
    private var standbyMaintenanceJob: Job? = null
    /** The seamless advance waiting for the end of the current song ([startSeamlessAdvanceIfDue]). */
    private var seamlessJob: Job? = null
    private var preloadTargetIndex: Int? = null
    private var queueGeneration: Long = 0L
    private var monitorJob: Job? = null
    private var crossfadeRunId = 0
    private var activeCrossfadeFromIndex: Int? = null
    private var activeCrossfadeToIndex: Int? = null
    private var activeCrossfadeCancellation: CompletableDeferred<Unit>? = null
    // Set while an armed crossfade is still waiting for its start position. Completing it makes
    // the fade start right away: a manual "next" asks for that (crossFade with waitUntil already
    // reached), like the iOS orchestrator does with its scheduled crossfade.
    private var scheduledCrossfadeStartNow: CompletableDeferred<Unit>? = null
    private var preparedCrossfadeFromIndex: Int? = null
    private var preparedCrossfadeToIndex: Int? = null
    private var preparedCrossfadeSeekToMs: Long = 0L
    private var nowPlayingOverride: TrackAudioItem? = null
    private val operationController = PlaybackOperationController()

    /** The ticket of the active engine's play start being waited for ([awaitPlaybackStart]), if any. */
    private var playStart: PlaybackOperationTicket? = null

    /**
     * The ticket of a [crossFadePrepare] loading the next song on the standby engine, if any. A
     * queue change that interrupts only this leaves the playing song alone, as on iOS (where
     * cancelling a prepare resets the standby player only): Djeeloo phone proof 2026-12-27, songs
     * appended right after a fade stopped and reloaded the playing one (about 120 ms of silence).
     */
    private var standbyPrepare: PlaybackOperationTicket? = null

    /** The ticket of the crossfade whose incoming song's start is being waited for, if any. */
    private var incomingStart: PlaybackOperationTicket? = null

    /** The last play start that failed: crossFade's error handling must not report it again. */
    private var playStartFailure: RejectionException? = null

    /**
     * The engine whose failure was last reported to JS ([reportActiveEngineFailure]); cleared
     * by each new prepare, so a song that fails again after a reload is reported again.
     */
    private var reportedFailureEngine: AndroidCrossfadeEnginePort? = null

    var currentIndex: Int = -1
        private set

    var playWhenReady: Boolean = false
        private set

    var volume: Float = 1f
        private set

    var rate: Float = 1f
        private set

    var repeatMode: RepeatMode = RepeatMode.OFF
        private set

    val transitionGeneration: Long
        get() = crossfadeRunId.toLong()

    var state: AndroidPlaybackOrchestratorState = AndroidPlaybackOrchestratorState.IDLE
        private set

    val currentTrack: TrackAudioItem?
        get() = queue.getOrNull(currentIndex)

    /** The position the running seek asked for; [positionMs] reports it while SEEKING. */
    /** The running seek and its target; see [positionMs]. */
    private var seekTarget: Pair<PlaybackOperationTicket, Long>? = null

    // During a seek the engine still reports where it was; the media session, progress events and
    // a relative seek read the asked position instead, like iOS's `currentTime`. A seek after a
    // stop prepares the song again first (LOADING), where the engine reports its reset position,
    // usually 0: the target is read then too (Greptile on fork PR 46). It is set by a seek only
    // and cleared when the seek ends and when any other operation begins, so another operation's
    // LOADING never reads it.
    val positionMs: Long
        get() = when (state) {
            AndroidPlaybackOrchestratorState.SEEKING,
            AndroidPlaybackOrchestratorState.LOADING -> seekTarget?.second ?: activeEngine.positionMs
            AndroidPlaybackOrchestratorState.CROSSFADING,
            AndroidPlaybackOrchestratorState.PAUSED_DURING_CROSSFADE -> standbyEngine.positionMs
            else -> activeEngine.positionMs
        }

    val durationMs: Long
        get() = when (state) {
            AndroidPlaybackOrchestratorState.CROSSFADING,
            AndroidPlaybackOrchestratorState.PAUSED_DURING_CROSSFADE -> standbyEngine.durationMs
            else -> activeEngine.durationMs
        }

    val bufferedMs: Long
        get() = when (state) {
            AndroidPlaybackOrchestratorState.CROSSFADING,
            AndroidPlaybackOrchestratorState.PAUSED_DURING_CROSSFADE -> standbyEngine.bufferedMs
            else -> activeEngine.bufferedMs
        }

    val playbackState: AudioPlayerState
        get() {
            if (state == AndroidPlaybackOrchestratorState.ERROR) return AudioPlayerState.ERROR
            if (state == AndroidPlaybackOrchestratorState.ENDED) return AudioPlayerState.ENDED
            if (state == AndroidPlaybackOrchestratorState.STOPPED) return AudioPlayerState.STOPPED
            if (state == AndroidPlaybackOrchestratorState.IDLE) return AudioPlayerState.IDLE
            if (state == AndroidPlaybackOrchestratorState.LOADING ||
                state == AndroidPlaybackOrchestratorState.SEEKING ||
                state == AndroidPlaybackOrchestratorState.SKIPPING
            ) {
                return AudioPlayerState.LOADING
            }
            if (state == AndroidPlaybackOrchestratorState.PAUSED ||
                state == AndroidPlaybackOrchestratorState.PAUSED_DURING_CROSSFADE
            ) {
                return AudioPlayerState.PAUSED
            }
            // During a fade the song shown is the incoming one (positionMs reads it too), so a stall
            // of that song, not of the outgoing one, stops the lock screen clock, as on iOS.
            val shownEngine = if (state == AndroidPlaybackOrchestratorState.CROSSFADING) standbyEngine else activeEngine
            if (shownEngine.playbackState == Player.STATE_BUFFERING) return AudioPlayerState.BUFFERING
            if (playWhenReady) return AudioPlayerState.PLAYING
            return AudioPlayerState.PAUSED
        }

    fun snapshot(): AndroidPlaybackSnapshot {
        return AndroidPlaybackSnapshot(
            currentIndex = currentIndex,
            queueSize = queue.size,
            currentItem = nowPlayingOverride ?: currentTrack,
            playbackState = playbackState,
            orchestratorState = state,
            playWhenReady = playWhenReady,
            positionMs = positionMs,
            durationMs = durationMs,
            bufferedMs = bufferedMs,
            rate = rate,
            hasPrevious = previousIndexFor(currentIndex) != null || positionMs > PREVIOUS_RESTART_THRESHOLD_MS,
            hasNext = nextIndexFor(currentIndex) != null
        )
    }

    suspend fun settleActiveTransition() {
        val wasCrossfading = activeCrossfadeCancellation != null
        val wasStarting = playStart != null
        val interrupted = operationController.invalidate("backend_swap") != null
        cancelPlayStart("backend_swap")
        cancelCrossfade("backend_swap", promoteIncoming = true)
        if (wasStarting && !wasCrossfading) {
            pauseCancelledStart()
        } else if (interrupted && !wasCrossfading) {
            playWhenReady = false
            preloadJob?.cancelAndJoin()
            standbyMaintenanceJob?.cancelAndJoin()
            preloadJob = null
            standbyMaintenanceJob = null
            activeEngine.reset()
            standbyEngine.reset()
            setState(AndroidPlaybackOrchestratorState.STOPPED)
        }
    }

    suspend fun beginHandoffQuiescence(): AndroidPlaybackHandoffQuiescence {
        settleActiveTransition()
        val quiescence = AndroidPlaybackHandoffQuiescence(playWhenReady, volume)
        setVolume(0f)
        pause()
        return quiescence
    }

    fun cancelHandoffQuiescence(quiescence: AndroidPlaybackHandoffQuiescence) {
        setVolume(quiescence.volume)
        if (!quiescence.playWhenReady) {
            playWhenReady = false
            activeEngine.pause()
            standbyEngine.pause()
            setState(AndroidPlaybackOrchestratorState.PAUSED)
            return
        }

        playWhenReady = true
        if (currentIndex !in queue.indices || !activeEngine.isReady) {
            setState(if (queue.isEmpty()) AndroidPlaybackOrchestratorState.IDLE else AndroidPlaybackOrchestratorState.PAUSED)
            return
        }
        activeEngine.setVolume(volume)
        activeEngine.play(rate)
        setState(AndroidPlaybackOrchestratorState.PLAYING_SINGLE)
        preloadNextIfPossible()
    }

    fun verifyPreparedForActivation(expectedIndex: Int?) {
        if (expectedIndex == null) return
        check(currentIndex == expectedIndex && activeEngine.isReady) {
            "The ping-pong playback candidate is not ready for activation."
        }
        check(state != AndroidPlaybackOrchestratorState.ERROR &&
            state != AndroidPlaybackOrchestratorState.LOADING
        ) { "The ping-pong playback candidate failed before activation." }
    }

    init {
        monitorJob = scope.launch {
            while (true) {
                try {
                    monitorActiveEngine()
                } catch (error: Exception) {
                    androidXfadeLog("monitor error=${error.message}")
                }
                delay(MONITOR_EVERY_MS)
            }
        }
    }

    fun setQueue(items: List<TrackAudioItem>) {
        val previousIndex = currentIndex.takeIf { it in queue.indices }
        val previousItem = previousIndex?.let(queue::get)
        val previousQueueId = previousItem?.track?.queueId
        val oldPositionMs = positionMs
        val nextQueue = items.toList()
        // As on iOS, where a metadata update edits the track in place and an unchanged queue returns
        // at once: the same tracks in the same order do not cancel a start being waited for. (A
        // queue set from JS has new track objects, so it is a new queue, as on iOS.)
        val sameTracks = queue.size == nextQueue.size &&
            queue.indices.all { index -> queue[index].track === nextQueue[index].track }
        if (sameTracks && (playStart != null || incomingStart != null)) {
            queue = nextQueue
            notifySnapshotChanged()
            return
        }
        // Djeeloo (2026-12-28, rename proof of app PR 495): a change of metadata alone (title,
        // artist, album, artwork, length) of the same tracks, as updateMetadataForTrack makes,
        // plays nothing differently. As on iOS, where Track.updateMetadata edits the track in
        // place, it only swaps the items and refreshes the media surface: an armed fade stays
        // armed, the prepared next song stays prepared and a fade under way runs to its end. The
        // length is read from the queue when it is used, as iOS reads it. Before, the queue sync
        // below cancelled the armed fade, reset the standby engine and prepared the next song
        // again (parity matrix row XF-META-01). An unchanged queue also returns here, as on iOS,
        // so everything below handles a queue that really changed.
        if (sameTracks && queue.indices.all { index -> playsTheSame(queue[index], nextQueue[index]) }) {
            queue = nextQueue
            notifySnapshotChanged()
            androidXfadeLog("queue relabel size=${queue.size} currentIndex=$currentIndex")
            return
        }
        val identityIndex = previousItem?.let { item -> nextQueue.indexOfFirst { it === item } } ?: -1
        val queueIdIndex = previousQueueId?.let { queueId ->
            nextQueue.indexOfFirst { it.track.queueId == queueId }
                .takeIf { nextQueue.count { it.track.queueId == queueId } == 1 }
        } ?: -1
        val retainedIndex = when {
            identityIndex >= 0 -> identityIndex
            queueIdIndex >= 0 -> queueIdIndex
            else -> -1
        }
        val invalidatedQueueJobs = listOfNotNull(preloadJob, standbyMaintenanceJob).distinct()

        val wasCrossfading = activeCrossfadeCancellation != null
        val invalidated = operationController.invalidate("queue")
        val interrupted = invalidated != null
        val startInterrupted = interrupted && invalidated === playStart
        if (startInterrupted) playStart = null
        // Only the next song's preparation was interrupted: the playing song keeps playing.
        val standbyOnlyInterrupted = interrupted && invalidated === standbyPrepare
        if (interrupted || wasCrossfading || preparedCrossfadeToIndex != null) {
            cancelCrossfade("queue", promoteIncoming = true)
        }

        queueGeneration += 1
        preloadJob?.cancel()
        preloadJob = null
        standbyMaintenanceJob?.cancel()
        standbyMaintenanceJob = null
        preloadTargetIndex = null
        standbyEngine.reset()

        queue = nextQueue
        if (previousItem != null && retainedIndex < 0) {
            playWhenReady = false
            activeEngine.reset()
            standbyEngine.reset()
            currentIndex = -1
            nowPlayingOverride = null
            delegate.onActiveTrackChanged(null, previousIndex, oldPositionMs, previousItem)
            setState(AndroidPlaybackOrchestratorState.STOPPED)
            recoverStandbyAfterQueueChange(invalidatedQueueJobs)
            androidXfadeLog("queue sync size=${queue.size} currentIndex=$currentIndex")
            return
        }

        currentIndex = retainedIndex
        if (previousIndex != null && retainedIndex != previousIndex) {
            delegate.onActiveTrackChanged(retainedIndex, previousIndex, oldPositionMs, previousItem)
        }
        if (startInterrupted && !wasCrossfading) {
            pauseCancelledStart()
        } else if (standbyOnlyInterrupted && !wasCrossfading) {
            // As on iOS: only the standby engine loses the song it was loading, and a preload the
            // preparation cancelled gives its state back.
            standbyEngine.reset()
            if (state == AndroidPlaybackOrchestratorState.PRELOADING_NEXT) {
                setState(
                    if (playWhenReady) AndroidPlaybackOrchestratorState.PLAYING_SINGLE
                    else AndroidPlaybackOrchestratorState.PAUSED
                )
            } else {
                notifySnapshotChanged()
            }
        } else if (interrupted && !wasCrossfading) {
            playWhenReady = false
            activeEngine.reset()
            standbyEngine.reset()
            setState(AndroidPlaybackOrchestratorState.STOPPED)
        } else if (state == AndroidPlaybackOrchestratorState.PRELOADING_NEXT) {
            setState(
                if (playWhenReady) AndroidPlaybackOrchestratorState.PLAYING_SINGLE
                else AndroidPlaybackOrchestratorState.PAUSED
            )
        } else {
            notifySnapshotChanged()
        }
        recoverStandbyAfterQueueChange(invalidatedQueueJobs)
        androidXfadeLog("queue sync size=${queue.size} currentIndex=$currentIndex")
    }

    suspend fun load(item: TrackAudioItem) = withPlaybackOperation { ticket ->
        cancelCrossfade("load", promoteIncoming = false)
        standbyMaintenanceJob?.cancelAndJoin()
        standbyMaintenanceJob = null
        preloadJob?.cancelAndJoin()
        nowPlayingOverride = null
        val existingIndex = queue.indexOfFirst { it.track.queueId == item.track.queueId }
        if (existingIndex >= 0) {
            startTrackAt(existingIndex, 0L, emitTrackChange = true, oldPositionMs = activeEngine.positionMs, ticket = ticket)
        } else {
            queue = listOf(item)
            currentIndex = 0
            activeEngine.reset()
            standbyEngine.reset()
            setState(AndroidPlaybackOrchestratorState.LOADING)
            // Announced before the load, as startTrackAt does: if the song fails, the
            // `playback-error` that follows must name it as the active track, not the song before
            // (an app renewing an expired link reads the active track; iOS makes it current too).
            delegate.onActiveTrackChanged(0, null, 0L)
            delegate.onNowPlayingChanged(0)
            notifySnapshotChanged()
            reportedFailureEngine = null
            activeEngine.prepare(item, 0L, timeoutMs = prepareTimeoutMs(), ticket = ticket)
            ticket.ensureActive()
            activeEngine.setVolume(if (playWhenReady) volume else 0f)
            if (playWhenReady) {
                activeEngine.play(rate)
                awaitPlaybackStart(ticket)
                setState(AndroidPlaybackOrchestratorState.PLAYING_SINGLE)
            } else {
                setState(AndroidPlaybackOrchestratorState.PAUSED)
            }
        }
    }

    fun setNowPlayingOverride(item: TrackAudioItem?) {
        nowPlayingOverride = item
        notifySnapshotChanged()
    }

    suspend fun play() = withPlaybackOperation { ticket ->
        playWhenReady = true
        if (state == AndroidPlaybackOrchestratorState.PAUSED_DURING_CROSSFADE) {
            activeEngine.play(rate)
            standbyEngine.play(rate)
            setState(AndroidPlaybackOrchestratorState.CROSSFADING)
            return@withPlaybackOperation
        }

        if (queue.isEmpty()) {
            setState(AndroidPlaybackOrchestratorState.IDLE)
            return@withPlaybackOperation
        }
        if (currentIndex !in queue.indices) {
            startTrackAt(0, 0L, emitTrackChange = true, oldPositionMs = 0L, ticket = ticket)
            return@withPlaybackOperation
        }
        // As on iOS, a play while already playing waits for nothing: a song that buffers halfway
        // must not be paused by it.
        val startsPlayback = state !in PLAY_ALREADY_UNDER_WAY
        ensureActivePrepared(currentIndex, positionMs, ticket, reloadIfFailed = true)
        ticket.ensureActive()
        activeEngine.setVolume(volume)
        activeEngine.play(rate)
        if (startsPlayback) awaitPlaybackStart(ticket)
        setState(AndroidPlaybackOrchestratorState.PLAYING_SINGLE)
        preloadNextIfPossible()
    }

    /**
     * Waits for the active engine to start playing, where iOS's loadIndex waits: after a play, or
     * a load that plays at once. As on iOS, the player is loading meanwhile, and a start that fails
     * ends paused with playWhenReady false (not in error); the command rejects.
     *
     * Without an operation's [ticket] (the natural advance to the next song), the wait has its own,
     * cancelled by the next command or pause: a late timeout must not pause what plays by then.
     */
    private suspend fun awaitPlaybackStart(ticket: PlaybackOperationTicket?) {
        val start = ticket ?: PlaybackOperationTicket(generation = 0L)
        playStart = start
        try {
            // Usually it plays at once: nothing to show.
            if (!activeEngine.isPlaying && activeEngine.playbackState != Player.STATE_ENDED) {
                setState(AndroidPlaybackOrchestratorState.LOADING)
            }
            activeEngine.awaitPlaying(timeoutMs = playStartTimeoutMs(), ticket = start)
            start.ensureActive()
        } catch (error: PlaybackOperationCancelledException) {
            // The system turned the player off: paused. After any other cancellation the newer
            // command owns the state.
            if (error.reason == PlayStartGate.AUDIO_FOCUS_LOST) {
                start.ensureActive()
                pauseCancelledStart()
            }
            throw error
        } catch (error: RejectionException) {
            start.ensureActive()
            playStartFailure = error
            playWhenReady = false
            setState(AndroidPlaybackOrchestratorState.PAUSED)
            throw error
        } finally {
            if (playStart === start) playStart = null
        }
    }

    /**
     * Pauses the loaded track whose start was cancelled by a backend switch, a queue change or the
     * loss of audio focus, as iOS's stabilizeCancelledOperation. The engine keeps the track and
     * its position, so the next play resumes there (iOS reads it from its checkpoint). Once the
     * player failed, ExoPlayer is dead on that track: the next play loads it again
     * (ensureActivePrepared).
     */
    private fun pauseCancelledStart() {
        playWhenReady = false
        activeEngine.pause()
        setState(AndroidPlaybackOrchestratorState.PAUSED)
    }

    private fun cancelPlayStart(reason: String) {
        playStart?.cancel(reason)
        playStart = null
        // Every command (pause, stop, skip, seek, fade, a backend swap) ends a pending seamless
        // advance here, before it suspends anywhere, so the advance cannot swap engines under it.
        seamlessJob?.cancel()
        seamlessJob = null
    }

    /** Begins an operation, which cancels the one in progress and any natural advance's start. */
    private fun beginOperation(): PlaybackOperationTicket {
        seekTarget = null
        val ticket = operationController.begin()
        cancelPlayStart("superseded")
        return ticket
    }

    /**
     * Activates state that was fully prepared by restore(). This is the
     * transaction's non-suspending commit hook; it must not perform I/O or
     * prepare a media source.
     */
    fun activatePreparedPlayback(playWhenReady: Boolean, restoredVolume: Float) {
        volume = restoredVolume.coerceIn(0f, 1f)
        this.playWhenReady = playWhenReady
        if (queue.isEmpty() || currentIndex !in queue.indices) {
            activeEngine.setVolume(0f)
            setState(AndroidPlaybackOrchestratorState.IDLE)
            return
        }
        if (playWhenReady) {
            activeEngine.setVolume(volume)
            activeEngine.play(rate)
            setState(AndroidPlaybackOrchestratorState.PLAYING_SINGLE)
            preloadNextIfPossible()
        } else {
            activeEngine.setVolume(0f)
            activeEngine.pause()
            standbyEngine.pause()
            setState(AndroidPlaybackOrchestratorState.PAUSED)
        }
        notifySnapshotChanged()
    }

    fun pause() {
        operationController.invalidate("pause")
        cancelPlayStart("pause")
        playWhenReady = false
        cancelCrossfade("pause", promoteIncoming = true)
        activeEngine.pause()
        standbyEngine.pause()
        setState(AndroidPlaybackOrchestratorState.PAUSED)
    }

    fun stop() {
        operationController.invalidate("stop")
        cancelPlayStart("stop")
        playWhenReady = false
        cancelCrossfade("stop", promoteIncoming = false)
        preloadJob?.cancel()
        standbyMaintenanceJob?.cancel()
        standbyMaintenanceJob = null
        preloadTargetIndex = null
        activeEngine.reset()
        standbyEngine.reset()
        setState(AndroidPlaybackOrchestratorState.STOPPED)
    }

    /**
     * [requestedPlay]: null keeps the play intent; true plays the song as soon as it is ready (no
     * separate play() round trip after the skip: time to first sound); false loads it paused.
     */
    suspend fun skip(index: Int, requestedPlay: Boolean? = null) = withPlaybackOperation { ticket ->
        if (index !in queue.indices) {
            throw RejectionException("The track index is out of bounds.", "index_out_of_bounds")
        }
        // A fade that is only armed (waiting for its start position) has not touched the standby
        // player yet, so a song prepared there stays usable, as on iOS.
        val fadeOnlyArmed = scheduledCrossfadeStartNow != null
        cancelCrossfade("skip", promoteIncoming = false, keepStandby = fadeOnlyArmed)
        // Set after the cancel, which reads the current intent; from here it holds for the load,
        // as on iOS.
        requestedPlay?.let { playWhenReady = it }
        startTrackAt(
            index,
            0L,
            emitTrackChange = true,
            oldPositionMs = activeEngine.positionMs,
            ticket = ticket,
            reusePreparedStandby = true
        )
    }

    suspend fun skipToNext() {
        val nextIndex = nextIndexFor(currentIndex)
            ?: throw RejectionException("There is no next track.", "no_next_track")
        skip(nextIndex)
    }

    suspend fun skipToPrevious() {
        if (currentIndex in queue.indices && positionMs > PREVIOUS_RESTART_THRESHOLD_MS) {
            seekTo(0L)
            return
        }
        val previousIndex = previousIndexFor(currentIndex)
            ?: throw RejectionException("There is no previous track.", "no_previous_track")
        skip(previousIndex)
    }

    suspend fun seekTo(positionMs: Long) = withPlaybackOperation { ticket ->
        if (queue.isEmpty() || currentIndex !in queue.indices) return@withPlaybackOperation
        cancelCrossfade("seek", promoteIncoming = true)
        // Read before SEEKING, which makes positionMs report the target: a song that must be
        // prepared again is prepared where it was, then seeks, as before.
        val positionBeforeSeek = this.positionMs
        seekTarget = ticket to max(0L, positionMs)
        try {
            setState(AndroidPlaybackOrchestratorState.SEEKING)
            ensureActivePrepared(currentIndex, positionBeforeSeek, ticket)
            ticket.ensureActive()
            activeEngine.seekTo(positionMs, timeoutMs = prepareTimeoutMs(), ticket = ticket)
            ticket.ensureActive()
        } finally {
            // Cleared before the state below, which publishes the engine's real position, and when
            // the seek fails or is cancelled. Only this seek's own target: a newer seek has set its own.
            if (seekTarget?.first === ticket) seekTarget = null
        }
        if (playWhenReady) {
            activeEngine.setVolume(volume)
            activeEngine.play(rate)
            setState(AndroidPlaybackOrchestratorState.PLAYING_SINGLE)
        } else {
            setState(AndroidPlaybackOrchestratorState.PAUSED)
        }
        preloadNextIfPossible()
    }

    suspend fun seekBy(offsetMs: Long) {
        seekTo(max(0L, positionMs + offsetMs))
    }

    fun setVolume(value: Float) {
        volume = value.coerceIn(0f, 1f)
        notifySnapshotChanged()
        if (state == AndroidPlaybackOrchestratorState.CROSSFADING) return
        activeEngine.setVolume(if (playWhenReady) volume else 0f)
    }

    fun setRate(value: Float) {
        rate = max(0.1f, value)
        activeEngine.setRate(rate)
        standbyEngine.setRate(rate)
        notifySnapshotChanged()
    }

    fun setRepeatMode(value: RepeatMode) {
        repeatMode = value
        notifySnapshotChanged()
    }

    suspend fun crossFadePrepare(previous: Boolean = false, seekTo: Double = 0.0) {
        // Refused before the operation is taken: taking it cancels the command in flight. A track
        // change still loading (a skip from the lock screen, a headset or the notification) would
        // otherwise be cancelled by a preparation that is then refused, and stay loading in silence.
        // Nothing suspends between these checks and `begin()`, so they still hold when it runs.
        val fromIndex = currentIndex
        val toIndex = if (previous) previousIndexFor(fromIndex) else nextIndexFor(fromIndex)
        if (!isPlaybackActiveForCrossfade()) {
            emitCrossfade("cancelled", fromIndex, toIndex ?: -1, errorCode = "not_playing")
            throw RejectionException("Crossfade cannot prepare while playback is not active.", "crossfade_not_playing")
        }
        if (state == AndroidPlaybackOrchestratorState.CROSSFADING ||
            state == AndroidPlaybackOrchestratorState.PAUSED_DURING_CROSSFADE
        ) {
            emitCrossfade("error", fromIndex, toIndex ?: -1, errorCode = "crossfade_in_progress")
            throw RejectionException("A crossfade is already in progress.", "crossfade_in_progress")
        }
        if (fromIndex !in queue.indices || toIndex == null || toIndex !in queue.indices) {
            emitCrossfade("error", fromIndex, toIndex ?: -1, errorCode = "crossfade_target_unavailable")
            throw RejectionException("No crossfade target track is available.", "crossfade_target_unavailable")
        }
        withPlaybackOperation { ticket ->
        val requestedSeekToMs = (max(0.0, seekTo) * 1000).toLong()
        standbyPrepare = ticket
        try {
            preloadJob?.cancelAndJoin()
            ticket.ensureActive()
            prepareStandby(toIndex, requestedSeekToMs, ticket)
            ticket.ensureActive()
        } catch (error: PlaybackOperationCancelledException) {
            // Another playback command (seek, skip, pause, queue change...) took over while the next
            // song was being prepared. Say so with an event, like crossFade does, so JS listeners learn
            // why the preparation stopped. The reason is the one the operation was cancelled with:
            // 'superseded' when a newer command started (as on iOS), 'pause', 'queue'... otherwise.
            emitCrossfade("cancelled", fromIndex, toIndex, errorCode = error.reason)
            throw error
        } finally {
            if (standbyPrepare === ticket) standbyPrepare = null
        }
        preparedCrossfadeFromIndex = fromIndex
        preparedCrossfadeToIndex = toIndex
        preparedCrossfadeSeekToMs = requestedSeekToMs
        emitCrossfade(
            state = "prepared",
            fromIndex = fromIndex,
            toIndex = toIndex,
            elapsedMs = 0,
            fromVolume = activeEngine.currentVolume,
            toVolume = 0f
        )
        }
    }

    suspend fun crossFade(
        fadeDuration: Double = 5000.0,
        fadeInterval: Double = 20.0,
        fadeToVolume: Double = 1.0,
        waitUntil: Double = 0.0
    ) {
        val fromIndex = currentIndex
        val startNow = scheduledCrossfadeStartNow
        if (activeCrossfadeCancellation != null &&
            startNow != null &&
            activeCrossfadeFromIndex == fromIndex &&
            activeCrossfadeToIndex != null &&
            (preparedCrossfadeFromIndex != fromIndex || preparedCrossfadeToIndex == activeCrossfadeToIndex) &&
            waitUntil <= activeEngine.positionMs.toDouble()
        ) {
            // The same fade is armed and only waiting: start it now instead of refusing. This call
            // resolves at once; the armed fade keeps reporting its own events and result.
            androidXfadeLog("crossfade forced start fromIndex=$fromIndex toIndex=$activeCrossfadeToIndex")
            startNow.complete(Unit)
            return
        }
        if (activeCrossfadeCancellation != null) {
            emitCrossfade("error", fromIndex, activeCrossfadeToIndex ?: -1, errorCode = "crossfade_in_progress")
            throw RejectionException("A crossfade is already in progress.", "crossfade_in_progress")
        }
        val toIndex = if (preparedCrossfadeFromIndex == fromIndex && preparedCrossfadeToIndex != null) {
            preparedCrossfadeToIndex!!
        } else {
            nextIndexFor(fromIndex) ?: -1
        }
        if (fromIndex !in queue.indices || toIndex !in queue.indices) {
            emitCrossfade("error", fromIndex, toIndex, errorCode = "crossfade_target_unavailable")
            throw RejectionException("No prepared crossfade target track is available.", "crossfade_target_unavailable")
        }

        val durationMs = max(0.0, fadeDuration).toLong()
        if (!isPlaybackActiveForCrossfade()) {
            emitCrossfade("cancelled", fromIndex, toIndex, errorCode = "not_playing")
            throw RejectionException("Crossfade cannot start while playback is not active.", "crossfade_not_playing")
        }
        if (!canCrossfade(fromIndex, toIndex, durationMs)) {
            emitCrossfade("error", fromIndex, toIndex, errorCode = "crossfade_not_supported")
            throw RejectionException("Crossfade is not supported for this transition.", "crossfade_not_supported")
        }

        val ticket = beginOperation()
        val cancellation = CompletableDeferred<Unit>()
        try {
            crossfadeRunId += 1
            val runId = crossfadeRunId
            activeCrossfadeCancellation = cancellation
            activeCrossfadeFromIndex = fromIndex
            activeCrossfadeToIndex = toIndex
            val intervalMs = max(10.0, fadeInterval).toLong()
            val rampDurationMs = max(1L, durationMs)
            val targetVolume = fadeToVolume.toFloat().coerceIn(0f, 1f)
            val outgoingStartVolume = volume
            val waitDelayMs = max(0L, waitUntil.toLong() - activeEngine.positionMs)

            emitCrossfade("scheduled", fromIndex, toIndex, elapsedMs = 0, fromVolume = outgoingStartVolume, toVolume = 0f)

            if (waitDelayMs > 0) {
                val startNowSignal = CompletableDeferred<Unit>()
                scheduledCrossfadeStartNow = startNowSignal
                try {
                    delayChecked(
                        waitDelayMs,
                        runId,
                        cancellation,
                        startNowSignal,
                        untilPositionMs = waitUntil.toLong(),
                        fromIndex = fromIndex
                    )
                } finally {
                    if (scheduledCrossfadeStartNow === startNowSignal) scheduledCrossfadeStartNow = null
                }
                ticket.ensureActive()
            }
            ensureCrossfadeRunActive(runId)
            ensurePlaybackStillActiveForCrossfade(fromIndex, toIndex, "Crossfade was cancelled because playback is paused.")
            standbyMaintenanceJob?.cancelAndJoin()
            ticket.ensureActive()
            standbyMaintenanceJob = null
            preloadJob?.cancelAndJoin()
            ticket.ensureActive()
            ensureActivePrepared(fromIndex, activeEngine.positionMs, ticket)
            prepareStandby(toIndex, preparedCrossfadeSeekToMs, ticket)
            ticket.ensureActive()
            ensurePlaybackStillActiveForCrossfade(fromIndex, toIndex, "Crossfade was cancelled because playback is paused.")
            val outgoingEngine = activeEngine
            val incomingEngine = standbyEngine

            outgoingEngine.setVolume(outgoingStartVolume)
            incomingEngine.setVolume(0f)
            outgoingEngine.play(rate)
            incomingEngine.play(rate)
            // As on iOS, the fade starts (current track, events) once the incoming song plays.
            awaitIncomingStart(incomingEngine, fromIndex, toIndex, runId, ticket)
            ensurePlaybackStillActiveForCrossfade(fromIndex, toIndex, "Crossfade was cancelled because playback is paused.")
            val oldPositionMs = outgoingEngine.positionMs

            currentIndex = toIndex
            delegate.onActiveTrackChanged(toIndex, fromIndex, oldPositionMs)
            delegate.onNowPlayingChanged(toIndex)
            setState(AndroidPlaybackOrchestratorState.CROSSFADING)
            emitCrossfade("started", fromIndex, toIndex, elapsedMs = 0, fromVolume = outgoingStartVolume, toVolume = 0f)

            val incomingStartMs = incomingEngine.positionMs
            var elapsedMs = 0L
            var lastRunningEmitMs = -CROSSFADE_RUNNING_EVENT_INTERVAL_MS
            // Djeeloo (2026-12-28, emulator): counting ticks alone, each a little longer than
            // asked, stretched an 8 s ramp, so the outgoing song reached its end with its volume
            // still at 0.14 and fell to 0 at once. A tick that comes late moves the ramp on by
            // the time that really passed, as iOS now does.
            var lastTickAtMs: Long? = null
            // The loop ends only by the breaks below, never on its condition: the tick that
            // reaches the duration still runs the stall and end guards, as on iOS. Ending on the
            // condition left the last interval unchecked, and once a late tick has shifted the
            // ticks, the last check could fall under the stall grace (Greptile, PR 35).
            while (true) {
                ensureCrossfadeRunActive(runId)
                val tickAtMs = monotonicClockMs()
                lastTickAtMs?.let { previous ->
                    val lateMs = tickAtMs - previous - intervalMs
                    if (lateMs > 0L) elapsedMs = min(durationMs, elapsedMs + lateMs)
                }
                lastTickAtMs = tickAtMs
                if (!playWhenReady) {
                    ensurePlaybackStillActiveForCrossfade(fromIndex, toIndex, "Crossfade was cancelled because playback is paused.")
                }
                if (elapsedMs >= INCOMING_STALL_GRACE_MS &&
                    incomingEngine.positionMs <= incomingStartMs + INCOMING_STALL_TOLERANCE_MS
                ) {
                    fallbackToTargetAfterStalledCrossfade(
                        fromIndex = fromIndex,
                        toIndex = toIndex,
                        elapsedMs = elapsedMs,
                        oldPositionMs = oldPositionMs,
                        errorCode = "incoming_stalled",
                        ticket = ticket
                    )
                    return
                }
                if (outgoingEngine.durationMs > 0L &&
                    outgoingEngine.positionMs >= max(0L, outgoingEngine.durationMs - OUTGOING_END_TOLERANCE_MS)
                ) {
                    if (incomingEngine.positionMs > incomingStartMs + INCOMING_STALL_TOLERANCE_MS) {
                        elapsedMs = durationMs
                    } else {
                        fallbackToTargetAfterStalledCrossfade(
                            fromIndex = fromIndex,
                            toIndex = toIndex,
                            elapsedMs = elapsedMs,
                            oldPositionMs = oldPositionMs,
                            errorCode = "incoming_stalled",
                            ticket = ticket
                        )
                        return
                    }
                    break
                }
                // At the end (counted or caught up): finish in this tick, after the guards above,
                // as iOS does.
                if (elapsedMs >= durationMs) break
                val progress = min(1.0, elapsedMs.toDouble() / rampDurationMs.toDouble())
                val angle = progress * PI / 2.0
                val fromVolume = (outgoingStartVolume.toDouble() * cos(angle)).toFloat()
                val toVolume = (targetVolume.toDouble() * sin(angle)).toFloat()
                outgoingEngine.setVolume(fromVolume)
                incomingEngine.setVolume(toVolume)
                if (elapsedMs - lastRunningEmitMs >= CROSSFADE_RUNNING_EVENT_INTERVAL_MS) {
                    emitCrossfade("running", fromIndex, toIndex, elapsedMs = elapsedMs.toInt(), fromVolume = fromVolume, toVolume = toVolume)
                    lastRunningEmitMs = elapsedMs
                }
                delayCrossfade(intervalMs, runId, cancellation)
                ticket.ensureActive()
                elapsedMs = min(durationMs, elapsedMs + intervalMs)
            }

            outgoingEngine.setVolume(0f)
            incomingEngine.setVolume(targetVolume)
            outgoingEngine.pause()
            activeEngine = incomingEngine
            standbyEngine = outgoingEngine
            preloadTargetIndex = null
            preparedCrossfadeFromIndex = null
            preparedCrossfadeToIndex = null
            preparedCrossfadeSeekToMs = 0L
            activeCrossfadeFromIndex = null
            activeCrossfadeToIndex = null
            volume = targetVolume
            if (playWhenReady) {
                activeEngine.play(rate)
                setState(AndroidPlaybackOrchestratorState.PLAYING_SINGLE)
            } else {
                activeEngine.pause()
                setState(AndroidPlaybackOrchestratorState.PAUSED)
            }
            emitCrossfade("completed", fromIndex, toIndex, elapsedMs = durationMs.toInt(), fromVolume = 0f, toVolume = targetVolume)
            schedulePostCrossfadeStandbyMaintenance(crossfadeDurationMs = durationMs)
        } catch (error: PlaybackOperationCancelledException) {
            emitCrossfade("cancelled", fromIndex, toIndex, errorCode = error.reason)
            throw RejectionException("Crossfade was cancelled.", "cancelled")
        } catch (error: RejectionException) {
            if (error.code == "cancelled") {
                emitCrossfade("cancelled", fromIndex, toIndex, errorCode = error.code)
            } else if (error !== playStartFailure && error.code != "crossfade_not_playing") {
                emitCrossfade("error", fromIndex, toIndex, errorCode = error.code)
                setState(AndroidPlaybackOrchestratorState.ERROR)
            }
            throw error
        } catch (error: Exception) {
            emitCrossfade("error", fromIndex, toIndex, errorCode = "crossfade_unexpected_error")
            setState(AndroidPlaybackOrchestratorState.ERROR)
            throw error
        } finally {
            operationController.finish(ticket)
            if (activeCrossfadeCancellation === cancellation) {
                activeCrossfadeCancellation = null
            }
        }
    }

    /**
     * Waits for the crossfade's incoming song to play. As on iOS, one that does not start reports
     * one `crossfade_start_failed` error event, the command rejects, and the outgoing song plays on
     * alone: state, current track and prepared target are unchanged. The incoming player, at volume
     * 0, is paused.
     */
    private suspend fun awaitIncomingStart(
        incomingEngine: AndroidCrossfadeEnginePort,
        fromIndex: Int,
        toIndex: Int,
        runId: Int,
        ticket: PlaybackOperationTicket
    ) {
        incomingStart = ticket
        try {
            incomingEngine.awaitPlaying(timeoutMs = playStartTimeoutMs(), ticket = ticket)
            ticket.ensureActive()
            ensureCrossfadeRunActive(runId)
        } catch (error: Exception) {
            // A changed run: cancelCrossfade already unloaded the incoming song and the fade.
            if (runId == crossfadeRunId) {
                // Another command may have taken this engine over as the active one.
                if (incomingEngine === standbyEngine) incomingEngine.pause()
                // No fade is under way any more: a later pause or skip must not see one.
                activeCrossfadeFromIndex = null
                activeCrossfadeToIndex = null
                if (error is RejectionException) {
                    playStartFailure = error
                    emitCrossfade("error", fromIndex, toIndex, errorCode = "crossfade_start_failed")
                }
            }
            throw error
        } finally {
            if (incomingStart === ticket) incomingStart = null
        }
    }

    private fun isPlaybackActiveForCrossfade(): Boolean {
        return playWhenReady &&
            (state == AndroidPlaybackOrchestratorState.PLAYING_SINGLE ||
                state == AndroidPlaybackOrchestratorState.PRELOADING_NEXT)
    }

    private fun ensurePlaybackStillActiveForCrossfade(fromIndex: Int, toIndex: Int, message: String) {
        if (playWhenReady) return
        emitCrossfade("cancelled", fromIndex, toIndex, errorCode = "not_playing")
        throw RejectionException(message, "crossfade_not_playing")
    }

    private suspend fun fallbackToTargetAfterStalledCrossfade(
        fromIndex: Int,
        toIndex: Int,
        elapsedMs: Long,
        oldPositionMs: Long,
        errorCode: String,
        ticket: PlaybackOperationTicket
    ) {
        androidXfadeLog("crossfade fallback to target fromIndex=$fromIndex toIndex=$toIndex error=$errorCode")
        emitCrossfade(
            "error",
            fromIndex,
            toIndex,
            elapsedMs = elapsedMs.toInt(),
            fromVolume = activeEngine.currentVolume,
            toVolume = standbyEngine.currentVolume,
            errorCode = errorCode
        )
        activeCrossfadeFromIndex = null
        activeCrossfadeToIndex = null
        preparedCrossfadeFromIndex = null
        preparedCrossfadeToIndex = null
        preparedCrossfadeSeekToMs = 0L
        preloadTargetIndex = null
        startTrackAt(
            toIndex,
            0L,
            emitTrackChange = true,
            oldPositionMs = oldPositionMs,
            ticket = ticket
        )
    }

    /** [preloadSoon]: loads after the settle delay only (seamless advance), not near the end. */
    private fun schedulePostCrossfadeStandbyMaintenance(crossfadeDurationMs: Long, preloadSoon: Boolean = false) {
        standbyMaintenanceJob?.cancel()
        if (!playWhenReady || state != AndroidPlaybackOrchestratorState.PLAYING_SINGLE) return
        if (nextIndexFor(currentIndex) == null) return

        val runId = crossfadeRunId
        val scheduledQueueGeneration = queueGeneration
        val activeDurationMs = durationMs
        val activePositionMs = positionMs
        val settleMs = POST_CROSSFADE_SETTLE_MS
        val targetPreloadPositionMs = if (activeDurationMs > 0L && !preloadSoon) {
            max(
                activePositionMs + settleMs,
                activeDurationMs - max(1L, crossfadeDurationMs) - POST_CROSSFADE_PRELOAD_LEAD_MS
            )
        } else {
            activePositionMs + settleMs
        }
        val delayMs = max(settleMs, targetPreloadPositionMs - activePositionMs)

        androidXfadeLog("post-crossfade standby maintenance scheduled delayMs=$delayMs")
        standbyMaintenanceJob = scope.launch {
            delay(delayMs)
            if (scheduledQueueGeneration != queueGeneration) return@launch
            // A newer crossfade (usually the next one, armed by JS right after this one completed)
            // now owns the standby engine and will prepare it itself. Step aside quietly: throwing
            // here would escape this background coroutine and crash the app.
            if (runId != crossfadeRunId) return@launch
            if (!playWhenReady || state != AndroidPlaybackOrchestratorState.PLAYING_SINGLE) return@launch
            standbyEngine.reset()
            preloadTargetIndex = null
            preloadNextIfPossible()
        }
    }

    fun release() {
        operationController.invalidate("release")
        cancelPlayStart("release")
        seamlessJob?.cancel()
        preloadJob?.cancel()
        standbyMaintenanceJob?.cancel()
        standbyMaintenanceJob = null
        preloadTargetIndex = null
        monitorJob?.cancel()
        engineA.release()
        engineB.release()
    }

    private suspend fun startTrackAt(
        index: Int,
        positionMs: Long,
        emitTrackChange: Boolean,
        oldPositionMs: Long,
        ticket: PlaybackOperationTicket? = null,
        reusePreparedStandby: Boolean = false
    ) {
        ticket?.ensureActive()
        val previousIndex = currentIndex.takeIf { it in queue.indices }
        standbyMaintenanceJob?.cancelAndJoin()
        ticket?.ensureActive()
        standbyMaintenanceJob = null
        preloadJob?.cancelAndJoin()
        ticket?.ensureActive()
        preloadTargetIndex = null
        // On a skip (the fan's tap, or next/previous; not a natural advance, as on iOS) the standby
        // engine may already hold this song, ready at its start: preloaded as the next song, or
        // prepared for a crossfade. A tap on that song used to reset both engines and load it again
        // from nothing (time to sound, 2026-12-07: about 100 ms on the emulator, plus the LOADING
        // work around it). The ready engine becomes the active one, as at the end of a crossfade;
        // anything else loads as before.
        // A skip to the song the active engine already holds (the fan taps the song that is playing
        // or paused) goes back to the asked position on that engine instead of loading it again
        // (time to sound, 2026-12-07: about 180 ms on the emulator). The standby keeps the next song.
        val restartsActive = reusePreparedStandby && index == currentIndex && canRestartActive(index)
        val reusesStandby = !restartsActive && reusePreparedStandby && promotePreparedStandby(index, positionMs)
        if (!restartsActive && !reusesStandby) {
            activeEngine.reset()
            standbyEngine.reset()
        }
        currentIndex = index
        nowPlayingOverride = null
        setState(AndroidPlaybackOrchestratorState.LOADING)
        if (emitTrackChange) {
            delegate.onActiveTrackChanged(index, previousIndex, oldPositionMs)
        }
        delegate.onNowPlayingChanged(index)
        notifySnapshotChanged()
        if (restartsActive) {
            androidXfadeLog("skip restarts active engine index=$index engine=${activeEngine.name}")
            // A skip asked to load paused stops an engine that was playing.
            if (!playWhenReady) activeEngine.pause()
            activeEngine.seekTo(positionMs, timeoutMs = prepareTimeoutMs(), ticket = ticket)
            ticket?.ensureActive()
        } else if (!reusesStandby) {
            reportedFailureEngine = null
            activeEngine.prepare(queue[index], positionMs, timeoutMs = prepareTimeoutMs(), ticket = ticket)
            ticket?.ensureActive()
        }
        activeEngine.setVolume(if (playWhenReady) volume else 0f)
        if (playWhenReady) {
            activeEngine.play(rate)
            awaitPlaybackStart(ticket)
            setState(AndroidPlaybackOrchestratorState.PLAYING_SINGLE)
        } else {
            setState(AndroidPlaybackOrchestratorState.PAUSED)
        }
        notifySnapshotChanged()
        preloadNextIfPossible()
    }

    /**
     * Whether a skip to [index] may reuse the active engine as it is: it holds that song, ready
     * with no error, and no fade has started (a fade moves the song between engines).
     */
    private fun canRestartActive(index: Int): Boolean {
        if (activeCrossfadeFromIndex != null || incomingStart != null) return false
        val item = queue.getOrNull(index) ?: return false
        return activeEngine.isPreparedFor(item) && activeEngine.isReady
    }

    /**
     * Makes the standby engine the active one when it already holds the song at [index], ready at
     * [positionMs] (a finished preload or crossfade preparation; callers have joined the preload
     * first), not playing, and no fade has started on it. The previous active engine is reset and
     * becomes the standby. Answers whether that happened.
     */
    private fun promotePreparedStandby(index: Int, positionMs: Long): Boolean {
        if (activeCrossfadeFromIndex != null || incomingStart != null) return false
        val item = queue.getOrNull(index) ?: return false
        if (!standbyEngine.isPreparedFor(item) || !standbyEngine.isReady || standbyEngine.isPlaying) return false
        if (abs(standbyEngine.positionMs - positionMs) > PREPARED_POSITION_TOLERANCE_MS) return false
        val outgoingEngine = activeEngine
        outgoingEngine.reset()
        activeEngine = standbyEngine
        standbyEngine = outgoingEngine
        androidXfadeLog("skip reuses prepared standby index=$index engine=${activeEngine.name}")
        return true
    }

    /**
     * Loads [index] on the active engine unless it already holds it. With [reloadIfFailed] (the
     * fan's play only), a failed ExoPlayer, dead on its track, is loaded again where it stopped, as
     * iOS reloads a failed item: after a stall stop, the fan's play resumes (Djeeloo check 2). A
     * fade or a seek never reloads it: a fade leaves the failed song for the next one, and iOS's
     * seek does not reload either.
     */
    private suspend fun ensureActivePrepared(
        index: Int,
        positionMs: Long,
        ticket: PlaybackOperationTicket? = null,
        reloadIfFailed: Boolean = false
    ) {
        ticket?.ensureActive()
        val item = queue[index]
        val failed = reloadIfFailed && activeEngine.playerErrorMessage != null
        if (activeEngine.isPreparedFor(item) && !failed) return
        setState(AndroidPlaybackOrchestratorState.LOADING)
        reportedFailureEngine = null
        activeEngine.prepare(item, positionMs, timeoutMs = prepareTimeoutMs(), ticket = ticket)
        ticket?.ensureActive()
    }

    private suspend fun prepareStandby(
        index: Int,
        positionMs: Long,
        ticket: PlaybackOperationTicket? = null
    ) {
        ticket?.ensureActive()
        val item = queue[index]
        if (standbyEngine.isPreparedFor(item) && standbyEngine.isReady) {
            if (positionMs > 0L && abs(standbyEngine.positionMs - positionMs) > PREPARED_POSITION_TOLERANCE_MS) {
                standbyEngine.seekTo(positionMs, timeoutMs = prepareTimeoutMs(), ticket = ticket)
                ticket?.ensureActive()
            }
            return
        }
        androidXfadeLog("standby prepare targetIndex=$index engine=${standbyEngine.name}")
        standbyEngine.prepare(item, positionMs, timeoutMs = prepareTimeoutMs(), ticket = ticket)
        ticket?.ensureActive()
    }

    private suspend fun <T> withPlaybackOperation(
        block: suspend (PlaybackOperationTicket) -> T
    ): T {
        val ticket = beginOperation()
        return try {
            block(ticket)
        } catch (_: PlaybackOperationCancelledException) {
            throw RejectionException("Playback operation was cancelled.", "cancelled")
        } finally {
            operationController.finish(ticket)
        }
    }

    private fun preloadNextIfPossible() {
        // As on iOS (preloadNextIfPossibleLocked only from playingSingle), the next song is loaded
        // once this one plays: preloaded while a loaded song still waited paused, it competed with
        // that song's start for the network, the proxy and the main thread (+130-170 ms before
        // the first sound on the emulator, 2026-12-07). Play, and every start, call this again.
        if (!playWhenReady || state !in PRELOAD_STATES) return
        val nextIndex = nextIndexFor(currentIndex) ?: return
        if (!canPreload(nextIndex)) return
        val nextItem = queue.getOrNull(nextIndex) ?: return
        if (standbyEngine.isPreparedFor(nextItem) && standbyEngine.isReady) {
            androidXfadeLog("preload reuse toIndex=$nextIndex standby=${standbyEngine.name}")
            preloadTargetIndex = nextIndex
            return
        }
        if (preloadTargetIndex == nextIndex && preloadJob?.isActive == true) {
            androidXfadeLog("preload already in flight toIndex=$nextIndex standby=${standbyEngine.name}")
            return
        }
        preloadJob?.cancel()
        preloadTargetIndex = nextIndex
        val scheduledQueueGeneration = queueGeneration
        preloadJob = scope.launch {
            try {
                if (!isCurrentPreloadTarget(scheduledQueueGeneration, nextIndex, nextItem)) {
                    return@launch
                }
                val restorePlayingState = state == AndroidPlaybackOrchestratorState.PLAYING_SINGLE
                if (restorePlayingState) setState(AndroidPlaybackOrchestratorState.PRELOADING_NEXT)
                prepareStandby(nextIndex, 0L)
                if (!isCurrentPreloadTarget(scheduledQueueGeneration, nextIndex, nextItem)) {
                    return@launch
                }
                androidXfadeLog("preload complete fromIndex=$currentIndex toIndex=$nextIndex standby=${standbyEngine.name}")
                if (restorePlayingState && state == AndroidPlaybackOrchestratorState.PRELOADING_NEXT) {
                    setState(AndroidPlaybackOrchestratorState.PLAYING_SINGLE)
                }
            } catch (error: CancellationException) {
                androidXfadeLog("preload cancelled toIndex=$nextIndex")
                if (scheduledQueueGeneration == queueGeneration &&
                    state == AndroidPlaybackOrchestratorState.PRELOADING_NEXT
                ) {
                    setState(if (playWhenReady) AndroidPlaybackOrchestratorState.PLAYING_SINGLE else AndroidPlaybackOrchestratorState.PAUSED)
                }
                throw error
            } catch (error: Exception) {
                androidXfadeLog("preload failed toIndex=$nextIndex error=${error.message}")
                if (!isCurrentPreloadTarget(scheduledQueueGeneration, nextIndex, nextItem)) {
                    return@launch
                }
                if (preloadTargetIndex == nextIndex) {
                    preloadTargetIndex = null
                }
                standbyEngine.reset()
                if (state == AndroidPlaybackOrchestratorState.PRELOADING_NEXT) {
                    setState(if (playWhenReady) AndroidPlaybackOrchestratorState.PLAYING_SINGLE else AndroidPlaybackOrchestratorState.PAUSED)
                }
            }
        }
    }

    private fun recoverStandbyAfterQueueChange(invalidatedJobs: List<Job>) {
        val scheduledQueueGeneration = queueGeneration
        val nextIndex = if (
            playWhenReady && state == AndroidPlaybackOrchestratorState.PLAYING_SINGLE
        ) {
            nextIndexFor(currentIndex)
        } else {
            null
        }
        val nextItem = nextIndex
            ?.takeIf(::canPreload)
            ?.let(queue::getOrNull)

        if (invalidatedJobs.isEmpty()) {
            if (nextItem != null) preloadNextIfPossible()
            return
        }

        preloadTargetIndex = nextIndex.takeIf { nextItem != null }
        preloadJob = scope.launch {
            withContext(NonCancellable) {
                invalidatedJobs.forEach { it.join() }
            }
            if (!isActive || scheduledQueueGeneration != queueGeneration) return@launch

            // A cancelled prepare may ignore cancellation and touch the shared
            // standby before completing. Reset only after it has joined, then
            // prepare the target captured from the current queue generation.
            standbyEngine.reset()
            if (nextIndex == null || nextItem == null) return@launch
            if (!isCurrentPreloadTarget(scheduledQueueGeneration, nextIndex, nextItem)) return@launch
            if (!playWhenReady || state != AndroidPlaybackOrchestratorState.PLAYING_SINGLE) return@launch

            try {
                setState(AndroidPlaybackOrchestratorState.PRELOADING_NEXT)
                prepareStandby(nextIndex, 0L)
                if (!isCurrentPreloadTarget(scheduledQueueGeneration, nextIndex, nextItem)) return@launch
                if (state == AndroidPlaybackOrchestratorState.PRELOADING_NEXT) {
                    setState(AndroidPlaybackOrchestratorState.PLAYING_SINGLE)
                }
            } catch (error: CancellationException) {
                if (scheduledQueueGeneration == queueGeneration &&
                    state == AndroidPlaybackOrchestratorState.PRELOADING_NEXT
                ) {
                    setState(
                        if (playWhenReady) AndroidPlaybackOrchestratorState.PLAYING_SINGLE
                        else AndroidPlaybackOrchestratorState.PAUSED
                    )
                }
                throw error
            } catch (error: Exception) {
                if (scheduledQueueGeneration != queueGeneration) return@launch
                if (preloadTargetIndex == nextIndex) preloadTargetIndex = null
                standbyEngine.reset()
                if (state == AndroidPlaybackOrchestratorState.PRELOADING_NEXT) {
                    setState(
                        if (playWhenReady) AndroidPlaybackOrchestratorState.PLAYING_SINGLE
                        else AndroidPlaybackOrchestratorState.PAUSED
                    )
                }
            }
        }
    }

    private fun isCurrentPreloadTarget(
        generation: Long,
        index: Int,
        item: TrackAudioItem
    ): Boolean = generation == queueGeneration &&
        preloadTargetIndex == index &&
        queue.getOrNull(index)?.let { playsTheSame(it, item) } == true

    /**
     * Whether two queue items play the same sound: the same Track (so the same queue id, headers
     * and user agent, which only its constructor sets) with the same address and media type.
     * Labels, artwork and length may differ: such an item replaces the old one without any
     * playback work (see setQueue). An update that changes the app's `id` changes the engines'
     * track key (AndroidCrossfadeEngine.trackKeyFor): they then load that song again when they
     * next need it, not at once.
     */
    private fun playsTheSame(current: TrackAudioItem, next: TrackAudioItem): Boolean =
        current === next || (
            current.track === next.track &&
                current.audioUrl == next.audioUrl &&
                current.type == next.type
            )

    private fun canPreload(index: Int): Boolean {
        val item = queue.getOrNull(index) ?: return false
        return (item.duration ?: 0L) > 0L
    }

    private fun canCrossfade(fromIndex: Int, toIndex: Int, durationMs: Long): Boolean {
        val fromItem = queue.getOrNull(fromIndex) ?: return false
        val toItem = queue.getOrNull(toIndex) ?: return false
        val fromDuration = fromItem.duration ?: activeEngine.durationMs
        val toDuration = toItem.duration ?: 0L
        if (fromDuration <= 0L || toDuration <= 0L) return false
        return fromDuration > durationMs && toDuration > 0L
    }

    private fun nextIndexFor(index: Int): Int? {
        if (queue.isEmpty()) return null
        if (index < 0) return 0
        if (index + 1 < queue.size) return index + 1
        return if (repeatMode == RepeatMode.ALL) 0 else null
    }

    private fun previousIndexFor(index: Int): Int? {
        if (queue.isEmpty()) return null
        if (index - 1 >= 0) return index - 1
        return if (repeatMode == RepeatMode.ALL) queue.lastIndex else null
    }

    private suspend fun monitorActiveEngine() {
        // The lock screen follows the sound, as on iOS (IOSCrossfadeEngine.onPlayingChange): a stall
        // or its end changes what the media surface shows (buffering, speed 0) with no orchestrator
        // event, so the snapshot is published again when it differs from the last one.
        if (playbackState != lastSnapshotPlaybackState) notifySnapshotChanged()
        if (reportActiveEngineFailure()) return
        if (state != AndroidPlaybackOrchestratorState.PLAYING_SINGLE || !playWhenReady) return
        startSeamlessAdvanceIfDue()
        if (activeEngine.playbackState != Player.STATE_ENDED) return
        // The seamless advance owns the end of this song; it moves on by itself.
        if (seamlessJob?.isActive == true) return
        val endedIndex = currentIndex
        val endedPosition = activeEngine.positionMs
        if (repeatMode == RepeatMode.ONE) {
            // Repeat one: the same song again from its start, as the standard player does. This
            // player used to move on to the next song (smart-music-player e2e ORDER-REPEAT-ONE).
            startTrackAt(endedIndex, 0L, emitTrackChange = true, oldPositionMs = endedPosition)
            return
        }
        val nextIndex = nextIndexFor(currentIndex)
        if (nextIndex != null) {
            startTrackAt(nextIndex, 0L, emitTrackChange = true, oldPositionMs = endedPosition)
        } else {
            // The queue is over: the player no longer means to play, as the standard player
            // reports at its end (smart-music-player e2e ORDER-REPEAT-OFF) and as on iOS.
            playWhenReady = false
            setState(AndroidPlaybackOrchestratorState.ENDED)
            delegate.onQueueEnded(endedIndex, endedPosition)
        }
    }

    /**
     * Moves on to the next song with no gap and no reload when no fade is armed: in the standard
     * and gapless modes (Dan 2026-12-30: one player for every mode, so these play on this player
     * too) and when a fade could not be armed. The next song is already loaded and ready at its
     * start on the other engine (the preload); it is told to play [seamlessStartLeadMs] before the
     * current song ends, so the two sounds meet. Before, the end was seen up to 250 ms late
     * (this monitor) and the next song was loaded again from nothing: a gap of a few hundred ms.
     *
     * Armed from the monitor once less than [SEAMLESS_LOOKAHEAD_MS] is left; the wait then reads
     * the position every [SEAMLESS_CHECK_MIN_MS] to [SEAMLESS_CHECK_MAX_MS] ms, as an armed fade's
     * wait does. Anything that changes the song, the queue, the play intent or the engines (a
     * pause, seek, skip, fade, new queue) is seen at the next check and ends the wait; a song
     * whose end it missed still ends through the monitor, as before. Same rule as iOS's
     * (`armSeamlessAdvanceIfDue`).
     */
    private fun startSeamlessAdvanceIfDue() {
        if (seamlessJob?.isActive == true) return
        if (activeCrossfadeCancellation != null) return
        // Repeating one song restarts it at its end (monitorActiveEngine): nothing to hand over.
        if (repeatMode == RepeatMode.ONE) return
        val fromIndex = currentIndex
        val toIndex = nextIndexFor(fromIndex) ?: return
        if (!seamlessTargetReady(toIndex)) return
        val outgoing = activeEngine
        val durationMs = outgoing.durationMs
        if (durationMs <= 0L || durationMs - outgoing.positionMs > SEAMLESS_LOOKAHEAD_MS) return
        val generation = queueGeneration
        androidXfadeLog("seamless advance armed fromIndex=$fromIndex toIndex=$toIndex leftMs=${durationMs - outgoing.positionMs}")
        seamlessJob = scope.launch {
            fun stillDue() = playWhenReady &&
                state == AndroidPlaybackOrchestratorState.PLAYING_SINGLE &&
                queueGeneration == generation &&
                currentIndex == fromIndex &&
                // The repeat mode may have changed during the wait (Codex): the next song must be
                // the one the advance was armed for.
                nextIndexFor(fromIndex) == toIndex &&
                // Repeat one chosen during the wait: the end restarts this song instead.
                repeatMode != RepeatMode.ONE &&
                activeEngine === outgoing &&
                activeCrossfadeCancellation == null &&
                seamlessTargetReady(toIndex) &&
                // A seek back (or a restart) that ended between two checks: not due any more.
                outgoing.durationMs - outgoing.positionMs <= SEAMLESS_LOOKAHEAD_MS
            while (true) {
                if (!stillDue()) {
                    androidXfadeLog("seamless advance dropped fromIndex=$fromIndex")
                    return@launch
                }
                val leftMs = outgoing.durationMs - outgoing.positionMs
                val waitMs = leftMs - seamlessLeadMs()
                if (waitMs <= 0L) break
                // Positions are media time, delay is wall time: at a higher rate the song moves on
                // faster than the clock.
                val wallMs = (waitMs / rate.coerceAtLeast(0.1f)).toLong()
                delay(wallMs.coerceIn(SEAMLESS_CHECK_MIN_MS, SEAMLESS_CHECK_MAX_MS))
            }
            val incoming = standbyEngine
            val endedPositionMs = outgoing.positionMs
            incoming.setVolume(volume)
            incoming.play(rate)
            activeEngine = incoming
            standbyEngine = outgoing
            preloadTargetIndex = null
            currentIndex = toIndex
            nowPlayingOverride = null
            // Leftovers of a fade prepared for this end would be reused by the next fade, as a
            // fade's own end clears them.
            preparedCrossfadeFromIndex = null
            preparedCrossfadeToIndex = null
            preparedCrossfadeSeekToMs = 0L
            androidXfadeLog(
                "seamless advance started toIndex=$toIndex outgoingPositionMs=$endedPositionMs " +
                    "outgoingDurationMs=${outgoing.durationMs} engine=${incoming.name}"
            )
            delegate.onActiveTrackChanged(toIndex, fromIndex, endedPositionMs)
            delegate.onNowPlayingChanged(toIndex)
            setState(AndroidPlaybackOrchestratorState.PLAYING_SINGLE)
            // The song that ends plays its last ms on the standby engine, which is reset and
            // loads the song after next once that is over (the settle delay), as a song started
            // otherwise preloads its next one. Not near the end, as after a fade: that wait is
            // counted in media time on a wall clock, too late at a higher rate (Codex), and no
            // fade will prepare the standby in these modes.
            schedulePostCrossfadeStandbyMaintenance(crossfadeDurationMs = seamlessLeadMs(), preloadSoon = true)
        }
    }

    /** The lead, kept below the lookahead so the start point is ahead when the advance is armed. */
    private fun seamlessLeadMs(): Long = seamlessStartLeadMs().coerceIn(0L, SEAMLESS_LEAD_MAX_MS)

    /** The standby engine holds the song at [index], ready at its start, paused and silent. */
    private fun seamlessTargetReady(index: Int): Boolean {
        val item = queue.getOrNull(index) ?: return false
        return standbyEngine.isPreparedFor(item) &&
            standbyEngine.isReady &&
            !standbyEngine.isPlaying &&
            standbyEngine.positionMs <= PREPARED_POSITION_TOLERANCE_MS
    }

    /**
     * Tells JS once (`playback-error`) that the current song's player failed: a link that expired
     * (a 30 s preview's, DJE-304), a server error, a file it cannot read. The standard player
     * (KotlinAudio) reports these from ExoPlayer at once; this one used to say nothing, so the app
     * never asked for a new link and the fan heard silence until the stall watchdog stopped it.
     *
     * Why from the monitor: a failure can come from a command's load (skip, play, load), the
     * natural advance to the next song (no command, nobody to reject to), the wait of an armed
     * fade, or a song failing mid-play. The engine keeps its ExoPlayer error until it is prepared
     * again or reset, so one look every [MONITOR_EVERY_MS] sees all of them, with one report each.
     *
     * A song that was loading or playing stops in ERROR and the queue stops there, as on the
     * standard player (ExoPlayer stops on an error); a play loads the song again
     * ([ensureActivePrepared] with reloadIfFailed), a skip loads another. A paused song stays
     * paused: a failed play start ends paused, as on iOS ([awaitPlaybackStart]), whichever of
     * the two runs first. A fade being armed or under way is left alone: it
     * owns its states, may still move on to the next song (a failed outgoing song is not loaded
     * again), and fails by itself otherwise; the failure, if it is still there, is reported once
     * the fade is over. Answers whether the active engine is in error (the monitor then stops).
     */
    private fun reportActiveEngineFailure(): Boolean {
        val message = activeEngine.playerErrorMessage
        if (message == null) {
            reportedFailureEngine = null
            return false
        }
        if (activeCrossfadeCancellation != null || state in FADE_STATES) return true
        // Checked at every look, not only at the report: a seek on the dead song (or a command
        // that ran between the failure and the report) may have set a playing state again.
        if (state in FAILS_TO_ERROR_STATES && currentIndex in queue.indices) {
            setState(AndroidPlaybackOrchestratorState.ERROR)
        }
        if (reportedFailureEngine === activeEngine) return true
        reportedFailureEngine = activeEngine
        if (currentIndex !in queue.indices) return true
        androidXfadeLog("active engine failed index=$currentIndex engine=${activeEngine.name} error=$message")
        delegate.onPlaybackError(activeEngine.playerErrorCode ?: GENERIC_ENGINE_ERROR_CODE, message)
        return true
    }

    /**
     * Cancels the crossfade that is scheduled but has not started yet: the music plays on,
     * untouched. The prepared target is forgotten, but the next song stays loaded on the standby
     * engine, as on iOS: when the listener leaves the fade mode (one player for every mode,
     * Djeeloo 2026-12-30) the end of the song then hands over to it with no gap (the seamless
     * advance); the phone proof found it unloaded here and reloaded at the end. A new fade (for
     * example with a new length) prepares it again as it needs. The waiting fade reports
     * `cancelled`, as after a seek. A fade already under way is left to finish. Answers whether
     * a scheduled fade was cancelled. Runs on the orchestrator's thread, like the waiting fade, so the fade cannot
     * start in between.
     */
    fun cancelScheduledCrossfade(): Boolean {
        val startNow = scheduledCrossfadeStartNow
        if (startNow == null || activeCrossfadeCancellation == null) return false
        // A forced start ("next" during the wait) already asked this fade to begin: leave it.
        if (startNow.isCompleted) return false
        if (state == AndroidPlaybackOrchestratorState.CROSSFADING ||
            state == AndroidPlaybackOrchestratorState.PAUSED_DURING_CROSSFADE
        ) return false
        androidXfadeLog("crossfade scheduled cancelled reason=rescheduled")
        // A fade may have prepared the next song past its start (smart crossfade skips its opening
        // silence): the seamless advance needs it at 0, so that one is loaded again (Greptile).
        val standbyAtStart = standbyEngine.positionMs <= PREPARED_POSITION_TOLERANCE_MS
        cancelCrossfade("rescheduled", promoteIncoming = false, keepStandby = standbyAtStart)
        if (!standbyAtStart) {
            standbyEngine.reset()
            preloadTargetIndex = null
        }
        // Loads the next song again only if the standby does not hold it (reused otherwise).
        preloadNextIfPossible()
        return true
    }

    /** [keepStandby]: a fade that was only armed leaves the standby player as it is. */
    private fun cancelCrossfade(errorCode: String, promoteIncoming: Boolean, keepStandby: Boolean = false) {
        val fromIndex = activeCrossfadeFromIndex
        val toIndex = activeCrossfadeToIndex
        val wasCrossfading = fromIndex != null && toIndex != null
        crossfadeRunId += 1
        activeCrossfadeCancellation?.complete(Unit)
        standbyMaintenanceJob?.cancel()
        standbyMaintenanceJob = null
        if (promoteIncoming && wasCrossfading && toIndex == currentIndex) {
            val outgoingEngine = activeEngine
            activeEngine = standbyEngine
            standbyEngine = outgoingEngine
            standbyEngine.reset()
            activeEngine.setVolume(if (playWhenReady) volume else 0f)
        } else if (wasCrossfading) {
            if (!keepStandby) standbyEngine.reset()
            activeEngine.setVolume(if (playWhenReady) volume else 0f)
        }
        activeCrossfadeFromIndex = null
        activeCrossfadeToIndex = null
        preparedCrossfadeFromIndex = null
        preparedCrossfadeToIndex = null
        preparedCrossfadeSeekToMs = 0L
        if (wasCrossfading) {
            setState(
                if (playWhenReady) AndroidPlaybackOrchestratorState.PLAYING_SINGLE
                else AndroidPlaybackOrchestratorState.PAUSED
            )
        }
    }

    private fun ensureCrossfadeRunActive(runId: Int) {
        if (runId != crossfadeRunId) {
            throw RejectionException("Crossfade was cancelled.", "cancelled")
        }
    }

    /**
     * Waits until the playing song reaches [untilPositionMs], reading its position at each check
     * (every 20 to 100 ms), as iOS reads `currentTime` before it starts a scheduled fade. Djeeloo
     * (2026-12-28, emulator): counting 100 ms slices instead started 8 s fades 0.2 to 0.9 s late
     * (each delay runs a little longer than asked), so the outgoing song ended before the fade
     * and its volume fell at once; and a song that stalls or plays slower made the count start the
     * fade early (parity row XF-WAIT-01). A song that stalls therefore waits as long as it stalls.
     * Should another song start playing during the wait (a natural advance does not cancel an
     * armed fade), its position says nothing about this fade: the wait then falls back to the
     * [durationMs] count, as before.
     */
    private suspend fun delayChecked(
        durationMs: Long,
        runId: Int,
        cancellation: CompletableDeferred<Unit>,
        startNow: CompletableDeferred<Unit>,
        untilPositionMs: Long,
        fromIndex: Int
    ) {
        var counted = 0L
        while (true) {
            // A manual "next" asked for the armed fade to start right away.
            if (startNow.isCompleted) return
            val onTheSong = currentIndex == fromIndex
            val leftMs = untilPositionMs - activeEngine.positionMs
            if (onTheSong && leftMs <= 0L) break
            if (!onTheSong && counted >= durationMs) break
            ensureCrossfadeRunActive(runId)
            activeEngine.playerErrorMessage?.let { message ->
                androidXfadeLog("crossfade wait interrupted by active engine error=$message")
                throw RejectionException(
                    "Active engine failed while waiting to start crossfade.",
                    "crossfade_engine_error"
                )
            }
            val slice = if (onTheSong) {
                leftMs.coerceIn(WAIT_CHECK_MIN_MS, WAIT_CHECK_MAX_MS)
            } else {
                min(durationMs - counted, WAIT_CHECK_MAX_MS)
            }
            delayCrossfade(slice, runId, cancellation, startNow)
            counted += slice
        }
        androidXfadeLog(
            "crossfade wait over position=${activeEngine.positionMs} asked=$untilPositionMs " +
                "counted=$counted computed=$durationMs"
        )
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun delayCrossfade(
        durationMs: Long,
        runId: Int,
        cancellation: CompletableDeferred<Unit>,
        startNow: CompletableDeferred<Unit>? = null
    ) {
        select<Unit> {
            onTimeout(durationMs) { }
            cancellation.onAwait { ensureCrossfadeRunActive(runId) }
            startNow?.onAwait { }
        }
        ensureCrossfadeRunActive(runId)
    }

    private fun emitCrossfade(
        state: String,
        fromIndex: Int,
        toIndex: Int,
        elapsedMs: Int? = null,
        fromVolume: Float? = null,
        toVolume: Float? = null,
        errorCode: String? = null
    ) {
        androidXfadeLog(
            "crossfade state=$state fromIndex=$fromIndex toIndex=$toIndex elapsedMs=$elapsedMs " +
                "fromVolume=$fromVolume toVolume=$toVolume error=${errorCode ?: "none"} active=${activeEngine.name} standby=${standbyEngine.name}"
        )
        delegate.onCrossfadeState(state, fromIndex, toIndex, elapsedMs, fromVolume, toVolume, errorCode)
        notifySnapshotChanged()
    }

    private fun setState(value: AndroidPlaybackOrchestratorState) {
        if (state != value) {
            androidXfadeLog("state $state -> $value currentIndex=$currentIndex active=${activeEngine.name} standby=${standbyEngine.name}")
            state = value
        }
        val mapped = playbackState
        if (lastEmittedPlaybackState != mapped) {
            lastEmittedPlaybackState = mapped
            delegate.onPlaybackStateChanged(mapped)
        }
        notifySnapshotChanged()
    }

    private fun notifySnapshotChanged() {
        val value = snapshot()
        lastSnapshotPlaybackState = value.playbackState
        delegate.onSnapshotChanged(value)
    }

    internal companion object {
        /**
         * How often an armed fade reads the song's position while it waits: at most every 100 ms
         * (the old slice), and no closer than 20 ms near the target, so a position stuck just
         * short of it does not wake the loop every millisecond (iOS checks every 50-250 ms).
         */
        private const val WAIT_CHECK_MIN_MS = 20L
        private const val WAIT_CHECK_MAX_MS = 100L
        /** The states from which the next song may be preloaded (crossfades excluded). */
        private val PRELOAD_STATES = setOf(
            AndroidPlaybackOrchestratorState.PLAYING_SINGLE,
            AndroidPlaybackOrchestratorState.PRELOADING_NEXT
        )
        fun forTesting(
            scope: CoroutineScope,
            delegate: AndroidPlaybackOrchestratorDelegate,
            engineA: AndroidCrossfadeEnginePort,
            engineB: AndroidCrossfadeEnginePort
        ): AndroidPlaybackOrchestrator = AndroidPlaybackOrchestrator(
            scope,
            delegate,
            engineA,
            engineB
        ).also {
            // Tests run on virtual time: a frozen clock keeps their ramps on counted ticks.
            it.monotonicClockMs = { 0L }
        }

        /** How often the monitor looks at the active engine (song end, failure). */
        private const val MONITOR_EVERY_MS = 250L
        /** A failure's code when the engine gives none (test engines). */
        const val GENERIC_ENGINE_ERROR_CODE = "crossfade_engine_error"
        /** The states a failure of the current song turns into ERROR (reportActiveEngineFailure). */
        private val FAILS_TO_ERROR_STATES = setOf(
            AndroidPlaybackOrchestratorState.LOADING,
            AndroidPlaybackOrchestratorState.PLAYING_SINGLE,
            AndroidPlaybackOrchestratorState.PRELOADING_NEXT,
            AndroidPlaybackOrchestratorState.SEEKING
        )
        /** A fade under way owns its states (see reportActiveEngineFailure). */
        private val FADE_STATES = setOf(
            AndroidPlaybackOrchestratorState.CROSSFADING,
            AndroidPlaybackOrchestratorState.PAUSED_DURING_CROSSFADE
        )

        /** States where iOS's play waits for nothing (it resolves at once). */
        private val PLAY_ALREADY_UNDER_WAY = setOf(
            AndroidPlaybackOrchestratorState.PLAYING_SINGLE,
            AndroidPlaybackOrchestratorState.PRELOADING_NEXT,
            AndroidPlaybackOrchestratorState.CROSSFADING,
            AndroidPlaybackOrchestratorState.SEEKING,
            AndroidPlaybackOrchestratorState.SKIPPING
        )

        /** Left of the song when the monitor arms the seamless advance: more than one monitor look. */
        const val SEAMLESS_LOOKAHEAD_MS = 1000L
        /** Highest lead taken from [seamlessStartLeadMs]: half the lookahead. Same bound on iOS. */
        const val SEAMLESS_LEAD_MAX_MS = 500L
        private const val SEAMLESS_CHECK_MIN_MS = 5L
        private const val SEAMLESS_CHECK_MAX_MS = 50L
        const val PREVIOUS_RESTART_THRESHOLD_MS = 3000L
        const val CROSSFADE_RUNNING_EVENT_INTERVAL_MS = 250L
        const val PREPARED_POSITION_TOLERANCE_MS = 250L
        const val INCOMING_STALL_GRACE_MS = 2000L
        const val INCOMING_STALL_TOLERANCE_MS = 200L
        const val OUTGOING_END_TOLERANCE_MS = 150L
        const val POST_CROSSFADE_SETTLE_MS = 1500L
        const val POST_CROSSFADE_PRELOAD_LEAD_MS = 8000L
    }
}
