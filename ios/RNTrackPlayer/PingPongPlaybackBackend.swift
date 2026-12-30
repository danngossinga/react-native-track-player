//
//  PingPongPlaybackBackend.swift
//  RNTrackPlayer
//
//  Routes native commands to the two-engine crossfade orchestrator while it is the
//  authoritative backend, and takes part in handoffs with the standard backend.
//
//  The queue lives only in the orchestrator (`IOSPlaybackOrchestrator.queueSnapshot`).
//  The shared SwiftAudioEx `QueuedAudioPlayer` (`player`) is kept for what it still
//  owns here, the remote commands, the Now Playing centre and the repeat mode, but
//  never receives the tracks: any item added to it made it load the current track on
//  its own muted AVPlayer, which downloaded the start of every track twice.
//
//  Because that player stays empty, its remote commands are applied with
//  `applyRemoteCommands` (end of file), never by setting `remoteCommands` alone:
//  SwiftAudioEx 1.1.0 registers them with iOS only for a player that holds an item
//  (AudioPlayer.remoteCommands didSet), so under crossfade iOS had no command handler
//  and never showed the app in Control Center or on the lock screen (2026-12-26).
//

import Foundation
import SwiftAudioEx

final class PingPongPlaybackBackend: IOSPlaybackBackendRouting {
    let kind = PlaybackBackendKind.pingPong
    var identity: AnyObject { return orchestrator }

#if RNTP_E2E_PROBES
    private let e2eIdentity = UUID().uuidString

    func e2eSnapshot() -> [String: Any] {
        orchestrator.e2eSnapshot(backendIdentity: e2eIdentity)
    }
#endif

    private let player: QueuedAudioPlayer
    private let orchestrator: IOSPlaybackOrchestrator
    private let transitionGenerationSidecar: PlaybackTransitionGenerationSidecar
    /// Reads the queue of the backend being replaced (the standard player's items) when
    /// this backend is a handoff candidate. Never used for this backend's own queue.
    private let incomingQueueProvider: () -> [Track]
    private let onCommitted: (IOSPlaybackOrchestrator, QueuedAudioPlayer) -> Void
    private let onActivated: (IOSPlaybackOrchestrator) -> Void
    private let onDisposed: (IOSPlaybackOrchestrator, QueuedAudioPlayer) -> Void
    private let queueState = PlaybackBackendQueueState<Track>()
    private var pendingSnapshot = PlaybackBackendSnapshot.empty
    private var isAuthoritative: Bool
    private var controlSurfaceRelinquished = false
    private var disposed = false
    private var pendingQueueChanged = false
    private(set) var queueResetCount = 0

    init(
        player: QueuedAudioPlayer,
        orchestrator: IOSPlaybackOrchestrator,
        transitionGenerationSidecar: PlaybackTransitionGenerationSidecar,
        onCommitted: @escaping (IOSPlaybackOrchestrator, QueuedAudioPlayer) -> Void,
        onActivated: @escaping (IOSPlaybackOrchestrator) -> Void,
        onDisposed: @escaping (IOSPlaybackOrchestrator, QueuedAudioPlayer) -> Void,
        initiallyAuthoritative: Bool = false,
        incomingQueueProvider: @escaping () -> [Track]
    ) {
        self.player = player
        self.orchestrator = orchestrator
        self.transitionGenerationSidecar = transitionGenerationSidecar
        self.onCommitted = onCommitted
        self.onActivated = onActivated
        self.onDisposed = onDisposed
        self.isAuthoritative = initiallyAuthoritative
        self.incomingQueueProvider = incomingQueueProvider
        // The repeat mode lives on the shared player (setRepeatMode and handoffs write it there);
        // the orchestrator reads it at each natural end, so a change applies at once.
        orchestrator.repeatModeRawValue = { [weak player] in player?.repeatMode.rawValue ?? 0 }
    }

