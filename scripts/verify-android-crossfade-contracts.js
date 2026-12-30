const fs = require('fs');
const path = require('path');

const root = path.resolve(__dirname, '..');

function read(relativePath) {
  return fs.readFileSync(path.join(root, relativePath), 'utf8');
}

function section(source, startToken, endToken) {
  const start = source.indexOf(startToken);
  const end = source.indexOf(endToken, start + startToken.length);
  if (start < 0 || end < 0) {
    throw new Error(`Unable to isolate section ${startToken}`);
  }
  return source.slice(start, end);
}

function assert(condition, message) {
  if (!condition) {
    throw new Error(message);
  }
}

const orchestrator = read('android/src/main/java/com/doublesymmetry/trackplayer/service/AndroidPlaybackOrchestrator.kt');
const musicService = read('android/src/main/java/com/doublesymmetry/trackplayer/service/MusicService.kt');
const facade = read('android/src/main/java/com/doublesymmetry/trackplayer/service/PlaybackBackend.kt');
const standardBackend = read('android/src/main/java/com/doublesymmetry/trackplayer/service/KotlinAudioPlaybackBackend.kt');
const pingPongBackend = read('android/src/main/java/com/doublesymmetry/trackplayer/service/PingPongPlaybackBackend.kt');
const mediaSurface = read('android/src/main/java/com/doublesymmetry/trackplayer/service/AndroidOrchestratedMediaSurface.kt');
const sharedFlowAdmission = read('android/src/main/java/com/doublesymmetry/trackplayer/service/SharedFlowAdmission.kt');
const mediaSessionInstrumentation = read('android/src/androidTest/java/com/doublesymmetry/trackplayer/service/KotlinAudioMediaSessionControlInstrumentationTest.kt');

const prepareCrossfade = section(
  orchestrator,
  'suspend fun crossFadePrepare(',
  'suspend fun crossFade('
);
const crossFade = section(
  orchestrator,
  'suspend fun crossFade(',
  'private suspend fun fallbackToTargetAfterStalledCrossfade('
);
const postCrossfadeMaintenance = section(
  orchestrator,
  'private fun schedulePostCrossfadeStandbyMaintenance(',
  'fun release()'
);
const refreshOrchestratedMediaSurface = section(
  musicService,
  'private fun refreshOrchestratedMediaSurface(',
  'private fun runOrchestratedRemoteCommand('
);
const startTrackAt = section(
  orchestrator,
  'private suspend fun startTrackAt(',
  'private suspend fun ensureActivePrepared('
);
const setupPlayer = section(
  musicService,
  'fun setupPlayer(playerOptions: Bundle?)',
  'override fun onBind('
);
const createPlaybackBackend = section(
  musicService,
  'private fun createPlaybackBackend(',
  '@MainThread\n    fun setupPlayer('
);
const progressUpdateEvent = section(
  musicService,
  'private suspend fun progressUpdateEvent()',
  'private fun getPendingIntentFlags()'
);
const standardRelinquish = section(
  standardBackend,
  'override fun relinquishExclusiveControlSurfaceBeforeCommit()',
  'override fun commitQueue('
);
const standardDispose = section(
  standardBackend,
  'override suspend fun dispose()',
  'private fun releasePlayer()'
);

