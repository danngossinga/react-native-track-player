import AVFoundation
import Foundation

/// How long a crossfade engine waits for a track to become ready before giving up, unless the app
/// sets `prepareTimeoutMs` (setupPlayer or updateOptions).
let prepareTimeoutDefaultMs = 5000
/// How long a crossfade engine waits for playback to start after `play` (`playStartTimeoutMs`).
let playStartTimeoutDefaultMs = 8000
/// How early, before the end of a song, the next song (already loaded on the other engine) is told
/// to play at a seamless advance (`seamlessStartLeadMs`), so its first sound meets the last one of
/// the song that ends. Same as Android. A value to tune by ear on phones.
let seamlessStartLeadDefaultMs = 40
/// How long the standard backend waits for a restored track to be ready (`standardReadyTimeoutMs`).
let standardReadyTimeoutDefaultMs = 5000
/// How long the standard backend waits for a seek to complete (`standardSeekTimeoutMs`).
let standardSeekTimeoutDefaultMs = 25000

/// How much audio, in seconds, a crossfade engine waits for before it starts a track, unless the
/// app sets `playBuffer` at setupPlayer. 2.5 s is ExoPlayer's default `bufferForPlaybackMs`, the
/// value the Android crossfade engine uses too: with 4 s segments both phones start as soon as the
/// first segment has arrived, the start rule the app owner chose (shortest time to sound).
let playBufferDefaultSeconds = 2.5

/// The `playBuffer` option, in seconds: nil when it is not a finite number of at least 0 (booleans
/// refused), so the default is kept. Android refuses a negative value the same way (MusicModule).
func playBufferOption(_ value: Any?) -> Double? {
    guard let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID() else { return nil }
    let seconds = number.doubleValue
    guard seconds.isFinite, seconds >= 0 else { return nil }
    return seconds
}

/// The app's start buffer (`playBuffer`). Taken at setupPlayer only, as on Android where it is
/// built into each player's load control: it is a setup constant on both phones, not a setting
/// that changes while the app runs. Locked because the module's queue writes it and the engines
/// (main) read it at every load.
final class PlayBufferSetting {
    private let lock = NSLock()
    private var value = playBufferDefaultSeconds

    var seconds: Double {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    /// Takes a valid `playBuffer` from the setup options; any other value keeps the default.
    func apply(_ options: [String: Any]) {
        guard let seconds = playBufferOption(options["playBuffer"]) else { return }
        lock.lock()
        value = seconds
        lock.unlock()
    }
}

/// A timeout option (`prepareTimeoutMs`, `playStartTimeoutMs`...), in milliseconds: nil when it is
/// not a number from 1 to 2147483646 (booleans refused), so the current value is kept. Same bounds
/// as Android.
func timeoutOption(_ value: Any?) -> Int? {
    guard let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID() else { return nil }
    let ms = number.doubleValue
    guard ms.isFinite, ms >= 1, ms < Double(Int32.max) else { return nil }
    return Int(ms)
}

/// One of the app's timeouts: one value, written from the module's queue and read by the engines
/// (main) and the backends (facade queues), so it is locked.
final class TimeoutSetting {
    let optionKey: String
    private let lock = NSLock()
    private var value: Int

    init(optionKey: String, defaultMs: Int) {
        self.optionKey = optionKey
        self.value = defaultMs
    }

    var milliseconds: Int {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    /// Takes a valid value of its option from setup or update options. Returns what happened:
    /// nil when the options do not carry it, false when its value was ignored, true when taken.
    @discardableResult
    func apply(_ options: [String: Any]) -> Bool? {
        guard let raw = options[optionKey] else { return nil }
        guard let timeout = timeoutOption(raw) else { return false }
        lock.lock()
        value = timeout
        lock.unlock()
        return true
    }
}

/// How long a synchronous ping-pong backend step may take (a backend switch, which loads or starts
/// a track, a rollback, and the play used to resume after an interruption): the load timeout plus
/// 5 s, or the play-start timeout plus 2 s, whichever is longer, and never less than the 10 s it
/// always had (10 s with both defaults).
func backendStepTimeout(loadTimeoutMs: Int, playStartTimeoutMs: Int) -> TimeInterval {
    max(10, TimeInterval(loadTimeoutMs) / 1000 + 5, TimeInterval(playStartTimeoutMs) / 1000 + 2)
}

enum PlaybackBackendKind: String {
    case standard
    case pingPong
}

struct PlaybackBackendSnapshot: Equatable {
    let queueIDs: [String]
    let activeIndex: Int?
    let activeTrackID: String?
    let position: Double
    let playWhenReady: Bool
    let volume: Float
    let rate: Float
    let repeatMode: Int
    let transitionGeneration: Int

    static let empty = PlaybackBackendSnapshot(
        queueIDs: [],
        activeIndex: nil,
        activeTrackID: nil,
        position: 0,
        playWhenReady: false,
        volume: 1,
        rate: 1,
        repeatMode: 0,
        transitionGeneration: 0
    )

    func with(playWhenReady: Bool) -> PlaybackBackendSnapshot {
        return PlaybackBackendSnapshot(
            queueIDs: queueIDs,
            activeIndex: activeIndex,
            activeTrackID: activeTrackID,
            position: position,
            playWhenReady: playWhenReady,
            volume: volume,
            rate: rate,
            repeatMode: repeatMode,
            transitionGeneration: transitionGeneration
        )
    }

