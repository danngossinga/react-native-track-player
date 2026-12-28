package com.doublesymmetry.trackplayer.module

import android.content.*
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.support.v4.media.RatingCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.doublesymmetry.kotlinaudio.models.Capability
import com.doublesymmetry.kotlinaudio.models.AudioPlayerState
import com.doublesymmetry.kotlinaudio.models.RepeatMode
import com.doublesymmetry.trackplayer.extensions.NumberExt.Companion.toMilliseconds
import com.doublesymmetry.trackplayer.extensions.NumberExt.Companion.toSeconds
import com.doublesymmetry.trackplayer.extensions.asLibState
import com.doublesymmetry.trackplayer.model.State
import com.doublesymmetry.trackplayer.model.Track
import com.doublesymmetry.trackplayer.module.MusicEvents.Companion.EVENT_INTENT
import com.doublesymmetry.trackplayer.service.MusicService
import com.doublesymmetry.trackplayer.service.PlaybackBackendType
import com.doublesymmetry.trackplayer.utils.AppForegroundTracker
import com.doublesymmetry.trackplayer.utils.RejectionException
import com.facebook.react.bridge.*
import com.facebook.react.turbomodule.core.interfaces.TurboModule
import com.google.android.exoplayer2.DefaultLoadControl.*
import com.google.android.exoplayer2.Player
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.*
import javax.annotation.Nonnull


/**
 * @author Milen Pivchev @mpivchev
 */