assert(
  prepareCrossfade.includes('crossfade_not_playing'),
  'Android crossFadePrepare must reject when playback is not active.'
);
assert(
  setupPlayer.includes('standardPlayerFactory = {') &&
    !setupPlayer.includes('createStandardPlayerBinding()') &&
    setupPlayer.includes('createPlaybackBackend(initialType, initiallyAuthoritative = true)'),
  'Android initial PingPong setup must keep the standard player factory lazy.'
);
assert(
  mediaSurface.includes('isActive = false') &&
    facade.includes('initialBackend.activateInitialControlSurface()') &&
    pingPongBackend.includes('override fun activateInitialControlSurface()'),
  'Android PingPong media control surface must start inactive and be explicitly activated by the facade.'
);
assert(
  facade.indexOf('previous.relinquishExclusiveControlSurfaceBeforeCommit()') <
    facade.indexOf('finalReplacement.commitQueue(snapshot)') &&
    facade.indexOf('finalReplacement.commitQueue(snapshot)') < facade.indexOf('backend = finalReplacement') &&
    facade.indexOf('backend = finalReplacement') < facade.indexOf('authority.publish(finalReplacement)') &&
    facade.indexOf('backend = finalReplacement') < facade.indexOf('finalReplacement.activateAfterCommit(snapshot)') &&
    !standardRelinquish.includes('releasePlayer()') &&
    standardDispose.includes('releasePlayer()'),
  'Android must defer standard-player destruction until post-commit disposal and activate the replacement only after commit.'
);
assert(
  facade.includes('owner?.let { it.type == type && it.identity === identity }') &&
    facade.includes('suspend fun routeIfAuthoritative(') &&
    facade.includes('val identity = Any()') &&
    facade.indexOf('candidateRemoteProxy = identity') <
      facade.indexOf('replacement = factory.create(type, identity)') &&
    createPlaybackBackend.includes('identity: Any = Any()') &&
    setupPlayer.includes('PlaybackBackendFactory { type, identity ->') &&
    setupPlayer.includes('createPlaybackBackend(type, identity = identity)') &&
    createPlaybackBackend.includes('createOrchestratedMediaSurface(identity)'),
  'Android authority, remotes, and media surfaces must pre-admit one exact identity per backend generation.'
);
assert(
  progressUpdateEvent.includes('withActivePlaybackBackendRead { backend ->') &&
    progressUpdateEvent.includes('backend.playbackState != AudioPlayerState.PLAYING') &&
    progressUpdateEvent.includes('backend.positionMs.toSeconds()') &&
    progressUpdateEvent.includes('backend.bufferedMs.toSeconds()'),
  'Android progress events must read one coherent backend snapshot under the facade mutex.'
);
assert(
  musicService.includes('withActivePlaybackBackend {\n            if (it.type == PlaybackBackendType.PING_PONG)') &&
    musicService.includes('withActivePlaybackBackend {\n            if (it.type == PlaybackBackendType.PING_PONG) {'),
  'Android legacy crossfade calls must decide their PingPong no-op inside the serialized facade route.'
);
assert(
  crossFade.includes('crossfade_not_playing'),
  'Android crossFade must cancel/reject when playback is not active.'
);
assert(
  !crossFade.includes('playWhenReady = true'),
  'Android crossFade must not invent playback intent; play() owns playWhenReady=true.'
);
assert(
  !crossFade.includes('correcting playWhenReady'),
  'Android crossFade must not patch over playWhenReady=false.'
);
assert(
  crossFade.includes('error.code != "crossfade_not_playing"'),
  'Android crossFade must treat pause/not-playing cancellation as non-fatal.'
);
assert(
  orchestrator.includes('private var activeCrossfadeCancellation: CompletableDeferred<Unit>?') &&
    orchestrator.includes('cancelCrossfade("pause", promoteIncoming = true)') &&
    crossFade.includes('delayCrossfade(intervalMs, runId, cancellation)'),
  'Android pause must cancel and release the exact active crossfade lease without waiting for its full duration.'
);
assert(
  crossFade.indexOf('delegate.onActiveTrackChanged(toIndex, fromIndex, oldPositionMs)') >= 0 &&
    crossFade.indexOf('delegate.onActiveTrackChanged(toIndex, fromIndex, oldPositionMs)') <
      crossFade.indexOf('delegate.onNowPlayingChanged(toIndex)'),
  'Android crossFade must publish the active track change before refreshing now-playing metadata.'
);
assert(
  orchestrator.includes('private var standbyMaintenanceJob: Job? = null'),
  'Android orchestrator must track deferred standby maintenance work.'
);
assert(
  crossFade.includes('outgoingEngine.setVolume(0f)') &&
    crossFade.includes('outgoingEngine.pause()') &&
    !crossFade.includes('outgoingEngine.reset()'),
  'Android crossFade completion must mute/pause the outgoing ExoPlayer without resetting it synchronously.'
);
assert(
  crossFade.includes('schedulePostCrossfadeStandbyMaintenance(crossfadeDurationMs = durationMs)') &&
    !crossFade.includes('preloadNextIfPossible()'),
  'Android crossFade completion must defer next standby preload off the audible completion path.'
);
assert(
  postCrossfadeMaintenance.includes('standbyEngine.reset()') &&
    postCrossfadeMaintenance.includes('preloadNextIfPossible()'),
  'Android post-crossfade maintenance must own standby reset and next preload.'
);
assert(
  musicService.includes('LocalBroadcastManager.getInstance(this).sendBroadcast(intent)'),
  'MusicService events must go through MusicEvents local broadcast transport.'
);
assert(
  !musicService.includes('DeviceEventManagerModule') && !musicService.includes('currentReactContext'),
  'MusicService must not emit JS events through a separate ReactContext lookup.'
);
assert(
  !musicService.includes('suppressKotlinAudioMediaSurface'),
  'Crossfade mode must not patch over KotlinAudio media surface suppression.'
);
assert(
  !musicService.includes('getDeclaredField("mediaSession")') &&
    !musicService.includes('getDeclaredField("mediaSessionConnector")'),
  'Crossfade mode must not use reflection to deactivate KotlinAudio private MediaSession state.'
);
assert(
  !refreshOrchestratedMediaSurface.includes('notificationManager'),
  'Crossfade publication must use AndroidOrchestratedMediaSurface, not KotlinAudio notificationManager.'
);
assert(
  startTrackAt.indexOf('delegate.onActiveTrackChanged(index, previousIndex, oldPositionMs)') >= 0 &&
    startTrackAt.indexOf('delegate.onActiveTrackChanged(index, previousIndex, oldPositionMs)') <
      startTrackAt.indexOf('activeEngine.play(rate)'),
  'Direct Android crossfade skips must publish the active track before starting audible playback.'
);
assert(
  facade.includes('suspend fun <T> withCurrentBackend(') &&
    facade.includes('activeCommandLeases') &&
    facade.includes('withContext(NonCancellable)') &&
    musicService.includes('withActivePlaybackBackend { backend ->'),
  'Android playback commands must use cancellable operations with non-leaking facade leases.'
);
assert(
  standardBackend.includes('private val queueState = PlaybackBackendQueueState<TrackAudioItem>()') &&
    standardBackend.includes('queueState.captureAuthoritative(queue)') &&
    standardBackend.includes('queueStore.replaceWith(queueState.rollback())') &&
    pingPongBackend.includes('private val queueState = PlaybackBackendQueueState<TrackAudioItem>()') &&
    pingPongBackend.includes('queueState.captureAuthoritative(queue)') &&
    pingPongBackend.includes('queueStore.replaceWith(queueState.rollback())') &&
    facade.includes('rollbackHandoffQuiescence(') &&
    facade.includes('previous.cancelHandoffQuiescence(snapshot)') &&
    facade.includes('previous.resumeControlSurface(snapshot)'),
  'Android backend rollback must retain full TrackAudioItem identity and restore the authoritative queue.'
);
assert(
  standardBackend.includes('private val logicalPlaybackState = KotlinAudioLogicalPlaybackStateSidecar()') &&
    standardBackend.includes('override val currentIndex: Int\n        get() = logicalPlaybackState.currentIndex(player.currentIndex)') &&
    standardBackend.includes('selectFirstPhysicalItemIfNeeded()') &&
    standardBackend.includes('if (logicalPlaybackState.shouldIgnorePrevious()) return') &&
    mediaSessionInstrumentation.includes('testRestoredIdlePlayPublishesCanonicalFirstTrack') &&
    mediaSessionInstrumentation.includes('testRestoredIdleRetryPublishesCanonicalFirstTrack') &&
    mediaSessionInstrumentation.includes('testRestoredIdleLoadPublishesCanonicalCallbackAndQueue') &&
    mediaSessionInstrumentation.includes('testRestoredIdleQueueActivatesPhysicalZeroOnlyOnNext') &&
    mediaSessionInstrumentation.includes('canonicalActivationIndices()'),
  'Android restored standard-idle activation must publish exactly canonical index 0 and guard previous/double activation.'
);
assert(
  sharedFlowAdmission.includes('CoroutineStart.UNDISPATCHED') &&
    sharedFlowAdmission.includes('if (gate.acceptsEvents())') &&
    musicService.includes('val productAdmission = SharedFlowAdmissionGate()') &&
    musicService.includes('binding.productAdmission.suspendAdmission()') &&
    musicService.includes('binding.productAdmission.admitAfterProducerDrain(binding.ownerScope)'),
  'Android standard candidates must subscribe before restore and quarantine replayed product events until post-commit admission.'
);
assert(
  facade.includes('capturePhysicalRemoteTicket(') &&
    facade.includes('routePhysicalRemote(') &&
    musicService.includes('facade.capturePhysicalRemoteTicket(identity)') &&
    musicService.includes('facade.routePhysicalRemote(ticket)'),
  'Android physical remotes must use generation tickets that survive successful handoff and reject rollback generations.'
);
assert(
  musicService.includes('val initialType = if (crossfadeEnabled) PlaybackBackendType.PING_PONG else PlaybackBackendType.STANDARD') &&
    musicService.includes('initiallyAuthoritative = true'),
  'Android legacy crossfade setup must converge to the authoritative pingPong backend.'
);