    func with(position: Double) -> PlaybackBackendSnapshot {
        return PlaybackBackendSnapshot(
            queueIDs: queueIDs,
            activeIndex: activeIndex,
            activeTrackID: activeTrackID,
            position: position,
            playWhenReady: playWhenReady,
            volume: volume,
            rate: rate,
            repeatMode: repeatMode,
            transitionGeneration: transitionGeneration
        )
    }

    func withIntent(playWhenReady: Bool, volume: Float) -> PlaybackBackendSnapshot {
        return PlaybackBackendSnapshot(
            queueIDs: queueIDs,
            activeIndex: activeIndex,
            activeTrackID: activeTrackID,
            position: position,
            playWhenReady: playWhenReady,
            volume: volume,
            rate: rate,
            repeatMode: repeatMode,
            transitionGeneration: transitionGeneration
        )
    }
}

struct PlaybackTransitionRequest {
    let duration: Double
    let interval: Double
    let targetVolume: Float
    let waitUntil: Double
}

struct PlaybackBackendTransactionResult {
    let backend: PlaybackBackendKind
    let operationID: Int
    let snapshot: PlaybackBackendSnapshot
}

struct PlaybackBackendCleanupDiagnostic {
    let code: String
    let message: String

    static let disposalFailed = PlaybackBackendCleanupDiagnostic(
        code: "playback_backend_cleanup_failed",
        message: "The previous playback backend could not be fully disposed."
    )
}

func playbackBackendQueueForRestore<Item: AnyObject>(
    incoming: [Item]?,
    current: () -> [Item]
) -> [Item] {
    return incoming ?? current()
}

func playbackBackendQueueForRestore<Item: AnyObject>(
    incomingProvider: (() -> [Item])?,
    current: () -> [Item]
) -> [Item] {
    return incomingProvider?() ?? current()
}

func validateStandardPlaybackActivationSnapshot(
    _ snapshot: PlaybackBackendSnapshot,
    queueCount: Int
) throws {
    let hasMatchingQueueCount = snapshot.queueIDs.count == queueCount
    let hasValidIdleState = hasMatchingQueueCount &&
        snapshot.activeIndex == nil &&
        snapshot.activeTrackID == nil &&
        !snapshot.playWhenReady
    let hasCoherentActiveTrack = snapshot.activeIndex.map { index in
        hasMatchingQueueCount &&
            snapshot.queueIDs.indices.contains(index) &&
            snapshot.activeTrackID == snapshot.queueIDs[index]
    } ?? false
    guard hasValidIdleState || hasCoherentActiveTrack else {
        throw NSError(
            domain: "RNTrackPlayer.PlaybackBackend",
            code: 1,
            userInfo: [
                NSLocalizedDescriptionKey:
                    "The standard playback candidate did not restore the active track.",
                "code": "playback_backend_activation_not_ready"
            ]
        )
    }
}

func performPlaybackBackendOnMainSync<Value>(
    _ operation: () throws -> Value
) throws -> Value {
    if Thread.isMainThread { return try operation() }

    var value: Value?
    var failure: Error?
    DispatchQueue.main.sync {
        do {
            value = try operation()
        } catch {
            failure = error
        }
    }
    if let failure = failure { throw failure }
    return value!
}

/// Whether an unplug (headphones out, Bluetooth headset gone) pauses the player: only the
/// crossfade player (the standard one is paused by the system and SwiftAudioEx), and only while
/// it means to play, so an ended queue or a stop keeps its state and a paused load keeps
/// running. An error that still means to play pauses too, so a recovery does not start the
/// music again out of the speaker. Same rule as Android's (CrossfadeBecomingNoisy.pausesOnUnplug,
/// parity: Pullfrog on Djeeloo PR 516). `state` is a
/// State raw value (pure, so the core test target checks it without a player).
func crossfadePausesOnUnplug(isCrossfade: Bool, playWhenReady: Bool, state: String) -> Bool {
    guard isCrossfade, playWhenReady else { return false }
    return !["none", "stopped", "ended"].contains(state)
}

protocol PlaybackBackend: AnyObject {
    var kind: PlaybackBackendKind { get }
    var identity: AnyObject { get }
    func settleActiveTransition() throws
    func snapshot() throws -> PlaybackBackendSnapshot
    func beginHandoffQuiescence() throws -> PlaybackBackendSnapshot
    func cancelHandoffQuiescence(_ snapshot: PlaybackBackendSnapshot) throws
    func prepareSilently(_ snapshot: PlaybackBackendSnapshot) throws
    func restore(_ snapshot: PlaybackBackendSnapshot) throws
    func prepareActivation(_ snapshot: PlaybackBackendSnapshot) throws
    func stopAndMute() throws
    func suspendEventDeliveryForHandoff() throws
    func resumeEventDeliveryAfterHandoff(_ snapshot: PlaybackBackendSnapshot)
    func suspendControlSurface() throws
    func resumeControlSurface(_ snapshot: PlaybackBackendSnapshot)
    func activateInitialControlSurface()
    func relinquishExclusiveControlSurfaceBeforeCommit() throws
    func commitQueue(_ snapshot: PlaybackBackendSnapshot)
    func activateAfterCommit(_ snapshot: PlaybackBackendSnapshot)
    func reactivateAfterRollback(_ snapshot: PlaybackBackendSnapshot)
    func play() throws
    func pause()
    func seek(to position: Double) throws
    func startTransition(_ request: PlaybackTransitionRequest) throws
    func dispose() throws
}

extension PlaybackBackend {
    var identity: AnyObject { return self }
    func beginHandoffQuiescence() throws -> PlaybackBackendSnapshot { return try snapshot() }
    func cancelHandoffQuiescence(_ snapshot: PlaybackBackendSnapshot) throws {}
    func suspendEventDeliveryForHandoff() throws {}
    func resumeEventDeliveryAfterHandoff(_ snapshot: PlaybackBackendSnapshot) {
        resumeControlSurface(snapshot)
    }
    func suspendControlSurface() throws {}
    func resumeControlSurface(_ snapshot: PlaybackBackendSnapshot) {}
    func activateInitialControlSurface() {}
    func relinquishExclusiveControlSurfaceBeforeCommit() throws {}
    func prepareActivation(_ snapshot: PlaybackBackendSnapshot) throws {}
    func activateAfterCommit(_ snapshot: PlaybackBackendSnapshot) {}
    func reactivateAfterRollback(_ snapshot: PlaybackBackendSnapshot) {
        resumeControlSurface(snapshot)
    }
}

protocol PlaybackBackendFactory: AnyObject {
    func create(_ kind: PlaybackBackendKind) -> PlaybackBackend
}

final class PlaybackBackendAuthority {
    private struct Owner {
        let kind: PlaybackBackendKind
        let identity: ObjectIdentifier
    }