    var playbackState: State { return orchestrator.playbackState }
    var publicPlaybackError: IOSPlaybackErrorSnapshot? { return nil }
    var currentIndex: Int { return orchestrator.currentIndex }
    var position: Double { return orchestrator.currentTime }
    var duration: Double { return orchestrator.duration }
    var bufferedPosition: Double { return orchestrator.bufferedPosition }
    var publicVolume: Float { return orchestrator.volume }
    var publicRate: Float { return orchestrator.rate }
    var publicPlayWhenReady: Bool { return orchestrator.playWhenReady }
    var publicRepeatMode: Int { return player.repeatMode.rawValue }
    var queue: [Track] { return orchestrator.queueSnapshot }

    func settleActiveTransition() throws {
        orchestrator.settleActiveTransition()
    }

    func snapshot() throws -> PlaybackBackendSnapshot {
        let queue = orchestrator.queueSnapshot
        queueState.captureAuthoritative(queue)
        let index = queue.indices.contains(orchestrator.currentIndex) ? orchestrator.currentIndex : nil
        return PlaybackBackendSnapshot(
            queueIDs: queue.map(playbackBackendTrackID),
            activeIndex: index,
            activeTrackID: index.map { playbackBackendTrackID(queue[$0]) },
            position: max(0, orchestrator.currentTime),
            playWhenReady: orchestrator.playWhenReady,
            volume: orchestrator.volume,
            rate: orchestrator.rate,
            repeatMode: player.repeatMode.rawValue,
            transitionGeneration: transitionGenerationSidecar.observe(orchestrator.transitionGeneration)
        )
    }

    func prepareSilently(_ snapshot: PlaybackBackendSnapshot) throws {
        let queue = incomingQueueProvider()
        pendingQueueChanged = !samePlaybackBackendTrackObjects(queueState.pending, queue)
        transitionGenerationSidecar.restore(snapshot.transitionGeneration)
        queueState.stage(queue)
        pendingSnapshot = snapshot
        orchestrator.setVolume(0)
    }

    func restore(_ snapshot: PlaybackBackendSnapshot) throws {
        transitionGenerationSidecar.restore(snapshot.transitionGeneration)
        let queue = isAuthoritative ? queueState.authoritative : queueState.pending
        // A rollback restores the queue this backend held before the handoff began.
        let authoritativeQueueDiffers = isAuthoritative
            && !samePlaybackBackendTrackObjects(orchestrator.queueSnapshot, queue)
        orchestrator.setRate(snapshot.rate)
        if isAuthoritative {
            player.repeatMode = SwiftAudioEx.RepeatMode(rawValue: snapshot.repeatMode) ?? .off
        }
        let expectedIndex = snapshot.activeIndex ?? -1
        let queueNeedsReplacement = pendingQueueChanged
            || authoritativeQueueDiffers
            || orchestrator.currentIndex != expectedIndex
        if queueNeedsReplacement {
            queueResetCount += 1
            orchestrator.replaceQueue(queue, currentIndex: snapshot.activeIndex ?? -1)
        }
        if let index = snapshot.activeIndex, queue.indices.contains(index) {
            if queueNeedsReplacement {
                try awaitResult { completion in
                    orchestrator.skip(to: index, initialTime: snapshot.position, completion: completion)
                }
            } else if abs(orchestrator.currentTime - snapshot.position) > 0.75 {
                try awaitResult { completion in
                    orchestrator.seek(to: snapshot.position, completion: completion)
                }
            }
        }
        orchestrator.pause()
    }

    func prepareActivation(_ snapshot: PlaybackBackendSnapshot) throws {
        guard !disposed else {
            throw playbackBackendError(
                code: "playback_backend_activation_not_ready",
                message: "The ping-pong playback candidate was disposed before activation."
            )
        }
        try orchestrator.verifyPreparedForActivation(expectedIndex: snapshot.activeIndex)
        try awaitResult { completion in
            orchestrator.preparePlaybackForActivation(
                playWhenReady: snapshot.playWhenReady,
                completion: completion
            )
        }
    }

    func beginHandoffQuiescence() throws -> PlaybackBackendSnapshot {
        return try performPlaybackBackendOnMainSync {
            let intendedPlayWhenReady = orchestrator.playWhenReady
            let intendedVolume = orchestrator.volume
            orchestrator.setVolume(0)
            orchestrator.pause()
            return try snapshot().withIntent(
                playWhenReady: intendedPlayWhenReady,
                volume: intendedVolume
            )
        }
    }

