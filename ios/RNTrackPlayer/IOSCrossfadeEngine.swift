//
//  IOSCrossfadeEngine.swift
//  RNTrackPlayer
//

import AVFoundation
import Foundation
import QuartzCore

#if RNTP_E2E_PROBES
enum IOSPlaybackE2EProbe {
    static func finite(_ value: Double) -> Any {
        value.isFinite ? value as Any : NSNull()
    }
}
#endif

enum IOSPlaybackLog {
    static func log(_ message: String) {
        let time = CACurrentMediaTime()
        print("[XF-ORCH][\(String(format: "%.6f", time))] \(message)")
    }
}

enum IOSCrossfadeEngineState {
    case idle
    case loading
    case ready
    case playing
    case paused
    case ended
    case failed
}

final class IOSCrossfadeEngine {
#if RNTP_E2E_PROBES
    let e2eIdentity = UUID().uuidString
    private final class WeakEngine {
        weak var value: IOSCrossfadeEngine?
        init(_ value: IOSCrossfadeEngine) { self.value = value }
    }
    private static let e2eRegistryLock = NSLock()
    private static var e2eRegistry: [String: WeakEngine] = [:]

    /// Includes retained engines from former backends, not just current A/B.
    /// Copy weak entries under the registry lock; inspect AVPlayer only on main
    /// and after releasing that lock. Reading never creates or resets an engine.
    static func e2eLiveSnapshots() -> [[String: Any]] {
        precondition(Thread.isMainThread)
        e2eRegistryLock.lock()
        let engines = e2eRegistry.values.compactMap(\.value)
        e2eRegistryLock.unlock()
        return engines.sorted { $0.e2eIdentity < $1.e2eIdentity }.map { $0.e2eSnapshot() }
    }

    func e2eSnapshot() -> [String: Any] {
        precondition(Thread.isMainThread)
        let status: Any
        switch player.timeControlStatus {
        case .paused: status = "paused"
        case .waitingToPlayAtSpecifiedRate: status = "waiting"
        case .playing: status = "playing"
        @unknown default: status = NSNull()
        }
        return [
            "id": e2eIdentity,
            "generation": generation,
            "state": String(describing: state),
            "volume": IOSPlaybackE2EProbe.finite(Double(player.volume)),
            "observedRate": IOSPlaybackE2EProbe.finite(Double(player.rate)),
            "timeControlStatus": status,
            "position": IOSPlaybackE2EProbe.finite(player.currentTime().seconds),
            "duration": player.currentItem.map { IOSPlaybackE2EProbe.finite($0.duration.seconds) } ?? NSNull(),
            "currentItemPresent": player.currentItem != nil
        ]
    }
#endif
    /// How long a track may take to become ready (`prepareTimeoutMs` option, 5000 ms by default).
    /// Read at every load, so a new value from the app applies to the next load at once.
    var prepareTimeoutMs: () -> Int = { prepareTimeoutDefaultMs }
    /// How long playback may take to start after `play` (`playStartTimeoutMs`, 8000 ms by
    /// default). Read at every play, so a new value from the app applies to the next one at once.
    var playStartTimeoutMs: () -> Int = { playStartTimeoutDefaultMs }
    /// How much audio (s) a track needs before it starts (`playBuffer`, 2.5 s by default, as on
    /// Android). Read at every load.
    var playBufferSeconds: () -> Double = { playBufferDefaultSeconds }
    /// How many start segments of a new item come in its lightest quality (`lightStartSegments`,
    /// 2 by default, as on Android). Read at every load.
    var lightStartSegments: () -> Int = { lightStartSegmentsDefault }
    /// How far ahead AVPlayer buffers once a track plays: the value this engine always used.
    static let playingForwardBufferSeconds: Double = 6
    /// AVPlayer reads a forward buffer of 0 as "choose for me", which buffers more, not less: a
    /// `playBuffer` of 0 asks for this smallest positive value instead.
    static let smallestStartBufferSeconds: Double = 0.1

    /// The forward buffer an item loads with: the app's `playBuffer`, at least the smallest one.
    static func startForwardBufferSeconds(playBuffer: Double) -> Double {
        return max(playBuffer, smallestStartBufferSeconds)
    }
    private let player = AVPlayer()