    private let lock = NSLock()
    private var owner: Owner?

    func publish(_ backend: PlaybackBackend?) {
        lock.lock()
        owner = backend.map { Owner(kind: $0.kind, identity: ObjectIdentifier($0.identity)) }
        lock.unlock()
    }

    func clear() {
        publish(nil)
    }

    func isAuthoritative(_ kind: PlaybackBackendKind, identity: AnyObject) -> Bool {
        return isAuthoritative(kind, identity: ObjectIdentifier(identity))
    }

    func isAuthoritative(_ kind: PlaybackBackendKind, identity: ObjectIdentifier) -> Bool {
        lock.lock()
        let result = owner?.kind == kind && owner?.identity == identity
        lock.unlock()
        return result
    }

    var currentKind: PlaybackBackendKind? {
        lock.lock()
        let result = owner?.kind
        lock.unlock()
        return result
    }

    var currentIdentity: ObjectIdentifier? {
        lock.lock()
        let result = owner?.identity
        lock.unlock()
        return result
    }
}

final class PlaybackTransitionGenerationSidecar {
    private let lock = NSLock()
    private var generation = 0

    func observe(_ observedGeneration: Int) -> Int {
        lock.lock()
        generation = max(generation, max(0, observedGeneration))
        let result = generation
        lock.unlock()
        return result
    }

    func restore(_ snapshotGeneration: Int) {
        _ = observe(snapshotGeneration)
    }

    var current: Int {
        lock.lock()
        let result = generation
        lock.unlock()
        return result
    }
}

final class PlaybackBackendCommandCompletion<Value> {
    private let lock = NSLock()
    private var resolved = false
    private let resolveOnce: (Result<Value, Error>) -> Void

    init(resolve: @escaping (Result<Value, Error>) -> Void) {
        resolveOnce = resolve
    }

    func resolve(_ result: Result<Value, Error>) {
        lock.lock()
        guard !resolved else {
            lock.unlock()
            return
        }
        resolved = true
        lock.unlock()
        resolveOnce(result)
    }
}

final class PlaybackBackendExclusiveCommandSlot<Value> {
    private let lock = NSLock()
    private var current: PlaybackBackendCommandCompletion<Value>?

    var isOccupied: Bool {
        lock.lock()
        let result = current != nil
        lock.unlock()
        return result
    }

    func isCurrent(_ completion: PlaybackBackendCommandCompletion<Value>) -> Bool {
        lock.lock()
        let result = current === completion
        lock.unlock()
        return result
    }

    func begin(
        resolve: @escaping (Result<Value, Error>) -> Void
    ) -> PlaybackBackendCommandCompletion<Value>? {
        lock.lock()
        guard current == nil else {
            lock.unlock()
            return nil
        }
        let completion = PlaybackBackendCommandCompletion<Value>(resolve: resolve)
        current = completion
        lock.unlock()
        return completion
    }

    func complete(
        _ completion: PlaybackBackendCommandCompletion<Value>,
        result: Result<Value, Error>
    ) {
        takeResolver(completion, result: result)?()
    }

    func takeResolver(
        _ completion: PlaybackBackendCommandCompletion<Value>,
        result: Result<Value, Error>
    ) -> (() -> Void)? {
        lock.lock()
        guard current === completion else {
            lock.unlock()
            return nil
        }
        current = nil
        lock.unlock()
        return { completion.resolve(result) }
    }

    func cancelCurrent(with error: Error) {
        takeCurrentResolver(result: .failure(error))?()
    }

    func takeCurrentResolver(result: Result<Value, Error>) -> (() -> Void)? {
        lock.lock()
        let completion = current
        current = nil
        lock.unlock()
        guard let completion else { return nil }
        return { completion.resolve(result) }
    }
}

final class PlaybackBackendEventToken {
    private enum State: Equatable {
        case pending
        case active
        case invalid
    }

    private let lock = NSLock()
    private var state = State.pending

    func activate() {
        lock.lock()
        if state == .pending { state = .active }
        lock.unlock()
    }

    func invalidate() {
        lock.lock()
        state = .invalid
        lock.unlock()
    }

    var acceptsDelivery: Bool {
        lock.lock()
        let result = state == .active
        lock.unlock()
        return result
    }
}

final class PlaybackBackendOperationTicket {
    fileprivate let generation: UInt64
    private let lock = NSLock()
    private var cancelled = false
    private let onCancel: (String) -> Void

    fileprivate init(generation: UInt64, onCancel: @escaping (String) -> Void) {
        self.generation = generation
        self.onCancel = onCancel
    }