    func cancelHandoffQuiescence(_ snapshot: PlaybackBackendSnapshot) throws {
        try awaitResult { completion in
            orchestrator.preparePlaybackForActivation(
                playWhenReady: snapshot.playWhenReady,
                completion: completion
            )
        }
        try performPlaybackBackendOnMainSync {
            orchestrator.activatePreparedPlayback(
                playWhenReady: snapshot.playWhenReady,
                restoredVolume: snapshot.volume
            )
        }
    }

    func stopAndMute() throws {
        orchestrator.setVolume(0)
        orchestrator.stop()
    }

    func suspendEventDeliveryForHandoff() throws {
        orchestrator.delegate = nil
    }

    func suspendControlSurface() throws {
        player.applyRemoteCommands([])
        controlSurfaceRelinquished = true
    }

    func resumeControlSurface(_ snapshot: PlaybackBackendSnapshot) {
        controlSurfaceRelinquished = false
        onCommitted(orchestrator, player)
        onActivated(orchestrator)
    }

    func activateInitialControlSurface() {
        guard isAuthoritative else { return }
        onCommitted(orchestrator, player)
        onActivated(orchestrator)
    }

    func relinquishExclusiveControlSurfaceBeforeCommit() throws {
        if !controlSurfaceRelinquished {
            player.applyRemoteCommands([])
            controlSurfaceRelinquished = true
        }
    }

    func commitQueue(_ snapshot: PlaybackBackendSnapshot) {
        transitionGenerationSidecar.restore(snapshot.transitionGeneration)
        pendingSnapshot = snapshot
        _ = queueState.commit()
        isAuthoritative = true
    }

    func activateAfterCommit(_ snapshot: PlaybackBackendSnapshot) {
        // The canonical QueuedAudioPlayer may still be the previous standard
        // backend before the facade swap. Muting it is therefore post-commit.
        player.volume = 0
        player.playWhenReady = false
        player.automaticallyUpdateNowPlayingInfo = false
        player.repeatMode = SwiftAudioEx.RepeatMode(rawValue: snapshot.repeatMode) ?? .off
        orchestrator.activatePreparedPlayback(
            playWhenReady: snapshot.playWhenReady,
            restoredVolume: 0
        )
        controlSurfaceRelinquished = false
        onCommitted(orchestrator, player)
        orchestrator.setVolume(snapshot.volume)
        onActivated(orchestrator)
    }

    func reactivateAfterRollback(_ snapshot: PlaybackBackendSnapshot) {
        isAuthoritative = true
        _ = queueState.rollback()
        try? cancelHandoffQuiescence(snapshot)
        resumeControlSurface(snapshot)
    }

    func play() throws {
        try awaitResult { completion in orchestrator.play(completion: completion) }
    }

    func pause() { orchestrator.pause() }

    func seek(to position: Double) throws {
        try awaitResult { completion in orchestrator.seek(to: position, completion: completion) }
    }

    func startTransition(_ request: PlaybackTransitionRequest) throws {
        try awaitResult { completion in
            orchestrator.crossFade(
                fadeDuration: request.duration,
                fadeInterval: request.interval,
                fadeToVolume: Double(request.targetVolume),
                waitUntil: request.waitUntil,
                completion: completion
            )
        }
    }

    func dispose() throws {
        if disposed { return }
        disposed = true
        let wasAuthoritative = isAuthoritative
        isAuthoritative = false
        if wasAuthoritative && !controlSurfaceRelinquished {
            player.applyRemoteCommands([])
        }
        onDisposed(orchestrator, player)
        orchestrator.stop()
    }

    func syncQueue(_ tracks: [Track]) {
        orchestrator.setQueue(tracks)
    }

    // Queue edits follow SwiftAudioEx's `QueueManager` rules (same errors, same bounds),
    // so JavaScript sees the same results as before, then hand the new queue to the
    // orchestrator, which keeps the playing track when it is still in the queue.