class MusicModule(reactContext: ReactApplicationContext) : ReactContextBaseJavaModule(reactContext),
    ServiceConnection, TurboModule {
    private var playerOptions: Bundle? = null
    private var isServiceBound = false
    private var playerSetUpPromise: Promise? = null
    private val scope = MainScope()
    private lateinit var musicService: MusicService
    private val context = reactContext

    @Nonnull
    override fun getName(): String {
        return "TrackPlayerModule"
    }

    override fun initialize() {
        Timber.plant(Timber.DebugTree())
        AppForegroundTracker.start()
    }

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        scope.launch {
            // If a binder already exists, don't get a new one
            if (!::musicService.isInitialized) {
                val binder: MusicService.MusicBinder = service as MusicService.MusicBinder
                musicService = binder.service
                musicService.setupPlayer(playerOptions)
                playerSetUpPromise?.resolve(null)
                playerSetUpPromise = null
            }

            isServiceBound = true
        }
    }

    /**
     * Called when a connection to the Service has been lost.
     */
    override fun onServiceDisconnected(name: ComponentName) {
        scope.launch {
            isServiceBound = false
        }
    }

    /**
     * Checks wither service is bound, or rejects. Returns whether promise was rejected.
     */
    private fun verifyServiceBoundOrReject(promise: Promise): Boolean {
        if (!isServiceBound) {
            promise.reject(
                "player_not_initialized",
                "The player is not initialized. Call setupPlayer first."
            )
            return true
        }

        return false
    }

    private fun bundleToTrack(bundle: Bundle): Track {
        return Track(context, bundle, musicService.ratingType)
    }

    private fun rejectWithException(callback: Promise, exception: Exception) {
        when (exception) {
            is RejectionException -> {
                callback.reject(exception.code, exception)
            }
            else -> {
                callback.reject("runtime_exception", exception)
            }
        }
    }

    private suspend fun completeCommand(
        callback: Promise,
        operation: suspend () -> Unit
    ) {
        completePlaybackCommand(
            operation = operation,
            resolve = { callback.resolve(null) },
            reject = { rejectWithException(callback, it) }
        )
    }

    private fun readableArrayToTrackList(data: ReadableArray?): MutableList<Track> {
        val bundleList = Arguments.toList(data)
        if (bundleList !is ArrayList) {
            throw RejectionException("invalid_parameter", "Was not given an array of tracks")
        }
        return bundleList.map {
            if (it is Bundle) {
                bundleToTrack(it)
            } else {
                throw RejectionException(
                    "invalid_track_object",
                    "Track was not a dictionary type"
                )
            }
        }.toMutableList()
    }

    /* ****************************** API ****************************** */
    override fun getConstants(): Map<String, Any> {
        return HashMap<String, Any>().apply {
            // Capabilities
            this["CAPABILITY_PLAY"] = Capability.PLAY.ordinal
            this["CAPABILITY_PLAY_FROM_ID"] = Capability.PLAY_FROM_ID.ordinal
            this["CAPABILITY_PLAY_FROM_SEARCH"] = Capability.PLAY_FROM_SEARCH.ordinal
            this["CAPABILITY_PAUSE"] = Capability.PAUSE.ordinal
            this["CAPABILITY_STOP"] = Capability.STOP.ordinal
            this["CAPABILITY_SEEK_TO"] = Capability.SEEK_TO.ordinal
            this["CAPABILITY_SKIP"] = OnErrorAction.SKIP.ordinal
            this["CAPABILITY_SKIP_TO_NEXT"] = Capability.SKIP_TO_NEXT.ordinal
            this["CAPABILITY_SKIP_TO_PREVIOUS"] = Capability.SKIP_TO_PREVIOUS.ordinal
            this["CAPABILITY_SET_RATING"] = Capability.SET_RATING.ordinal
            this["CAPABILITY_JUMP_FORWARD"] = Capability.JUMP_FORWARD.ordinal
            this["CAPABILITY_JUMP_BACKWARD"] = Capability.JUMP_BACKWARD.ordinal

            // States
            this["STATE_NONE"] = State.None.state
            this["STATE_READY"] = State.Ready.state
            this["STATE_PLAYING"] = State.Playing.state
            this["STATE_PAUSED"] = State.Paused.state
            this["STATE_STOPPED"] = State.Stopped.state
            this["STATE_BUFFERING"] = State.Buffering.state
            this["STATE_LOADING"] = State.Loading.state

            // Rating Types
            this["RATING_HEART"] = RatingCompat.RATING_HEART
            this["RATING_THUMBS_UP_DOWN"] = RatingCompat.RATING_THUMB_UP_DOWN
            this["RATING_3_STARS"] = RatingCompat.RATING_3_STARS
            this["RATING_4_STARS"] = RatingCompat.RATING_4_STARS
            this["RATING_5_STARS"] = RatingCompat.RATING_5_STARS
            this["RATING_PERCENTAGE"] = RatingCompat.RATING_PERCENTAGE

            // Repeat Modes
            this["REPEAT_OFF"] = Player.REPEAT_MODE_OFF
            this["REPEAT_TRACK"] = Player.REPEAT_MODE_ONE
            this["REPEAT_QUEUE"] = Player.REPEAT_MODE_ALL
        }
    }

    @ReactMethod
    fun addListener(eventName: String) {
        // Required by NativeEventEmitter/TurboModule specs; events are sent by MusicEvents.
    }

    @ReactMethod
    fun removeListeners(count: Double) {
        // Required by NativeEventEmitter/TurboModule specs; events are sent by MusicEvents.
    }

    @ReactMethod
    fun setupPlayer(data: ReadableMap?, promise: Promise) {
        if (isServiceBound) {
            promise.reject(
                "player_already_initialized",
                "The player has already been initialized via setupPlayer."
            )
            return
        }

        // prevent crash Fatal Exception: android.app.RemoteServiceException$ForegroundServiceDidNotStartInTimeException
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && AppForegroundTracker.backgrounded) {
            promise.reject(
                "android_cannot_setup_player_in_background",
                "On Android the app must be in the foreground when setting up the player."
            )
            return
        }

        // Validate buffer keys.
        val bundledData = Arguments.toBundle(data)
        // A key the app left out takes its default (Bundle.getDouble would read it as 0, so
        // `playBuffer` alone was refused as larger than a missing minBuffer; iOS accepts it).
        fun bufferMs(key: String, defaultMs: Int): Int =
            bufferOptionMs(bundledData?.containsKey(key) == true, bundledData?.getDouble(key) ?: 0.0, defaultMs)
        val minBuffer = bufferMs(MusicService.MIN_BUFFER_KEY, DEFAULT_MIN_BUFFER_MS)
        val maxBuffer = bufferMs(MusicService.MAX_BUFFER_KEY, DEFAULT_MAX_BUFFER_MS)
        val playBuffer = bufferMs(MusicService.PLAY_BUFFER_KEY, DEFAULT_BUFFER_FOR_PLAYBACK_MS)
        val backBuffer = bufferMs(MusicService.BACK_BUFFER_KEY, DEFAULT_BACK_BUFFER_DURATION_MS)

        if (playBuffer < 0) {
            promise.reject(
                "play_buffer_error",
                "The value for playBuffer should be greater than or equal to zero."
            )
            return
        }

        if (backBuffer < 0) {
            promise.reject(
                "back_buffer_error",
                "The value for backBuffer should be greater than or equal to zero."
            )
            return
        }

        if (minBuffer < playBuffer) {
            promise.reject(
                "min_buffer_error",
                "The value for minBuffer should be greater than or equal to playBuffer."
            )
            return
        }

        if (maxBuffer < minBuffer) {
            promise.reject(
                "min_buffer_error",
                "The value for maxBuffer should be greater than or equal to minBuffer."
            )
            return
        }

        playerSetUpPromise = promise
        playerOptions = bundledData


        LocalBroadcastManager.getInstance(context).registerReceiver(
            MusicEvents(context),
            IntentFilter(EVENT_INTENT)
        )

        Intent(context, MusicService::class.java).also { intent ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            context.bindService(intent, this, Context.BIND_AUTO_CREATE)
        }
    }

    @ReactMethod
    @Deprecated("Backwards compatible function from the old android implementation. Should be removed in the next major release.")
    fun isServiceRunning(callback: Promise) {
        callback.resolve(isServiceBound)
    }

    @ReactMethod
    fun getPlayerLifecycle(callback: Promise) {
        scope.launch {
            val setupInProgress = playerSetUpPromise != null && !isServiceBound
            val bundle = if (isServiceBound && ::musicService.isInitialized) {
                musicService.getPlayerLifecycleBundle(
                    serviceBound = true,
                    playerInitialized = true,
                    setupInProgress = setupInProgress
                )
            } else {
                Bundle().apply {
                    putString("phase", if (setupInProgress) "settingUp" else "uninitialized")
                    putBoolean("serviceBound", false)
                    putBoolean("playerInitialized", false)
                    putBoolean("setupInProgress", setupInProgress)
                    putBoolean("canAcceptCommands", false)
                    putString("playbackState", State.None.state)
                    putBoolean("playWhenReady", false)
                    putString("backend", "none")
                    putInt("queueSize", 0)
                    putString("activeTrackIndex", null)
                }
            }
            callback.resolve(Arguments.fromBundle(bundle))
        }
    }

    @ReactMethod
    fun setPlaybackBackend(config: ReadableMap?, callback: Promise) {
        scope.launch {
            if (verifyServiceBoundOrReject(callback)) return@launch
            val backendType = try {
                if (config == null || !config.hasKey("type") ||
                    config.getType("type") != ReadableType.String
                ) {
                    null
                } else {
                    val keys = mutableSetOf<String>()
                    val iterator = config.keySetIterator()
                    while (iterator.hasNextKey()) keys += iterator.nextKey()
                    when (config.getString("type")) {
                        "standard" -> PlaybackBackendType.STANDARD.takeIf {
                            keys == setOf("type")
                        }
                        "pingPong" -> PlaybackBackendType.PING_PONG.takeIf {
                            keys.all { key -> key == "type" || key == "engineMode" } &&
                                (!config.hasKey("engineMode") ||
                                    (config.getType("engineMode") == ReadableType.String &&
                                        config.getString("engineMode") == "orchestratedDualEngine"))
                        }
                        else -> null
                    }
                }
            } catch (_: Exception) {
                null
            }
            if (backendType == null) {
                callback.reject(
                    "invalid_playback_backend_config",
                    "Invalid playback backend config."
                )
                return@launch
            }

            try {
                musicService.setPlaybackBackend(backendType)
                callback.resolve(Arguments.fromBundle(musicService.getPlayerLifecycleBundle(
                    serviceBound = true,
                    playerInitialized = true,
                    setupInProgress = false
                )))
            } catch (exception: Exception) {
                callback.reject(
                    "playback_backend_swap_failed",
                    "Unable to change playback backend.",
                    exception
                )
            }
        }
    }

    @ReactMethod
    fun updateOptions(data: ReadableMap?, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        val options = Arguments.toBundle(data)

        options?.let {
            musicService.updateOptions(it)
        }

        callback.resolve(null)
    }
    }

    @ReactMethod
    fun add(data: ReadableArray?, insertBeforeIndex: Double?, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        try {
            val tracks = readableArrayToTrackList(data);
            val requestedIndex = insertBeforeIndex?.toInt() ?: -1
            val queueSize = musicService.getPlaybackBackendReadSnapshot().queueItems.size
            if (requestedIndex < -1 || requestedIndex > queueSize) {
                callback.reject("index_out_of_bounds", "The track index is out of bounds")
                return@launch
            }
            val index = if (requestedIndex == -1) queueSize else requestedIndex
            musicService.add(
                tracks,
                index
            )
            callback.resolve(index)
        } catch (exception: Exception) {
            rejectWithException(callback, exception)
        }
    }
    }

    @ReactMethod
    fun load(data: ReadableMap?, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch
        if (data == null) {
            callback.resolve(null)
            return@launch
        }
        val bundle = Arguments.toBundle(data);
        if (bundle is Bundle) {
            completeCommand(callback) {
                musicService.load(bundleToTrack(bundle))
            }
        } else {
            callback.reject("invalid_track_object", "Track was not a dictionary type")
        }
    }
    }

    @ReactMethod
    fun move(fromIndex: Double, toIndex: Double, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch
        musicService.move(fromIndex.toInt(), toIndex.toInt())
        callback.resolve(null)
    }
    }

    @ReactMethod
    fun remove(data: ReadableArray?, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch
        val inputIndexes = Arguments.toList(data)
        if (inputIndexes != null) {
            val size = musicService.getPlaybackBackendReadSnapshot().queueItems.size
            val indexes: ArrayList<Int> = ArrayList();
            for (inputIndex in inputIndexes) {
                val index = if (inputIndex is Int) inputIndex else inputIndex.toString().toInt()
                if (index < 0 || index >= size) {
                    callback.reject(
                        "index_out_of_bounds",
                        "One or more indexes was out of bounds"
                    )
                    return@launch
                }
                indexes.add(index)
            }
            musicService.remove(indexes)
        }
        callback.resolve(null)
    }
    }

    // Returns Unit like every other promise method (9694e71b, "return unit from android turbo
    // promise methods"): this one was missed, and its `= scope.launch` returned a Job, which the
    // TurboModule bridge refuses, so every call failed in JS with no code (Djeeloo phone proof,
    // 2026-12-28: renaming a song failed on Android only). MusicModuleReactMethodsTest keeps it so.
    @ReactMethod
    fun updateMetadataForTrack(index: Double, map: ReadableMap?, callback: Promise) {
        scope.launch {
            if (verifyServiceBoundOrReject(callback)) return@launch

            val trackIndex = index.toInt()
            val queue = musicService.getPlaybackBackendReadSnapshot().queueItems
            if (trackIndex < 0 || trackIndex >= queue.size) {
                callback.reject("index_out_of_bounds", "The index is out of bounds")
            } else {
                val context: ReactContext = context
                val track = queue[trackIndex].track
                track.setMetadata(context, Arguments.toBundle(map), musicService.ratingType)
                musicService.updateMetadataForTrack(trackIndex, track)

                callback.resolve(null)
            }
        }
    }

    @ReactMethod
    fun updateNowPlayingMetadata(map: ReadableMap?, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        if (musicService.getPlaybackBackendReadSnapshot().queueItems.isEmpty())
            callback.reject("no_current_item", "There is no current item in the player")

        val context: ReactContext = context
        Arguments.toBundle(map)?.let {
            val track = bundleToTrack(it)
            musicService.updateNowPlayingMetadata(track)
        }

        callback.resolve(null)
    }
    }

    @ReactMethod
    fun clearNowPlayingMetadata(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        if (musicService.getPlaybackBackendReadSnapshot().queueItems.isEmpty())
            callback.reject("no_current_item", "There is no current item in the player")

        musicService.clearNotificationMetadata()
        callback.resolve(null)
    }
    }

    @ReactMethod
    fun removeUpcomingTracks(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        musicService.removeUpcomingTracks()
        callback.resolve(null)
    }
    }

    @ReactMethod
    fun skip(index: Double, initialTime: Double, playWhenReady: Double, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        completeCommand(callback) {
            // -1 keeps the play intent; 0 or 1 sets it before the track loads (no separate play()
            // round trip after the skip: time to first sound).
            musicService.skip(index.toInt(), if (playWhenReady < 0) null else playWhenReady > 0)
            if (initialTime >= 0) {
                musicService.seekTo(initialTime.toFloat())
            }
        }
    }
    }

    @ReactMethod
    fun skipToNext(initialTime: Double, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        completeCommand(callback) {
            musicService.skipToNext()
            if (initialTime >= 0) {
                musicService.seekTo(initialTime.toFloat())
            }
        }
    }
    }

    @ReactMethod
    fun skipToPrevious(initialTime: Double, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        completeCommand(callback) {
            musicService.skipToPrevious()
            if (initialTime >= 0) {
                musicService.seekTo(initialTime.toFloat())
            }
        }
    }
    }

    @ReactMethod
    fun reset(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        completeCommand(callback) { musicService.reset() }
    }
    }

    @ReactMethod
    fun play(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        completeCommand(callback) { musicService.play() }
    }
    }

    @ReactMethod
    fun pause(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        completeCommand(callback) { musicService.pause() }
    }
    }

    @ReactMethod
    fun stop(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        completeCommand(callback) { musicService.stop() }
    }
    }

    @ReactMethod
    fun seekTo(seconds: Double, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        completeCommand(callback) { musicService.seekTo(seconds.toFloat()) }
    }
    }

    @ReactMethod
    fun seekBy(offset: Double, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        completeCommand(callback) { musicService.seekBy(offset.toFloat()) }
    }
    }

    @ReactMethod
    fun retry(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        completeCommand(callback) { musicService.retry() }
    }
    }

    @ReactMethod
    fun setVolume(volume: Double, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        musicService.setVolume(volume.toFloat())
        callback.resolve(null)
    }
    }

    @ReactMethod
    fun crossFadePrepare(previous: Boolean, seekTo: Double, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        completeCommand(callback) {
            musicService.crossFadePrepare(previous, seekTo)
        }
    }
    }

    @ReactMethod
    fun crossFade(
        fadeDuration: Double,
        fadeInterval: Double,
        fadeToVolume: Double,
        waitUntil: Double,
        callback: Promise
    ) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        completeCommand(callback) {
            musicService.crossFade(fadeDuration, fadeInterval, fadeToVolume, waitUntil)
        }
    }
    }

    @ReactMethod
    fun crossFadeCancelScheduled(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        try {
            callback.resolve(musicService.crossFadeCancelScheduled())
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Exception) {
            rejectWithException(callback, error)
        }
    }
    }

    @ReactMethod
    fun getVolume(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        callback.resolve(musicService.getPlaybackBackendReadSnapshot().volume)
    }
    }

    @ReactMethod
    fun setRate(rate: Double, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        musicService.setRate(rate.toFloat())
        callback.resolve(null)
    }
    }

    @ReactMethod
    fun getRate(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        callback.resolve(musicService.getPlaybackBackendReadSnapshot().rate)
    }
    }

    @ReactMethod
    fun setRepeatMode(mode: Double, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        musicService.setRepeatMode(RepeatMode.fromOrdinal(mode.toInt()))
        callback.resolve(null)
    }
    }

    @ReactMethod
    fun getRepeatMode(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        callback.resolve(musicService.getPlaybackBackendReadSnapshot().repeatMode.ordinal)
    }
    }

    @ReactMethod
    fun setPlayWhenReady(playWhenReady: Boolean, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        // A play can fail or be cancelled: the promise rejects (uncaught here, it would end the app).
        completeCommand(callback) { musicService.setPlayWhenReady(playWhenReady) }
    }
    }

    /**
     * Time to first sound, step 5b: keeps the output warm while a finger is on a song
     * (MusicService.setOutputWarm). iOS: RNTrackPlayer.setOutputWarm.
     */
    @ReactMethod
    fun setOutputWarm(warm: Boolean, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        completeCommand(callback) { musicService.setOutputWarm(warm) }
    }
    }

    @ReactMethod
    fun getPlayWhenReady(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        callback.resolve(musicService.getPlaybackBackendReadSnapshot().playWhenReady)
    }
    }

    @ReactMethod
    fun getTrack(index: Double, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        val trackIndex = index.toInt()
        val queue = musicService.getPlaybackBackendReadSnapshot().queueItems
        if (trackIndex >= 0 && trackIndex < queue.size) {
            callback.resolve(queue[trackIndex].track.originalItem?.let { Arguments.fromBundle(it) })
        } else {
            callback.resolve(null)
        }
    }
    }

    @ReactMethod
    fun getQueue(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        try {
            val queue = musicService.getPlaybackBackendReadSnapshot().queueItems.map { it.track.originalItem }
            callback.resolve(Arguments.fromList(queue))
        } catch (exception: Exception) {
            rejectWithException(callback, exception)
        }
    }
    }

    @ReactMethod
    fun setQueue(data: ReadableArray?, callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        try {
            musicService.setQueue(readableArrayToTrackList(data))
            callback.resolve(null)
        } catch (exception: Exception) {
            rejectWithException(callback, exception)
        }
    }
    }

    @ReactMethod
    fun getActiveTrackIndex(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch
        val snapshot = musicService.getPlaybackBackendReadSnapshot()
        val index = snapshot.currentIndex
        callback.resolve(
            if (index in snapshot.queueItems.indices) index else null
        )
    }
    }

    @ReactMethod
    fun getActiveTrack(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch
        val snapshot = musicService.getPlaybackBackendReadSnapshot()
        val index = snapshot.currentIndex
        callback.resolve(
            if (index in snapshot.queueItems.indices) {
                snapshot.queueItems[index].track.originalItem?.let { Arguments.fromBundle(it) }
            } else {
                null
            }
        )
    }
    }

    @ReactMethod
    fun getDuration(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        callback.resolve(musicService.getPlaybackBackendReadSnapshot().durationMs.toSeconds())
    }
    }

    @ReactMethod
    fun getBufferedPosition(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        callback.resolve(musicService.getPlaybackBackendReadSnapshot().bufferedMs.toSeconds())
    }
    }

    @ReactMethod
    fun getPosition(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch

        callback.resolve(musicService.getPlaybackBackendReadSnapshot().positionMs.toSeconds())
    }
    }

    @ReactMethod
    fun getProgress(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch
        val snapshot = musicService.getPlaybackBackendReadSnapshot()
        var bundle = Bundle()
        bundle.putDouble("duration", snapshot.durationMs.toSeconds());
        bundle.putDouble("position", snapshot.positionMs.toSeconds());
        bundle.putDouble("buffered", snapshot.bufferedMs.toSeconds());
        callback.resolve(Arguments.fromBundle(bundle))
    }
    }

    @ReactMethod
    fun getPlaybackState(callback: Promise) {
        scope.launch {
        if (verifyServiceBoundOrReject(callback)) return@launch
        val snapshot = musicService.getPlaybackBackendReadSnapshot()
        val bundle = Bundle().apply {
            putString("state", snapshot.playbackState.asLibState.state)
            if (snapshot.playbackState == AudioPlayerState.ERROR) {
                putBundle("error", Bundle().apply {
                    snapshot.playbackError?.let { error ->
                        error.message?.let { putString("message", it) }
                        error.code?.let { putString("code", it) }
                    }
                })
            }
        }
        callback.resolve(Arguments.fromBundle(bundle))
    }
    }
}

/**
 * A buffer option of setupPlayer in milliseconds: its default when the app left the key out,
 * otherwise the seconds it gave. Used to validate the options as the players will read them.
 */
internal fun bufferOptionMs(present: Boolean, seconds: Double, defaultMs: Int): Int =
    if (present) (seconds * 1000).toLong().toInt() else defaultMs