    fileprivate func cancel(reason: String) {
        lock.lock()
        guard !cancelled else {
            lock.unlock()
            return
        }
        cancelled = true
        lock.unlock()
        onCancel(reason)
    }
}

final class PlaybackBackendOperationRegistry {
    private let lock = NSRecursiveLock()
    private var generation: UInt64 = 0
    private var current: PlaybackBackendOperationTicket?
    private var mutationDepth = 0
    private var afterMutationActions: [() -> Void] = []

    func begin(onCancel: @escaping (String) -> Void) -> PlaybackBackendOperationTicket {
        lock.lock()
        let previous = current
        generation &+= 1
        let ticket = PlaybackBackendOperationTicket(generation: generation, onCancel: onCancel)
        current = ticket
        lock.unlock()
        previous?.cancel(reason: "superseded")
        return ticket
    }

    func invalidateAll(reason: String) {
        lock.lock()
        let invalidated = current
        current = nil
        lock.unlock()
        invalidated?.cancel(reason: reason)
    }

    func isCurrent(_ ticket: PlaybackBackendOperationTicket) -> Bool {
        lock.lock()
        let result = current === ticket
        lock.unlock()
        return result
    }

    @discardableResult
    func performIfCurrent(
        _ ticket: PlaybackBackendOperationTicket,
        perform: () -> Void
    ) -> Bool {
        lock.lock()
        guard current === ticket else {
            lock.unlock()
            return false
        }
        mutationDepth += 1
        perform()
        mutationDepth -= 1
        let actions = drainAfterMutationActionsIfNeeded()
        lock.unlock()
        actions.forEach { $0() }
        return true
    }

    @discardableResult
    func complete(
        _ ticket: PlaybackBackendOperationTicket,
        perform: () -> Void = {}
    ) -> Bool {
        lock.lock()
        guard current === ticket else {
            lock.unlock()
            return false
        }
        current = nil
        mutationDepth += 1
        perform()
        mutationDepth -= 1
        let actions = drainAfterMutationActionsIfNeeded()
        lock.unlock()
        actions.forEach { $0() }
        return true
    }

    /// Runs `action` only after the outermost registry mutation has released its lock.
    /// This keeps synchronous engine callbacks from invoking command completions while
    /// a registry mutation is still in progress.
    func performAfterCurrentMutation(_ action: @escaping () -> Void) {
        lock.lock()
        guard mutationDepth > 0 else {
            lock.unlock()
            action()
            return
        }
        afterMutationActions.append(action)
        lock.unlock()
    }

    func finish(_ ticket: PlaybackBackendOperationTicket) {
        _ = complete(ticket)
    }

    private func drainAfterMutationActionsIfNeeded() -> [() -> Void] {
        guard mutationDepth == 0 else { return [] }
        let actions = afterMutationActions
        afterMutationActions.removeAll()
        return actions
    }
}

final class PlaybackBackendQueueState<Item> {
    private let lock = NSLock()
    private var pendingValues: [Item]
    private var authoritativeValues: [Item]

    init(_ initial: [Item] = []) {
        pendingValues = initial
        authoritativeValues = initial
    }

    func captureAuthoritative(_ values: [Item]) {
        lock.lock()
        authoritativeValues = values
        lock.unlock()
    }

    func stage(_ values: [Item]) {
        lock.lock()
        pendingValues = values
        lock.unlock()
    }

    var pending: [Item] {
        lock.lock()
        let result = pendingValues
        lock.unlock()
        return result
    }

    var authoritative: [Item] {
        lock.lock()
        let result = authoritativeValues
        lock.unlock()
        return result
    }

    @discardableResult
    func commit() -> [Item] {
        lock.lock()
        authoritativeValues = pendingValues
        let result = authoritativeValues
        lock.unlock()
        return result
    }

    func rollback() -> [Item] {
        lock.lock()
        pendingValues = authoritativeValues
        let result = authoritativeValues
        lock.unlock()
        return result
    }
}

final class PlaybackBackendFacade {
    static let maximumPreparationAttempts = 8

    private struct VersionedSnapshot {
        let snapshot: PlaybackBackendSnapshot
        let version: UInt64
    }

    private enum CommitDecision {
        case readyForHandoff
        case stale
        case wait(DispatchSemaphore)
        case failed(Error)
    }

    private let admissionQueue = DispatchQueue(label: "com.doublesymmetry.trackplayer.playback-backend.admission")
    private let swapQueue = DispatchQueue(label: "com.doublesymmetry.trackplayer.playback-backend.swap")
    private let cleanupDiagnosticQueue = DispatchQueue(
        label: "com.doublesymmetry.trackplayer.playback-backend.cleanup-diagnostic"
    )
    private let factory: PlaybackBackendFactory
    private let authority: PlaybackBackendAuthority
    private let onCleanupDiagnostic: (PlaybackBackendCleanupDiagnostic) -> Void
    private let backendLock = NSLock()
    private var backend: PlaybackBackend
    private var nextOperationID = 0
    private var commandVersion: UInt64 = 0
    private var activeCommandLeases = 0
    private var leaseDrainWaiters: [DispatchSemaphore] = []
    private var physicalHandoffActive = false
    private var pendingCommandAdmissions: [() -> Void] = []

    init(
        initial: PlaybackBackend,
        factory: PlaybackBackendFactory,
        authority: PlaybackBackendAuthority = PlaybackBackendAuthority(),
        onCleanupDiagnostic: @escaping (PlaybackBackendCleanupDiagnostic) -> Void = { _ in }
    ) {
        backend = initial
        self.factory = factory
        self.authority = authority
        self.onCleanupDiagnostic = onCleanupDiagnostic
        authority.publish(initial)
        initial.activateInitialControlSurface()
    }