    func add(_ tracks: [Track], at index: Int) throws {
        var updated = orchestrator.queueSnapshot
        guard !tracks.isEmpty else { return }
        guard index >= 0 && index <= updated.count else {
            throw AudioPlayerError.QueueError.invalidIndex(
                index: index,
                message: "Index to insert at has to be non-negative and equal to or smaller than the number of items: (\(updated.count))"
            )
        }
        updated.insert(contentsOf: tracks, at: index)
        orchestrator.setQueue(updated)
    }

    func remove(at indexes: [Int]) throws {
        let indexes = Array(Set(indexes)).sorted(by: >)
        guard !indexes.isEmpty else { return }
        var updated = orchestrator.queueSnapshot
        if let invalid = indexes.first(where: { !updated.indices.contains($0) }) {
            throw AudioPlayerError.QueueError.invalidIndex(index: invalid, message: "One or more indexes were out of bounds.")
        }
        for index in indexes {
            updated.remove(at: index)
        }
        orchestrator.setQueue(updated)
    }

    func move(from: Int, to: Int) throws {
        var updated = orchestrator.queueSnapshot
        guard !updated.isEmpty else { throw AudioPlayerError.QueueError.empty }
        guard updated.indices.contains(from) else {
            throw AudioPlayerError.QueueError.invalidIndex(
                index: from,
                message: "FromIndex has to be positive and smaller than the count of current items (\(updated.count))"
            )
        }
        guard to >= 0 else {
            throw AudioPlayerError.QueueError.invalidIndex(
                index: to,
                message: "ToIndex has to be positive and smaller than the count of current items (\(updated.count))"
            )
        }
        let track = updated.remove(at: from)
        updated.insert(track, at: min(updated.count, to))
        orchestrator.setQueue(updated)
    }

    /// Removes the tracks after the one the orchestrator plays. (The old mirror used its
    /// own current index, which stayed on the first track after any skip.) With no
    /// active track (queue set but not played yet) nothing is removed, like Android's
    /// `removeUpcoming` and the standard backend. A stop keeps the active track, so the
    /// tracks after it are removed then too, as on Android.
    func removeUpcomingTracks() {
        let currentIndex = orchestrator.currentIndex
        guard currentIndex >= 0 else { return }
        var updated = orchestrator.queueSnapshot
        let nextIndex = currentIndex + 1
        guard nextIndex < updated.count else { return }
        updated.removeSubrange(nextIndex..<updated.count)
        orchestrator.setQueue(updated)
    }

    /// `player.clear()` still runs: it empties any items left by a standard backend that
    /// was authoritative before, and resets Now Playing as before, without loading.
    func replaceQueue(_ tracks: [Track]) throws {
        player.clear()
        player.volume = 0
        orchestrator.replaceQueue(tracks, currentIndex: -1)
    }

    func clearQueue() {
        player.clear()
        orchestrator.replaceQueue([], currentIndex: -1)
    }

    /// The orchestrator's `load` makes the queue `[track]`; the queue the app reads now
    /// says the same (the old mirror replaced only its own current item).
    func load(_ track: Track, completion: @escaping (Result<Int, Error>) -> Void) {
        player.volume = 0
        orchestrator.load(track: track, completion: completion)
    }

    func skip(to index: Int, initialTime: Double, playWhenReady: Bool?, completion: @escaping (Result<Void, Error>) -> Void) {
        orchestrator.skip(to: index, initialTime: initialTime, playWhenReady: playWhenReady, completion: completion)
    }

    func skipToNext(initialTime: Double, completion: @escaping (Result<Void, Error>) -> Void) {
        orchestrator.skipToNext(initialTime: initialTime, completion: completion)
    }

    func skipToPrevious(initialTime: Double, completion: @escaping (Result<Void, Error>) -> Void) {
        orchestrator.skipToPrevious(initialTime: initialTime, completion: completion)
    }

    func play(completion: @escaping (Result<Void, Error>) -> Void) {
        player.volume = 0
        orchestrator.play(completion: completion)
    }

    func stop() { orchestrator.stop() }

    func setPlayWhenReady(_ value: Bool, completion: @escaping (Result<Void, Error>) -> Void) {
        orchestrator.setPlayWhenReady(value, completion: completion)
    }