const musicModule = read('android/src/main/java/com/doublesymmetry/trackplayer/module/MusicModule.kt');
const jniSpec = read('android/src/main/jni/RNTrackPlayerSpec/RNTrackPlayerSpec-generated.cpp');
const scheduledCancel = orchestrator.slice(
  orchestrator.indexOf('fun cancelScheduledCrossfade(): Boolean {'),
  orchestrator.indexOf('private fun cancelCrossfade(')
);
assert(
  scheduledCancel.includes('if (startNow == null || activeCrossfadeCancellation == null) return false') &&
    scheduledCancel.includes('if (startNow.isCompleted) return false') &&
    scheduledCancel.includes('AndroidPlaybackOrchestratorState.CROSSFADING') &&
    pingPongBackend.includes('override fun cancelScheduledCrossfade(): Boolean = orchestrator.cancelScheduledCrossfade()') &&
    standardBackend.includes('override fun cancelScheduledCrossfade(): Boolean = false') &&
    musicService.includes('suspend fun crossFadeCancelScheduled(): Boolean') &&
    musicModule.includes('fun crossFadeCancelScheduled(callback: Promise)') &&
    jniSpec.includes('TRACK_PLAYER_PROMISE_METHOD(crossFadeCancelScheduled, "(Lcom/facebook/react/bridge/Promise;)V")') &&
    jniSpec.includes('methodMap_["crossFadeCancelScheduled"] = MethodMetadata {0,'),
  'Android must cancel only a waiting (not started) fade through crossFadeCancelScheduled, wired from the module to the orchestrator.'
);