    var currentBackend: PlaybackBackend {
        backendLock.lock()
        let result = backend
        backendLock.unlock()
        return result
    }

    func withCurrentBackendAsync<Value>(
        timeout: TimeInterval = 30,
        _ operation: @escaping (
            PlaybackBackend,
            @escaping (Result<Value, Error>) -> Void
        ) throws -> Void,
        completion: @escaping (Result<Value, Error>) -> Void
    ) {
        // Kept for source compatibility. A native command is never reported as
        // timed out while it can still mutate a backend; its lease ends only
        // when the native operation resolves or is explicitly cancelled.
        _ = timeout
        admissionQueue.async {
            self.admitCommand(operation, completion: completion)
        }
    }

    func withCurrentBackendRead<Value>(
        _ operation: @escaping (PlaybackBackend) throws -> Value,
        completion: @escaping (Result<Value, Error>) -> Void
    ) {
        admissionQueue.async {
            self.admitRead(operation, completion: completion)
        }
    }

    func setPlaybackBackend(
        _ kind: PlaybackBackendKind,
        completion: @escaping (Result<PlaybackBackendTransactionResult, Error>) -> Void
    ) {
        swapQueue.async {
            self.nextOperationID += 1
            let operationID = self.nextOperationID

            do {
                let sameTarget: PlaybackBackend? = self.admissionQueue.sync {
                    let previous = self.backend
                    guard previous.kind == kind else { return nil }
                    return previous
                }
                if let sameTarget {
                    let snapshot = try self.captureSameTargetSnapshot(of: sameTarget)
                    completion(.success(PlaybackBackendTransactionResult(
                        backend: kind,
                        operationID: operationID,
                        snapshot: snapshot
                    )))
                    return
                }

                let previous = self.admissionQueue.sync { self.backend }
                for _ in 0..<Self.maximumPreparationAttempts {
                    let captured = try self.captureVersionedSnapshot(of: previous)
                    let replacement = self.factory.create(kind)
                    do {
                        try replacement.prepareSilently(captured.snapshot)
                        try replacement.restore(captured.snapshot)
                        try replacement.prepareActivation(captured.snapshot)
                    } catch {
                        self.cleanupUncommitted(replacement)
                        completion(.failure(error))
                        return
                    }

                    var admissionWaitCount = 0
                    while true {
                        let decision = self.admissionQueue.sync {
                            guard self.backend === previous else {
                                return CommitDecision.failed(self.busyError())
                            }
                            guard self.activeCommandLeases == 0 else {
                                let waiter = DispatchSemaphore(value: 0)
                                self.leaseDrainWaiters.append(waiter)
                                return CommitDecision.wait(waiter)
                            }
                            guard self.commandVersion == captured.version else {
                                return CommitDecision.stale
                            }

                            self.physicalHandoffActive = true
                            return CommitDecision.readyForHandoff
                        }

                        switch decision {
                        case .wait(let waiter):
                            admissionWaitCount += 1
                            waiter.wait()
                            if admissionWaitCount >= Self.maximumPreparationAttempts {
                                self.cleanupUncommitted(replacement)
                                completion(.failure(self.busyError()))
                                return
                            }
                            continue
                        case .stale:
                            self.cleanupUncommitted(replacement)
                        case .failed(let error):
                            self.cleanupUncommitted(replacement)
                            completion(.failure(error))
                            return
                        case .readyForHandoff:
                            var eventDeliverySuspended = false
                            var quiescenceStarted = false
                            var finalSnapshot: PlaybackBackendSnapshot?
                            do {
                                // From this point until finishPhysicalHandoff(), new commands
                                // are queued. Physical playback and its public event surface are
                                // therefore quarantined while the final snapshot is frozen.
                                eventDeliverySuspended = true
                                try previous.suspendEventDeliveryForHandoff()
                                quiescenceStarted = true
                                let quiescedSnapshot = try previous.beginHandoffQuiescence()
                                finalSnapshot = quiescedSnapshot

                                // Re-read the old backend's live queue and playback state. Both
                                // may have advanced naturally while the candidate was warming up.
                                try replacement.prepareSilently(quiescedSnapshot)
                                try replacement.restore(quiescedSnapshot)
                                try replacement.prepareActivation(quiescedSnapshot)
                                try previous.suspendControlSurface()
                                try previous.relinquishExclusiveControlSurfaceBeforeCommit()

                                let commitResult: Result<Void, Error> = self.admissionQueue.sync {
                                    guard self.physicalHandoffActive,
                                          self.backend === previous,
                                          self.activeCommandLeases == 0,
                                          self.commandVersion == captured.version else {
                                        return .failure(self.busyError())
                                    }
                                    replacement.commitQueue(quiescedSnapshot)
                                    self.backendLock.lock()
                                    self.backend = replacement
                                    self.backendLock.unlock()
                                    self.authority.publish(replacement)
                                    return .success(())
                                }
                                try commitResult.get()

                                replacement.activateAfterCommit(quiescedSnapshot)
                                self.finishPhysicalHandoff()
                                completion(.success(PlaybackBackendTransactionResult(
                                    backend: kind,
                                    operationID: operationID,
                                    snapshot: quiescedSnapshot
                                )))
                                self.disposeCommittedBackend(previous)
                                return
                            } catch {
                                var completionError = error
                                self.cleanupUncommitted(replacement)
                                let rollbackSnapshot = finalSnapshot ??
                                    (try? previous.snapshot()) ?? captured.snapshot
                                if quiescenceStarted {
                                    do {
                                        try previous.cancelHandoffQuiescence(rollbackSnapshot)
                                    } catch {
                                        completionError = self.rollbackFailedError()
                                    }
                                }
                                if eventDeliverySuspended {
                                    previous.resumeEventDeliveryAfterHandoff(rollbackSnapshot)
                                }
                                self.finishPhysicalHandoff()
                                completion(.failure(completionError))
                                return
                            }
                        }
                        break
                    }
                }

                completion(.failure(self.busyError()))
            } catch {
                completion(.failure(error))
            }
        }
    }