    /// Whether a song is loaded at all (a reset leaves none). The orchestrator reads it to load
    /// the song before a seek when a stop emptied this engine.
    var holdsItem: Bool { player.currentItem != nil }
    private var pendingAsset: AVURLAsset?
    /// The current item's light start (IOSLightStart, PlaybackBackend.swift): lowest quality until
    /// it plays or has its start segments.
    private var lightStart: IOSLightStart?
    private var itemStatusObservation: NSKeyValueObservation?
    private var timeControlObservation: NSKeyValueObservation?
    /// Watches for the first `.playing` after a start to switch the item to its playing buffer.
    private var startSettleObservation: NSKeyValueObservation?
    /// Called on main each time this engine's AVPlayer `timeControlStatus` changes (it starts,
    /// waits or stops really playing), so the orchestrator can tell the lock
    /// screen at once. A play is fire-and-forget: right after it, or after a seek, AVPlayer is often
    /// still waiting, and the lock screen, told rate 0 then, froze its clock and bar until another
    /// event (Dan's iPhone, 2026-12-31: a scrub on the lock screen froze the counter every other time).
    /// Every change is passed on, with no dedupe here: a dedupe that re-reads the state later could
    /// swallow a quick playing-waiting-playing and leave rate 0 (review of fork PR 43); the module
    /// already merges Now Playing updates within one main-queue turn.
    var onPlayingChange: ((IOSCrossfadeEngine) -> Void)?
    private var playingObservation: NSKeyValueObservation?
    private var timeoutWorkItem: DispatchWorkItem?
    private var generation = 0
    private let name: String
    private(set) var state: IOSCrossfadeEngineState = .idle
    /// The source failure of the current load (the asset is not playable, the item failed), kept
    /// until the next load or reset. A timeout or a cancelled seek is not one: Android's engine
    /// keeps only ExoPlayer's own error too.
    private var loadFailure: Error?
    /// The token of `observeBoundary`, removed with `clearBoundary`.
    private var boundaryObserver: Any?
    /// Counts the boundaries set, so a callback only clears its own observer.
    private var boundaryId = 0

    init(name: String = "engine") {
        self.name = name
        // Start rule (same on Android): a track starts once `playBuffer` seconds have arrived, not
        // when AVPlayer judges it "likely to keep up" (which waited for two 4 s segments). Each
        // load asks only for the start buffer until ready and turns the wait off until the first
        // `.playing`, so a stall later in the song is still handled by AVPlayer (`settleAfterStart`).
        player.automaticallyWaitsToMinimizeStalling = false
        player.actionAtItemEnd = .pause
        player.volume = 0
        playingObservation = player.observe(\.timeControlStatus, options: [.new]) { [weak self] _, _ in
            DispatchQueue.main.async {
                guard let self = self else { return }
                self.onPlayingChange?(self)
            }
        }
#if RNTP_E2E_PROBES
        Self.e2eRegistryLock.lock()
        Self.e2eRegistry[e2eIdentity] = WeakEngine(self)
        Self.e2eRegistryLock.unlock()
#endif
    }

#if RNTP_E2E_PROBES
    deinit {
        Self.e2eRegistryLock.lock()
        Self.e2eRegistry.removeValue(forKey: e2eIdentity)
        Self.e2eRegistryLock.unlock()
    }
#endif

    var volume: Float {
        get { player.volume }
        set { player.volume = newValue }
    }

    var currentTime: Double {
        let seconds = player.currentTime().seconds
        return seconds.isFinite ? seconds : 0
    }

    var duration: Double {
        guard let item = player.currentItem else { return 0 }
        let seconds = item.duration.seconds
        return seconds.isFinite ? seconds : 0
    }

    var bufferedPosition: Double {
        guard let range = player.currentItem?.loadedTimeRanges.last?.timeRangeValue else {
            return currentTime
        }
        let end = range.start.seconds + range.duration.seconds
        return end.isFinite ? end : currentTime
    }

    var isReady: Bool {
        return player.currentItem?.status == .readyToPlay
    }

