package com.doublesymmetry.trackplayer.service

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.support.v4.media.RatingCompat
import androidx.annotation.MainThread
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationCompat.PRIORITY_LOW
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.doublesymmetry.kotlinaudio.models.*
import com.doublesymmetry.kotlinaudio.models.NotificationButton.*
import com.doublesymmetry.kotlinaudio.players.KotlinAudioExoPlayerAccess
import com.doublesymmetry.kotlinaudio.players.QueuedAudioPlayer
import com.doublesymmetry.trackplayer.R as TrackPlayerR
import com.doublesymmetry.trackplayer.extensions.NumberExt.Companion.toMilliseconds
import com.doublesymmetry.trackplayer.extensions.NumberExt.Companion.toSeconds
import com.doublesymmetry.trackplayer.extensions.asLibState
import com.doublesymmetry.trackplayer.extensions.find
import com.doublesymmetry.trackplayer.model.MetadataAdapter
import com.doublesymmetry.trackplayer.model.PlaybackMetadata
import com.doublesymmetry.trackplayer.model.Track
import com.doublesymmetry.trackplayer.model.TrackAudioItem
import com.doublesymmetry.trackplayer.module.MusicEvents
import com.doublesymmetry.trackplayer.module.MusicEvents.Companion.METADATA_PAYLOAD_KEY
import com.doublesymmetry.trackplayer.utils.BundleUtils
import com.doublesymmetry.trackplayer.utils.BundleUtils.setRating
import com.facebook.react.HeadlessJsTaskService
import com.facebook.react.bridge.Arguments
import com.facebook.react.jstasks.HeadlessJsTaskConfig
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.DefaultLoadControl
import com.google.android.exoplayer2.ui.R as ExoPlayerR
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlin.system.exitProcess
import timber.log.Timber

internal fun resolvePreviousTrackForPlaybackEvent(
    tracks: List<Track>,
    previousIndex: Int?,
    explicitPreviousTrack: Track?
): Track? = explicitPreviousTrack ?: previousIndex?.let(tracks::getOrNull)

@MainThread
class MusicService : HeadlessJsTaskService() {
    private data class StandardPlayerBinding(
        val player: QueuedAudioPlayer,
        val identity: Any,
        val ownerJob: Job,
        val ownerScope: CoroutineScope,
        val productAdmission: SharedFlowAdmissionGate,
        val mediaSessionControl: KotlinAudioMediaSessionControl
    )

    private var player: QueuedAudioPlayer? = null
    private var standardPlayerBinding: StandardPlayerBinding? = null
    private var standardPlayerFactory: (() -> QueuedAudioPlayer)? = null
    private val crossfadeQueue = AndroidTrackQueue()
    private val transitionGenerationSidecar = PlaybackTransitionGenerationSidecar()
    private val playbackBackendAuthority = AndroidPlaybackBackendAuthority()
    private var playbackOrchestrator: AndroidPlaybackOrchestrator? = null
    private var playbackOrchestratorIdentity: Any? = null
    private var orchestratorAudioContentType: Int = C.AUDIO_CONTENT_TYPE_MUSIC
    private var orchestratorHandlesAudioFocus: Boolean = false
    // The crossfade engines' start buffer (playBuffer option, setup only, as on iOS); ExoPlayer's
    // default 2.5 s until setupPlayer sets it.
    private var orchestratorPlayBufferMs: Int = DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS
    // How many start segments of a new track come in its lightest quality, both modes
    // (lightStartSegments option, setup only, as on iOS; LightStart.kt).
    private var lightStartSegments: Int = LightStart.DEFAULT_START_SEGMENTS
    private var playbackBackendFacade: PlaybackBackendFacade? = null
    private var orchestratedMediaSurface: AndroidOrchestratedMediaSurface? = null
    private val playbackControlOwnerRegistry = PlaybackControlOwnerRegistry()
    private val binder = MusicBinder()
    private val scope = MainScope()
    private var progressUpdateJob: Job? = null
    private var crossfadeEnabled = false
    /** The crossfade engines' load timeout (`prepareTimeoutMs`), read by every orchestrator. */
    private val prepareTimeout = TimeoutSetting(DEFAULT_PREPARE_TIMEOUT_MS)
    /** The standard backend's readiness wait (`standardReadyTimeoutMs`), read at every activation. */
    private val standardReadyTimeout = TimeoutSetting(DEFAULT_STANDARD_READY_TIMEOUT_MS)
    /** The crossfade engines' wait for playback to start (`playStartTimeoutMs`), read by every orchestrator. */
    private val playStartTimeout = TimeoutSetting(DEFAULT_PLAY_START_TIMEOUT_MS)
    /** How early the next song starts at a seamless advance (`seamlessStartLeadMs`), read at every advance. */
    private val seamlessStartLead = TimeoutSetting(DEFAULT_SEAMLESS_START_LEAD_MS)
    /** The standard backend's wait for a seek (`standardSeekTimeoutMs`), read at every seek. */
    private val standardSeekTimeout = TimeoutSetting(DEFAULT_STANDARD_SEEK_TIMEOUT_MS)
    /** The longest the output stays warm when nobody stops it (`outputWarmUpMaxMs`). */
    private val outputWarmUpMaxHold = TimeoutSetting(DEFAULT_OUTPUT_WARM_UP_MAX_MS)
    /** The longest a play may wait without sound before it is stopped (`stallStopMs`, 0 = off). */
    private val stallStop = TimeoutSetting(DEFAULT_STALL_STOP_MS)
    /** Stops a play that goes too long without sound (StallWatchdog), sampled by [stallSampling]. */
    private val stallWatchdog = StallWatchdog { stallStop.milliseconds }
    /** The sampling loop of [stallWatchdog], on the main looper; runs only once the app set a delay. */
    private var stallSampling: Job? = null
    /** Backend commands run so far (see StallWatchdog.Sample.commandGeneration). Main thread. */
    private var commandGeneration = 0L
    /** Whether a call or another app holds the audio (last remote-duck said paused). Main thread. */
    private var audioInterrupted = false
    /** The longest a short interruption keeps the service in the foreground (`interruptionForegroundHoldMs`). */
    private val interruptionForegroundHoldLimit = TimeoutSetting(DEFAULT_INTERRUPTION_FOREGROUND_HOLD_MS)
    /** Runs the hold's limit and resume-grace timers on the main thread. */
    private val interruptionHoldHandler by lazy { Handler(Looper.getMainLooper()) }
    /**
     * Keeps a player paused by a call in the foreground, so the resume at its end may play from
     * the background (InterruptionForegroundHold). Read by the crossfade media surface and the
     * standard backend's foreground rules; fed by both backends' remote-duck. Main thread.
     */
    private val interruptionForegroundHoldLazy = lazy {
        InterruptionForegroundHold(
            limitMs = { interruptionForegroundHoldLimit.milliseconds },
            resumeGraceMs = { stopForegroundGracePeriod.toLong() * 1000L },
            nowMs = { SystemClock.elapsedRealtime() },
            scheduler = object : InterruptionForegroundHold.Scheduler {
                private var pending: Runnable? = null
                override fun schedule(delayMs: Long, task: () -> Unit) {
                    val runnable = Runnable { pending = null; task() }
                    pending = runnable
                    interruptionHoldHandler.postDelayed(runnable, delayMs)
                }
                override fun cancel() {
                    pending?.let { interruptionHoldHandler.removeCallbacks(it) }
                    pending = null
                }
            },
            ended = {
                androidXfadeLog("interruption foreground hold ended")
                // A fresh snapshot (the last one's position may be old), only if crossfade leads.
                refreshOrchestratedMediaSurface("interruption-hold")
                standardForegroundRechecks.values.toList().forEach { it() }
            }
        )
    }
    private val interruptionForegroundHold: InterruptionForegroundHold by interruptionForegroundHoldLazy
    /** Ends the hold, if one was ever made: the player plays again or the service goes. */
    private fun endInterruptionForegroundHold() {
        if (interruptionForegroundHoldLazy.isInitialized()) interruptionForegroundHold.end()
    }
    /** Each standard player's foreground re-check (setupForegrounding), run when the hold changes. */
    private val standardForegroundRechecks = mutableMapOf<Any, () -> Unit>()
    /**
     * The crossfade backend's audio focus, held once for both engines (CrossfadeAudioFocus), when
     * the engines do not take it themselves (no `autoHandleInterruptions`). Its losses and returns
     * are reported as remote-duck, like the standard player's and iOS's interruptions. Main thread.
     */
    private val crossfadeAudioFocusLazy = lazy {
        CrossfadeAudioFocus(
            CrossfadeAudioFocus.AndroidPort(
                getSystemService(Context.AUDIO_SERVICE) as AudioManager,
                orchestratorAudioContentType
            ),
            systemDucks = CrossfadeAudioFocus.systemDucks(Build.VERSION.SDK_INT, orchestratorAudioContentType),
            report = { paused, permanent ->
                androidXfadeLog("audio_focus change paused=$paused permanent=$permanent")
                // Before the event: the library's pause publishes with the hold already on.
                interruptionForegroundHold.onRemoteDuck(
                    paused,
                    permanent,
                    playing = playbackOrchestrator?.playWhenReady == true
                )
                emit(MusicEvents.BUTTON_DUCK, Bundle().apply {
                    putBoolean(IS_FOCUS_LOSS_PERMANENT_KEY, permanent)
                    putBoolean(IS_PAUSED_KEY, paused)
                })
            },
            interrupted = { audioInterrupted = it }
        )
    }

    /**
     * Brings the crossfade backend's audio focus in line with [orchestrator] (CrossfadeAudioFocus
     * acts on the rising edge of "means to play"). Called after every authoritative snapshot and
     * when a crossfade backend becomes the active one (its activation publishes no snapshot).
     * Runs on the next main-loop turn, after the surface's own posted publish: an app that targets
     * Android 15 must be the top app or run a foreground service to get the focus, and a resume from
     * the notification after a pause (which left the foreground) starts the foreground service only
     * in that publish (Codex and Greptile review, PR 31). Several calls in one turn run once, on
     * the latest orchestrator, whose state is read when it runs.
     */
    private fun syncCrossfadeAudioFocus(orchestrator: AndroidPlaybackOrchestrator) {
        // Also the unplug listener (CrossfadeBecomingNoisy), at once: whatever handles the
        // focus, nothing else pauses the engines on an unplug.
        syncCrossfadeBecomingNoisy(orchestrator)
        if (orchestratorHandlesAudioFocus) return
        focusSyncTarget = orchestrator
        if (focusSyncPosted) return
        focusSyncPosted = true
        focusSyncHandler.post {
            focusSyncPosted = false
            val target = focusSyncTarget ?: return@post
            focusSyncTarget = null
            if (!focusSyncClosed) syncCrossfadeAudioFocusNow(target)
        }
    }
    private val focusSyncHandler by lazy { Handler(Looper.getMainLooper()) }
    private var focusSyncPosted = false
    private var focusSyncTarget: AndroidPlaybackOrchestrator? = null
    /** Set by onDestroy: a sync still posted does nothing. */
    private var focusSyncClosed = false
    /**
     * Gives the crossfade focus back now, and drops a sync still posted (it would ask again). The
     * unplug listener stops with it: both belong to the crossfade backend while it is active.
     */
    private fun stopCrossfadeAudioFocus() {
        if (crossfadeBecomingNoisyLazy.isInitialized()) crossfadeBecomingNoisy.stop()
        focusSyncTarget = null
        if (crossfadeAudioFocusLazy.isInitialized()) crossfadeAudioFocus.stopped()
        // The focus is given back: no "focus back" will end the hold, so end it here.
        endInterruptionForegroundHold()
    }
    private fun syncCrossfadeAudioFocusNow(orchestrator: AndroidPlaybackOrchestrator) {
        if (orchestratorHandlesAudioFocus) return
        val releasing = orchestrator.playbackState in FOCUS_RELEASING_STATES
        if (!crossfadeAudioFocusLazy.isInitialized() && (releasing || !orchestrator.playWhenReady)) return
        crossfadeAudioFocus.onPlayback(orchestrator.playWhenReady, releasing)
    }
    private val crossfadeAudioFocus: CrossfadeAudioFocus by crossfadeAudioFocusLazy