    private func admitCommand<Value>(
        _ operation: @escaping (
            PlaybackBackend,
            @escaping (Result<Value, Error>) -> Void
        ) throws -> Void,
        completion: @escaping (Result<Value, Error>) -> Void
    ) {
        if physicalHandoffActive {
            pendingCommandAdmissions.append { [weak self] in
                self?.admitCommand(operation, completion: completion)
            }
            return
        }

        let capturedBackend = backend
        commandVersion &+= 1
        activeCommandLeases += 1
        let commandCompletion = PlaybackBackendCommandCompletion<Value> { result in
            self.admissionQueue.async {
                self.activeCommandLeases -= 1
                if self.activeCommandLeases == 0 {
                    let waiters = self.leaseDrainWaiters
                    self.leaseDrainWaiters.removeAll()
                    waiters.forEach { $0.signal() }
                }
                completion(result)
            }
        }
        do {
            try operation(capturedBackend, commandCompletion.resolve)
        } catch {
            commandCompletion.resolve(.failure(error))
        }
    }

    private func admitRead<Value>(
        _ operation: @escaping (PlaybackBackend) throws -> Value,
        completion: @escaping (Result<Value, Error>) -> Void
    ) {
        if physicalHandoffActive {
            pendingCommandAdmissions.append { [weak self] in
                self?.admitRead(operation, completion: completion)
            }
            return
        }

        let capturedBackend = backend
        activeCommandLeases += 1
        let result = Result { try operation(capturedBackend) }
        activeCommandLeases -= 1
        if activeCommandLeases == 0 {
            let waiters = leaseDrainWaiters
            leaseDrainWaiters.removeAll()
            waiters.forEach { $0.signal() }
        }
        completion(result)
    }

    private func finishPhysicalHandoff() {
        admissionQueue.sync {
            physicalHandoffActive = false
            let admissions = pendingCommandAdmissions
            pendingCommandAdmissions.removeAll()
            admissions.forEach { admission in
                admissionQueue.async(execute: admission)
            }
        }
    }

    private func captureSameTargetSnapshot(
        of expectedBackend: PlaybackBackend
    ) throws -> PlaybackBackendSnapshot {
        for _ in 0..<Self.maximumPreparationAttempts {
            let decision: (Result<PlaybackBackendSnapshot, Error>?, DispatchSemaphore?) = try admissionQueue.sync {
                guard backend === expectedBackend else {
                    return (.failure(busyError()), nil)
                }
                guard activeCommandLeases == 0 else {
                    let waiter = DispatchSemaphore(value: 0)
                    leaseDrainWaiters.append(waiter)
                    return (nil, waiter)
                }
                return (.success(try expectedBackend.snapshot()), nil)
            }
            if let result = decision.0 { return try result.get() }
            decision.1!.wait()
        }
        throw busyError()
    }

    private func captureVersionedSnapshot(
        of expectedBackend: PlaybackBackend
    ) throws -> VersionedSnapshot {
        for _ in 0..<Self.maximumPreparationAttempts {
            let decision: (Result<VersionedSnapshot, Error>?, DispatchSemaphore?) = try admissionQueue.sync {
                guard backend === expectedBackend else {
                    return (.failure(busyError()), nil)
                }
                try expectedBackend.settleActiveTransition()
                guard activeCommandLeases == 0 else {
                    let waiter = DispatchSemaphore(value: 0)
                    leaseDrainWaiters.append(waiter)
                    return (nil, waiter)
                }
                return (.success(VersionedSnapshot(
                    snapshot: try expectedBackend.snapshot(),
                    version: commandVersion
                )), nil)
            }

            if let capture = decision.0 {
                return try capture.get()
            }
            decision.1!.wait()
        }
        throw busyError()
    }

    private func cleanupUncommitted(_ replacement: PlaybackBackend) {
        try? replacement.stopAndMute()
        try? replacement.dispose()
    }

    private func disposeCommittedBackend(_ previous: PlaybackBackend) {
        let observer = onCleanupDiagnostic
        cleanupDiagnosticQueue.async {
            do {
                try previous.dispose()
            } catch {
                observer(.disposalFailed)
            }
        }
    }

    private func busyError() -> Error {
        return NSError(
            domain: "RNTrackPlayer.PlaybackBackend",
            code: 3,
            userInfo: [
                NSLocalizedDescriptionKey: "The playback backend remained busy while preparing a replacement.",
                "code": "playback_backend_busy"
            ]
        )
    }