    /// Why the song this engine holds cannot play: a load that failed (an expired link answers
    /// 403, DJE-304), or an item that failed later, mid-play (its status observation ends once the
    /// item is ready, so the status is read here). Nil while nothing failed. The orchestrator
    /// reports it to JS once per load (`failureLoad`), as the standard player does.
    var failure: Error? {
        if let loadFailure { return loadFailure }
        guard let item = player.currentItem, item.status == .failed else { return nil }
        return item.error ?? NSError(
            domain: "RNTP-Crossfade",
            code: 4,
            userInfo: [NSLocalizedDescriptionKey: "Crossfade engine item failed."]
        )
    }

    /// Changes at every load and reset: tells one failure from the next one of the same engine.
    var failureLoad: Int { generation }

    /// The current item's forward buffer (s), nil without an item: the start buffer while it
    /// loads, then `playingForwardBufferSeconds` once ready. Read by tests of the start rule.
    var forwardBufferSeconds: Double? {
        return player.currentItem?.preferredForwardBufferDuration
    }

    /// The forward buffer the last item was loaded with (the start buffer). Read by tests.
    private(set) var loadForwardBufferSeconds: Double?

    /// Whether AVPlayer waits to minimize stalling: off from each load until the track plays.
    var waitsToMinimizeStalling: Bool {
        return player.automaticallyWaitsToMinimizeStalling
    }

    var isPlaying: Bool {
        return player.timeControlStatus == .playing && player.rate > 0
    }

    var rate: Float {
        get { return player.rate }
        set {
            if player.rate > 0 {
                player.rate = max(newValue, 0.1)
            }
        }
    }

    var timeControlStatus: AVPlayer.TimeControlStatus {
        return player.timeControlStatus
    }

    func setVolume(_ volume: Float) {
        player.volume = max(0, min(1, volume))
    }