    /**
     * Pauses the crossfade backend on an unplug (CrossfadeBecomingNoisy), as the standard player
     * pauses by itself. Listens while the authoritative crossfade backend means to play; stopped
     * with the focus at a handover, a disposal and onDestroy. Main thread.
     */
    private val crossfadeBecomingNoisyLazy = lazy {
        CrossfadeBecomingNoisy(CrossfadeBecomingNoisy.AndroidPort(this)) {
            androidXfadeLog("becoming_noisy pause")
            scope.launch {
                // The service scope has no handler: a failure here must not end the service.
                try {
                    pauseCrossfadeForBecomingNoisy()
                } catch (error: Exception) {
                    androidXfadeLog("becoming_noisy pause failed error=${error.message}")
                }
            }
        }
    }
    private val crossfadeBecomingNoisy: CrossfadeBecomingNoisy by crossfadeBecomingNoisyLazy

    private fun syncCrossfadeBecomingNoisy(orchestrator: AndroidPlaybackOrchestrator) {
        if (focusSyncClosed) return
        val wantsToPlay = CrossfadeBecomingNoisy.pausesOnUnplug(
            orchestrator.playWhenReady,
            orchestrator.playbackState
        )
        if (!crossfadeBecomingNoisyLazy.isInitialized() && !wantsToPlay) return
        crossfadeBecomingNoisy.onPlayback(wantsToPlay)
    }

    /** The fan's own pause, on the crossfade backend only, if it still means to play. */
    @MainThread
    private suspend fun pauseCrossfadeForBecomingNoisy() {
        val facade = playbackBackendFacade ?: return
        facade.withCurrentBackend { current ->
            val backend = current as AndroidPlaybackBackendRouting
            if (backend.type != PlaybackBackendType.PING_PONG) return@withCurrentBackend
            if (!CrossfadeBecomingNoisy.pausesOnUnplug(backend.playWhenReady, backend.playbackState)) {
                return@withCurrentBackend
            }
            commandGeneration++
            backend.pause()
            refreshOrchestratedMediaSurface(reason = "becoming-noisy")
        }
    }
    /** The output warm-up's own thread (OutputWarmUp): its track starts and stops there. */
    private val outputWarmUpThread: HandlerThread by lazy {
        HandlerThread("rntp-output-warm-up").apply { start() }
    }
    private val outputWarmUpHandler: Handler by lazy { Handler(outputWarmUpThread.looper) }
    /** Set by onDestroy: the warm-up's thread is gone, nothing more goes to it. */
    private var outputWarmUpClosed = false
    /**
     * Silence on the output while a finger is on a song (time to first sound, step 5b;
     * OutputWarmUp). Created at first use; its AudioTrack opens only on a press. It takes a
     * transient audio focus (on main, at the press) only when the player handles it
     * (`autoHandleInterruptions`), as the engines then do (without it, playing takes the
     * crossfade backend's own focus, CrossfadeAudioFocus, not the warm-up). Kept as a Lazy so the playing publication and
     * onDestroy can skip it (and its thread) in an app that never warmed.
     */
    private val outputWarmUpLazy: Lazy<OutputWarmUp> = lazy {
        OutputWarmUp(
            AudioTrackSilentOutput(
                this,
                outputWarmUpHandler,
                takesFocus = { orchestratorHandlesAudioFocus },
                // The player (or another app) took the focus: the warm-up gave it back and keeps
                // its silence until the player's own output plays (emit), the finger leaves, or
                // the maximum hold. Stopping here would let the output go cold before the
                // player's AudioTrack opens (its focus request comes first).
                onFocusLost = { androidXfadeLog("output_warm_up focus_given_back") }
            ),
            OutputWarmUp.handlerScheduler(outputWarmUpHandler),
            execute = OutputWarmUp.handlerExecutor(outputWarmUpHandler)
        )
    }
    private val outputWarmUp: OutputWarmUp by outputWarmUpLazy
    private var latestNotificationConfig: NotificationConfig? = null
    private var latestOrchestratedMediaSurfaceConfig: AndroidOrchestratedMediaSurfaceConfig? = null
    private var automaticallyUpdateNotificationMetadata = true
    private var configuredRatingType: Int = RatingCompat.RATING_NONE
    private var configuredRepeatMode: RepeatMode = RepeatMode.OFF

    private fun isPrimaryPlayerInitialized(): Boolean = playbackBackendFacade != null

    private fun useOrchestratedCrossfade(): Boolean =
        playbackOrchestratorIdentity?.let {
            playbackBackendAuthority.isAuthoritative(PlaybackBackendType.PING_PONG, it)
        } == true

    private fun activePlaybackBackend(): AndroidPlaybackBackendRouting {
        return playbackBackendFacade?.currentBackend() as? AndroidPlaybackBackendRouting
            ?: throw IllegalStateException("Playback backend is not initialized. Call setupPlayer first.")
    }

    private suspend fun <T> withActivePlaybackBackend(
        operation: suspend (AndroidPlaybackBackendRouting) -> T
    ): T {
        return playbackBackendFacade!!.withCurrentBackend { backend ->
            // Every command makes another play for the stall watchdog (a new queue at the same
            // index and position included).
            commandGeneration++
            operation(backend as AndroidPlaybackBackendRouting)
        }
    }

    private suspend fun <T> withActivePlaybackBackendRead(
        operation: suspend (AndroidPlaybackBackendRouting) -> T
    ): T {
        return playbackBackendFacade!!.withCurrentBackendRead { backend ->
            operation(backend as AndroidPlaybackBackendRouting)
        }
    }

    internal suspend fun getPlaybackBackendReadSnapshot(): AndroidPlaybackBackendReadSnapshot =
        withActivePlaybackBackendRead { it.readSnapshot() }

    private fun requireKotlinAudioPlayer(): QueuedAudioPlayer {
        return player ?: throw IllegalStateException("KotlinAudio player is not initialized for this playback mode.")
    }

    private fun createStandardPlayerBinding(identity: Any): StandardPlayerBinding {
        val created = try {
            playbackControlOwnerRegistry.activate(identity) {
                standardPlayerFactory?.invoke()
                    ?: throw IllegalStateException("Standard playback backend is not configured.")
            }
        } catch (error: Exception) {
            throw error
        }
        val ownerJob = SupervisorJob(scope.coroutineContext[Job])
        val ownerScope = CoroutineScope(scope.coroutineContext + ownerJob)
        val productAdmission = SharedFlowAdmissionGate()
        return try {
            val mediaSessionControl = KotlinAudioMediaSessionControl.from(created)
            created.automaticallyUpdateNotificationMetadata = false
            created.ratingType = configuredRatingType
            (created.playerOptions as? QueuedPlayerOptions)?.repeatMode = configuredRepeatMode
            observeRemoteActions(created, identity, ownerScope)
            observeEvents(created, identity, ownerScope, productAdmission)
            setupForegrounding(created, identity, ownerScope, productAdmission)
            StandardPlayerBinding(
                created,
                identity,
                ownerJob,
                ownerScope,
                productAdmission,
                mediaSessionControl
            )
        } catch (error: Exception) {
            ownerJob.cancel()
            playbackControlOwnerRegistry.deactivate(identity) { created.destroy() }
            throw error
        }
    }

    private fun allPlayers(): List<QueuedAudioPlayer> = player?.let { listOf(it) } ?: emptyList()

    private fun isActivePlayer(source: QueuedAudioPlayer, identity: Any): Boolean =
        standardPlayerBinding?.let { it.player === source && it.identity === identity } == true &&
            playbackBackendAuthority.isAuthoritative(PlaybackBackendType.STANDARD, identity)

    private fun commitStandardPlayerBinding(binding: StandardPlayerBinding) {
        player = binding.player
        standardPlayerBinding = binding
        binding.player.automaticallyUpdateNotificationMetadata = automaticallyUpdateNotificationMetadata
        binding.player.ratingType = configuredRatingType
        (binding.player.playerOptions as? QueuedPlayerOptions)?.repeatMode = configuredRepeatMode
        val androidOptions = latestOptions?.getBundle(ANDROID_OPTIONS_KEY)
        binding.player.playerOptions.alwaysPauseOnInterruption =
            androidOptions?.getBoolean(PAUSE_ON_INTERRUPTION_KEY) ?: false
    }

    private fun activateStandardPlayerBinding(
        binding: StandardPlayerBinding,
        canonicalPlaybackState: AudioPlayerState = binding.player.playerState
    ): Job {
        // Authority is already published for swaps when this hook runs. Admit
        // the continuously subscribed product collectors first, then create a
        // fresh canonical notification/state event that cannot be mistaken for
        // candidate restore replay.
        return binding.productAdmission.admitAfterProducerDrain(binding.ownerScope) {
            if (!isActivePlayer(binding.player, binding.identity)) return@admitAfterProducerDrain
            try {
                latestNotificationConfig?.let {
                    binding.player.notificationManager.createNotification(it)
                }
            } catch (error: Exception) {
                Timber.e(error, "Unable to publish the committed standard notification")
            }
            emit(
                MusicEvents.PLAYBACK_STATE,
                getPlayerStateBundle(canonicalPlaybackState)
            )
        }
    }

    /**
     * Use [appKilledPlaybackBehavior] instead.
     */
    @Deprecated("This will be removed soon")
    var stoppingAppPausesPlayback = true
        private set

    enum class AppKilledPlaybackBehavior(val string: String) {
        CONTINUE_PLAYBACK("continue-playback"), PAUSE_PLAYBACK("pause-playback"), STOP_PLAYBACK_AND_REMOVE_NOTIFICATION("stop-playback-and-remove-notification")
    }

    private var appKilledPlaybackBehavior = AppKilledPlaybackBehavior.CONTINUE_PLAYBACK
    private var stopForegroundGracePeriod: Int = DEFAULT_STOP_FOREGROUND_GRACE_PERIOD

    private val tracks: List<Track>
        get() = activePlaybackBackend().queueItems.map { it.track }

    var ratingType: Int
        get() = configuredRatingType
        set(value) {
            configuredRatingType = value
            allPlayers().forEach { it.ratingType = value }
        }