const onPingPongSnapshot = musicService.slice(
  musicService.indexOf('override fun onSnapshotChanged(snapshot: AndroidPlaybackSnapshot) {'),
  musicService.indexOf('Timber.tag("RNTP-Crossfade").d("[XF-ORCH] engine=android-ping-pong")')
);
assert(
  onPingPongSnapshot.includes('if (!isAuthoritative()) return') &&
    onPingPongSnapshot.indexOf('if (!isAuthoritative()) return') <
    onPingPongSnapshot.indexOf('publishPingPongPlayWhenReady(created.playWhenReady, force = false)') &&
    onPingPongSnapshot.includes('publishPingPongPlayWhenReady(created.playWhenReady, force = false)') &&
    musicService.split('publishPingPongPlayWhenReady(orchestrator.playWhenReady, force = true)').length === 3 &&
    musicService.includes('if (!pingPongPlayWhenReady.shouldPublish(playWhenReady, force)) return') &&
    musicService.includes('emit(MusicEvents.PLAYBACK_PLAY_WHEN_READY_CHANGED, this)'),
  'Android pingPong must emit PlaybackPlayWhenReadyChanged when play/pause flips playWhenReady, and on backend activation, or useIsPlaying stays stale.'
);

// Every engine load and seek passes the app's setting, never a number. Each call is checked rather
// than a fixed count, so a new load path (one more call) needs no edit here.
const engineLoadsAndSeeks = orchestrator.match(/Engine\.(?:prepare|seekTo)\([^\n]*/g) || [];
assert(
  !/timeoutMs\s*=\s*\d/.test(orchestrator) &&
    engineLoadsAndSeeks.length > 0 &&
    engineLoadsAndSeeks.every((call) => call.includes('timeoutMs = prepareTimeoutMs()')),
  'Android engine loads and seeks must all pass prepareTimeoutMs(), never a fixed timeout.'
);

// The app's load timeout (prepareTimeoutMs) reaches every orchestrator, from setup (even when the
// service is already set up) and from updateOptions.
const setupPlayerSection = section(musicService, 'fun setupPlayer(playerOptions: Bundle?)', 'val bufferConfig');
const updateOptionsSection = section(musicService, 'fun updateOptions(options: Bundle)', 'val androidOptions');
const applyTimeoutSection = section(musicService, 'private fun applyTimeouts(options: Bundle?)', '@MainThread');
assert(
  musicService.includes('private val prepareTimeout = TimeoutSetting(DEFAULT_PREPARE_TIMEOUT_MS)') &&
    musicService.includes('created.prepareTimeoutMs = { prepareTimeout.milliseconds }') &&
    setupPlayerSection.indexOf('applyTimeouts(playerOptions)') >= 0 &&
    setupPlayerSection.indexOf('applyTimeouts(playerOptions)') < setupPlayerSection.indexOf('if (isPrimaryPlayerInitialized())') &&
    updateOptionsSection.includes('applyTimeouts(options)') &&
    applyTimeoutSection.includes('applyTimeout(options, PREPARE_TIMEOUT_KEY, prepareTimeout)') &&
    applyTimeoutSection.includes('applyTimeout(options, STANDARD_READY_TIMEOUT_KEY, standardReadyTimeout)') &&
    section(musicService, 'private fun applyTimeout(options: Bundle?, key: String, setting: TimeoutSetting)', '@MainThread').includes('setting.apply(value)') &&
    section(musicService, 'private fun applyTimeout(options: Bundle?, key: String, setting: TimeoutSetting)', '@MainThread').includes('if (options?.containsKey(key) == true) options.get(key) else return'),
  'Android prepareTimeoutMs must be taken at setup (before the early return) and on updateOptions, and read by every orchestrator.'
);

// The standard backend's readiness wait reads the app's setting (standardReadyTimeoutMs).
assert(
  musicService.includes('private val standardReadyTimeout = TimeoutSetting(DEFAULT_STANDARD_READY_TIMEOUT_MS)') &&
    musicService.includes('readinessGate = StandardPlaybackReadinessGate(timeoutMs = { standardReadyTimeout.milliseconds })') &&
    read('android/src/main/java/com/doublesymmetry/trackplayer/service/PlaybackBackendRuntime.kt').includes('private val timeoutMs: () -> Long,') &&
    read('android/src/main/java/com/doublesymmetry/trackplayer/service/KotlinAudioPlaybackBackend.kt').includes('private val readinessGate: StandardPlaybackReadinessGate,') &&
    standardBackend.includes('        readinessGate.await(index, snapshot.positionMs) {'),
  'Android standard readiness wait must read standardReadyTimeoutMs, not a fixed 5 s.'
);

// The wait for playback to start (playStartTimeoutMs) and for a standard seek
// (standardSeekTimeoutMs): the app's settings reach them, and the parts that unit tests cannot build
// (the ExoPlayer engine, the KotlinAudio backend) do what the tested gates expect.
const crossfadeEngine = read('android/src/main/java/com/doublesymmetry/trackplayer/service/AndroidCrossfadeEngine.kt');
const awaitPlaying = section(crossfadeEngine, 'override suspend fun awaitPlaying(', 'override fun pause()');
assert(
  musicService.includes('private val playStartTimeout = TimeoutSetting(DEFAULT_PLAY_START_TIMEOUT_MS)') &&
    musicService.includes('created.playStartTimeoutMs = { playStartTimeout.milliseconds }') &&
    applyTimeoutSection.includes('applyTimeout(options, PLAY_START_TIMEOUT_KEY, playStartTimeout)') &&
    crossfadeEngine.includes('internal const val DEFAULT_PLAY_START_TIMEOUT_MS = 8000L') &&
    (orchestrator.match(/awaitPlaying\(timeoutMs = playStartTimeoutMs\(\)/g) || []).length === 2 &&
    (orchestrator.match(/\.awaitPlaying\(/g) || []).length === 2,
  'Android play starts must all wait playStartTimeoutMs(), the app\'s setting.'
);
assert(
  awaitPlaying.includes('timeoutMs = timeoutMs,') &&
    // playStartObservationOf and what it reads are unit tested (ExoSeekPlayerTest).
    awaitPlaying.includes('observe = { playStartObservationOf(player, isCurrent = operationGeneration == generation) }') &&
    read('android/src/test/java/com/doublesymmetry/trackplayer/service/ExoSeekPlayerTest.kt').includes('fun aPlayStartReadsExoPlayer()') &&
    awaitPlaying.includes('player.playWhenReady = false') &&
    awaitPlaying.includes('player.pause()') &&
    awaitPlaying.includes('state = AndroidCrossfadeEngineState.FAILED'),
  'Android engine play start must watch ExoPlayer, and pause and fail the engine when it gives up.'
);
assert(
  musicService.includes('private val standardSeekTimeout = TimeoutSetting(DEFAULT_STANDARD_SEEK_TIMEOUT_MS)') &&
    musicService.includes('seekTimeoutMs = { standardSeekTimeout.milliseconds },') &&
    applyTimeoutSection.includes('applyTimeout(options, STANDARD_SEEK_TIMEOUT_KEY, standardSeekTimeout)') &&
    crossfadeEngine.includes('internal const val DEFAULT_STANDARD_SEEK_TIMEOUT_MS = 25000L') &&
    standardBackend.includes('    seekTimeoutMs: () -> Long,') &&
    standardBackend.includes('override suspend fun seekTo(positionMs: Long) { seekGate.seek(positionMs) }') &&
    standardBackend.includes('override suspend fun seekBy(offsetMs: Long) { seekGate.seek(player.position + offsetMs) }') &&
    // ExoSeekPlayer itself is unit tested (ExoSeekPlayerTest).
    standardBackend.includes('private val seekPlayer = ExoSeekPlayer(exoPlayer, player::prepare)') &&
    standardBackend.includes('private val seekGate = StandardSeekGate(seekPlayer, seekTimeoutMs)') &&
    standardBackend.includes('seekPlayer.watch(seekGate::onPlayerChanged)') &&
    standardBackend.includes('seekPlayer.unwatch()'),
  'Android standard seeks must wait for ExoPlayer, at most standardSeekTimeoutMs.'
);
// As on iOS (cancelPendingSeeks): each of these ends the seeks under way.
for (const [start, stop] of [
  ['override suspend fun restore(', 'override suspend fun prepareActivation('],
  ['override suspend fun beginHandoffQuiescence(', 'override suspend fun cancelHandoffQuiescence('],
  ['override suspend fun stopAndMute(', 'override suspend fun suspendControlSurface('],
  ['override fun pause()', 'override suspend fun seekTo('],
  ['override suspend fun dispose()', 'private fun releasePlayer()'],
  ['override fun remove(', 'override fun removeUpcomingTracks('],
  ['override fun replaceQueue(', 'override fun clearQueue('],
  ['override fun clearQueue(', 'override suspend fun load('],
  ['override suspend fun load(', 'override suspend fun skip('],
  ['override suspend fun skip(', 'override suspend fun skipToNext('],
  ['override suspend fun skipToNext(', 'override suspend fun skipToPrevious('],
  ['override suspend fun skipToPrevious(', 'override suspend fun seekBy('],
  ['override fun stop()', 'override fun setVolume('],
]) {
  assert(
    section(standardBackend, start, stop).includes('seekGate.cancel()'),
    `Android standard backend must cancel the seeks under way in: ${start}`
  );
}
// These commands can fail or be cancelled: outside completeCommand, the error would end the app and
// the promise would never settle.
for (const command of [
  'skip', 'skipToNext', 'skipToPrevious', 'seekTo', 'seekBy', 'play', 'pause', 'stop', 'reset',
  'retry', 'load', 'setPlayWhenReady', 'crossFade', 'crossFadePrepare',
]) {
  const method = musicModule.split('@ReactMethod').find((part) => new RegExp(`^\\s*fun ${command}\\(`).test(part));
  const call = `musicService.${command}(`;
  assert(
    method && method.includes('completeCommand(callback)') &&
      method.indexOf('completeCommand(callback)') < method.indexOf(call) &&
      method.split(call).length === 2,
    `Android module method ${command} must run in completeCommand.`
  );
}
// Both options are typed and documented for Android too.
for (const option of ['playStartTimeoutMs', 'standardSeekTimeoutMs']) {
  for (const doc of ['player-options', 'update-options']) {
    const row = read(`docs/docs/api/objects/${doc}.md`).split('\n').find((line) => line.startsWith(`| \`${option}\` |`));
    assert(row && row.includes('| ✅ | ✅ |'), `${option} must be documented as supported on Android and iOS in ${doc}.`);
  }
}

console.log('Android crossfade contracts OK');