    private func rollbackFailedError() -> Error {
        return NSError(
            domain: "RNTrackPlayer.PlaybackBackend",
            code: 4,
            userInfo: [
                NSLocalizedDescriptionKey:
                    "The previous playback backend could not be resumed after a failed handoff.",
                "code": "playback_backend_rollback_failed"
            ]
        )
    }
}

// MARK: - Light start (DJE-268)

/// Every new preparation of an adaptive (HLS) track starts on its lightest quality, then AVPlayer
/// chooses by the measured network: the same rule as Android (LightStart.kt), in both playback
/// modes (owner's choices of 2026-12-10: "light then climb", then "every start that is not
/// preloaded starts light, not only the first").
///
/// Why: the start segments the proxy prepares during the press are the lightest quality (96k).
/// Once AVPlayer has measured a good network it starts the next track straight in 192k: it then
/// waits for two heavy segments and throws the prepared light ones away, about +1 s to the sound on
/// a weak 4G link without a ceiling (2026-12-10).
///
/// The rule: a new item gets a peak bit rate of 1 bit/s (below every quality, so AVPlayer takes the
/// lowest one). An item being started (its AVPlayer is asked to play: rate above 0) keeps it until
/// it plays; Android found that ending earlier makes the player re-plan before the first sound. A
/// preloaded item (not asked to play yet) keeps it until it plays or has asked for `startSegments`
/// media segments (the setupPlayer option `lightStartSegments`, 2 by default: the segments the
/// proxy predicts), so it does not fill its buffer with them. Then the peak is lifted (0, no limit:
/// the proxy's master already holds only the qualities the listener's ceiling allows) and AVPlayer
/// climbs at its own pace.
let lightStartSegmentsDefault = 2

/// The `lightStartSegments` option: nil when it is not a whole number of at least 1 (booleans
/// refused), so the default is kept. Android reads it the same way (MusicService).
func lightStartSegmentsOption(_ value: Any?) -> Int? {
    guard let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID() else { return nil }
    let count = number.doubleValue
    guard count.isFinite, count >= 1, count < Double(Int32.max) else { return nil }
    return Int(count)
}

/// The app's `lightStartSegments`, taken at setupPlayer only (a setup constant on both phones, as
/// on Android where it is built into each player's track selector). Locked because the module's
/// queue writes it and the players (main) read it at every new item.
final class LightStartSetting {
    private let lock = NSLock()
    private var value = lightStartSegmentsDefault

    var segments: Int {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    /// Takes a valid `lightStartSegments` from the setup options; any other value keeps the default.
    func apply(_ options: [String: Any]) {
        guard let count = lightStartSegmentsOption(options["lightStartSegments"]) else { return }
        lock.lock()
        value = count
        lock.unlock()
    }
}

/// Whether an item is still starting: true from its creation until it plays, or, while it is not
/// asked to play (a preload), until it has asked for `startSegments` media segments; then false for
/// good. Android's StartPhase has the same rule.
struct LightStartPhase {
    let startSegments: Int
    private(set) var light = true

    init(startSegments: Int) {
        self.startSegments = max(1, startSegments)
    }

    /// Returns true when this call ends the start (the caller then lifts the peak once).
    mutating func update(mediaRequests: Int, playing: Bool, playAsked: Bool = false) -> Bool {
        guard light else { return false }
        if playing || (!playAsked && mediaRequests >= startSegments) {
            light = false
            return true
        }
        return false
    }
}

/// Applies the light start to one AVPlayerItem. Main thread only (its KVO hops to main).
final class IOSLightStart {
    /// Below every quality, so AVPlayer takes the lowest one (Android: START_BITRATE_ESTIMATE).
    static let startPeakBitRate: Double = 1

    private weak var item: AVPlayerItem?
    private var phase: LightStartPhase
    private var loadObservation: NSKeyValueObservation?
    private let playAsked: () -> Bool
    private let log: (String) -> Void

    /// `playAsked`: whether the item's AVPlayer is asked to play (Android: playWhenReady).
    init(item: AVPlayerItem, startSegments: Int, playAsked: @escaping () -> Bool = { false }, log: @escaping (String) -> Void) {
        self.item = item
        self.phase = LightStartPhase(startSegments: startSegments)
        self.playAsked = playAsked
        self.log = log
        item.preferredPeakBitRate = Self.startPeakBitRate
        // Each loaded range comes with the segment requests behind it in the access log.
        loadObservation = item.observe(\.loadedTimeRanges, options: [.new]) { [weak self] _, _ in
            DispatchQueue.main.async { self?.check(playing: false) }
        }
    }

    deinit {
        loadObservation?.invalidate()
        // Dropped while still light (backend disposed, item replaced): never leave an item that may
        // still play capped at the lightest quality.
        if phase.light, let item = item {
            item.preferredPeakBitRate = 0
            log("light_start lifted reason=dropped")
        }
    }

    var isLight: Bool { phase.light }

    /// The item this light start applies to (nil once it is gone).
    var watchedItem: AVPlayerItem? { item }

    /// The item started playing: the start is over.
    func played() {
        check(playing: true)
    }

    private func check(playing: Bool) {
        guard let item = item else { return }
        let requests = item.accessLog()?.events.reduce(0) { $0 + max(0, $1.numberOfMediaRequests) } ?? 0
        guard phase.update(mediaRequests: requests, playing: playing, playAsked: playAsked()) else { return }
        loadObservation?.invalidate()
        loadObservation = nil
        item.preferredPeakBitRate = 0
        log("light_start lifted reason=\(playing ? "playing" : "segments") segments=\(requests)")
    }

    /// The AVPlayer inside a SwiftAudioEx 1.1.0 AudioPlayer (standard mode, IOSStandardLightStart):
    /// `wrapper` (on AudioPlayer, found on the class chain since the source is a subclass), then
    /// `avPlayer` on that wrapper, read through Mirror, which needs no access level. Kept here,
    /// without SwiftAudioEx types, so the unit tests (which do not link SwiftAudioEx) can check it.
    static func avPlayer(inAudioPlayer source: AnyObject) -> AVPlayer? {
        guard let wrapper = child(named: "wrapper", in: Mirror(reflecting: source)) else { return nil }
        return child(named: "avPlayer", in: Mirror(reflecting: wrapper)) as? AVPlayer
    }