    val playbackError
        get() = player?.playbackError

    val event
        get() = requireKotlinAudioPlayer().event

    private var latestOptions: Bundle? = null
    private var capabilities: List<Capability> = emptyList()
    private var notificationCapabilities: List<Capability> = emptyList()
    private var compactCapabilities: List<Capability> = emptyList()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (useOrchestratedCrossfade() && orchestratedMediaSurface?.handleIntent(intent) == true) {
            return START_STICKY
        }
        startTask(getTaskConfig(intent))
        startAndStopEmptyNotificationToAvoidANR()
        // That workaround leaves the foreground: the media surface, which only sends what changed,
        // must send its notification and foreground state again.
        orchestratedMediaSurface?.forgetSent()
        refreshOrchestratedMediaSurface(reason = "start-command")
        return START_STICKY
    }

    /**
     * Workaround for the "Context.startForegroundService() did not then call Service.startForeground()"
     * within 5s" ANR and crash by creating an empty notification and stopping it right after. For more
     * information see https://github.com/doublesymmetry/react-native-track-player/issues/1666
     */
    private fun startAndStopEmptyNotificationToAvoidANR() {
        val notificationManager = this.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.createNotificationChannel(
                NotificationChannel(getString(TrackPlayerR.string.rntp_temporary_channel_id), getString(TrackPlayerR.string.rntp_temporary_channel_name), NotificationManager.IMPORTANCE_LOW)
            )
        }

        val notificationBuilder = NotificationCompat.Builder(this, getString(TrackPlayerR.string.rntp_temporary_channel_id))
            .setPriority(PRIORITY_LOW)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setSmallIcon(ExoPlayerR.drawable.exo_notification_small_icon)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            notificationBuilder.foregroundServiceBehavior = NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE
        }
        val notification = notificationBuilder.build()
        startForeground(EMPTY_NOTIFICATION_ID, notification)
        @Suppress("DEPRECATION")
        stopForeground(true)
    }

    /** The playWhenReady sent to JS for the PingPong backend (see [PlayWhenReadyPublication]). */
    private val pingPongPlayWhenReady = PlayWhenReadyPublication()

    /** Sends `playback-play-when-ready-changed` for the PingPong backend when JS must hear it. */
    private fun publishPingPongPlayWhenReady(playWhenReady: Boolean, force: Boolean) {
        if (!pingPongPlayWhenReady.shouldPublish(playWhenReady, force)) return
        Bundle().apply {
            putBoolean("playWhenReady", playWhenReady)
            emit(MusicEvents.PLAYBACK_PLAY_WHEN_READY_CHANGED, this)
        }
    }

    private fun createPlaybackOrchestrator(
        identity: Any,
        eventAdmission: SharedFlowAdmissionGate
    ): AndroidPlaybackOrchestrator {
        lateinit var created: AndroidPlaybackOrchestrator
        fun isAuthoritative(): Boolean =
                playbackOrchestrator === created &&
                playbackOrchestratorIdentity === identity &&
                playbackBackendAuthority.isAuthoritative(PlaybackBackendType.PING_PONG, identity) &&
                eventAdmission.acceptsEvents()

        created = AndroidPlaybackOrchestrator(
            context = this@MusicService,
            scope = scope,
            audioContentType = orchestratorAudioContentType,
            handleAudioFocus = orchestratorHandlesAudioFocus,
            playBufferMs = orchestratorPlayBufferMs,
            lightStartSegments = lightStartSegments,
            delegate = object : AndroidPlaybackOrchestratorDelegate {
                override fun onPlaybackStateChanged(state: AudioPlayerState) {
                    if (!isAuthoritative()) return
                    emit(MusicEvents.PLAYBACK_STATE, getPlayerStateBundle(state))
                }

                override fun onActiveTrackChanged(
                    index: Int?,
                    previousIndex: Int?,
                    oldPositionMs: Long,
                    previousItem: TrackAudioItem?
                ) {
                    if (!isAuthoritative()) return
                    emitPlaybackTrackChangedEvents(
                        index,
                        previousIndex,
                        oldPositionMs.toSeconds(),
                        previousItem?.track
                    )
                }

                override fun onQueueEnded(index: Int, positionMs: Long) {
                    if (!isAuthoritative()) return
                    emitQueueEndedEvent(index, positionMs)
                }

                override fun onCrossfadeState(
                    state: String,
                    fromIndex: Int,
                    toIndex: Int,
                    elapsedMs: Int?,
                    fromVolume: Float?,
                    toVolume: Float?,
                    errorCode: String?
                ) {
                    if (!isAuthoritative()) return
                    emitCrossfadeState(state, fromIndex, toIndex, elapsedMs, fromVolume, toVolume, errorCode)
                    refreshOrchestratedMediaSurface(reason = "crossfade-$state")
                }

                override fun onNowPlayingChanged(index: Int) {
                    if (!isAuthoritative()) return
                    updateNotificationMetadataForIndex(index)
                }

                override fun onPlaybackError(code: String, message: String?) {
                    if (!isAuthoritative()) return
                    emit(MusicEvents.PLAYBACK_ERROR, Bundle().apply {
                        putString("code", code)
                        putString("message", message)
                    })
                }

                override fun onSnapshotChanged(snapshot: AndroidPlaybackSnapshot) {
                    if (!isAuthoritative()) return
                    // Sent on every state change (after its playback-state), not only when the
                    // mapped state changes, so no play or pause flip of playWhenReady is lost.
                    publishPingPongPlayWhenReady(created.playWhenReady, force = false)
                    // A real play (the resume, or the fan) or a stop ends the interruption hold.
                    if (interruptionForegroundHoldLazy.isInitialized()) {
                        interruptionForegroundHold.onPlayback(
                            created.playWhenReady,
                            InterruptionForegroundHold.releases(created.playbackState)
                        )
                    }
                    orchestratedMediaSurface?.publish(snapshot, "orchestrator")
                    syncCrossfadeAudioFocus(created)
                }
            }
        )
        // Read at every load and play: a later updateOptions reaches every engine.
        created.prepareTimeoutMs = { prepareTimeout.milliseconds }
        created.playStartTimeoutMs = { playStartTimeout.milliseconds }
        created.seamlessStartLeadMs = { seamlessStartLead.milliseconds }
        Timber.tag("RNTP-Crossfade").d("[XF-ORCH] engine=android-ping-pong")
        return created
    }

    private fun createOrchestratedMediaSurface(identity: Any): AndroidOrchestratedMediaSurface {
        lateinit var created: AndroidOrchestratedMediaSurface
        created = AndroidOrchestratedMediaSurface(
            service = this@MusicService,
            scope = scope,
            activateExclusiveControlSurface = { physicalActivation ->
                playbackControlOwnerRegistry.activate(identity, physicalActivation)
            },
            deactivateExclusiveControlSurface = { physicalDeactivation ->
                playbackControlOwnerRegistry.deactivate(identity, physicalDeactivation)
            },
            interruptionHoldActive = {
                interruptionForegroundHoldLazy.isInitialized() && interruptionForegroundHold.active
            },
            delegate = object : AndroidOrchestratedMediaSurfaceDelegate {
                override fun onRemotePlay() =
                    runOrchestratedRemoteCommand(identity, "play", MusicEvents.BUTTON_PLAY) { it.play() }
                override fun onRemotePause() =
                    runOrchestratedRemoteCommand(identity, "pause", MusicEvents.BUTTON_PAUSE) { it.pause() }
                override fun onRemoteStop() = runOrchestratedRemoteCommand(
                    identity,
                    "stop",
                    MusicEvents.BUTTON_STOP,
                    refreshAfter = false
                ) {
                    it.stop()
                    created.hide()
                }
                override fun onRemoteNext() =
                    runOrchestratedRemoteCommand(identity, "next", MusicEvents.BUTTON_SKIP_NEXT) { it.skipToNext() }
                override fun onRemotePrevious() =
                    runOrchestratedRemoteCommand(identity, "previous", MusicEvents.BUTTON_SKIP_PREVIOUS) { it.skipToPrevious() }
                override fun onRemoteSeekTo(positionMs: Long) =
                    runOrchestratedRemoteCommand(
                        identity,
                        "seek",
                        MusicEvents.BUTTON_SEEK_TO,
                        Bundle().apply { putDouble("position", positionMs.toSeconds()) }
                    ) { it.seekTo(positionMs) }
                override fun onRemoteJumpForward(interval: Int) =
                    runOrchestratedRemoteCommand(
                        identity,
                        "jump-forward",
                        MusicEvents.BUTTON_JUMP_FORWARD,
                        Bundle().apply { putInt("interval", interval) }
                    ) { it.seekBy(interval * 1000L) }
                override fun onRemoteJumpBackward(interval: Int) =
                    runOrchestratedRemoteCommand(
                        identity,
                        "jump-backward",
                        MusicEvents.BUTTON_JUMP_BACKWARD,
                        Bundle().apply { putInt("interval", interval) }
                    ) { it.seekBy(-interval * 1000L) }
                override fun onRemoteSetRating(rating: RatingCompat) =
                    runOrchestratedRemoteCommand(
                        identity,
                        "set-rating",
                        MusicEvents.BUTTON_SET_RATING,
                        Bundle().apply { setRating(this, "rating", rating) },
                        refreshAfter = false
                    ) { }
                override fun onForegroundServiceStartError(error: Exception) {
                    if (!playbackBackendAuthority.isAuthoritative(PlaybackBackendType.PING_PONG, identity)) return
                    Timber.e(
                        "ForegroundServiceStartNotAllowedException: App tried to start a foreground Service when it was not allowed to do so.",
                        error
                    )
                    emit(MusicEvents.PLAYER_ERROR, Bundle().apply {
                        putString("message", error.message)
                        putString("code", "android-foreground-service-start-not-allowed")
                    })
                }
            }
        )
        return created
    }

    private fun createPlaybackBackend(
        type: PlaybackBackendType,
        initiallyAuthoritative: Boolean = false,
        identity: Any = Any()
    ): PlaybackBackend {
        return when (type) {
            PlaybackBackendType.STANDARD -> {
                val binding = createStandardPlayerBinding(identity)
                KotlinAudioPlaybackBackend(
                    binding.player,
                    binding.identity,
                    crossfadeQueue,
                    transitionGenerationSidecar,
                    readinessGate = StandardPlaybackReadinessGate(timeoutMs = { standardReadyTimeout.milliseconds }),
                    seekTimeoutMs = { standardSeekTimeout.milliseconds },
                    onCommitted = { committed ->
                        if (committed === binding.player) commitStandardPlayerBinding(binding)
                    },
                    onActivated = { activated ->
                        if (activated === binding.player) activateStandardPlayerBinding(binding)
                    },
                    onDisposed = { disposed ->
                        binding.ownerJob.cancel()
                        playbackControlOwnerRegistry.deactivate(binding.identity) { disposed.destroy() }
                        if (standardPlayerBinding === binding) standardPlayerBinding = null
                        if (player === disposed) player = null
                    },
                    onLogicalActiveItemActivated = { index ->
                        if (isActivePlayer(binding.player, binding.identity)) {
                            emitPlaybackTrackChangedEvents(index, null, 0.0)
                            updateNotificationMetadataForIndex(index)
                        }
                    },
                    onActivatedAfterDrain = { activated, canonicalPlaybackState ->
                        if (activated === binding.player) {
                            activateStandardPlayerBinding(binding, canonicalPlaybackState).join()
                        }
                    },
                    suspendControlSurface = {
                        binding.productAdmission.suspendAdmission()
                        playbackControlOwnerRegistry.deactivate(binding.identity) {
                            binding.mediaSessionControl.deactivate()
                        }
                    },
                    resumeControlSurface = { canonicalPlaybackState ->
                        playbackControlOwnerRegistry.activate(binding.identity) {
                            binding.mediaSessionControl.activate()
                        }
                        activateStandardPlayerBinding(binding, canonicalPlaybackState).join()
                    },
                    initiallyAuthoritative = initiallyAuthoritative
                )
            }
            PlaybackBackendType.PING_PONG -> {
                val eventAdmission = SharedFlowAdmissionGate()
                val orchestrator = createPlaybackOrchestrator(identity, eventAdmission)
                val surface = createOrchestratedMediaSurface(identity)
                fun publishSurface(reason: String) {
                    latestOrchestratedMediaSurfaceConfig?.let(surface::updateConfig)
                    surface.publish(orchestrator.snapshot(), reason)
                }
                fun publishInitialSurface() {
                    eventAdmission.admit()
                    emit(MusicEvents.PLAYBACK_STATE, getPlayerStateBundle(orchestrator.playbackState))
                    publishPingPongPlayWhenReady(orchestrator.playWhenReady, force = true)
                    publishSurface("backend-initial")
                    syncCrossfadeAudioFocus(orchestrator)
                }
                suspend fun admitAndPublishSurface(reason: String) {
                    eventAdmission.admitAfterProducerDrain(scope) {
                        emit(
                            MusicEvents.PLAYBACK_STATE,
                            getPlayerStateBundle(orchestrator.playbackState)
                        )
                        publishPingPongPlayWhenReady(orchestrator.playWhenReady, force = true)
                        publishSurface(reason)
                        syncCrossfadeAudioFocus(orchestrator)
                    }.join()
                }
                PingPongPlaybackBackend(
                    orchestrator,
                    identity,
                    crossfadeQueue,
                    transitionGenerationSidecar,
                    suspendControlSurface = {
                        eventAdmission.suspendAdmission()
                        // End a call's hold before hiding: its end publishes the surface again,
                        // which would show it in the middle of the handover (review 2, N1).
                        endInterruptionForegroundHold()
                        surface.hide()
                        // Handing over to another backend: give the focus back first, or the new
                        // player's own request would reach us as a loss for good and pause the
                        // music. A rollback takes it again (resumeControlSurface's sync).
                        stopCrossfadeAudioFocus()
                    },
                    resumeControlSurface = { admitAndPublishSurface("backend-rollback") },
                    activateControlSurface = ::publishInitialSurface,
                    activateControlSurfaceAfterDrain = {
                        admitAndPublishSurface("backend-commit")
                    },
                    onCommitted = { committed ->
                        if (committed === orchestrator) {
                            playbackOrchestrator = orchestrator
                            playbackOrchestratorIdentity = identity
                            orchestratedMediaSurface = surface
                        }
                    },
                    onDisposed = { disposed ->
                        surface.release()
                        // The crossfade backend goes: its audio focus goes with it.
                        stopCrossfadeAudioFocus()
                        if (playbackOrchestrator === disposed && playbackOrchestratorIdentity === identity) {
                            playbackOrchestrator = null
                            playbackOrchestratorIdentity = null
                            if (orchestratedMediaSurface === surface) orchestratedMediaSurface = null
                        }
                    },
                    initiallyAuthoritative = initiallyAuthoritative
                )
            }
        }
    }

    @MainThread
    fun setupPlayer(playerOptions: Bundle?) {
        // Taken even when the player is already set up (a reloaded app meeting a running service).
        applyTimeouts(playerOptions)
        if (isPrimaryPlayerInitialized()) {
            print("Player was initialized. Prevent re-initializing again")
            return
        }

        val bufferConfig = BufferConfig(
            playerOptions?.getDouble(MIN_BUFFER_KEY)?.toMilliseconds()?.toInt(),
            playerOptions?.getDouble(MAX_BUFFER_KEY)?.toMilliseconds()?.toInt(),
            playerOptions?.getDouble(PLAY_BUFFER_KEY)?.toMilliseconds()?.toInt(),
            playerOptions?.getDouble(BACK_BUFFER_KEY)?.toMilliseconds()?.toInt(),
        )

        val cacheConfig = CacheConfig(playerOptions?.getDouble(MAX_CACHE_SIZE_KEY)?.toLong())
        val handleAudioFocus = playerOptions?.getBoolean(AUTO_HANDLE_INTERRUPTIONS) ?: false
        val audioContentType = when(playerOptions?.getString(ANDROID_AUDIO_CONTENT_TYPE)) {
            "music" -> AudioContentType.MUSIC
            "speech" -> AudioContentType.SPEECH
            "sonification" -> AudioContentType.SONIFICATION
            "movie" -> AudioContentType.MOVIE
            "unknown" -> AudioContentType.UNKNOWN
            else -> AudioContentType.MUSIC
        }
        val playerConfig = PlayerConfig(
            interceptPlayerActionsTriggeredExternally = true,
            handleAudioBecomingNoisy = true,
            handleAudioFocus = handleAudioFocus,
            audioContentType = audioContentType
        )

        crossfadeEnabled = playerOptions?.getBoolean(CROSSFADE_KEY, false) ?: false
        automaticallyUpdateNotificationMetadata = playerOptions?.getBoolean(AUTO_UPDATE_METADATA, true) ?: true

        if (playerOptions?.containsKey(LIGHT_START_SEGMENTS_KEY) == true) {
            playerOptions.getDouble(LIGHT_START_SEGMENTS_KEY).toInt().takeIf { it >= 1 }
                ?.let { lightStartSegments = it }
        }
        val startSegments = lightStartSegments

        standardPlayerFactory = {
            QueuedAudioPlayer(this@MusicService, playerConfig, bufferConfig, cacheConfig).also {
                // Every new track starts on its lightest quality, then climbs (LightStart.kt).
                LightStart.applyTo(KotlinAudioExoPlayerAccess.exoPlayerOf(it), startSegments)
            }
        }
        orchestratorAudioContentType = playerConfig.audioContentType.toExoAudioContentType()
        orchestratorHandlesAudioFocus = handleAudioFocus
        playerOptions?.getDouble(PLAY_BUFFER_KEY)?.toMilliseconds()?.toInt()
            ?.takeIf { playerOptions.containsKey(PLAY_BUFFER_KEY) && it >= 0 }
            ?.let { orchestratorPlayBufferMs = it }

        val initialType = if (crossfadeEnabled) PlaybackBackendType.PING_PONG else PlaybackBackendType.STANDARD
        val backendFactory = PlaybackBackendFactory { type, identity ->
            createPlaybackBackend(type, identity = identity)
        }
        playbackBackendFacade = PlaybackBackendFacade(
            initialBackend = createPlaybackBackend(initialType, initiallyAuthoritative = true),
            factory = backendFactory,
            onCleanupDiagnostic = { diagnostic ->
                emit(MusicEvents.PLAYBACK_ERROR, Bundle().apply {
                    putString("code", diagnostic.code)
                    putString("message", diagnostic.message)
                })
            },
            authority = playbackBackendAuthority,
            diagnosticScope = scope
        )
    }

    /**
     * Takes the valid timeouts (`prepareTimeoutMs`, `playStartTimeoutMs`, `standardReadyTimeoutMs`,
     * `standardSeekTimeoutMs`, `outputWarmUpMaxMs`, `stallStopMs`, `interruptionForegroundHoldMs`,
     * `seamlessStartLeadMs`) from setup or update options; any other value is ignored, and one
     * left out keeps its current value.
     */
    private fun applyTimeouts(options: Bundle?) {
        applyTimeout(options, PREPARE_TIMEOUT_KEY, prepareTimeout)
        applyTimeout(options, PLAY_START_TIMEOUT_KEY, playStartTimeout)
        applyTimeout(options, SEAMLESS_START_LEAD_KEY, seamlessStartLead)
        applyTimeout(options, STANDARD_READY_TIMEOUT_KEY, standardReadyTimeout)
        applyTimeout(options, STANDARD_SEEK_TIMEOUT_KEY, standardSeekTimeout)
        applyTimeout(options, OUTPUT_WARM_UP_MAX_KEY, outputWarmUpMaxHold)
        applyTimeout(options, STALL_STOP_KEY, stallStop)
        applyTimeout(options, INTERRUPTION_FOREGROUND_HOLD_KEY, interruptionForegroundHoldLimit)
        if (stallStop.milliseconds > 0L) startStallSampling()
    }

    private fun applyTimeout(options: Bundle?, key: String, setting: TimeoutSetting) {
        val value = if (options?.containsKey(key) == true) options.get(key) else return
        if (setting.apply(value)) {
            androidXfadeLog("$key set to ${setting.milliseconds}ms")
        } else {
            androidXfadeLog("$key ignored value=$value kept=${setting.milliseconds}ms")
        }
    }

    @MainThread
    fun updateOptions(options: Bundle) {
        latestOptions = options
        applyTimeouts(options)
        val androidOptions = options.getBundle(ANDROID_OPTIONS_KEY)

        appKilledPlaybackBehavior = AppKilledPlaybackBehavior::string.find(androidOptions?.getString(APP_KILLED_PLAYBACK_BEHAVIOR_KEY)) ?: AppKilledPlaybackBehavior.CONTINUE_PLAYBACK

        BundleUtils.getIntOrNull(androidOptions, STOP_FOREGROUND_GRACE_PERIOD_KEY)?.let { stopForegroundGracePeriod = it }

        // TODO: This handles a deprecated flag. Should be removed soon.
        options.getBoolean(STOPPING_APP_PAUSES_PLAYBACK_KEY).let {
            stoppingAppPausesPlayback = options.getBoolean(STOPPING_APP_PAUSES_PLAYBACK_KEY)
            if (stoppingAppPausesPlayback) {
                appKilledPlaybackBehavior = AppKilledPlaybackBehavior.PAUSE_PLAYBACK
            }
        }

        ratingType = BundleUtils.getInt(options, "ratingType", RatingCompat.RATING_NONE)

        val alwaysPauseOnInterruption = androidOptions?.getBoolean(PAUSE_ON_INTERRUPTION_KEY) ?: false
        allPlayers().forEach {
            it.playerOptions.alwaysPauseOnInterruption = alwaysPauseOnInterruption
        }

        capabilities = options.getIntegerArrayList("capabilities")?.map { Capability.values()[it] } ?: emptyList()
        notificationCapabilities = options.getIntegerArrayList("notificationCapabilities")?.map { Capability.values()[it] } ?: emptyList()
        compactCapabilities = options.getIntegerArrayList("compactCapabilities")?.map { Capability.values()[it] } ?: emptyList()

        if (notificationCapabilities.isEmpty()) notificationCapabilities = capabilities

        val buttonsList = notificationCapabilities.mapNotNull {
            when (it) {
                Capability.PLAY, Capability.PAUSE -> {
                    val playIcon = BundleUtils.getIconOrNull(this, options, "playIcon")
                    val pauseIcon = BundleUtils.getIconOrNull(this, options, "pauseIcon")
                    PLAY_PAUSE(playIcon = playIcon, pauseIcon = pauseIcon)
                }
                Capability.STOP -> {
                    val stopIcon = BundleUtils.getIconOrNull(this, options, "stopIcon")
                    STOP(icon = stopIcon)
                }
                Capability.SKIP_TO_NEXT -> {
                    val nextIcon = BundleUtils.getIconOrNull(this, options, "nextIcon")
                    NEXT(icon = nextIcon, isCompact = isCompact(it))
                }
                Capability.SKIP_TO_PREVIOUS -> {
                    val previousIcon = BundleUtils.getIconOrNull(this, options, "previousIcon")
                    PREVIOUS(icon = previousIcon, isCompact = isCompact(it))
                }
                Capability.JUMP_FORWARD -> {
                    val forwardIcon = BundleUtils.getIcon(this, options, "forwardIcon", TrackPlayerR.drawable.forward)
                    FORWARD(icon = forwardIcon, isCompact = isCompact(it))
                }
                Capability.JUMP_BACKWARD -> {
                    val backwardIcon = BundleUtils.getIcon(this, options, "rewindIcon", TrackPlayerR.drawable.rewind)
                    BACKWARD(icon = backwardIcon, isCompact = isCompact(it))
                }
                Capability.SEEK_TO -> {
                    SEEK_TO
                }
                else -> { null }
            }
        }

        val openAppIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            // Add the Uri data so apps can identify that it was a notification click
            data = Uri.parse("trackplayer://notification.click")
            action = Intent.ACTION_VIEW
        }

        val accentColor = BundleUtils.getIntOrNull(options, "color")
        val smallIcon = BundleUtils.getIconOrNull(this, options, "icon")
        val pendingIntent = PendingIntent.getActivity(this, 0, openAppIntent, getPendingIntentFlags())
        val notificationConfig = NotificationConfig(buttonsList, accentColor, smallIcon, pendingIntent)

        latestNotificationConfig = notificationConfig
        latestOrchestratedMediaSurfaceConfig = AndroidOrchestratedMediaSurfaceConfig(
            notificationCapabilities = notificationCapabilities,
            compactCapabilities = compactCapabilities,
            accentColor = accentColor,
            smallIcon = smallIcon,
            playIcon = BundleUtils.getIconOrNull(this, options, "playIcon"),
            pauseIcon = BundleUtils.getIconOrNull(this, options, "pauseIcon"),
            stopIcon = BundleUtils.getIconOrNull(this, options, "stopIcon"),
            nextIcon = BundleUtils.getIconOrNull(this, options, "nextIcon"),
            previousIcon = BundleUtils.getIconOrNull(this, options, "previousIcon"),
            forwardIcon = BundleUtils.getIcon(this, options, "forwardIcon", TrackPlayerR.drawable.forward),
            rewindIcon = BundleUtils.getIcon(this, options, "rewindIcon", TrackPlayerR.drawable.rewind),
            contentIntent = pendingIntent,
            forwardJumpInterval = (latestOptions?.getDouble(FORWARD_JUMP_INTERVAL_KEY, DEFAULT_JUMP_INTERVAL)
                ?: DEFAULT_JUMP_INTERVAL).toInt(),
            backwardJumpInterval = (latestOptions?.getDouble(BACKWARD_JUMP_INTERVAL_KEY, DEFAULT_JUMP_INTERVAL)
                ?: DEFAULT_JUMP_INTERVAL).toInt()
        )
        if (useOrchestratedCrossfade()) {
            orchestratedMediaSurface?.updateConfig(latestOrchestratedMediaSurfaceConfig!!)
            refreshOrchestratedMediaSurface(reason = "options")
        } else {
            requireKotlinAudioPlayer().notificationManager.createNotification(notificationConfig)
        }

        // setup progress update events if configured
        progressUpdateJob?.cancel()
        val updateInterval = BundleUtils.getDoubleOrNull(options, PROGRESS_UPDATE_EVENT_INTERVAL_KEY)
        if (updateInterval != null && updateInterval > 0) {
            progressUpdateJob = scope.launch {
                progressUpdateEventFlow(updateInterval).collect { emit(MusicEvents.PLAYBACK_PROGRESS_UPDATED, it) }
            }
        }
    }

    @MainThread
    private fun progressUpdateEventFlow(interval: Double) = flow {
        while (true) {
            progressUpdateEvent()?.let { emit(it) }

            delay((interval * 1000).toLong())
        }
    }

    @MainThread
    private suspend fun progressUpdateEvent(): Bundle? {
        return withContext(Dispatchers.Main) {
            withActivePlaybackBackendRead { backend ->
                if (backend.playbackState != AudioPlayerState.PLAYING) {
                    return@withActivePlaybackBackendRead null
                }
                Bundle().apply {
                    putDouble(POSITION_KEY, backend.positionMs.toSeconds())
                    putDouble(DURATION_KEY, backend.durationMs.toSeconds())
                    putDouble(BUFFERED_POSITION_KEY, backend.bufferedMs.toSeconds())
                    putInt(TRACK_KEY, backend.currentIndex)
                }
            }
        }
    }

    private fun getPendingIntentFlags(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT
        } else {
            PendingIntent.FLAG_CANCEL_CURRENT
        }
    }

    private fun isCompact(capability: Capability): Boolean {
        return compactCapabilities.contains(capability)
    }

    @MainThread
    suspend fun add(track: Track) {
        add(listOf(track))
    }

    private fun AudioContentType.toExoAudioContentType(): Int {
        return when (this) {
            AudioContentType.MUSIC -> C.AUDIO_CONTENT_TYPE_MUSIC
            AudioContentType.SPEECH -> C.AUDIO_CONTENT_TYPE_SPEECH
            AudioContentType.SONIFICATION -> C.AUDIO_CONTENT_TYPE_SONIFICATION
            AudioContentType.MOVIE -> C.AUDIO_CONTENT_TYPE_MOVIE
            AudioContentType.UNKNOWN -> C.AUDIO_CONTENT_TYPE_UNKNOWN
        }
    }

    private fun playerItems(): List<TrackAudioItem> {
        return activePlaybackBackend().queueItems
    }

    private fun updateNotificationMetadataForIndex(index: Int) {
        val item = playerItems().getOrNull(index) ?: return
        if (useOrchestratedCrossfade()) {
            refreshOrchestratedMediaSurface(reason = "current-track", itemOverride = item)
        } else {
            val player = requireKotlinAudioPlayer()
            player.notificationManager.overrideMetadata(item)
            player.notificationManager.invalidate()
        }
    }

    private fun refreshOrchestratedMediaSurface(
        reason: String,
        itemOverride: TrackAudioItem? = null
    ) {
        val orchestrator = playbackOrchestrator ?: return
        val identity = playbackOrchestratorIdentity ?: return
        if (!playbackBackendAuthority.isAuthoritative(PlaybackBackendType.PING_PONG, identity)) return
        val snapshot = orchestrator.snapshot()
        val surface = orchestratedMediaSurface ?: return
        if (itemOverride != null) {
            surface.publish(snapshot.copy(currentItem = itemOverride), reason)
        } else {
            surface.publish(snapshot, reason)
        }
    }

    private fun runOrchestratedRemoteCommand(
        identity: Any,
        reason: String,
        event: String,
        eventData: Bundle? = null,
        refreshAfter: Boolean = true,
        command: suspend (AndroidPlaybackBackendRouting) -> Unit
    ) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val facade = playbackBackendFacade ?: return@launch
                val ticket = facade.capturePhysicalRemoteTicket(identity) ?: return@launch
                var routedBackendType: PlaybackBackendType? = null
                val executed = facade.routePhysicalRemote(ticket) { backend ->
                    // A notification or headset command is another play for the stall watchdog.
                    commandGeneration++
                    command(backend as AndroidPlaybackBackendRouting)
                    routedBackendType = backend.type
                }
                if (!executed) return@launch
                if (refreshAfter && routedBackendType == PlaybackBackendType.PING_PONG) {
                    refreshOrchestratedMediaSurface(reason = "remote-$reason")
                }
                emitHandledByNativeRemoteEvent(event, eventData)
            } catch (error: Exception) {
                androidXfadeLog("remote command failed reason=$reason error=${error.message}")
            }
        }
    }

    @MainThread
    private fun emitHandledByNativeRemoteEvent(event: String, eventData: Bundle? = null) {
        val payload = eventData ?: Bundle()
        payload.putBoolean("handledByNative", true)
        emit(event, payload)
    }

    @MainThread
    suspend fun add(tracks: List<Track>) {
        val items = tracks.map { it.toAudioItem() }
        withActivePlaybackBackend { it.add(items) }
    }

    @MainThread
    suspend fun add(tracks: List<Track>, atIndex: Int) {
        val items = tracks.map { it.toAudioItem() }
        withActivePlaybackBackend { it.add(items, atIndex) }
    }

    @MainThread
    suspend fun load(track: Track) {
        withActivePlaybackBackend { backend ->
            backend.load(track.toAudioItem())
            if (backend.type == PlaybackBackendType.PING_PONG) {
                refreshOrchestratedMediaSurface(reason = "load")
            }
        }
    }

    @MainThread
    suspend fun move(fromIndex: Int, toIndex: Int) {
        withActivePlaybackBackend { it.move(fromIndex, toIndex) }
    }

    @MainThread
    suspend fun remove(index: Int) {
        remove(listOf(index))
    }

    @MainThread
    suspend fun remove(indexes: List<Int>) {
        withActivePlaybackBackend { it.remove(indexes) }
    }

    @MainThread
    suspend fun clear() {
        withActivePlaybackBackend { backend ->
            backend.clearQueue()
            if (backend.type == PlaybackBackendType.PING_PONG) {
                orchestratedMediaSurface?.hide()
            }
        }
    }

    @MainThread
    suspend fun reset() {
        withActivePlaybackBackend { backend ->
            backend.stop()
            backend.clearQueue()
            if (backend.type == PlaybackBackendType.PING_PONG) {
                orchestratedMediaSurface?.hide()
            }
        }
    }

    @MainThread
    suspend fun setQueue(tracks: List<Track>) {
        val items = tracks.map { it.toAudioItem() }
        withActivePlaybackBackend { it.replaceQueue(items) }
    }

    @MainThread
    suspend fun play() {
        withActivePlaybackBackend { backend ->
            backend.play()
            if (backend.type == PlaybackBackendType.PING_PONG) {
                refreshOrchestratedMediaSurface(reason = "play")
            }
        }
    }

    /**
     * Time to first sound, step 5b: [warm] true while a finger is on a song (the app plays it on
     * release), false when the finger left without playing. Warming starts silence on the output
     * ([OutputWarmUp]) unless the player means to play ([outputWarmUpWanted]: its output runs or is
     * about to, and the warm-up's focus would pause it); it ends by itself when the player plays
     * (see [emit]) or after `outputWarmUpMaxMs`; when the player takes the focus, the warm-up gives
     * the focus back but keeps its silence until then. iOS:
     * RNTrackPlayer.setOutputWarm.
     */
    @MainThread
    suspend fun setOutputWarm(warm: Boolean) {
        if (!warm) {
            if (!outputWarmUpClosed) outputWarmUp.release()
            return
        }
        if (!playerAllowsOutputWarmUp() || outputWarmUpClosed) return
        // The focus is taken here, on main, before any later play command can take it; opening
        // the track runs on the warm-up's thread (OutputWarmUp), since on main it would delay the
        // play command that follows a short tap.
        outputWarmUp.request(outputWarmUpMaxHold.milliseconds)
        // A play may have run while the player's state was read (a suspension): the warm-up's
        // focus would then come after the player's, so it gives way at once.
        if (!playerAllowsOutputWarmUp()) outputWarmUp.release("player_play_intent")
    }

    private suspend fun playerAllowsOutputWarmUp(): Boolean {
        val snapshot = runCatching { getPlaybackBackendReadSnapshot() }.getOrNull() ?: return false
        val state = snapshot.playbackState
        return outputWarmUpWanted(
            playWhenReady = snapshot.playWhenReady,
            playing = state == AudioPlayerState.PLAYING,
            settling = state == AudioPlayerState.LOADING ||
                state == AudioPlayerState.BUFFERING ||
                state == AudioPlayerState.READY
        )
    }

    @MainThread
    suspend fun setPlayWhenReady(value: Boolean) {
        withActivePlaybackBackend { backend ->
            if (value) backend.play() else backend.pause()
            if (backend.type == PlaybackBackendType.PING_PONG) {
                refreshOrchestratedMediaSurface(reason = "play-when-ready")
            }
        }
    }

    /**
     * Samples the player for [stallWatchdog] until the service is destroyed (onDestroy). A
     * sample is a plain read of the active backend (no snapshot, which rewrites the queue store).
     */
    @MainThread
    private fun startStallSampling() {
        if (stallSampling?.isActive == true) return
        stallSampling = scope.launch {
            while (isActive) {
                delay(stallWatchdog.sampleEveryMs())
                if (playbackBackendFacade == null) continue
                try {
                    val sample = withActivePlaybackBackendRead { stallSample(it) }
                    if (stallWatchdog.onSample(SystemClock.elapsedRealtime(), sample)) {
                        stopStalledPlay(sample)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // A backend switch or a teardown in progress: the next sample tries again.
                    androidXfadeLog("stall_sample_failed error=${error.javaClass.simpleName}")
                }
            }
        }
    }

    private fun stallSample(backend: AndroidPlaybackBackendRouting) = StallWatchdog.Sample(
        wantsToPlay = backend.playWhenReady,
        state = backend.playbackState.asLibState.state,
        index = backend.currentIndex,
        positionMs = backend.positionMs,
        commandGeneration = commandGeneration,
        // remote-duck says it for the standard player and for the crossfade backend's own focus
        // (CrossfadeAudioFocus); with autoHandleInterruptions the crossfade engines hold their own
        // focus, so their ExoPlayer suppression is read too.
        interrupted = audioInterrupted || playbackOrchestrator?.audioSuppressed == true
    )

    /**
     * The play has been stuck for `stallStopMs`: pauses it and reports [STALL_STOP_ERROR_CODE],
     * only if it is still the same stuck play inside the same backend step as the pause, so a
     * pause, skip, seek or start that came after the sample is not undone. The app shows
     * "Connectez-vous à Internet"; the next play starts as usual.
     */
    @MainThread
    private suspend fun stopStalledPlay(stuck: StallWatchdog.Sample) {
        // Straight to the facade, so this step is not counted as a new command before its check.
        val stopped = playbackBackendFacade!!.withCurrentBackend { current ->
            val backend = current as AndroidPlaybackBackendRouting
            if (!stallWatchdog.isStillStuck(stuck, stallSample(backend))) return@withCurrentBackend false
            backend.pause()
            if (backend.type == PlaybackBackendType.PING_PONG) {
                refreshOrchestratedMediaSurface(reason = "stall-stop")
            }
            true
        }
        androidXfadeLog("stall_stop waitedMs=${stallStop.milliseconds} stopped=$stopped index=${stuck.index} positionMs=${stuck.positionMs}")
        if (stopped) {
            emit(MusicEvents.PLAYBACK_ERROR, Bundle().apply {
                putString("code", STALL_STOP_ERROR_CODE)
                putString("message", "No sound after ${stallStop.milliseconds} ms of waiting")
            })
        }
    }

    @MainThread
    suspend fun pause() {
        withActivePlaybackBackend { backend ->
            backend.pause()
            if (backend.type == PlaybackBackendType.PING_PONG) {
                refreshOrchestratedMediaSurface(reason = "pause")
            }
        }
    }

    @MainThread
    suspend fun stop() {
        withActivePlaybackBackend { backend ->
            backend.stop()
            if (backend.type == PlaybackBackendType.PING_PONG) {
                orchestratedMediaSurface?.hide()
            }
        }
    }

    @MainThread
    suspend fun removeUpcomingTracks() {
        withActivePlaybackBackend { it.removeUpcomingTracks() }
    }

    @MainThread
    suspend fun removePreviousTracks() {
        withActivePlaybackBackend { it.removePreviousTracks() }
    }

    @MainThread
    suspend fun skip(index: Int, playWhenReady: Boolean? = null) {
        withActivePlaybackBackend { backend ->
            backend.skip(index, playWhenReady)
            if (backend.type == PlaybackBackendType.PING_PONG) {
                refreshOrchestratedMediaSurface(reason = "skip")
            }
        }
    }

    @MainThread
    suspend fun skipToNext() {
        withActivePlaybackBackend { backend ->
            backend.skipToNext()
            if (backend.type == PlaybackBackendType.PING_PONG) {
                refreshOrchestratedMediaSurface(reason = "skip-next")
            }
        }
    }

    @MainThread
    suspend fun skipToPrevious() {
        withActivePlaybackBackend { backend ->
            backend.skipToPrevious()
            if (backend.type == PlaybackBackendType.PING_PONG) {
                refreshOrchestratedMediaSurface(reason = "skip-previous")
            }
        }
    }

    @MainThread
    suspend fun seekTo(seconds: Float) {
        withActivePlaybackBackend { backend ->
            backend.seekTo((seconds * 1000).toLong())
            if (backend.type == PlaybackBackendType.PING_PONG) {
                refreshOrchestratedMediaSurface(reason = "seek-to")
            }
        }
    }

    @MainThread
    suspend fun seekBy(offset: Float) {
        withActivePlaybackBackend { backend ->
            backend.seekBy((offset * 1000).toLong())
            if (backend.type == PlaybackBackendType.PING_PONG) {
                refreshOrchestratedMediaSurface(reason = "seek-by")
            }
        }
    }

    @MainThread
    suspend fun retry() {
        withActivePlaybackBackend { backend ->
            backend.retry()
            if (backend.type == PlaybackBackendType.PING_PONG) {
                refreshOrchestratedMediaSurface(reason = "retry")
            }
        }
    }

    @MainThread
    private fun getCurrentTrackIndex(): Int = activePlaybackBackend().currentIndex

    @MainThread
    suspend fun setRate(value: Float) {
        withActivePlaybackBackend { it.setRate(value) }
    }

    @MainThread
    suspend fun setRepeatMode(value: RepeatMode) {
        configuredRepeatMode = value
        withActivePlaybackBackend { it.setRepeatMode(value) }
    }

    @MainThread
    suspend fun setVolume(value: Float) {
        withActivePlaybackBackend { it.setVolume(value) }
    }

    @MainThread
    suspend fun crossFadePrepare(previous: Boolean = false, seekTo: Double = 0.0) {
        withActivePlaybackBackend {
            if (it.type == PlaybackBackendType.PING_PONG) {
                it.prepareCrossfade(previous, seekTo)
            }
        }
    }

    /** Cancels the scheduled crossfade that has not started (see the orchestrator). */
    @MainThread
    suspend fun crossFadeCancelScheduled(): Boolean =
        withActivePlaybackBackend {
            it.type == PlaybackBackendType.PING_PONG && it.cancelScheduledCrossfade()
        }

    @MainThread
    suspend fun crossFade(
        fadeDuration: Double = 5000.0,
        fadeInterval: Double = 20.0,
        fadeToVolume: Double = 1.0,
        waitUntil: Double = 0.0
    ) {
        withActivePlaybackBackend {
            if (it.type == PlaybackBackendType.PING_PONG) {
                it.startTransition(PlaybackTransitionRequest(
                    durationMs = fadeDuration.toLong(),
                    intervalMs = fadeInterval.toLong(),
                    targetVolume = fadeToVolume.toFloat(),
                    waitUntilMs = waitUntil.toLong()
                ))
            }
        }
    }

    private fun emitCrossfadeState(
        state: String,
        fromIndex: Int,
        toIndex: Int,
        elapsedMs: Int? = null,
        fromVolume: Float? = null,
        toVolume: Float? = null,
        errorCode: String? = null
    ) {
        val bundle = Bundle().apply {
            putString("state", state)
            putInt("fromIndex", fromIndex)
            putInt("toIndex", toIndex)
            elapsedMs?.let { putInt("elapsedMs", it) }
            fromVolume?.let { putDouble("fromVolume", it.toDouble()) }
            toVolume?.let { putDouble("toVolume", it.toDouble()) }
            errorCode?.let { putString("errorCode", it) }
        }
        Timber.tag("RNTP-Crossfade").d(
            "state=%s fromIndex=%s toIndex=%s elapsedMs=%s fromVolume=%s toVolume=%s error=%s",
            state,
            fromIndex,
            toIndex,
            elapsedMs,
            fromVolume,
            toVolume,
            errorCode ?: "none"
        )
        emit(MusicEvents.PLAYBACK_CROSSFADE_STATE, bundle)
    }

    @MainThread
    private fun getDurationInSeconds(): Double = activePlaybackBackend().durationMs.toSeconds()

    @MainThread
    private fun getPositionInSeconds(): Double = activePlaybackBackend().positionMs.toSeconds()

    @MainThread
    private fun getBufferedPositionInSeconds(): Double = activePlaybackBackend().bufferedMs.toSeconds()

    @MainThread
    fun getPlayerStateBundle(state: AudioPlayerState): Bundle {
        val bundle = Bundle()
        bundle.putString(STATE_KEY, state.asLibState.state)
        if (state == AudioPlayerState.ERROR) {
            bundle.putBundle(ERROR_KEY, getPlaybackErrorBundle())
        }
        return bundle
    }

    @MainThread
    suspend fun setPlaybackBackend(type: PlaybackBackendType) {
        playbackBackendFacade?.setPlaybackBackend(type)
            ?: throw IllegalStateException("Playback backend is not initialized.")
        crossfadeEnabled = type == PlaybackBackendType.PING_PONG
    }

    @MainThread
    suspend fun getPlayerLifecycleBundle(
        serviceBound: Boolean,
        playerInitialized: Boolean,
        setupInProgress: Boolean
    ): Bundle {
        val snapshot = getPlaybackBackendReadSnapshot()
        val items = snapshot.queueItems
        val activeIndex = snapshot.currentIndex
        return Bundle().apply {
            putString("phase", if (setupInProgress) "settingUp" else "ready")
            putBoolean("serviceBound", serviceBound)
            putBoolean("playerInitialized", playerInitialized)
            putBoolean("setupInProgress", setupInProgress)
            putBoolean("canAcceptCommands", serviceBound && playerInitialized && !setupInProgress)
            putString("playbackState", snapshot.playbackState.asLibState.state)
            putBoolean("playWhenReady", snapshot.playWhenReady)
            putString("backend", if (snapshot.backendType == PlaybackBackendType.PING_PONG) "crossfade" else "standard")
            putInt("queueSize", items.size)
            if (activeIndex in items.indices) {
                putInt("activeTrackIndex", activeIndex)
            } else {
                putString("activeTrackIndex", null)
            }
        }
    }

    @MainThread
    suspend fun updateMetadataForTrack(index: Int, track: Track) {
        withActivePlaybackBackend { it.replace(index, track.toAudioItem()) }
        if (playbackOrchestrator?.currentIndex == index) {
            updateNotificationMetadataForIndex(index)
        }
    }

    @MainThread
    fun updateNowPlayingMetadata(track: Track) {
        val item = track.toAudioItem()
        if (useOrchestratedCrossfade()) {
            playbackOrchestrator?.setNowPlayingOverride(item)
        } else {
            requireKotlinAudioPlayer().notificationManager.overrideMetadata(item)
        }
    }

    @MainThread
    fun clearNotificationMetadata() {
        if (useOrchestratedCrossfade()) {
            playbackOrchestrator?.setNowPlayingOverride(null)
            refreshOrchestratedMediaSurface(reason = "clear-metadata")
        } else {
            requireKotlinAudioPlayer().notificationManager.hideNotification()
        }
    }

    private fun emitPlaybackTrackChangedEvents(
        index: Int?,
        previousIndex: Int?,
        oldPosition: Double,
        previousTrack: Track? = null
    ) {
        val a = Bundle()
        a.putDouble(POSITION_KEY, oldPosition)
        if (index != null) {
            a.putInt(NEXT_TRACK_KEY, index)
        }

        if (previousIndex != null) {
            a.putInt(TRACK_KEY, previousIndex)
        }

        emit(MusicEvents.PLAYBACK_TRACK_CHANGED, a)

        val b = Bundle()
        b.putDouble("lastPosition", oldPosition)
        val activeIndex = index ?: getCurrentTrackIndex()
        if (tracks.isNotEmpty() && activeIndex in tracks.indices) {
            b.putInt("index", activeIndex)
            b.putBundle("track", tracks[activeIndex].originalItem)
        }
        val resolvedPreviousTrack = resolvePreviousTrackForPlaybackEvent(
            tracks,
            previousIndex,
            previousTrack
        )
        if (previousIndex != null && resolvedPreviousTrack != null) {
            b.putInt("lastIndex", previousIndex)
            b.putBundle("lastTrack", resolvedPreviousTrack.originalItem)
        }
        emit(MusicEvents.PLAYBACK_ACTIVE_TRACK_CHANGED, b)
    }

    private fun emitQueueEndedEvent() {
        emitQueueEndedEvent(getCurrentTrackIndex(), getPositionInSeconds().toMilliseconds())
    }

    private fun emitQueueEndedEvent(index: Int, positionMs: Long) {
        val bundle = Bundle()
        bundle.putInt(TRACK_KEY, index)
        bundle.putDouble(POSITION_KEY, positionMs.toSeconds())
        emit(MusicEvents.PLAYBACK_QUEUE_ENDED, bundle)
    }

    @Suppress("DEPRECATION")
    fun isForegroundService(): Boolean {
        val manager = baseContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        for (service in manager.getRunningServices(Int.MAX_VALUE)) {
            if (MusicService::class.java.name == service.service.className) {
                return service.foreground
            }
        }
        Timber.e("isForegroundService found no matching service")
        return false
    }

    @MainThread
    private fun setupForegrounding(
        source: QueuedAudioPlayer,
        identity: Any,
        ownerScope: CoroutineScope,
        admission: SharedFlowAdmissionGate
    ) {
        // Implementation based on https://github.com/Automattic/pocket-casts-android/blob/ee8da0c095560ef64a82d3a31464491b8d713104/modules/services/repositories/src/main/java/au/com/shiftyjelly/pocketcasts/repositories/playback/PlaybackService.kt#L218
        var notificationId: Int? = null
        var notification: Notification? = null
        var stopForegroundWhenNotOngoing = false
        var removeNotificationWhenNotOngoing = false
        /** The latest state, for the interruption hold (interruptionKeepsForeground). */
        var lastState: AudioPlayerState? = null

        fun startForegroundIfNecessary() {
            if (isForegroundService()) {
                Timber.d("skipping foregrounding as the service is already foregrounded")
                return
            }
            if (notification == null) {
                Timber.d("can't startForeground as the notification is null")
                return
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        notificationId!!,
                        notification!!,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )
                } else {
                    startForeground(notificationId!!, notification)
                }
                Timber.d("notification has been foregrounded")
            } catch (error: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    error is ForegroundServiceStartNotAllowedException
                ) {
                    Timber.e(
                        "ForegroundServiceStartNotAllowedException: App tried to start a foreground Service when it was not allowed to do so.",
                        error
                    )
                    emit(MusicEvents.PLAYER_ERROR, Bundle().apply {
                        putString("message", error.message)
                        putString("code", "android-foreground-service-start-not-allowed")
                    });
                }
            }
        }

        val backgroundableStates = listOf(
            AudioPlayerState.IDLE,
            AudioPlayerState.ENDED,
            AudioPlayerState.STOPPED,
            AudioPlayerState.ERROR,
            AudioPlayerState.PAUSED
        )
        val removableStates = listOf(
            AudioPlayerState.IDLE,
            AudioPlayerState.STOPPED,
            AudioPlayerState.ERROR
        )
        val loadingStates = listOf(
            AudioPlayerState.LOADING,
            AudioPlayerState.READY,
            AudioPlayerState.BUFFERING
        )
        var stateCount = 0

        fun observeForegrounding() = ownerScope.collectWithAdmission(source.event.stateChange, admission) {
            if (!isActivePlayer(source, identity)) return@collectWithAdmission
            stateCount++
            lastState = it
            if (it !in loadingStates) {
                // Skip initial idle state, since we are only interested when
                // state becomes idle after not being idle
                stopForegroundWhenNotOngoing = stateCount > 1 && it in backgroundableStates
                removeNotificationWhenNotOngoing = stopForegroundWhenNotOngoing && it in removableStates
            }
            // After the flags: a real play (the resume, or the fan) or a stop ends the hold, and
            // its re-check then reads this state, not the paused one.
            if (interruptionForegroundHoldLazy.isInitialized()) {
                interruptionForegroundHold.onPlayback(
                    source.playWhenReady,
                    InterruptionForegroundHold.releases(it)
                )
            }
        }

        fun shouldStopForeground(): Boolean {
            // Paused by a call that may still give the music back: stay in the foreground, so the
            // resume may play from the background (InterruptionForegroundHold).
            if (interruptionForegroundHoldLazy.isInitialized() &&
                interruptionKeepsForeground(interruptionForegroundHold.active, source.playWhenReady, lastState)
            ) return false
            return stopForegroundWhenNotOngoing && (removeNotificationWhenNotOngoing || isForegroundService())
        }
        // The hold ended with the player still paused: leave the foreground now, as a pause
        // would have (its grace period has gone by during the hold).
        standardForegroundRechecks[identity] = {
            if (isActivePlayer(source, identity) && !source.playWhenReady && shouldStopForeground()) {
                @Suppress("DEPRECATION")
                stopForeground(removeNotificationWhenNotOngoing)
            }
        }
        ownerScope.coroutineContext[Job]?.invokeOnCompletion {
            interruptionHoldHandler.post { standardForegroundRechecks.remove(identity) }
        }

        fun observeNotification() = ownerScope.collectWithAdmission(source.event.notificationStateChange, admission) {
            if (!isActivePlayer(source, identity)) return@collectWithAdmission
            when (it) {
                is NotificationState.POSTED -> {
                    Timber.d("notification posted with id=%s, ongoing=%s", it.notificationId, it.ongoing)
                    notificationId = it.notificationId;
                    notification = it.notification;
                    if (it.ongoing) {
                        if (source.playWhenReady) {
                            startForegroundIfNecessary()
                        }
                    } else if (shouldStopForeground()) {
                            // Allow the application a grace period to complete any actions
                            // that may necessitate keeping the service in a foreground state.
                            // For instance, queuing new media (e.g., related music) after the
                            // user's queue is complete. This prevents the service from potentially
                            // being immediately destroyed once the player finishes playing media.
                        ownerScope.launch {
                            delay(stopForegroundGracePeriod.toLong() * 1000)
                            if (isActivePlayer(source, identity) && shouldStopForeground()) {
                                @Suppress("DEPRECATION")
                                stopForeground(removeNotificationWhenNotOngoing)
                                Timber.d("Notification has been stopped")
                            }
                        }
                    }
                }
                else -> {}
            }
        }

        observeForegrounding()
        observeNotification()
    }

    @MainThread
    private fun observeEvents(
        source: QueuedAudioPlayer,
        identity: Any,
        ownerScope: CoroutineScope,
        admission: SharedFlowAdmissionGate
    ) {
        ownerScope.collectWithAdmission(source.event.stateChange, admission) {
            if (!isActivePlayer(source, identity)) return@collectWithAdmission
            if (useOrchestratedCrossfade()) return@collectWithAdmission
            emit(MusicEvents.PLAYBACK_STATE, getPlayerStateBundle(it))

            if (it == AudioPlayerState.ENDED && source.nextItem == null) {
                emitQueueEndedEvent()
            }
        }

        ownerScope.collectWithAdmission(source.event.audioItemTransition, admission) {
            if (!isActivePlayer(source, identity)) return@collectWithAdmission
            if (useOrchestratedCrossfade()) return@collectWithAdmission
            if (it !is AudioItemTransitionReason.REPEAT) {
                emitPlaybackTrackChangedEvents(
                    source.currentIndex,
                    source.previousIndex,
                    (it?.oldPosition ?: 0).toSeconds()
                )
            }
        }

        ownerScope.collectWithAdmission(source.event.onAudioFocusChanged, admission) {
            if (!isActivePlayer(source, identity)) return@collectWithAdmission
            // Before the event, as in crossfade mode (InterruptionForegroundHold).
            interruptionForegroundHold.onRemoteDuck(
                it.isPaused,
                it.isFocusLostPermanently,
                playing = source.playWhenReady
            )
            Bundle().apply {
                putBoolean(IS_FOCUS_LOSS_PERMANENT_KEY, it.isFocusLostPermanently)
                putBoolean(IS_PAUSED_KEY, it.isPaused)
                emit(MusicEvents.BUTTON_DUCK, this)
            }
        }

        ownerScope.collectWithAdmission(source.event.onTimedMetadata, admission) {
            if (!isActivePlayer(source, identity)) return@collectWithAdmission
            if (useOrchestratedCrossfade()) return@collectWithAdmission
            val data = MetadataAdapter.fromMetadata(it)
            val bundle = Bundle().apply {
                putParcelableArrayList(METADATA_PAYLOAD_KEY, ArrayList(data))
            }
            emit(MusicEvents.METADATA_TIMED_RECEIVED, bundle)

            // TODO: Handle the different types of metadata and publish to new events
            val metadata = PlaybackMetadata.fromId3Metadata(it)
                ?: PlaybackMetadata.fromIcy(it)
                ?: PlaybackMetadata.fromVorbisComment(it)
                ?: PlaybackMetadata.fromQuickTime(it)

            if (metadata != null) {
                Bundle().apply {
                    putString("source", metadata.source)
                    putString("title", metadata.title)
                    putString("url", metadata.url)
                    putString("artist", metadata.artist)
                    putString("album", metadata.album)
                    putString("date", metadata.date)
                    putString("genre", metadata.genre)
                    emit(MusicEvents.PLAYBACK_METADATA, this)
                }
            }
        }

        ownerScope.collectWithAdmission(source.event.onCommonMetadata, admission) {
            if (!isActivePlayer(source, identity)) return@collectWithAdmission
            if (useOrchestratedCrossfade()) return@collectWithAdmission
            val data = MetadataAdapter.fromMediaMetadata(it)
            val bundle = Bundle().apply {
                putBundle(METADATA_PAYLOAD_KEY, data)
            }
            emit(MusicEvents.METADATA_COMMON_RECEIVED, bundle)
        }

        ownerScope.collectWithAdmission(source.event.playWhenReadyChange, admission) {
            if (!isActivePlayer(source, identity)) return@collectWithAdmission
            if (useOrchestratedCrossfade()) return@collectWithAdmission
            Bundle().apply {
                putBoolean("playWhenReady", it.playWhenReady)
                emit(MusicEvents.PLAYBACK_PLAY_WHEN_READY_CHANGED, this)
            }
        }

        ownerScope.collectWithAdmission(source.event.playbackError, admission) {
            if (!isActivePlayer(source, identity)) return@collectWithAdmission
            if (useOrchestratedCrossfade()) return@collectWithAdmission
            emit(MusicEvents.PLAYBACK_ERROR, getPlaybackErrorBundle())
        }
    }

    @MainThread
    private fun observeRemoteActions(
        source: QueuedAudioPlayer,
        identity: Any,
        ownerScope: CoroutineScope
    ) {
        val remoteAdmission = SharedFlowAdmissionGate()
        ownerScope.collectWithAdmission(source.event.onPlayerActionTriggeredExternally, remoteAdmission) { action ->
            // This command is deliberately launched in the service scope. If
            // the source player is disposed during a physical handoff, an
            // already-received remote action survives ownerJob cancellation,
            // waits for admission to reopen, and is emitted exactly once for
            // the new logical backend.
            val facade = playbackBackendFacade ?: return@collectWithAdmission
            val ticket = facade.capturePhysicalRemoteTicket(identity)
                ?: return@collectWithAdmission
            scope.launch {
                facade.routePhysicalRemote(ticket) {
                    when (action) {
                        is MediaSessionCallback.RATING -> Bundle().apply {
                            setRating(this, "rating", action.rating)
                            emit(MusicEvents.BUTTON_SET_RATING, this)
                        }
                        is MediaSessionCallback.SEEK -> Bundle().apply {
                            putDouble("position", action.positionMs.toSeconds())
                            emit(MusicEvents.BUTTON_SEEK_TO, this)
                        }
                        MediaSessionCallback.PLAY -> emit(MusicEvents.BUTTON_PLAY)
                        MediaSessionCallback.PAUSE -> emit(MusicEvents.BUTTON_PAUSE)
                        MediaSessionCallback.NEXT -> emit(MusicEvents.BUTTON_SKIP_NEXT)
                        MediaSessionCallback.PREVIOUS -> emit(MusicEvents.BUTTON_SKIP_PREVIOUS)
                        MediaSessionCallback.STOP -> emit(MusicEvents.BUTTON_STOP)
                        MediaSessionCallback.FORWARD -> Bundle().apply {
                            val interval = latestOptions?.getDouble(
                                FORWARD_JUMP_INTERVAL_KEY,
                                DEFAULT_JUMP_INTERVAL
                            ) ?: DEFAULT_JUMP_INTERVAL
                            putInt("interval", interval.toInt())
                            emit(MusicEvents.BUTTON_JUMP_FORWARD, this)
                        }
                        MediaSessionCallback.REWIND -> Bundle().apply {
                            val interval = latestOptions?.getDouble(
                                BACKWARD_JUMP_INTERVAL_KEY,
                                DEFAULT_JUMP_INTERVAL
                            ) ?: DEFAULT_JUMP_INTERVAL
                            putInt("interval", interval.toInt())
                            emit(MusicEvents.BUTTON_JUMP_BACKWARD, this)
                        }
                    }
                }
            }
        }
        remoteAdmission.admit()
    }

    private fun getPlaybackErrorBundle(): Bundle {
        val bundle = Bundle()
        val error = playbackError
        if (error?.message != null) {
            bundle.putString("message", error.message)
        }
        if (error?.code != null) {
            bundle.putString("code", "android-" + error.code)
        }
        return bundle
    }

    @MainThread
    private fun emit(event: String, data: Bundle? = null) {
        // Output warm-up (step 5b): it ends once the player itself plays, whose output now runs.
        // Every state publication passes here.
        if (event == MusicEvents.BUTTON_DUCK) {
            audioInterrupted = data?.getBoolean(IS_PAUSED_KEY) ?: false
        }
        if (event == MusicEvents.PLAYBACK_STATE && data?.getString(STATE_KEY) == com.doublesymmetry.trackplayer.model.State.Playing.state &&
            outputWarmUpLazy.isInitialized() && !outputWarmUpClosed
        ) {
            outputWarmUp.release("player_playing")
        }
        val intent = Intent(MusicEvents.EVENT_INTENT).apply {
            putExtra("event", event)
            data?.let { putExtra("data", it) }
        }
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
    }

    override fun getTaskConfig(intent: Intent?): HeadlessJsTaskConfig {
        return HeadlessJsTaskConfig(TASK_KEY, Arguments.createMap(), 0, true)
    }

    @MainThread
    override fun onBind(intent: Intent): IBinder {
        return binder
    }

    @MainThread
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)

        if (!isPrimaryPlayerInitialized()) return

        when (appKilledPlaybackBehavior) {
            AppKilledPlaybackBehavior.PAUSE_PLAYBACK -> scope.launch { pause() }
            AppKilledPlaybackBehavior.STOP_PLAYBACK_AND_REMOVE_NOTIFICATION -> {
                playbackOrchestrator?.stop()
                orchestratedMediaSurface?.hide()
                crossfadeQueue.clear()
                player?.clear()
                player?.stop()

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }

                stopSelf()
                exitProcess(0)
            }
            else -> {}
        }
    }

    @MainThread
    override fun onHeadlessJsTaskFinish(taskId: Int) {
        // This is empty so ReactNative doesn't kill this service
    }

    @MainThread
    override fun onDestroy() {
        super.onDestroy()
        if (outputWarmUpLazy.isInitialized() && !outputWarmUpClosed) {
            outputWarmUpClosed = true
            outputWarmUp.release("service_destroyed")
            // Its last work (the release above) runs, then the thread ends.
            outputWarmUpThread.quitSafely()
        }
        allPlayers().forEach { it.destroy() }
        playbackOrchestrator?.release()
        playbackOrchestrator = null
        focusSyncClosed = true
        stopCrossfadeAudioFocus()
        endInterruptionForegroundHold()

        progressUpdateJob?.cancel()
        stallSampling?.cancel()
        orchestratedMediaSurface?.release()
        orchestratedMediaSurface = null
    }

    @MainThread
    inner class MusicBinder : Binder() {
        val service = this@MusicService
    }

    companion object {
        const val EMPTY_NOTIFICATION_ID = 1
        const val STATE_KEY = "state"
        const val ERROR_KEY  = "error"
        const val EVENT_KEY = "event"
        const val DATA_KEY = "data"
        const val TRACK_KEY = "track"
        const val NEXT_TRACK_KEY = "nextTrack"
        const val POSITION_KEY = "position"
        const val DURATION_KEY = "duration"
        const val BUFFERED_POSITION_KEY = "buffered"

        const val TASK_KEY = "TrackPlayer"

        const val MIN_BUFFER_KEY = "minBuffer"
        const val MAX_BUFFER_KEY = "maxBuffer"
        const val PLAY_BUFFER_KEY = "playBuffer"
        const val LIGHT_START_SEGMENTS_KEY = "lightStartSegments"
        const val BACK_BUFFER_KEY = "backBuffer"

        const val FORWARD_JUMP_INTERVAL_KEY = "forwardJumpInterval"
        const val BACKWARD_JUMP_INTERVAL_KEY = "backwardJumpInterval"
        const val PROGRESS_UPDATE_EVENT_INTERVAL_KEY = "progressUpdateEventInterval"

        const val MAX_CACHE_SIZE_KEY = "maxCacheSize"

        const val ANDROID_OPTIONS_KEY = "android"

        const val STOPPING_APP_PAUSES_PLAYBACK_KEY = "stoppingAppPausesPlayback"
        const val APP_KILLED_PLAYBACK_BEHAVIOR_KEY = "appKilledPlaybackBehavior"
        const val STOP_FOREGROUND_GRACE_PERIOD_KEY = "stopForegroundGracePeriod"
        const val PAUSE_ON_INTERRUPTION_KEY = "alwaysPauseOnInterruption"
        const val AUTO_UPDATE_METADATA = "autoUpdateMetadata"
        const val AUTO_HANDLE_INTERRUPTIONS = "autoHandleInterruptions"
        const val ANDROID_AUDIO_CONTENT_TYPE = "androidAudioContentType"
        const val CROSSFADE_KEY = "crossfade"
        const val IS_FOCUS_LOSS_PERMANENT_KEY = "permanent"
        const val IS_PAUSED_KEY = "paused"
        /**
         * States after which the crossfade backend gives its audio focus back (a pause keeps it).
         * Not ERROR: a fade whose incoming song fails sets it while the outgoing song still plays,
         * so the focus is kept, as across a pause, until playback stops (Codex review, PR 31).
         */
        private val FOCUS_RELEASING_STATES = setOf(
            AudioPlayerState.STOPPED, AudioPlayerState.ENDED, AudioPlayerState.IDLE
        )

        const val DEFAULT_JUMP_INTERVAL = 15.0
        const val DEFAULT_STOP_FOREGROUND_GRACE_PERIOD = 5
        const val CROSSFADE_PREPARE_TIMEOUT_MS = 2500L
        const val CROSSFADE_RUNNING_EVENT_INTERVAL_MS = 250L
    }
}