    func prepare(track: Track, position: Double, completion: @escaping (Result<Void, Error>) -> Void) {
        IOSPlaybackLog.log("\(name) prepare start title=\(track.title ?? "unknown") position=\(position)")
        reset()
        generation += 1
        state = .loading
        let currentGeneration = generation
        let asset = AVURLAsset(url: track.url.value, options: track.getAssetOptions())
        pendingAsset = asset
        // One time budget for the asset stage and the item wait, counted from here like Android's
        // prepare (the seek and preroll after it keep their own waits). The asset stage used to
        // have no limit, and a stuck `playable` load once kept a preview loading ~13 s before the
        // item's own 5 s even started (DJE-350).
        let deadline = DispatchTime.now() + .milliseconds(prepareTimeoutMs())
        var assetStageTimedOut = false
        // Declared before the work item so both paths can compare the shared timeout slot with it;
        // each path sets it to nil, which also breaks the item -> closure -> item reference (the
        // asset callback always comes, `cancelLoading` included, so a cancelled item is freed too).
        var assetTimeout: DispatchWorkItem?
        let assetTimeoutWork = DispatchWorkItem { [weak self] in
            defer { assetTimeout = nil }
            guard let self = self, self.generation == currentGeneration else { return }
            assetStageTimedOut = true
            if self.timeoutWorkItem === assetTimeout { self.timeoutWorkItem = nil }
            self.pendingAsset?.cancelLoading()
            self.pendingAsset = nil
            self.state = .failed
            IOSPlaybackLog.log("\(self.name) asset ready timeout")
            completion(.failure(NSError(
                domain: "RNTP-Crossfade",
                code: 5,
                userInfo: [NSLocalizedDescriptionKey: "Crossfade engine did not become ready."]
            )))
        }
        assetTimeout = assetTimeoutWork
        timeoutWorkItem = assetTimeoutWork
        DispatchQueue.main.asyncAfter(deadline: deadline, execute: assetTimeoutWork)

        asset.loadValuesAsynchronously(forKeys: ["playable"]) { [weak self] in
            DispatchQueue.main.async {
                assetTimeout = nil
                guard let self = self, self.generation == currentGeneration, !assetStageTimedOut else { return }
                assetTimeoutWork.cancel()
                // The slot is shared with other waits: only clear it when it still holds this one.
                if self.timeoutWorkItem === assetTimeoutWork { self.timeoutWorkItem = nil }
                IOSPlaybackLog.log("\(self.name) asset loaded")

                var assetError: NSError?
                let status = asset.statusOfValue(forKey: "playable", error: &assetError)
                guard status == .loaded, asset.isPlayable else {
                    self.state = .failed
                    let failure: Error = assetError ?? NSError(
                        domain: "RNTP-Crossfade",
                        code: 1,
                        userInfo: [NSLocalizedDescriptionKey: "Crossfade asset is not playable."]
                    )
                    self.loadFailure = failure
                    IOSPlaybackLog.log("\(self.name) prepare failed playable status=\(status.rawValue)")
                    completion(.failure(failure))
                    return
                }

                let item = AVPlayerItem(asset: asset)
                // Every new item starts on its lightest quality, then climbs (DJE-268).
                let engineName = self.name
                self.lightStart = IOSLightStart(
                    item: item,
                    startSegments: self.lightStartSegments(),
                    playAsked: { [weak self] in (self?.player.rate ?? 0) > 0 }
                ) { line in
                    IOSPlaybackLog.log("\(engineName) \(line)")
                }
                // Until it is ready, the item only asks for the start buffer: AVPlayer reports the
                // item ready once that much has arrived instead of filling its playing buffer.
                item.preferredForwardBufferDuration = Self.startForwardBufferSeconds(playBuffer: self.playBufferSeconds())
                self.loadForwardBufferSeconds = item.preferredForwardBufferDuration
                self.player.automaticallyWaitsToMinimizeStalling = false
                item.canUseNetworkResourcesForLiveStreamingWhilePaused = true
                self.pendingAsset = nil
                self.player.replaceCurrentItem(with: item)
                self.player.volume = 0

                self.waitForReadyItem(item: item, generation: currentGeneration, deadline: deadline) { [weak self] result in
                    guard let self = self, self.generation == currentGeneration else { return }
                    switch result {
                    case .failure(let error):
                        completion(.failure(error))
                    case .success:
                        self.seek(to: position) { [weak self] seekResult in
                            guard let self = self, self.generation == currentGeneration else { return }
                            switch seekResult {
                            case .failure(let error):
                                self.state = .failed
                                IOSPlaybackLog.log("\(self.name) seek failed during prepare error=\(error.localizedDescription)")
                                completion(.failure(error))
                            case .success:
                                self.preroll(generation: currentGeneration) { result in
                                    if case .success = result {
                                        // Readiness came on the start buffer; from here the item
                                        // fills its playing buffer, so a standby track waiting for
                                        // its crossfade preloads as much as before.
                                        item.preferredForwardBufferDuration = Self.playingForwardBufferSeconds
                                        self.state = .ready
                                        IOSPlaybackLog.log("\(self.name) prepare end duration=\(self.duration) buffered=\(self.bufferedPosition)")
                                    }
                                    completion(result)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    func seek(to position: Double, completion: ((Result<Void, Error>) -> Void)? = nil) {
        let currentGeneration = generation
        let time = CMTime(seconds: max(0, position), preferredTimescale: 1000)
        let tolerance = CMTime(seconds: 0.05, preferredTimescale: 1000)
        IOSPlaybackLog.log("\(name) seek to=\(max(0, position))")
        player.seek(to: time, toleranceBefore: tolerance, toleranceAfter: tolerance) { [weak self] finished in
            DispatchQueue.main.async {
                guard let self = self, self.generation == currentGeneration else { return }
                guard finished else {
                    self.state = .failed
                    completion?(.failure(NSError(
                        domain: "RNTP-Crossfade",
                        code: 3,
                        userInfo: [NSLocalizedDescriptionKey: "Crossfade engine seek failed."]
                    )))
                    return
                }
                completion?(.success(()))
            }
        }
    }

    func play(
        rate: Float,
        completion: @escaping (Result<Void, Error>) -> Void
    ) {
        let currentGeneration = generation
        IOSPlaybackLog.log("\(name) play rate=\(rate) volume=\(player.volume)")
        player.playImmediately(atRate: max(rate, 0.1))
        settleAfterStart(generation: currentGeneration)
        waitForPlaying(generation: currentGeneration, timeoutMs: playStartTimeoutMs(), completion: completion)
    }

    func play(rate: Float = 1) {
        IOSPlaybackLog.log("\(name) play fire-and-forget rate=\(rate) volume=\(player.volume)")
        player.playImmediately(atRate: max(rate, 0.1))
        settleAfterStart(generation: generation)
        state = .playing
    }

    /// Once the track really plays, gives it back AVPlayer's stall protection (wait until likely
    /// to keep up after a stall). Done on the first `.playing` rather than at `play`, because with
    /// the wait on AVPlayer would hold the start for its own buffer.
    private func settleAfterStart(generation: Int) {
        startSettleObservation?.invalidate()
        startSettleObservation = nil
        if player.timeControlStatus == .playing {
            settleStallWait()
            return
        }
        startSettleObservation = player.observe(\.timeControlStatus, options: [.new]) { [weak self] observedPlayer, _ in
            DispatchQueue.main.async {
                guard let self = self, self.generation == generation, self.startSettleObservation != nil else { return }
                if observedPlayer.timeControlStatus == .playing {
                    self.settleStallWait()
                }
            }
        }
    }

    private func settleStallWait() {
        startSettleObservation?.invalidate()
        startSettleObservation = nil
        player.automaticallyWaitsToMinimizeStalling = true
        IOSPlaybackLog.log("\(name) started, stall wait on")
        lightStart?.played()
        // Time to first sound (DJE-268): the same marker as Android's audio_playout_start
        // (AndroidCrossfadeEngine), in wall-clock ms. On iOS the sound follows the first .playing
        // within a few ms, so this stands for the real sound. It is taken on main after the KVO
        // .playing, so it includes that hop; Android's is ExoPlayer's own playout estimate.
        IOSPlaybackLog.log("audio_playout_start engine=\(name) startMs=\(Int64(Date().timeIntervalSince1970 * 1000))")
    }

    /// One callback at a position of the current item (`addBoundaryTimeObserver`, on main), which
    /// AVPlayer calls when playback crosses it, to the ms, where a poll would be late by its period
    /// (the seamless advance, IOSPlaybackOrchestrator). A new one, a load or a reset removes the
    /// last one. A seek over the position does not call it (AVPlayer's rule).
    func observeBoundary(at seconds: Double, _ block: @escaping () -> Void) {
        clearBoundary()
        let time = CMTime(seconds: max(0, seconds), preferredTimescale: 1000)
        let currentGeneration = generation
        boundaryId &+= 1
        let mine = boundaryId
        boundaryObserver = player.addBoundaryTimeObserver(forTimes: [NSValue(time: time)], queue: .main) { [weak self] in
            // Only its own observer: a newer one set in between is left alone.
            guard let self, self.generation == currentGeneration, self.boundaryId == mine,
                  self.boundaryObserver != nil else { return }
            self.clearBoundary()
            block()
        }
    }

    func clearBoundary() {
        guard let observer = boundaryObserver else { return }
        boundaryObserver = nil
        player.removeTimeObserver(observer)
    }

    func pause() {
        IOSPlaybackLog.log("\(name) pause")
        player.pause()
        if state == .playing {
            state = .paused
        }
    }

    func stop() {
        IOSPlaybackLog.log("\(name) stop")
        player.pause()
        player.seek(to: .zero)
        state = .idle
    }

    func reset() {
        IOSPlaybackLog.log("\(name) reset")
        generation += 1
        loadFailure = nil
        clearBoundary()
        itemStatusObservation?.invalidate()
        itemStatusObservation = nil
        timeControlObservation?.invalidate()
        timeControlObservation = nil
        startSettleObservation?.invalidate()
        startSettleObservation = nil
        timeoutWorkItem?.cancel()
        timeoutWorkItem = nil
        pendingAsset?.cancelLoading()
        pendingAsset = nil
        player.pause()
        player.replaceCurrentItem(with: nil)
        player.volume = 0
        state = .idle
    }

    private func preroll(
        generation: Int,
        completion: @escaping (Result<Void, Error>) -> Void
    ) {
        player.preroll(atRate: 1) { [weak self] _ in
            DispatchQueue.main.async {
                guard let self = self, self.generation == generation else { return }
                IOSPlaybackLog.log("\(self.name) preroll complete")
                completion(.success(()))
            }
        }
    }

    private func waitForReadyItem(
        item: AVPlayerItem,
        generation: Int,
        deadline: DispatchTime,
        completion: @escaping (Result<Void, Error>) -> Void
    ) {
        var didComplete = false

        func finish(_ result: Result<Void, Error>) {
            guard !didComplete else { return }
            didComplete = true
            self.itemStatusObservation?.invalidate()
            self.itemStatusObservation = nil
            self.timeoutWorkItem?.cancel()
            self.timeoutWorkItem = nil
            completion(result)
        }

        itemStatusObservation = item.observe(\.status, options: [.initial, .new]) { [weak self] observedItem, _ in
            DispatchQueue.main.async {
                guard let self = self, self.generation == generation else { return }
                switch observedItem.status {
                case .readyToPlay:
                    self.state = .ready
                    IOSPlaybackLog.log("\(self.name) item ready")
                    finish(.success(()))
                case .failed:
                    self.state = .failed
                    self.loadFailure = observedItem.error
                    IOSPlaybackLog.log("\(self.name) item failed error=\(observedItem.error?.localizedDescription ?? "unknown")")
                    finish(.failure(observedItem.error ?? NSError(
                        domain: "RNTP-Crossfade",
                        code: 4,
                        userInfo: [NSLocalizedDescriptionKey: "Crossfade engine item failed."]
                    )))
                default:
                    break
                }
            }
        }

        let timeout = DispatchWorkItem { [weak self] in
            guard let self = self, self.generation == generation else { return }
            self.state = .failed
            IOSPlaybackLog.log("\(self.name) item ready timeout")
            finish(.failure(NSError(
                domain: "RNTP-Crossfade",
                code: 5,
                userInfo: [NSLocalizedDescriptionKey: "Crossfade engine did not become ready."]
            )))
        }
        timeoutWorkItem = timeout
        // The rest of the budget `prepare` started, not a fresh one: the asset stage already used part of it.
        DispatchQueue.main.asyncAfter(deadline: deadline, execute: timeout)
    }

    private func waitForPlaying(
        generation: Int,
        timeoutMs: Int,
        completion: @escaping (Result<Void, Error>) -> Void
    ) {
        var didComplete = false

        func finish(_ result: Result<Void, Error>) {
            guard !didComplete else { return }
            didComplete = true
            self.timeControlObservation?.invalidate()
            self.timeControlObservation = nil
            self.timeoutWorkItem?.cancel()
            self.timeoutWorkItem = nil
            completion(result)
        }

        if player.timeControlStatus == .playing {
            state = .playing
            finish(.success(()))
            return
        }

        timeControlObservation = player.observe(\.timeControlStatus, options: [.new]) { [weak self] observedPlayer, _ in
            DispatchQueue.main.async {
                guard let self = self, self.generation == generation else { return }
                if observedPlayer.timeControlStatus == .playing {
                    self.state = .playing
                    IOSPlaybackLog.log("\(self.name) playing")
                    finish(.success(()))
                }
            }
        }

        let timeout = DispatchWorkItem { [weak self] in
            guard let self = self, self.generation == generation else { return }
            self.state = .failed
            IOSPlaybackLog.log("\(self.name) playing timeout status=\(self.player.timeControlStatus.rawValue) waitingReason=\(self.player.reasonForWaitingToPlay?.rawValue ?? "none") itemError=\(self.player.currentItem?.error?.localizedDescription ?? "none")")
            finish(.failure(NSError(
                domain: "RNTP-Crossfade",
                code: 6,
                userInfo: [NSLocalizedDescriptionKey: "Crossfade engine did not start playing."]
            )))
        }
        timeoutWorkItem = timeout
        DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(timeoutMs), execute: timeout)
    }
}