    private static func child(named label: String, in mirror: Mirror) -> Any? {
        var next: Mirror? = mirror
        while let current = next {
            if let found = current.children.first(where: { $0.label == label }) {
                return found.value
            }
            next = current.superclassMirror
        }
        return nil
    }
}

// MARK: - Stall watchdog (`stallStopMs`)

/// The option that turns the stall watchdog on, its default (off) and the error code it reports:
/// the same strings and default as Android (StallWatchdog.kt).
let stallStopOptionKey = "stallStopMs"
let stallStopDefaultMs = 0
let stallStopErrorCode = "playback_stalled"

/// Stops a play that has gone too long without sound (`stallStopMs`), on the native side.
///
/// Why: the phone can have a network while our servers stop answering. The player then waits
/// with nothing to play, and the fan hears silence with no message. Dan chose "stop and tell"
/// (DJE-268, 2026-12-26): after the configured wait the player pauses and reports
/// `stallStopErrorCode`, which the app shows as "Connectez-vous à Internet". Native, because JS
/// timers do not run while the app is in the background.
///
/// Same rules and numbers as Android's StallWatchdog (see its comment for the reasons):
/// - it watches progress, not published states: the module samples (wants to play, state, track
///   index, position) and the wait is "the fan wants to play, a track is active, and the position
///   has not moved" (the crossfade player keeps publishing "playing" while one engine stalls);
/// - sound, a seek, a skip or a pause start the count again, and so does any backend command
///   (a new queue at the same index and position is another play);
/// - a call or another app holding the audio (remote-duck paused) is not a stall;
/// - before stopping, the caller checks `isStillStuck` in the same backend step as the pause;
/// - off until the app sets `stallStopMs` (0); the delay is read at every sample (rule 13).
///
/// Not thread-safe: the module uses it on the main queue only (`isStillStuck` reads no state).
final class StallWatchdog {
    struct Sample: Equatable {
        var wantsToPlay: Bool
        /// `State` raw value of the player's own state.
        var state: String
        var index: Int
        var positionMs: Int
        /// The module's count of backend commands run: any command (a new queue, a play, a
        /// skip...) makes it another play, even at the same index and position.
        var commandGeneration: Int
        /// A call or another app holds the audio (remote-duck paused): silence is expected.
        var interrupted: Bool
    }

    /// States in which a fan who wants to play should hear sound (`State` raw values). "error"
    /// is one: a play that failed while the fan still wants it is silence with no message (servers
    /// that stop answering; Djeeloo device check 2, 2026-12-27). Same set as Android's.
    static let activeStates: Set<String> = ["loading", "buffering", "ready", "playing", "error"]
    /// Less than this between two samples is not sound (rounding of a still player). Small, so
    /// slow playback still counts: at rate 0.1 a 250 ms sample moves 25 ms (Codex on PR 28).
    static let moveToleranceMs = 10
    static let minSampleMs = 250
    static let maxSampleMs = 1_000

    private let stallStopMs: () -> Int
    private var stuckSince: Int?
    private var stuckAt: Sample?

    /// Whether a wait is being timed (for tests and logs).
    var isTiming: Bool { stuckSince != nil }

    init(stallStopMs: @escaping () -> Int) {
        self.stallStopMs = stallStopMs
    }

    /// How often the module samples: often enough to stop within a quarter of the delay.
    func sampleEveryMs() -> Int {
        min(max(stallStopMs() / 4, Self.minSampleMs), Self.maxSampleMs)
    }

    /// Takes one sample at `nowMs`. Returns true when the play has been stuck for the whole delay:
    /// the caller then stops it (after `isStillStuck`). The wait starts again after a stop.
    func onSample(nowMs: Int, _ sample: Sample) -> Bool {
        let delayMs = stallStopMs()
        guard delayMs > 0, waits(sample) else {
            reset()
            return false
        }
        guard let previous = stuckAt, !moved(from: previous, to: sample) else {
            stuckSince = nowMs
            stuckAt = sample
            return false
        }
        if nowMs - (stuckSince ?? nowMs) < delayMs { return false }
        reset()
        return true
    }

    /// Whether `now` is still the stuck play that `onSample` reported (same track, same place).
    func isStillStuck(_ stuck: Sample, now: Sample) -> Bool {
        waits(now) && !moved(from: stuck, to: now)
    }

    func reset() {
        stuckSince = nil
        stuckAt = nil
    }

    private func waits(_ sample: Sample) -> Bool {
        sample.wantsToPlay && !sample.interrupted && Self.activeStates.contains(sample.state)
    }

    private func moved(from: Sample, to: Sample) -> Bool {
        from.commandGeneration != to.commandGeneration || from.index != to.index
            || abs(to.positionMs - from.positionMs) >= Self.moveToleranceMs
    }
}

/// The module's count of backend commands run, bumped on the facade's queues and read when the
/// stall watchdog samples, so it is locked.
final class CommandGeneration {
    private let lock = NSLock()
    private var count = 0

    var value: Int {
        lock.lock()
        defer { lock.unlock() }
        return count
    }

    func bump() {
        lock.lock()
        count += 1
        lock.unlock()
    }
}

/// Whether a call or another app holds the audio, written by the interruption handler and read
/// when the stall watchdog samples, so it is locked.
final class AudioInterruptionFlag {
    private let lock = NSLock()
    private var interrupted = false

    var value: Bool {
        get { lock.lock(); defer { lock.unlock() }; return interrupted }
        set { lock.lock(); interrupted = newValue; lock.unlock() }
    }
}