    func seek(to position: Double, completion: @escaping (Result<Void, Error>) -> Void) {
        orchestrator.seek(to: position, completion: completion)
    }

    func seek(by offset: Double, completion: @escaping (Result<Void, Error>) -> Void) {
        orchestrator.seek(by: offset, completion: completion)
    }

    func setVolume(_ value: Float) { orchestrator.setVolume(value) }
    func setRate(_ value: Float) { orchestrator.setRate(value) }
    func retry() { orchestrator.play { _ in } }
    func setRepeatMode(_ rawValue: Int) {
        player.repeatMode = SwiftAudioEx.RepeatMode(rawValue: rawValue) ?? .off
    }

    func prepareCrossfade(
        previous: Bool,
        seekTo: Double,
        completion: @escaping (Result<Void, Error>) -> Void
    ) {
        orchestrator.prepareCrossfade(previous: previous, seekTo: seekTo, completion: completion)
    }

    func cancelScheduledCrossfade(reason: String) -> Bool {
        orchestrator.cancelScheduledCrossfade(reason: reason)
    }

    func crossFade(
        fadeDuration: Double,
        fadeInterval: Double,
        fadeToVolume: Double,
        waitUntil: Double,
        completion: @escaping (Result<Void, Error>) -> Void
    ) {
        orchestrator.crossFade(
            fadeDuration: fadeDuration,
            fadeInterval: fadeInterval,
            fadeToVolume: fadeToVolume,
            waitUntil: waitUntil,
            completion: completion
        )
    }

    /// Waits for a synchronous step (see `backendStepTimeout`): the load or play-start timeout
    /// plus a margin, at least 10 s. A backend switch only loads or only starts playback; the play
    /// used to resume after an interruption may do both, and the asset's own playable stage has no
    /// bound, so the margin may not cover them (that result is not used). Other commands wait
    /// behind such a step.
    private func awaitResult(
        _ start: (@escaping (Result<Void, Error>) -> Void) -> Void
    ) throws {
        let timeout = backendStepTimeout(
            loadTimeoutMs: orchestrator.prepareTimeoutMs(),
            playStartTimeoutMs: orchestrator.playStartTimeoutMs()
        )
        let semaphore = DispatchSemaphore(value: 0)
        var captured: Result<Void, Error>?
        start { result in
            captured = result
            semaphore.signal()
        }
        guard semaphore.wait(timeout: .now() + timeout) == .success else {
            throw playbackBackendError(
                code: "playback_backend_restore_timeout",
                message: "The replacement playback backend did not become ready in time."
            )
        }
        switch captured {
        case .success?: return
        case .failure(let error)?: throw error
        case nil:
            throw playbackBackendError(
                code: "playback_backend_restore_failed",
                message: "The replacement playback backend did not report a result."
            )
        }
    }
}

final class IOSPlaybackBackendFactory: PlaybackBackendFactory {
    private let createBackend: (PlaybackBackendKind) -> PlaybackBackend

    init(createBackend: @escaping (PlaybackBackendKind) -> PlaybackBackend) {
        self.createBackend = createBackend
    }

    func create(_ kind: PlaybackBackendKind) -> PlaybackBackend {
        return createBackend(kind)
    }
}

/// Lets the RNTrackPlayer module reach SwiftAudioEx's command-centre sync without its
/// deprecation warning: the library deprecates it in favour of setting `remoteCommands`,
/// which does nothing on a player with no item (see the file header).
private protocol RemoteCommandCentreSync {
    func syncRemoteCommandsWithCommandCenter()
}

extension AudioPlayer: RemoteCommandCentreSync {}

extension AudioPlayer {
    /// Sets the player's remote commands and registers them with iOS at once, item or not:
    /// enables the listed commands with this player's handlers and disables the others it
    /// had enabled (an empty list gives the control surface up). The same commands the
    /// library would apply when an item loads (Djeeloo's tracks are not RemoteCommandable).
    func applyRemoteCommands(_ commands: [RemoteCommand]) {
        remoteCommands = commands
        (self as RemoteCommandCentreSync).syncRemoteCommandsWithCommandCenter()
    }
}
