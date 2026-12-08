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
    private let queueProvider: () -> [Track]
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
        queueProvider: @escaping () -> [Track]
    ) {
        self.player = player
        self.orchestrator = orchestrator
        self.transitionGenerationSidecar = transitionGenerationSidecar
        self.onCommitted = onCommitted
        self.onActivated = onActivated
        self.onDisposed = onDisposed
        self.isAuthoritative = initiallyAuthoritative
        self.queueProvider = queueProvider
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
    var queue: [Track] { return queueProvider() }

    func settleActiveTransition() throws {
        orchestrator.settleActiveTransition()
    }

    func snapshot() throws -> PlaybackBackendSnapshot {
        let queue = queueProvider()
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
        let queue = queueProvider()
        pendingQueueChanged = !samePlaybackBackendTrackObjects(queueState.pending, queue)
        transitionGenerationSidecar.restore(snapshot.transitionGeneration)
        queueState.stage(queue)
        pendingSnapshot = snapshot
        orchestrator.setVolume(0)
    }

    func restore(_ snapshot: PlaybackBackendSnapshot) throws {
        transitionGenerationSidecar.restore(snapshot.transitionGeneration)
        let queue = isAuthoritative ? queueState.authoritative : queueState.pending
        if isAuthoritative && !samePlaybackBackendTrackObjects(queueProvider(), queue) {
            player.stop()
            player.clear()
            try player.add(items: queue)
            keepQueueStoreSilent()
        }
        orchestrator.setRate(snapshot.rate)
        if isAuthoritative {
            player.repeatMode = SwiftAudioEx.RepeatMode(rawValue: snapshot.repeatMode) ?? .off
        }
        let expectedIndex = snapshot.activeIndex ?? -1
        let queueNeedsReplacement = pendingQueueChanged || orchestrator.currentIndex != expectedIndex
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
        player.remoteCommands = []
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
            player.remoteCommands = []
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
        // The shared player may still hold the standard backend's item: it stops loading it.
        keepQueueStoreSilent()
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
            player.remoteCommands = []
        }
        onDisposed(orchestrator, player)
        orchestrator.stop()
    }

    /// The queue lives in the shared `QueuedAudioPlayer` (it is the queue every backend reads),
    /// but in this mode its own AVPlayer never plays: the two engines do. SwiftAudioEx loads the
    /// queue's current item into that AVPlayer whenever the current item changes (a new queue,
    /// a load, removing the current song), so every new queue fetched the first song twice
    /// (time to first sound, 2026-12-08: a second playlist, key, first and second segment in
    /// the proxy next to the active engine's, and the second segment reached the engine ~40 ms
    /// later). `stop()` cancels that load before it asks for anything past the playlist; the queue
    /// stays. Only while this backend is the authority: before that, the shared player is the
    /// standard backend's, playing for real.
    private func keepQueueStoreSilent() {
        guard isAuthoritative, !disposed else { return }
        player.stop()
    }

    func syncQueue(_ tracks: [Track]) {
        orchestrator.setQueue(tracks)
    }

    func add(_ tracks: [Track], at index: Int) throws {
        try player.add(items: tracks, at: index)
        keepQueueStoreSilent()
        orchestrator.setQueue(queueProvider())
    }

    func remove(at indexes: [Int]) throws {
        let indexes = Array(Set(indexes)).sorted(by: >)
        guard !indexes.isEmpty else { return }
        let validIndexes = player.items.indices
        if let invalid = indexes.first(where: { !validIndexes.contains($0) }) {
            throw AudioPlayerError.QueueError.invalidIndex(index: invalid, message: "One or more indexes were out of bounds.")
        }
        for index in indexes {
            try player.removeItem(at: index)
        }
        keepQueueStoreSilent()
        orchestrator.setQueue(queueProvider())
    }

    func move(from: Int, to: Int) throws {
        try player.moveItem(fromIndex: from, toIndex: to)
        orchestrator.setQueue(queueProvider())
    }

    func removeUpcomingTracks() {
        player.removeUpcomingItems()
        keepQueueStoreSilent()
        orchestrator.setQueue(queueProvider())
    }

    func replaceQueue(_ tracks: [Track]) throws {
        player.clear()
        try player.add(items: tracks)
        player.volume = 0
        keepQueueStoreSilent()
        orchestrator.replaceQueue(tracks, currentIndex: -1)
    }

    func clearQueue() {
        player.clear()
        orchestrator.replaceQueue([], currentIndex: -1)
    }

    func load(_ track: Track, completion: @escaping (Result<Int, Error>) -> Void) {
        player.load(item: track)
        player.volume = 0
        keepQueueStoreSilent()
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
