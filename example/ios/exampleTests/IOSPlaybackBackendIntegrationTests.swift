import XCTest
import AVFoundation
import MediaPlayer
import Network
import React
@testable import SwiftAudioEx
@testable import react_native_track_player

final class IOSPlaybackBackendIntegrationTests: XCTestCase {
    // These tests run in the private RNTP integration host with RNTP_E2E_PROBES
    // enabled for its Pods. The production module exposes no additional API.
    func test_legacyLifecycleReportsCrossfadeForPingPongBackend() throws {
        let module = makeE2EProbeModule(crossfade: false)

        let lifecycle = awaitBackendSwap(module, config: [
            "type": "pingPong",
            "engineMode": "orchestratedDualEngine",
        ])

        XCTAssertEqual(lifecycle?["backend"] as? String, "crossfade")
    }

    func test_e2eLifecycleProbeIsReadOnlyAndRetiredEnginesAreSilentAfterModeSwitch() throws {
        let module = makeE2EProbeModule(crossfade: false)
        let empty = try awaitE2EProbe(module)
        assertE2EProbeShape(empty)
        XCTAssertEqual(empty["backendKind"] as? String, "standard")
        let standard = try XCTUnwrap(e2eEngines(empty).first)
        // SwiftAudioEx exposes configured volume/rate, not its AVPlayer. A
        // Standard observation must not manufacture physical playing evidence.
        XCTAssertTrue(standard["observedRate"] is NSNull)
        XCTAssertTrue(standard["timeControlStatus"] is NSNull)
        XCTAssertTrue(standard["currentItemPresent"] is NSNull)
        let again = try awaitE2EProbe(module)
        XCTAssertEqual(again["backendId"] as? String, empty["backendId"] as? String)
        XCTAssertEqual(again["generation"] as? Int, empty["generation"] as? Int)
        XCTAssertEqual(e2eEngines(again).first?["id"] as? String, standard["id"] as? String)
        XCTAssertTrue(standard["generation"] is NSNull)
        XCTAssertTrue(e2eEngines(again).first?["generation"] is NSNull)
        XCTAssertEqual(again["currentIndex"] as? Int, empty["currentIndex"] as? Int)
        XCTAssertTrue(e2eEngineIDs(again, live: true).isSubset(of: e2eEngineIDs(empty, live: true)), "Reading the probe created a crossfade engine")

        // Keep an engine outside the current backend alive. A registry built
        // only from current A/B would incorrectly omit this real AVPlayer.
        let witness = onMain { IOSCrossfadeEngine(name: "retained-probe-witness") }
        defer { withExtendedLifetime(witness) {} }
        let witnessed = try awaitE2EProbe(module)
        let witnessIDs = e2eEngineIDs(witnessed, live: true).subtracting(e2eEngineIDs(again, live: true))
        XCTAssertEqual(witnessIDs.count, 1)

        try addE2EProbeTracks(module)
        _ = awaitBackendSwap(module, config: ["type": "pingPong", "engineMode": "orchestratedDualEngine"])
        awaitE2ECommand("play") { module.play(resolve: $0, reject: $1) }
        let playing = try awaitE2EProbe(module) { probe in
            self.e2eEngines(probe).contains {
                self.e2eNumber($0, "observedRate") > 0 && self.e2eNumber($0, "volume") > 0 &&
                    $0["timeControlStatus"] as? String == "playing" && self.e2eNumber($0, "position") >= 0.25
            }
        }
        assertE2EProbeShape(playing)
        XCTAssertEqual(e2eEngines(playing).count, 2)
        let oldIDs = e2eEngineIDs(playing)
        XCTAssertEqual(oldIDs.count, 2)
        XCTAssertTrue(oldIDs.isSubset(of: e2eEngineIDs(playing, live: true)))

        _ = awaitBackendSwap(module, config: ["type": "standard"])
        let switched = try awaitE2EProbe(module) { probe in
            guard probe["backendKind"] as? String == "standard" else { return false }
            return self.e2eEngines(probe, live: true).filter {
                oldIDs.contains($0["id"] as? String ?? "")
            }.allSatisfy {
                self.e2eNumber($0, "observedRate") == 0 || self.e2eNumber($0, "volume") == 0
            }
        }
        assertE2EProbeShape(switched)
        XCTAssertNotEqual(switched["backendId"] as? String, playing["backendId"] as? String)
        XCTAssertNotEqual(switched["backendId"] as? String, empty["backendId"] as? String)
        XCTAssertEqual(switched["currentIndex"] as? Int, 0)
        XCTAssertTrue(witnessIDs.isSubset(of: e2eEngineIDs(switched, live: true)))
        // Missing weak entries prove release; remaining old entries must carry
        // an actual silent rate or volume. Absence never means disposed=true.
        XCTAssertNil(switched["disposed"])
    }

    func test_e2eLifecycleProbeObservesRealABOverlapProgressAndPauseBoth() throws {
        let module = makeE2EProbeModule(crossfade: true)
        assertE2EProbeShape(try awaitE2EProbe(module))
        try addE2EProbeTracks(module)
        awaitE2ECommand("play") { module.play(resolve: $0, reject: $1) }
        awaitE2ECommand("crossFadePrepare") { module.crossFadePrepare(previous: false, seekTo: 0, resolve: $0, reject: $1) }
        let terminal = expectation(description: "pause cancels the admitted crossfade")
        onMain {
            module.crossFade(fadeDuration: 8_000, fadeInterval: 50, fadeToVolume: 1, waitUntil: 0,
                resolve: { _ in XCTFail("Crossfade completed before the test paused its real overlap"); terminal.fulfill() },
                reject: { code, _, error in
                    XCTAssertEqual(code, "crossfade_failed")
                    XCTAssertEqual((error as NSError?)?.userInfo["code"] as? String, "crossfade_cancelled")
                    terminal.fulfill()
                })
        }
        let overlap = try awaitE2EProbe(module) { probe in
            let engines = self.e2eEngines(probe)
            return engines.count == 2 && engines.allSatisfy {
                self.e2eNumber($0, "observedRate") > 0 && self.e2eNumber($0, "volume") > 0.1 &&
                    $0["timeControlStatus"] as? String == "playing" && $0["currentItemPresent"] as? Bool == true
            }
        }
        let initialPositions = e2eEngines(overlap).reduce(into: [String: Double]()) {
            $0[$1["id"] as? String ?? ""] = e2eNumber($1, "position")
        }
        XCTAssertEqual(initialPositions.count, 2)
        XCTAssertEqual(overlap["activeEngineIndex"] as? Int, 0)
        XCTAssertEqual(overlap["standbyEngineIndex"] as? Int, 1)
        let advanced = try awaitE2EProbe(module, timeout: 5) { probe in
            let engines = self.e2eEngines(probe)
            return engines.count == 2 && engines.allSatisfy {
                guard let start = initialPositions[$0["id"] as? String ?? ""] else { return false }
                return self.e2eNumber($0, "position") >= start + 2 &&
                    self.e2eNumber($0, "observedRate") > 0 && self.e2eNumber($0, "volume") > 0 &&
                    $0["timeControlStatus"] as? String == "playing"
            }
        }
        XCTAssertEqual(e2eEngineIDs(advanced), e2eEngineIDs(overlap))
        awaitE2ECommand("pause") { module.pause(resolve: $0, reject: $1) }
        wait(for: [terminal], timeout: 5)
        let paused = try awaitE2EProbe(module) { probe in
            let engines = self.e2eEngines(probe)
            return engines.count == 2 && engines.allSatisfy {
                self.e2eNumber($0, "observedRate") == 0 && $0["timeControlStatus"] as? String == "paused"
            }
        }
        let activeID = try XCTUnwrap(paused["activeEngineId"] as? String, "Paused probe: \(paused)")
        let standbyID = try XCTUnwrap(paused["standbyEngineId"] as? String, "Paused probe: \(paused)")
        XCTAssertNotEqual(activeID, standbyID, "Paused probe: \(paused)")
        XCTAssertEqual(e2eEngineIDs(paused), e2eEngineIDs(overlap), "Paused probe: \(paused)")
        let pausedPositions = e2eEngines(paused).reduce(into: [String: Double]()) {
            if $1["currentItemPresent"] as? Bool == true {
                $0[$1["id"] as? String ?? ""] = e2eNumber($1, "position")
            }
        }
        XCTAssertTrue(pausedPositions[activeID]?.isFinite == true, "Active item position is unavailable: \(paused)")
        let stableUntil = ProcessInfo.processInfo.systemUptime + 2
        _ = try awaitE2EProbe(module, timeout: 4) { probe in
            let evidence = "Paused probe: \(probe)"
            let engines = self.e2eEngines(probe)
            XCTAssertEqual(engines.count, 2, evidence)
            XCTAssertEqual(self.e2eEngineIDs(probe), self.e2eEngineIDs(overlap), evidence)
            XCTAssertEqual(probe["activeEngineId"] as? String, activeID, evidence)
            XCTAssertEqual(probe["standbyEngineId"] as? String, standbyID, evidence)
            for engine in engines {
                let id = engine["id"] as? String ?? ""
                XCTAssertEqual(self.e2eNumber(engine, "observedRate"), 0, evidence)
                XCTAssertEqual(engine["timeControlStatus"] as? String, "paused", evidence)
                if engine["currentItemPresent"] as? Bool == false {
                    // Pause deliberately releases the outgoing standby item.
                    // Its position may be null; its identity and silence may not.
                    XCTAssertEqual(id, standbyID, evidence)
                    XCTAssertEqual(self.e2eNumber(engine, "volume"), 0, evidence)
                } else {
                    XCTAssertEqual(engine["currentItemPresent"] as? Bool, true, evidence)
                    let position = self.e2eNumber(engine, "position")
                    let start = pausedPositions[id] ?? .nan
                    XCTAssertTrue(position.isFinite && start.isFinite, evidence)
                    XCTAssertLessThanOrEqual(abs(position - start), 0.25, evidence)
                }
            }
            return ProcessInfo.processInfo.systemUptime >= stableUntil
        }
    }

    func test_manualCrossfadeStartsAnAlreadyScheduledMatchingTransitionImmediately() throws {
        let module = makeE2EProbeModule(crossfade: true)
        try addE2EProbeTracks(module)
        awaitE2ECommand("play") { module.play(resolve: $0, reject: $1) }
        awaitE2ECommand("crossFadePrepare") { module.crossFadePrepare(previous: false, seekTo: 0, resolve: $0, reject: $1) }

        let scheduledTerminal = expectation(description: "scheduled crossfade is cancelled during cleanup")
        onMain {
            module.crossFade(fadeDuration: 2_000, fadeInterval: 50, fadeToVolume: 1, waitUntil: 20_000,
                resolve: { _ in XCTFail("scheduled crossfade completed before cleanup") },
                reject: { _, _, _ in scheduledTerminal.fulfill() })
        }
        _ = try awaitE2EProbe(module) { probe in
            self.e2eEngines(probe).count == 2 && self.e2eEngines(probe).allSatisfy {
                $0["currentItemPresent"] as? Bool == true
            }
        }

        let manual = expectation(description: "manual crossfade is admitted")
        let manualResult = ObjectBox<Result<Void, Error>>()
        onMain {
            module.crossFade(fadeDuration: 2_000, fadeInterval: 50, fadeToVolume: 1, waitUntil: 0,
                resolve: { _ in manualResult.value = .success(()); manual.fulfill() },
                reject: { _, _, error in manualResult.value = .failure(error ?? NSError(domain: "test", code: 1)); manual.fulfill() })
        }
        wait(for: [manual], timeout: 5)
        XCTAssertNoThrow(try XCTUnwrap(manualResult.value).get())

        let overlap = try awaitE2EProbe(module) { probe in
            self.e2eEngines(probe).count == 2 && self.e2eEngines(probe).allSatisfy {
                self.e2eNumber($0, "observedRate") > 0 && $0["currentItemPresent"] as? Bool == true
            }
        }
        XCTAssertEqual(e2eEngines(overlap).count, 2)
        awaitE2ECommand("pause") { module.pause(resolve: $0, reject: $1) }
        wait(for: [scheduledTerminal], timeout: 5)
    }

    func test_standardRemovalDeduplicatesOriginalIndexes() throws {
        try assertRemovalContract(pingPong: false, invalid: false)
    }

    func test_pingPongRemovalDeduplicatesOriginalIndexes() throws {
        try assertRemovalContract(pingPong: true, invalid: false)
    }

    func test_standardRemovalRejectsInvalidBatchBeforeMutation() throws {
        try assertRemovalContract(pingPong: false, invalid: true)
    }

    func test_pingPongRemovalRejectsInvalidBatchBeforeMutation() throws {
        try assertRemovalContract(pingPong: true, invalid: true)
    }

    /// The shared SwiftAudioEx player used to receive the ping-pong queue, which made it
    /// load the current track on its own muted AVPlayer (a second download of the
    /// playlist, key and first segments). Every queue edit must now leave it empty, keep
    /// SwiftAudioEx's bounds errors, and trim upcoming tracks after the track the
    /// orchestrator plays.
    func test_pingPongQueueEditsNeverLoadTheSharedPlayer() throws {
        let url = try bundledAudioURL()
        let tracks = ["ghost-a", "ghost-b", "ghost-c"].map {
            makeTrack(id: $0, url: url, duration: 28.2)
        }
        try onMain {
            let player = QueuedAudioPlayer()
            let orchestrator = IOSPlaybackOrchestrator()
            let backend = PingPongPlaybackBackend(
                player: player, orchestrator: orchestrator,
                transitionGenerationSidecar: PlaybackTransitionGenerationSidecar(),
                onCommitted: { _, _ in }, onActivated: { _ in },
                onDisposed: { _, _ in }, initiallyAuthoritative: true,
                incomingQueueProvider: { [] }
            )
            defer { try? backend.dispose() }
            let ids = { backend.queue.map(playbackBackendTrackID) }

            try backend.replaceQueue([tracks[0], tracks[2]])
            try backend.add([tracks[1]], at: 1)
            XCTAssertEqual(ids(), ["ghost-a", "ghost-b", "ghost-c"])
            // No active track yet (queue set, never played): nothing is upcoming.
            XCTAssertEqual(orchestrator.currentIndex, -1)
            backend.removeUpcomingTracks()
            XCTAssertEqual(ids(), ["ghost-a", "ghost-b", "ghost-c"])
            XCTAssertThrowsError(try backend.add([tracks[0]], at: 4))
            XCTAssertThrowsError(try backend.add([tracks[0]], at: -1))
            try backend.move(from: 0, to: 9)
            XCTAssertEqual(ids(), ["ghost-b", "ghost-c", "ghost-a"])
            XCTAssertThrowsError(try backend.move(from: 3, to: 0))
            XCTAssertThrowsError(try backend.move(from: 0, to: -1))
            XCTAssertEqual(ids(), ["ghost-b", "ghost-c", "ghost-a"])

            orchestrator.replaceQueue(backend.queue, currentIndex: 1)
            backend.removeUpcomingTracks()
            XCTAssertEqual(ids(), ["ghost-b", "ghost-c"])
            XCTAssertEqual(orchestrator.queueSnapshot.map(playbackBackendTrackID), ids())
            // Stopped: the song stays the active one and the queue is kept, as with the standard
            // backend (state "stopped", play() starts the same song again). The tracks after it
            // are still upcoming, as on Android.
            orchestrator.replaceQueue(backend.queue + [tracks[0]], currentIndex: 0)
            backend.stop()
            XCTAssertEqual(orchestrator.currentIndex, 0)
            XCTAssertEqual(orchestrator.playbackState.rawValue, State.stopped.rawValue)
            backend.removeUpcomingTracks()
            XCTAssertEqual(ids(), ["ghost-b"])

            XCTAssertTrue(player.items.isEmpty, "The shared player must never hold the ping-pong queue")
            XCTAssertNil(player.currentItem, "The shared player must never load a ping-pong track")
            backend.clearQueue()
            XCTAssertTrue(ids().isEmpty)
        }
    }

    private func assertRemovalContract(pingPong: Bool, invalid: Bool) throws {
        let url = try bundledAudioURL()
        let tracks = ["removal-a", "removal-b", "removal-c"].map {
            makeTrack(id: $0, url: url, duration: 28.2)
        }
        try onMain {
            let player = QueuedAudioPlayer()
            // Ping-pong keeps its queue only in the orchestrator; the shared player
            // must stay empty so it never loads a silent duplicate of the track.
            if !pingPong { try player.add(items: tracks) }
            let backend: IOSPlaybackBackendRouting
            if pingPong {
                let orchestrator = IOSPlaybackOrchestrator()
                orchestrator.setQueue(tracks)
                backend = PingPongPlaybackBackend(
                    player: player, orchestrator: orchestrator,
                    transitionGenerationSidecar: PlaybackTransitionGenerationSidecar(),
                    onCommitted: { _, _ in }, onActivated: { _ in },
                    onDisposed: { _, _ in }, initiallyAuthoritative: true,
                    incomingQueueProvider: { player.items.compactMap { $0 as? Track } }
                )
            } else {
                backend = StandardPlaybackBackend(
                    player: player,
                    transitionGenerationSidecar: PlaybackTransitionGenerationSidecar(),
                    readinessTimeoutMs: { standardReadyTimeoutDefaultMs },
                    seekTimeoutMs: { standardSeekTimeoutDefaultMs },
                    automaticallyUpdateNowPlayingInfo: { false },
                    onCommitted: { _ in }, onActivated: { _ in },
                    onDisposed: { _ in }, initiallyAuthoritative: true,
                    queueProvider: { player.items.compactMap { $0 as? Track } }
                )
            }
            defer { try? backend.dispose(); player.stop(); player.clear() }
            let before = backend.queue.map(playbackBackendTrackID)
            if invalid {
                // Descending removal would delete index 2 before discovering -1.
                XCTAssertThrowsError(try backend.remove(at: [-1, 2]))
                XCTAssertEqual(backend.queue.map(playbackBackendTrackID), before)
                XCTAssertThrowsError(try backend.remove(at: [0, 3]))
                XCTAssertEqual(backend.queue.map(playbackBackendTrackID), before)
            } else {
                try backend.remove(at: [1, 1])
                XCTAssertEqual(backend.queue.map(playbackBackendTrackID), ["removal-a", "removal-c"])
                try backend.remove(at: [])
                XCTAssertEqual(backend.queue.map(playbackBackendTrackID), ["removal-a", "removal-c"])
            }
            if pingPong {
                XCTAssertTrue(player.items.isEmpty, "Ping-pong must not mirror its queue into the shared player")
            } else {
                XCTAssertEqual(player.items.compactMap { $0 as? Track }.map(playbackBackendTrackID), backend.queue.map(playbackBackendTrackID))
            }
            XCTAssertFalse(backend.publicPlayWhenReady)
        }
    }

    func test_realStandardSeekWaitsForActualNativeCompletionExactlyOnce() throws {
        let fixture = try makeStandardSeekFixture()
        let captured = expectation(description: "AVFoundation finished the retained seek")
        fixture.gate.didCapture = { seconds in if seconds == 5 { captured.fulfill() } }
        let completed = expectation(description: "standard seek completion")
        let results = StandardSeekResults()

        onMain {
            fixture.backend.seek(to: 5) { result in
                results.append(result)
                completed.fulfill()
            }
        }
        wait(for: [captured], timeout: 10)
        XCTAssertEqual(results.count, 0, "The command completed before its actual native seek callback was delivered")

        onMain { fixture.gate.releaseFirst(seconds: 5) }
        wait(for: [completed], timeout: 5)
        XCTAssertTrue(results.succeeded)

        // Re-delivery is an explicit callback fault injection, not another seek.
        onMain { fixture.player.AVWrapper(seekTo: 5, didFinish: true) }
        drainStandardSeekEvents(fixture.player)
        XCTAssertEqual(results.count, 1)
    }

    func test_realStandardSameIndexSkipWaitsForItsExplicitInitialTime() throws {
        let fixture = try makeStandardSeekFixture()
        let captured = expectation(description: "native skip position reached")
        fixture.gate.didCapture = { seconds in
            XCTAssertNotEqual(seconds, 0, "An explicit same-index skip emitted a redundant seek-to-zero callback")
            if seconds == 5 { captured.fulfill() }
        }
        let completed = expectation(description: "skip completion")
        let results = StandardSeekResults()

        onMain {
            fixture.backend.skip(to: 0, initialTime: 5) { result in
                results.append(result)
                completed.fulfill()
            }
        }
        wait(for: [captured], timeout: 10)
        XCTAssertEqual(results.count, 0, "skip(initialTime:) completed before the native position restore")
        XCTAssertFalse(fixture.gate.capturedSeconds.contains(0), "An explicit same-index skip must not issue a redundant seek to zero")

        onMain { fixture.gate.releaseFirst(seconds: 5) }
        wait(for: [completed], timeout: 5)
        drainStandardSeekEvents(fixture.player)
        XCTAssertFalse(fixture.gate.capturedSeconds.contains(0), "A late redundant seek-to-zero callback escaped the initial assertion")
        XCTAssertTrue(results.succeeded)
        XCTAssertEqual(onMain { fixture.backend.currentIndex }, 0)
    }

    func test_realStandardPauseCancelsPendingSeekAndLateCompletionCannotResume() throws {
        let fixture = try makeStandardSeekFixture()
        let captured = expectation(description: "native seek retained before pause")
        fixture.gate.didCapture = { seconds in if seconds == 5 { captured.fulfill() } }
        let results = StandardSeekResults()

        onMain {
            fixture.player.play()
            fixture.backend.seek(to: 5) { results.append($0) }
        }
        wait(for: [captured], timeout: 10)
        onMain { fixture.backend.pause() }
        XCTAssertEqual(results.count, 1)
        XCTAssertTrue(results.failed, "A real pause must invalidate the pending seek")
        XCTAssertFalse(onMain { fixture.backend.publicPlayWhenReady })

        onMain { fixture.gate.releaseFirst(seconds: 5) }
        drainStandardSeekEvents(fixture.player)
        XCTAssertEqual(results.count, 1)
        XCTAssertFalse(onMain { fixture.backend.publicPlayWhenReady }, "A late seek callback undid the explicit pause")
    }

    func test_realStandardReplacementDrainsOldSamePositionCallbackBeforeNewSeek() throws {
        let fixture = try makeStandardSeekFixture()
        let firstCaptured = expectation(description: "old item seek retained")
        fixture.gate.didCapture = { seconds in if seconds == 5 { firstCaptured.fulfill() } }
        let oldResults = StandardSeekResults()
        onMain { fixture.backend.seek(to: 5) { oldResults.append($0) } }
        wait(for: [firstCaptured], timeout: 10)

        let replacement = makeTrack(id: "replacement-same-position", url: try bundledAudioURL(), duration: 28.2)
        let secondCaptured = expectation(description: "replacement item seek retained")
        fixture.gate.didCapture = { seconds in if seconds == 5 { secondCaptured.fulfill() } }
        let newResults = StandardSeekResults()
        let newCompleted = expectation(description: "replacement seek completion")
        onMain {
            do {
                try fixture.backend.replaceQueue([replacement])
            } catch {
                XCTFail("Replacing the fixture queue failed: \(error)")
                return
            }
            fixture.backend.seek(to: 5) { result in
                newResults.append(result)
                newCompleted.fulfill()
            }
        }
        XCTAssertEqual(oldResults.count, 1)
        XCTAssertTrue(oldResults.failed, "Replacing the item must cancel its admitted seek")
        XCTAssertEqual(newResults.count, 0)

        // The SDK event carries only (seconds, didFinish): both operations use 5.
        // Releasing the OLD actual callback must never complete the NEW command.
        onMain { fixture.gate.releaseFirst(seconds: 5) }
        drainStandardSeekEvents(fixture.player)
        XCTAssertEqual(newResults.count, 0, "An old callback with the same target completed the new item's seek")
        wait(for: [secondCaptured], timeout: 10)

        onMain { fixture.gate.releaseFirst(seconds: 5) }
        wait(for: [newCompleted], timeout: 5)
        XCTAssertTrue(newResults.succeeded)
        XCTAssertEqual(oldResults.count, 1)
    }

    func test_realStandardDisposalCancelsPendingSeekExactlyOnce() throws {
        let fixture = try makeStandardSeekFixture()
        let captured = expectation(description: "native seek retained before disposal")
        fixture.gate.didCapture = { seconds in if seconds == 5 { captured.fulfill() } }
        let results = StandardSeekResults()
        onMain { fixture.backend.seek(to: 5) { results.append($0) } }
        wait(for: [captured], timeout: 10)

        onMain {
            do {
                try fixture.backend.dispose()
            } catch {
                XCTFail("Disposing the fixture backend failed: \(error)")
            }
        }
        XCTAssertEqual(results.count, 1)
        XCTAssertTrue(results.failed)
        onMain { fixture.gate.releaseFirst(seconds: 5) }
        drainStandardSeekEvents(fixture.player)
        XCTAssertEqual(results.count, 1)
    }

    func test_realStandardStopBeforeItemReadinessDoesNotLeakDeferredSeekIntoNextLoad() throws {
        let fixture = try makeStandardSeekFixture()
        let loadingTrack = makeTrack(id: "cancel-before-ready", url: try bundledAudioURL(), duration: 28.2)
        let nextTrack = makeTrack(id: "after-cancel-before-ready", url: try bundledAudioURL(), duration: 28.2)
        let cancelled = StandardSeekResults()
        let nextResult = StandardSeekResults()
        let captured = expectation(description: "only the new item's native seek is issued")
        fixture.gate.didCapture = { seconds in
            XCTAssertEqual(seconds, 7, "A cancelled pre-readiness seek escaped into a later load")
            if seconds == 7 { captured.fulfill() }
        }
        let completed = expectation(description: "new seek completes after its actual callback")
        onMain {
            fixture.backend.load(loadingTrack) { _ in }
            XCTAssertEqual(fixture.player.duration, 0, "Fixture must still have no native item in this main block")
            fixture.backend.seek(to: 5) { cancelled.append($0) }
            XCTAssertEqual(cancelled.count, 0)
            fixture.backend.stop()
            XCTAssertTrue(cancelled.failed)
            fixture.backend.load(nextTrack) { _ in }
            fixture.backend.seek(to: 7) {
                nextResult.append($0)
                completed.fulfill()
            }
        }
        wait(for: [captured], timeout: 10)
        XCTAssertEqual(nextResult.count, 0)
        onMain { fixture.gate.releaseFirst(seconds: 7) }
        wait(for: [completed], timeout: 5)
        drainStandardSeekEvents(fixture.player)
        XCTAssertTrue(nextResult.succeeded)
        XCTAssertEqual(cancelled.count, 1)
        XCTAssertEqual(fixture.gate.capturedSeconds, [7])
    }

    func test_realStandardFailedLoadSeekDoesNotQuarantineNextValidLoad() throws {
        let fixture = try makeStandardSeekFixture()
        let invalid = makeTrack(
            id: "missing-native-fixture",
            url: URL(fileURLWithPath: "/missing-rntp-fixture-\(UUID().uuidString).m4a"),
            duration: 28.2
        )
        let valid = makeTrack(id: "recovered-native-fixture", url: try bundledAudioURL(), duration: 28.2)
        let failed = expectation(description: "seek reports actual load failure")
        let failedResult = StandardSeekResults()
        onMain {
            fixture.backend.load(invalid) { _ in }
            fixture.backend.seek(to: 5) {
                failedResult.append($0)
                failed.fulfill()
            }
        }
        wait(for: [failed], timeout: 10)
        XCTAssertTrue(failedResult.failed)
        XCTAssertTrue(fixture.gate.capturedSeconds.isEmpty, "No SDK seek should have been emitted without a native item")

        let captured = expectation(description: "recovered item's native seek")
        fixture.gate.didCapture = { seconds in if seconds == 5 { captured.fulfill() } }
        let completed = expectation(description: "recovery seek completion")
        let recovered = StandardSeekResults()
        onMain {
            fixture.backend.load(valid) { _ in }
            fixture.backend.seek(to: 5) {
                recovered.append($0)
                completed.fulfill()
            }
        }
        wait(for: [captured], timeout: 10)
        XCTAssertEqual(recovered.count, 0)
        onMain { fixture.gate.releaseFirst(seconds: 5) }
        wait(for: [completed], timeout: 5)
        drainStandardSeekEvents(fixture.player)
        XCTAssertTrue(recovered.succeeded)
        XCTAssertEqual(failedResult.count, 1)
        XCTAssertEqual(fixture.gate.capturedSeconds, [5])
    }

    func test_realStandardSeekAfterStopLoadsSilentlyBeforeSubsequentPlay() throws {
        let fixture = try makeStandardSeekFixture()
        let originalTrack = try XCTUnwrap(onMain { fixture.player.currentItem as? Track })
        let nextTrack = makeTrack(id: "retained-after-stop-seek", url: try bundledAudioURL(), duration: 28.2)
        let results = StandardSeekResults()
        let completed = expectation(description: "seek after stop finishes without an external play or reload")
        fixture.gate.didCapture = { seconds in
            XCTAssertEqual(seconds, 5)
            XCTAssertEqual(results.count, 0, "The seek promise resolved before its actual callback")
            self.onMain {
                XCTAssertFalse(fixture.backend.publicPlayWhenReady, "Loading for a stopped seek must remain paused")
                fixture.gate.releaseFirst(seconds: 5)
            }
        }
        onMain {
            do {
                try fixture.backend.add([nextTrack], at: 1)
            } catch {
                XCTFail("Adding the second fixture track failed: \(error)")
                return
            }
            fixture.backend.stop()
            XCTAssertEqual(fixture.player.duration, 0)
            XCTAssertFalse(fixture.backend.publicPlayWhenReady)
            fixture.backend.seek(to: 5) {
                results.append($0)
                completed.fulfill()
            }
        }
        wait(for: [completed], timeout: 30)
        XCTAssertTrue(results.succeeded, "A stopped seek must load the native item instead of timing out while waiting for a later play")
        XCTAssertEqual(fixture.gate.capturedSeconds, [5])
        guard results.succeeded else { return }

        onMain {
            XCTAssertEqual(fixture.player.items.count, 2)
            XCTAssertTrue((fixture.player.items[0] as? Track) === originalTrack)
            XCTAssertTrue((fixture.player.items[1] as? Track) === nextTrack)
            XCTAssertEqual(fixture.backend.currentIndex, 0)
            XCTAssertEqual(fixture.backend.position, 5, accuracy: 0.25)
            XCTAssertFalse(fixture.backend.publicPlayWhenReady)
            fixture.backend.play { result in
                if case .failure(let error) = result { XCTFail("Play after the completed seek failed: \(error)") }
            }
            XCTAssertTrue(fixture.backend.publicPlayWhenReady)
        }

        let skipResults = StandardSeekResults()
        let skipCompleted = expectation(description: "same-index skip after a second stop finishes silently")
        fixture.gate.didCapture = { seconds in
            XCTAssertEqual(seconds, 6, "Reloading a stopped same-index skip must not issue an implicit seek")
            XCTAssertEqual(skipResults.count, 0, "The skip completed before its actual native callback")
            self.onMain {
                XCTAssertFalse(fixture.backend.publicPlayWhenReady)
                fixture.gate.releaseFirst(seconds: 6)
            }
        }
        onMain {
            fixture.backend.stop()
            XCTAssertEqual(fixture.player.duration, 0)
            fixture.backend.skip(to: 0, initialTime: 6) {
                skipResults.append($0)
                skipCompleted.fulfill()
            }
        }
        wait(for: [skipCompleted], timeout: 30)
        drainStandardSeekEvents(fixture.player)
        XCTAssertTrue(skipResults.succeeded)
        XCTAssertEqual(skipResults.count, 1)
        XCTAssertEqual(fixture.gate.capturedSeconds, [5, 6])
        onMain {
            XCTAssertEqual(fixture.player.items.count, 2)
            XCTAssertTrue((fixture.player.items[0] as? Track) === originalTrack)
            XCTAssertTrue((fixture.player.items[1] as? Track) === nextTrack)
            XCTAssertEqual(fixture.backend.currentIndex, 0)
            XCTAssertEqual(fixture.backend.position, 6, accuracy: 0.25)
            XCTAssertFalse(fixture.backend.publicPlayWhenReady)
        }
    }

    func test_iosPlaybackStateErrorContractUsesBackendReadLease() throws {
        let source = try sourceFile("ios/RNTrackPlayer/RNTrackPlayer.swift")
        let getter = source
            .substring(after: "public func getPlaybackState")
            .substring(before: "@objc(updateMetadataForTrack")
        let stateBody = source
            .substring(after: "state: State,")
            .substring(before: "// MARK: - QueuedAudioPlayer Event Handlers")

        XCTAssertTrue(getter.contains("$0.publicPlaybackError"))
        XCTAssertFalse(getter.contains("getPlaybackStateBodyKeyValues(state: $0.playbackState)"))
        XCTAssertTrue(stateBody.contains("error: IOSPlaybackErrorSnapshot? = nil"))
        XCTAssertTrue(stateBody.contains("if state == .error"))
        XCTAssertTrue(stateBody.contains("body[\"error\"]"))
    }

    func test_realRNTrackPlayerPreservesLoadedFixtureAcrossBackendRoundTrip() throws {
        let fixtureURL = try bundledAudioURL()
        let module: RNTrackPlayer = onMain {
            let module = RNTrackPlayer()
            module.setValue(RNTrackPlayerTestEventSink.shared, forKey: "callableJSModules")
            var setupResolved = false
            module.setupPlayer(
                config: ["crossfade": false, "autoUpdateMetadata": false],
                resolve: { _ in setupResolved = true },
                reject: rejecting("setupPlayer")
            )
            XCTAssertTrue(setupResolved)
            return module
        }

        let loaded = expectation(description: "load bundled audio")
        onMain {
            module.load(
                trackDict: [
                    "id": "bundled-pure-round-trip",
                    "url": fixtureURL.absoluteString,
                    "title": "Bundled pure fixture"
                ],
                resolve: { index in
                    XCTAssertEqual((index as? NSNumber)?.intValue, 0)
                    loaded.fulfill()
                },
                reject: rejecting("load", fulfilling: loaded)
            )
        }
        wait(for: [loaded], timeout: 10)

        let pingPong = awaitBackendSwap(
            module,
            config: [
                "type": "pingPong",
                "engineMode": "orchestratedDualEngine"
            ]
        )
        XCTAssertEqual(pingPong?["backend"] as? String, "crossfade")
        XCTAssertEqual((pingPong?["queueSize"] as? NSNumber)?.intValue, 1)
        XCTAssertEqual((pingPong?["activeTrackIndex"] as? NSNumber)?.intValue, 0)

        let standard = awaitBackendSwap(module, config: ["type": "standard"])
        XCTAssertEqual(standard?["backend"] as? String, "standard")
        XCTAssertEqual((standard?["queueSize"] as? NSNumber)?.intValue, 1)
        XCTAssertEqual((standard?["activeTrackIndex"] as? NSNumber)?.intValue, 0)

        var activeTrack: [String: Any]?
        let activeTrackRead = expectation(description: "read active track after round trip")
        onMain {
            module.getActiveTrack(
                resolve: {
                    activeTrack = $0 as? [String: Any]
                    activeTrackRead.fulfill()
                },
                reject: rejecting("getActiveTrack", fulfilling: activeTrackRead)
            )
        }
        wait(for: [activeTrackRead], timeout: 2)
        XCTAssertEqual(activeTrack?["id"] as? String, "bundled-pure-round-trip")

        let reset = expectation(description: "reset RNTrackPlayer")
        onMain {
            module.reset(
                resolve: { _ in reset.fulfill() },
                reject: rejecting("reset", fulfilling: reset)
            )
        }
        wait(for: [reset], timeout: 5)
    }

    func test_realStandardCandidateRestoresIdleNonemptyQueueWithoutActiveIndex() throws {
        let fixtureURL = try bundledAudioURL()
        let track = makeTrack(id: "nil-active-standard", url: fixtureURL, duration: 28.2)
        let player = QueuedAudioPlayer()
        let snapshot = PlaybackBackendSnapshot(
            queueIDs: ["nil-active-standard"],
            activeIndex: nil,
            activeTrackID: nil,
            position: 0,
            playWhenReady: false,
            volume: 0.7,
            rate: 1,
            repeatMode: SwiftAudioEx.RepeatMode.off.rawValue,
            transitionGeneration: 0
        )
        var committedCount = 0
        var activatedCount = 0
        let candidate = StandardPlaybackBackend(
            player: player,
            transitionGenerationSidecar: PlaybackTransitionGenerationSidecar(),
            readinessTimeoutMs: { standardReadyTimeoutDefaultMs },
            seekTimeoutMs: { standardSeekTimeoutDefaultMs },
            automaticallyUpdateNowPlayingInfo: { false },
            onCommitted: { _ in committedCount += 1 },
            onActivated: { _ in activatedCount += 1 },
            onDisposed: { _ in },
            incomingQueue: [track],
            queueProvider: { player.items.compactMap { $0 as? Track } }
        )

        try candidate.prepareSilently(snapshot)
        try candidate.restore(snapshot)
        try candidate.prepareActivation(snapshot)
        candidate.commitQueue(snapshot)
        candidate.activateAfterCommit(snapshot)

        XCTAssertEqual(player.items.count, 1)
        XCTAssertEqual(candidate.currentIndex, -1)
        XCTAssertFalse(candidate.publicPlayWhenReady)
        XCTAssertEqual(candidate.playbackState.rawValue, State.none.rawValue)
        XCTAssertEqual(committedCount, 1)
        XCTAssertEqual(activatedCount, 1)

        let appended = makeTrack(id: "nil-active-appended", url: fixtureURL, duration: 28.2)
        let third = makeTrack(id: "nil-active-third", url: fixtureURL, duration: 28.2)
        try candidate.add([appended, third], at: 1)
        XCTAssertEqual(candidate.currentIndex, -1)
        candidate.removeUpcomingTracks()
        XCTAssertEqual(candidate.queue.map(playbackBackendTrackID), [
            "nil-active-standard", "nil-active-appended", "nil-active-third"
        ])
        try candidate.replaceQueue([track])
        XCTAssertEqual(candidate.currentIndex, -1)
        try candidate.remove(at: [0])
        XCTAssertTrue(candidate.queue.isEmpty)
        try candidate.add([appended], at: 0)
        XCTAssertEqual(candidate.currentIndex, 0)

        try candidate.restore(snapshot)
        XCTAssertEqual(candidate.currentIndex, -1)
        try candidate.replaceQueue([])
        try candidate.add([appended], at: 0)
        XCTAssertEqual(candidate.currentIndex, 0)
    }

    func test_standardQueueMutationsDoNotCreateIdleSidecarWithoutRestoredSnapshot() throws {
        let fixtureURL = try bundledAudioURL()
        let first = makeTrack(id: "normal-add", url: fixtureURL, duration: 28.2)
        let replacement = makeTrack(id: "normal-replace", url: fixtureURL, duration: 28.2)
        let player = QueuedAudioPlayer()
        let backend = StandardPlaybackBackend(
            player: player,
            transitionGenerationSidecar: PlaybackTransitionGenerationSidecar(),
            readinessTimeoutMs: { standardReadyTimeoutDefaultMs },
            seekTimeoutMs: { standardSeekTimeoutDefaultMs },
            automaticallyUpdateNowPlayingInfo: { false },
            onCommitted: { _ in },
            onActivated: { _ in },
            onDisposed: { _ in },
            initiallyAuthoritative: true,
            queueProvider: { player.items.compactMap { $0 as? Track } }
        )

        try backend.add([first], at: 0)
        XCTAssertEqual(backend.currentIndex, 0)
        try backend.replaceQueue([replacement])
        XCTAssertEqual(backend.currentIndex, 0)
    }

    func test_realRNTrackPlayerFirstPlayFromRestoredStandardIdlePublishesCanonicalTrackAndRemoteAvailabilityOnce() throws {
        let recorder = RecordingEventObserver()
        EventEmitter.shared.onEmit = { [weak recorder] event, body in
            recorder?.record(event: event, body: body)
        }
        defer { EventEmitter.shared.onEmit = nil }

        let fixtureURL = try bundledAudioURL()
        let module: RNTrackPlayer = onMain {
            let module = RNTrackPlayer()
            module.setValue(RNTrackPlayerTestEventSink.shared, forKey: "callableJSModules")
            module.setupPlayer(
                config: ["crossfade": true, "autoUpdateMetadata": false],
                resolve: { _ in },
                reject: rejecting("setupPlayer")
            )
            module.update(
                options: ["capabilities": ["play", "pause", "next", "previous"]],
                resolve: { _ in },
                reject: rejecting("updateOptions")
            )
            return module
        }

        let added = expectation(description: "add idle queue")
        onMain {
            module.add(
                trackDicts: [
                    ["id": "idle-first", "url": fixtureURL.absoluteString, "duration": 28.2],
                    ["id": "idle-second", "url": fixtureURL.absoluteString, "duration": 28.2]
                ],
                before: -1,
                resolve: { _ in added.fulfill() },
                reject: rejecting("add", fulfilling: added)
            )
        }
        wait(for: [added], timeout: 5)

        let lifecycle = awaitBackendSwap(module, config: ["type": "standard"])
        XCTAssertTrue(lifecycle?["activeTrackIndex"] is NSNull)
        XCTAssertFalse(MPRemoteCommandCenter.shared().nextTrackCommand.isEnabled)
        XCTAssertFalse(MPRemoteCommandCenter.shared().previousTrackCommand.isEnabled)
        recorder.reset()

        let played = expectation(description: "play restored standard idle queue")
        onMain {
            module.play(
                resolve: { _ in
                    let activeEvents = recorder.events(for: .PlaybackActiveTrackChanged)
                    XCTAssertEqual(activeEvents.count, 1)
                    XCTAssertEqual(activeEvents.first?["index"] as? Int, 0)
                    XCTAssertEqual(
                        (activeEvents.first?["track"] as? [String: Any])?["id"] as? String,
                        "idle-first"
                    )
                    XCTAssertTrue(MPRemoteCommandCenter.shared().nextTrackCommand.isEnabled)
                    XCTAssertFalse(MPRemoteCommandCenter.shared().previousTrackCommand.isEnabled)
                    played.fulfill()
                },
                reject: rejecting("play", fulfilling: played)
            )
        }
        wait(for: [played], timeout: 5)

        let duplicateWindow = expectation(description: "no duplicate canonical active-track event")
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { duplicateWindow.fulfill() }
        wait(for: [duplicateWindow], timeout: 1)
        XCTAssertEqual(recorder.events(for: .PlaybackActiveTrackChanged).count, 1)

        let reset = expectation(description: "reset idle activation module")
        onMain {
            module.reset(
                resolve: { _ in reset.fulfill() },
                reject: rejecting("reset", fulfilling: reset)
            )
        }
        wait(for: [reset], timeout: 5)
    }

    func test_standardIdleSkipNextActivatesIndexZeroAndPreviousRejects() throws {
        let fixtureURL = try bundledAudioURL()
        let tracks = [
            makeTrack(id: "idle-skip-first", url: fixtureURL, duration: 28.2),
            makeTrack(id: "idle-skip-second", url: fixtureURL, duration: 28.2)
        ]
        let player = QueuedAudioPlayer()
        let snapshot = PlaybackBackendSnapshot(
            queueIDs: tracks.map(playbackBackendTrackID),
            activeIndex: nil,
            activeTrackID: nil,
            position: 0,
            playWhenReady: false,
            volume: 1,
            rate: 1,
            repeatMode: SwiftAudioEx.RepeatMode.off.rawValue,
            transitionGeneration: 0
        )
        let candidate = StandardPlaybackBackend(
            player: player,
            transitionGenerationSidecar: PlaybackTransitionGenerationSidecar(),
            readinessTimeoutMs: { standardReadyTimeoutDefaultMs },
            seekTimeoutMs: { standardSeekTimeoutDefaultMs },
            automaticallyUpdateNowPlayingInfo: { false },
            onCommitted: { _ in },
            onActivated: { _ in },
            onDisposed: { _ in },
            incomingQueue: tracks,
            queueProvider: { player.items.compactMap { $0 as? Track } }
        )
        try candidate.prepareSilently(snapshot)
        try candidate.restore(snapshot)
        try candidate.prepareActivation(snapshot)
        candidate.commitQueue(snapshot)
        candidate.activateAfterCommit(snapshot)

        var nextResult: Result<Void, Error>?
        candidate.skipToNext(initialTime: -1) { nextResult = $0 }
        XCTAssertNoThrow(try nextResult?.get())
        XCTAssertEqual(candidate.currentIndex, 0)

        try candidate.restore(snapshot)
        XCTAssertEqual(candidate.currentIndex, -1)
        var previousResult: Result<Void, Error>?
        candidate.skipToPrevious(initialTime: -1) { previousResult = $0 }
        XCTAssertThrowsError(try previousResult?.get()) { error in
            XCTAssertEqual((error as NSError).userInfo["code"] as? String, "index_out_of_bounds")
        }
        XCTAssertEqual(candidate.currentIndex, -1)
    }

    func test_realStandardFinalRebaseUpdatesPositionWithoutReloadingSameQueue() throws {
        let fixtureURL = try bundledAudioURL()
        let track = makeTrack(
            id: "standard-idempotent-rebase",
            url: fixtureURL,
            duration: 28.2
        )
        let finished = expectation(description: "real standard final rebase")
        let result = ObjectBox<Result<StandardRebaseObservation, Error>>()

        DispatchQueue.global(qos: .userInitiated).async {
            let player = QueuedAudioPlayer()
            let initial = PlaybackBackendSnapshot(
                queueIDs: ["standard-idempotent-rebase"],
                activeIndex: 0,
                activeTrackID: "standard-idempotent-rebase",
                position: 0,
                playWhenReady: false,
                volume: 0.65,
                rate: 1,
                repeatMode: SwiftAudioEx.RepeatMode.off.rawValue,
                transitionGeneration: 3
            )
            let final = PlaybackBackendSnapshot(
                queueIDs: initial.queueIDs,
                activeIndex: 0,
                activeTrackID: initial.activeTrackID,
                position: 3,
                playWhenReady: false,
                volume: initial.volume,
                rate: initial.rate,
                repeatMode: initial.repeatMode,
                transitionGeneration: initial.transitionGeneration
            )
            let candidate = StandardPlaybackBackend(
                player: player,
                transitionGenerationSidecar: PlaybackTransitionGenerationSidecar(),
                readinessTimeoutMs: { standardReadyTimeoutDefaultMs },
                seekTimeoutMs: { standardSeekTimeoutDefaultMs },
                automaticallyUpdateNowPlayingInfo: { false },
                onCommitted: { _ in },
                onActivated: { _ in },
                onDisposed: { _ in },
                incomingQueueProvider: { [track] },
                queueProvider: { player.items.compactMap { $0 as? Track } }
            )

            do {
                try candidate.prepareSilently(initial)
                try candidate.restore(initial)
                try candidate.prepareActivation(initial)
                let loadedTrack = player.items.first as? Track

                try candidate.prepareSilently(final)
                try candidate.restore(final)
                try candidate.prepareActivation(final)

                result.value = .success(StandardRebaseObservation(
                    queueReloadCount: candidate.queueReloadCount,
                    retainedTrackObject: (player.items.first as? Track) === loadedTrack,
                    position: candidate.position
                ))
                try candidate.dispose()
            } catch {
                result.value = .failure(error)
            }
            finished.fulfill()
        }

        wait(for: [finished], timeout: 15)
        switch try XCTUnwrap(result.value) {
        case .failure(let error):
            XCTFail("real standard final rebase failed: \(error)")
        case .success(let observation):
            XCTAssertEqual(observation.queueReloadCount, 1)
            XCTAssertTrue(observation.retainedTrackObject)
            XCTAssertEqual(observation.position, 3, accuracy: 0.75)
        }
    }

    func test_realPingPongFinalRebaseUpdatesPositionWithoutResettingSameQueue() throws {
        let fixtureURL = try bundledAudioURL()
        let track = makeTrack(
            id: "ping-pong-idempotent-rebase",
            url: fixtureURL,
            duration: 28.2
        )
        let finished = expectation(description: "real ping-pong final rebase")
        let result = ObjectBox<Result<PingPongRebaseObservation, Error>>()

        DispatchQueue.global(qos: .userInitiated).async {
            let player = QueuedAudioPlayer()
            let orchestrator = IOSPlaybackOrchestrator()
            let initial = PlaybackBackendSnapshot(
                queueIDs: ["ping-pong-idempotent-rebase"],
                activeIndex: 0,
                activeTrackID: "ping-pong-idempotent-rebase",
                position: 0,
                playWhenReady: false,
                volume: 0.55,
                rate: 1,
                repeatMode: SwiftAudioEx.RepeatMode.off.rawValue,
                transitionGeneration: 4
            )
            let final = PlaybackBackendSnapshot(
                queueIDs: initial.queueIDs,
                activeIndex: 0,
                activeTrackID: initial.activeTrackID,
                position: 3,
                playWhenReady: false,
                volume: initial.volume,
                rate: initial.rate,
                repeatMode: initial.repeatMode,
                transitionGeneration: initial.transitionGeneration
            )
            let candidate = PingPongPlaybackBackend(
                player: player,
                orchestrator: orchestrator,
                transitionGenerationSidecar: PlaybackTransitionGenerationSidecar(),
                onCommitted: { _, _ in },
                onActivated: { _ in },
                onDisposed: { _, _ in },
                incomingQueueProvider: { [track] }
            )

            do {
                try candidate.prepareSilently(initial)
                try candidate.restore(initial)
                try candidate.prepareActivation(initial)

                try candidate.prepareSilently(final)
                try candidate.restore(final)
                try candidate.prepareActivation(final)

                result.value = .success(PingPongRebaseObservation(
                    queueResetCount: candidate.queueResetCount,
                    retainedTrackObject: orchestrator.currentTrack === track,
                    position: candidate.position
                ))
                try candidate.dispose()
            } catch {
                result.value = .failure(error)
            }
            finished.fulfill()
        }

        wait(for: [finished], timeout: 20)
        switch try XCTUnwrap(result.value) {
        case .failure(let error):
            XCTFail("real ping-pong final rebase failed: \(error)")
        case .success(let observation):
            XCTAssertEqual(observation.queueResetCount, 1)
            XCTAssertTrue(observation.retainedTrackObject)
            XCTAssertEqual(observation.position, 3, accuracy: 0.75)
        }
    }

    func test_realPingPongQuiescenceSuppressesTransientStateBeforeCanonicalResume() {
        let track = makeTrack(id: "ping-pong-event-quarantine")
        let player = QueuedAudioPlayer()
        let orchestrator = IOSPlaybackOrchestrator()
        let delegate = RecordingOrchestratorDelegate()
        var committedCount = 0
        var canonicalResumeCount = 0
        let backend = PingPongPlaybackBackend(
            player: player,
            orchestrator: orchestrator,
            transitionGenerationSidecar: PlaybackTransitionGenerationSidecar(),
            onCommitted: { committed, _ in
                committedCount += 1
                committed.delegate = delegate
            },
            onActivated: { _ in canonicalResumeCount += 1 },
            onDisposed: { _, _ in },
            initiallyAuthoritative: true,
            incomingQueueProvider: { [track] }
        )
        orchestrator.replaceQueue([track], currentIndex: 0)
        orchestrator.delegate = delegate
        delegate.states.removeAll()

        XCTAssertNoThrow(try backend.suspendEventDeliveryForHandoff())
        let snapshot = try? backend.beginHandoffQuiescence()
        XCTAssertNotNil(snapshot)
        if let snapshot {
            XCTAssertNoThrow(try backend.cancelHandoffQuiescence(snapshot))
            backend.resumeEventDeliveryAfterHandoff(snapshot)
        }

        XCTAssertTrue(delegate.states.isEmpty)
        XCTAssertEqual(committedCount, 1)
        XCTAssertEqual(canonicalResumeCount, 1)
        XCTAssertNoThrow(try backend.dispose())
    }

    func test_realOrchestratorQueueSyncRetainsPlayingTrackAndReschedulesEndObservation() throws {
        let fixtureURL = try bundledAudioURL()
        let active = makeTrack(id: "retained-playing", url: fixtureURL, duration: 28.2)
        let nonCrossfadeNext = makeTrack(
            id: "non-crossfade-next",
            url: fixtureURL,
            duration: 0,
            isLiveStream: true
        )
        let orchestrator = IOSPlaybackOrchestrator()
        let played = expectation(description: "orchestrator playing")
        let playResult = ObjectBox<Result<Void, Error>>()
        orchestrator.replaceQueue([active], currentIndex: 0)

        orchestrator.play {
            playResult.value = $0
            played.fulfill()
        }
        wait(for: [played], timeout: 10)
        if case .failure(let error) = try XCTUnwrap(playResult.value) {
            XCTFail("real orchestrator failed to play: \(error)")
        }
        XCTAssertTrue(orchestrator.playWhenReady)
        XCTAssertEqual(orchestrator.state, .playingSingle)
        XCTAssertTrue(orchestrator.isEndObservationScheduled)

        orchestrator.setQueue([active, nonCrossfadeNext])

        XCTAssertTrue(orchestrator.currentTrack === active)
        XCTAssertEqual(orchestrator.currentIndex, 0)
        XCTAssertTrue(orchestrator.playWhenReady)
        XCTAssertEqual(orchestrator.state, .playingSingle)
        XCTAssertTrue(orchestrator.isEndObservationScheduled)

        orchestrator.settleActiveTransition()

        XCTAssertTrue(orchestrator.playWhenReady)
        XCTAssertEqual(orchestrator.state, .playingSingle)
        XCTAssertTrue(orchestrator.isEndObservationScheduled)
        orchestrator.pause()
    }

    /// Djeeloo (2026-12-28): the ramp counted its ticks, each a little longer than asked, so a
    /// fade took longer than asked and the outgoing song could end before it. Here the ramp's
    /// clock runs twice as fast as real time (every tick looks late by its own length): the ramp
    /// follows the clock and a 4 s fade ends in about 2 s instead of 4 s or more.
    func test_realOrchestratorRampWhoseTicksRunLateFollowsTheClock() throws {
        let fixtureURL = try bundledAudioURL()
        let first = makeTrack(id: "ramp-clock-first", url: fixtureURL, duration: 28.2)
        let second = makeTrack(id: "ramp-clock-second", url: fixtureURL, duration: 28.2)
        let clockStart = ProcessInfo.processInfo.systemUptime
        let orchestrator = IOSPlaybackOrchestrator(monotonicNow: {
            clockStart + (ProcessInfo.processInfo.systemUptime - clockStart) * 2
        })
        orchestrator.replaceQueue([first, second], currentIndex: 0)
        let played = expectation(description: "orchestrator playing")
        orchestrator.play { _ in played.fulfill() }
        wait(for: [played], timeout: 10)

        let faded = expectation(description: "fade completed")
        let fadeResult = ObjectBox<Result<Void, Error>>()
        let fadeCalledAt = ProcessInfo.processInfo.systemUptime
        var fadeEndedAt = fadeCalledAt
        orchestrator.crossFade(fadeDuration: 4_000, fadeInterval: 50, fadeToVolume: 1, waitUntil: 0) {
            fadeResult.value = $0
            fadeEndedAt = ProcessInfo.processInfo.systemUptime
            faded.fulfill()
        }
        wait(for: [faded], timeout: 10)
        XCTAssertNoThrow(try XCTUnwrap(fadeResult.value).get())
        XCTAssertEqual(orchestrator.currentIndex, 1)
        // Counted ticks alone take 4 s or more, plus the incoming song's start.
        XCTAssertLessThan(fadeEndedAt - fadeCalledAt, 3.2)
        orchestrator.pause()
    }

    /// Time to sound (2026-12-06): a track the queue prepared and left paused starts from that
    /// item on play, as on Android, instead of being loaded a second time.
    func test_realOrchestratorPlayStartsFreshlyPreparedItemWithoutReloading() throws {
        let fixtureURL = try bundledAudioURL()
        let track = makeTrack(id: "prepared-then-played", url: fixtureURL, duration: 28.2)
        let orchestrator = IOSPlaybackOrchestrator()
        orchestrator.replaceQueue([track])

        let loaded = expectation(description: "track prepared paused")
        let loadResult = ObjectBox<Result<Void, Error>>()
        orchestrator.skip(to: 0) {
            loadResult.value = $0
            loaded.fulfill()
        }
        wait(for: [loaded], timeout: 10)
        if case .failure(let error) = try XCTUnwrap(loadResult.value) {
            XCTFail("real orchestrator failed to prepare: \(error)")
        }
        XCTAssertEqual(orchestrator.state, .paused)
        XCTAssertFalse(orchestrator.playWhenReady)
        XCTAssertEqual(orchestrator.activeLoadCount, 1)

        let played = expectation(description: "prepared item playing")
        let playResult = ObjectBox<Result<Void, Error>>()
        orchestrator.play {
            playResult.value = $0
            played.fulfill()
        }
        wait(for: [played], timeout: 10)
        if case .failure(let error) = try XCTUnwrap(playResult.value) {
            XCTFail("real orchestrator failed to play the prepared item: \(error)")
        }
        XCTAssertEqual(orchestrator.state, .playingSingle)
        XCTAssertTrue(orchestrator.playWhenReady)
        XCTAssertEqual(orchestrator.activeLoadCount, 1, "play must not load the prepared track again")
        orchestrator.pause()
    }

    /// One player for every mode (Dan 2026-12-30): a song the crossfade player cannot load is
    /// reported once per load, as the standard player's playback-error, and becomes the current
    /// song (as on Android), so the app renews the right link and a play retries that song.
    func test_realOrchestratorReportsASongThatCannotLoadOncePerLoad() throws {
        let fixtureURL = try bundledAudioURL()
        let good = makeTrack(id: "plays", url: fixtureURL, duration: 28.2)
        let missing = makeTrack(
            id: "missing",
            url: URL(fileURLWithPath: "/missing-rntp-fixture-\(UUID().uuidString).m4a"),
            duration: 30
        )
        let orchestrator = IOSPlaybackOrchestrator()
        let delegate = RecordingOrchestratorDelegate()
        orchestrator.delegate = delegate
        orchestrator.replaceQueue([good, missing])

        func skip(to index: Int) -> Result<Void, Error>? {
            let done = expectation(description: "skip to \(index)")
            let result = ObjectBox<Result<Void, Error>>()
            orchestrator.skip(to: index) {
                result.value = $0
                done.fulfill()
            }
            wait(for: [done], timeout: 10)
            return result.value
        }

        if case .failure(let error) = try XCTUnwrap(skip(to: 0)) {
            XCTFail("the good track failed to load: \(error)")
        }
        XCTAssertTrue(delegate.playbackErrors.isEmpty)

        guard case .failure = try XCTUnwrap(skip(to: 1)) else {
            return XCTFail("a missing file must fail to load")
        }
        let reported = expectation(description: "failure reported")
        DispatchQueue.main.async { reported.fulfill() }
        wait(for: [reported], timeout: 2)
        XCTAssertEqual(orchestrator.state, .error)
        XCTAssertEqual(orchestrator.currentIndex, 1)
        XCTAssertEqual(delegate.activeTrackChanges.last ?? nil, 1)
        XCTAssertEqual(delegate.playbackErrors.map(\.code), [IOSPlaybackOrchestrator.engineFailureCode])

        // A new load of the same song that fails again is reported again.
        _ = skip(to: 1)
        let again = expectation(description: "second failure reported")
        DispatchQueue.main.async { again.fulfill() }
        wait(for: [again], timeout: 2)
        XCTAssertEqual(delegate.playbackErrors.count, 2)
    }

    /// One player for every mode (Dan 2026-12-30): with no fade armed, the next song, preloaded on
    /// the standby engine, starts at the end of the current one with no reload.
    func test_realOrchestratorMovesToThePreloadedNextSongAtTheEndWithoutReloading() throws {
        let fixtureURL = try bundledAudioURL()
        let first = makeTrack(id: "first", url: fixtureURL, duration: 28.2)
        let second = makeTrack(id: "second", url: fixtureURL, duration: 28.2)
        let orchestrator = IOSPlaybackOrchestrator()
        let delegate = RecordingOrchestratorDelegate()
        orchestrator.delegate = delegate
        orchestrator.replaceQueue([first, second])

        let played = expectation(description: "first song playing")
        orchestrator.skip(to: 0, playWhenReady: true) { _ in played.fulfill() }
        wait(for: [played], timeout: 10)
        // Let the preload of the second song end, then go near the end of the first.
        let preloaded = expectation(description: "preload settled")
        DispatchQueue.main.asyncAfter(deadline: .now() + 2) { preloaded.fulfill() }
        wait(for: [preloaded], timeout: 5)
        let loadsBefore = orchestrator.activeLoadCount
        let sought = expectation(description: "seek near the end")
        orchestrator.seek(to: 26.5) { _ in sought.fulfill() }
        wait(for: [sought], timeout: 5)

        let advanced = expectation(description: "advanced to the second song")
        func poll() {
            if orchestrator.currentIndex == 1 { advanced.fulfill(); return }
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.05, execute: poll)
        }
        poll()
        wait(for: [advanced], timeout: 6)
        XCTAssertEqual(orchestrator.activeLoadCount, loadsBefore, "the preloaded song plays, nothing is loaded again")
        XCTAssertEqual(delegate.activeTrackChanges.last ?? nil, 1)
        XCTAssertEqual(orchestrator.state, .playingSingle)
        orchestrator.pause()
    }

    /// The `playBuffer` option (seconds) is taken when it is a finite number of at least 0; any
    /// other value keeps the default 2.5 s, which is ExoPlayer's start buffer on Android too.
    func test_playBufferOptionKeepsTheDefaultUnlessValid() {
        XCTAssertEqual(playBufferDefaultSeconds, 2.5)
        XCTAssertEqual(playBufferOption(NSNumber(value: 1.5)), 1.5)
        XCTAssertEqual(playBufferOption(NSNumber(value: 0)), 0)
        XCTAssertNil(playBufferOption(NSNumber(value: -1)))
        XCTAssertNil(playBufferOption(NSNumber(value: Double.nan)))
        XCTAssertNil(playBufferOption(NSNumber(value: true)))
        XCTAssertNil(playBufferOption("2"))
        XCTAssertNil(playBufferOption(nil))

        let setting = PlayBufferSetting()
        XCTAssertEqual(setting.seconds, 2.5)
        setting.apply(["playBuffer": "4"])
        XCTAssertEqual(setting.seconds, 2.5)
        setting.apply(["playBuffer": NSNumber(value: 1)])
        XCTAssertEqual(setting.seconds, 1)
    }

    /// Start rule (same as Android): a track loads on the start buffer and does not wait to be
    /// "likely to keep up"; once ready it fills its playing buffer (a standby track preloads as
    /// before), and once it plays AVPlayer's stall protection is back.
    func test_engineStartsOnTheStartBufferThenKeepsItsPlayingBuffer() throws {
        let fixtureURL = try bundledAudioURL()
        let track = makeTrack(id: "start-buffer", url: fixtureURL, duration: 28.2)
        let engine = IOSCrossfadeEngine(name: "start-buffer")
        engine.playBufferSeconds = { 1.5 }

        let prepared = expectation(description: "engine prepared")
        let prepareResult = ObjectBox<Result<Void, Error>>()
        engine.prepare(track: track, position: 0) {
            prepareResult.value = $0
            prepared.fulfill()
        }
        wait(for: [prepared], timeout: 10)
        if case .failure(let error) = try XCTUnwrap(prepareResult.value) {
            XCTFail("engine failed to prepare: \(error)")
        }
        XCTAssertEqual(engine.loadForwardBufferSeconds, 1.5, "the item loads on the start buffer")
        // Prepared but not played (a standby track): playing buffer, no stall wait yet.
        XCTAssertEqual(engine.forwardBufferSeconds, IOSCrossfadeEngine.playingForwardBufferSeconds)
        XCTAssertFalse(engine.waitsToMinimizeStalling)

        let played = expectation(description: "engine playing")
        let playResult = ObjectBox<Result<Void, Error>>()
        engine.play(rate: 1) {
            playResult.value = $0
            played.fulfill()
        }
        wait(for: [played], timeout: 10)
        if case .failure(let error) = try XCTUnwrap(playResult.value) {
            XCTFail("engine failed to play: \(error)")
        }
        // The settle runs on the same `.playing` change; let the main queue deliver it.
        let settled = expectation(description: "playing buffer restored")
        DispatchQueue.main.async { settled.fulfill() }
        wait(for: [settled], timeout: 2)
        XCTAssertEqual(engine.forwardBufferSeconds, IOSCrossfadeEngine.playingForwardBufferSeconds)
        XCTAssertTrue(engine.waitsToMinimizeStalling)

        // A new load turns the stall wait off again until it plays.
        let reloaded = expectation(description: "engine prepared again")
        engine.prepare(track: track, position: 0) { _ in reloaded.fulfill() }
        wait(for: [reloaded], timeout: 10)
        XCTAssertFalse(engine.waitsToMinimizeStalling)
        engine.reset()
    }

    /// An item loads with the app's playBuffer as forward buffer; 0 becomes the smallest positive
    /// one, because AVPlayer reads 0 as "choose for me", which would buffer more.
    func test_itemLoadsWithThePlayBufferAsForwardBuffer() {
        XCTAssertEqual(IOSCrossfadeEngine.startForwardBufferSeconds(playBuffer: 2.5), 2.5)
        XCTAssertEqual(IOSCrossfadeEngine.startForwardBufferSeconds(playBuffer: 1.5), 1.5)
        XCTAssertEqual(
            IOSCrossfadeEngine.startForwardBufferSeconds(playBuffer: 0),
            IOSCrossfadeEngine.smallestStartBufferSeconds
        )
    }

    /// A system event (interruption, route change, media reset) while the track waits paused
    /// keeps the reload that recovers a stale item (lock-screen pause fix).
    func test_realOrchestratorPlayAfterSystemEventReloadsPreparedItem() throws {
        let fixtureURL = try bundledAudioURL()
        let track = makeTrack(id: "prepared-then-interrupted", url: fixtureURL, duration: 28.2)
        let orchestrator = IOSPlaybackOrchestrator()
        orchestrator.replaceQueue([track])

        let loaded = expectation(description: "track prepared paused")
        orchestrator.skip(to: 0) { _ in loaded.fulfill() }
        wait(for: [loaded], timeout: 10)
        XCTAssertEqual(orchestrator.activeLoadCount, 1)

        orchestrator.checkpointForSystemEvent("audioRouteChange")

        let played = expectation(description: "reloaded item playing")
        let playResult = ObjectBox<Result<Void, Error>>()
        orchestrator.play {
            playResult.value = $0
            played.fulfill()
        }
        wait(for: [played], timeout: 10)
        if case .failure(let error) = try XCTUnwrap(playResult.value) {
            XCTFail("real orchestrator failed to play after the system event: \(error)")
        }
        XCTAssertEqual(orchestrator.state, .playingSingle)
        XCTAssertEqual(orchestrator.activeLoadCount, 2, "a system event keeps the recovery reload")
        orchestrator.pause()
    }

    func test_explicitPrepareReusesReadyStandbyButHonorsDifferentPositionAndTarget() throws {
        let url = try bundledAudioURL()
        let preloaded = expectation(description: "automatic standby preload finished")
        var preparations = 0
        let orchestrator = IOSPlaybackOrchestrator(standbyPrepareOperation: { engine, track, position, completion in
            preparations += 1
            let first = preparations == 1
            engine.prepare(track: track, position: position) { result in
                completion(result)
                if first { DispatchQueue.main.async { preloaded.fulfill() } }
            }
        })
        orchestrator.setVolume(0)
        defer { orchestrator.stop() }
        orchestrator.replaceQueue((0..<3).map { makeTrack(id: "reuse-\($0)", url: url, duration: 28.2) }, currentIndex: 1)
        let playing = expectation(description: "source playing")
        orchestrator.play { result in
            if case .failure(let error) = result { XCTFail("Playback failed: \(error)") }
            playing.fulfill()
        }
        wait(for: [playing, preloaded], timeout: 10)
        XCTAssertEqual(preparations, 1)
        func prepare(previous: Bool = false, position: Double = 0) {
            let done = expectation(description: "explicit preparation")
            orchestrator.prepareCrossfade(previous: previous, seekTo: position) { result in
                if case .failure(let error) = result { XCTFail("Preparation failed: \(error)") }
                done.fulfill()
            }
            wait(for: [done], timeout: 10)
        }
        prepare()
        prepare()
        XCTAssertEqual(preparations, 1, "Ready standby must not reset/reload for repeated preparation")
        prepare(position: 2)
        XCTAssertEqual(preparations, 2, "A different requested position must still be prepared")
        prepare(previous: true)
        XCTAssertEqual(preparations, 3, "Previous-track preparation must still select the other track")
    }

    /// Time to sound (2026-12-07): a tap on the next song, already preloaded on the standby
    /// engine, reset both engines and loaded it again (about 145 ms on the simulator). The ready
    /// standby now becomes the active engine and plays, with no new load; another song loads.
    func test_skipToThePreloadedSongPlaysTheReadyStandbyWithoutLoadingAgain() throws {
        let url = try bundledAudioURL()
        let preloaded = expectation(description: "automatic standby preload finished")
        var preparations = 0
        let orchestrator = IOSPlaybackOrchestrator(standbyPrepareOperation: { engine, track, position, completion in
            preparations += 1
            let first = preparations == 1
            engine.prepare(track: track, position: position) { result in
                completion(result)
                if first { DispatchQueue.main.async { preloaded.fulfill() } }
            }
        })
        orchestrator.setVolume(0)
        defer { orchestrator.stop() }
        // Two songs: after the skip there is no next song to preload, so the state settles.
        orchestrator.replaceQueue((0..<2).map { makeTrack(id: "skip-reuse-\($0)", url: url, duration: 28.2) }, currentIndex: 0)
        let playing = expectation(description: "first song playing")
        orchestrator.play { result in
            if case .failure(let error) = result { XCTFail("Playback failed: \(error)") }
            playing.fulfill()
        }
        wait(for: [playing, preloaded], timeout: 10)
        let loadsBefore = orchestrator.activeLoadCount

        let skipped = expectation(description: "skip to the preloaded song")
        orchestrator.skip(to: 1) { result in
            if case .failure(let error) = result { XCTFail("Skip failed: \(error)") }
            skipped.fulfill()
        }
        wait(for: [skipped], timeout: 10)
        XCTAssertEqual(orchestrator.preparedStandbyPromotionCount, 1)
        XCTAssertEqual(orchestrator.activeLoadCount, loadsBefore, "The preloaded song must not load again")
        XCTAssertEqual(orchestrator.currentIndex, 1)
        XCTAssertTrue(orchestrator.playWhenReady)
        XCTAssertEqual(orchestrator.state, .playingSingle)

        let back = expectation(description: "skip to a song the standby does not hold")
        orchestrator.skip(to: 0) { result in
            if case .failure(let error) = result { XCTFail("Skip failed: \(error)") }
            back.fulfill()
        }
        wait(for: [back], timeout: 10)
        XCTAssertEqual(orchestrator.preparedStandbyPromotionCount, 1, "A song the standby does not hold loads as before")
        XCTAssertEqual(orchestrator.activeLoadCount, loadsBefore + 1)
        XCTAssertEqual(orchestrator.currentIndex, 0)
    }

    func test_stopKeepsTheSongAndPlayStartsItAgainFromItsStart() throws {
        // Every transition mode runs on this player (smart-music-player PR 47): a stop must keep the
        // song, report "stopped" and let play() start that same song from 0, like the standard
        // backend and Android's orchestrator.
        let url = try bundledAudioURL()
        let orchestrator = IOSPlaybackOrchestrator()
        let delegate = RecordingOrchestratorDelegate()
        orchestrator.delegate = delegate
        orchestrator.setVolume(0)
        defer { orchestrator.stop() }
        orchestrator.replaceQueue([
            makeTrack(id: "stop-0", url: url, duration: 28.2),
            makeTrack(id: "stop-1", url: url, duration: 28.2)
        ], currentIndex: 1)
        let playing = expectation(description: "second song playing")
        orchestrator.play { _ in playing.fulfill() }
        wait(for: [playing], timeout: 10)
        let sought = expectation(description: "seek into the song")
        orchestrator.seek(to: 5) { _ in sought.fulfill() }
        wait(for: [sought], timeout: 10)

        orchestrator.stop()
        XCTAssertEqual(orchestrator.currentIndex, 1)
        XCTAssertEqual(orchestrator.state, .stopped)
        XCTAssertEqual(delegate.states.last, State.stopped.rawValue)

        let replayed = expectation(description: "play after stop")
        orchestrator.play { result in
            if case .failure(let error) = result { XCTFail("Play after stop failed: \(error)") }
            replayed.fulfill()
        }
        wait(for: [replayed], timeout: 10)
        XCTAssertEqual(orchestrator.currentIndex, 1, "play() after a stop starts the same song")
        XCTAssertLessThan(orchestrator.currentTime, 2, "play() after a stop starts the song from 0")
        XCTAssertEqual(orchestrator.playbackState.rawValue, State.playing.rawValue)
    }

    func test_seekAfterStopLoadsTheSongAtThatPositionPaused() throws {
        // After a stop nothing is loaded; a seek loads the song there, paused, like Android's seekTo
        // and the standard backend (test_realStandardSeekAfterStopLoadsSilentlyBeforeSubsequentPlay).
        let url = try bundledAudioURL()
        let orchestrator = IOSPlaybackOrchestrator()
        orchestrator.setVolume(0)
        defer { orchestrator.stop() }
        orchestrator.replaceQueue([makeTrack(id: "stop-seek-0", url: url, duration: 28.2)], currentIndex: 0)
        let playing = expectation(description: "song playing")
        orchestrator.play { _ in playing.fulfill() }
        wait(for: [playing], timeout: 10)
        orchestrator.stop()

        let sought = expectation(description: "seek after stop")
        orchestrator.seek(to: 7) { result in
            if case .failure(let error) = result { XCTFail("Seek after stop failed: \(error)") }
            sought.fulfill()
        }
        wait(for: [sought], timeout: 10)
        XCTAssertEqual(orchestrator.currentIndex, 0)
        XCTAssertFalse(orchestrator.playWhenReady)
        XCTAssertEqual(orchestrator.playbackState.rawValue, State.paused.rawValue)
        XCTAssertEqual(orchestrator.currentTime, 7, accuracy: 1)
    }

    func test_aSeekBackToTheStartReportsZeroAtOnce() throws {
        // A seek to 0 is a real position: the saved one moves to 0 too. Before, the save treated
        // it as a load's passing zero and kept the old one, so until the engine moved past 0 the
        // player reported the position before the seek (smart-music-player e2e
        // NAV-PREVIOUS-DEFAULT-AFTER-THRESHOLD read 4 s right after "previous" restarted the song).
        let url = try bundledAudioURL()
        let orchestrator = IOSPlaybackOrchestrator()
        orchestrator.setVolume(0)
        defer { orchestrator.stop() }
        orchestrator.replaceQueue([makeTrack(id: "seek-zero-0", url: url, duration: 28.2)], currentIndex: 0)
        let playing = expectation(description: "song playing")
        orchestrator.play { _ in playing.fulfill() }
        wait(for: [playing], timeout: 10)
        let atFour = expectation(description: "seek to 4")
        orchestrator.seek(to: 4) { _ in atFour.fulfill() }
        wait(for: [atFour], timeout: 10)
        // Paused, the engine stays at 0 after the next seek: only the saved position could say 4.
        orchestrator.pause()

        let atZero = expectation(description: "seek to 0")
        orchestrator.seek(to: 0) { result in
            if case .failure(let error) = result { XCTFail("Seek to 0 failed: \(error)") }
            atZero.fulfill()
        }
        wait(for: [atZero], timeout: 10)
        XCTAssertEqual(orchestrator.currentTime, 0, accuracy: 0.1)
    }

    func test_stopAfterTheActiveSongWasRemovedStillReportsStopped() {
        // smart-music-player's queue.remove(current, { ifCurrent: 'stop' }) sets the queue without
        // the song, then stops: Android and the standard backend report "stopped" (e2e
        // QUEUE-REMOVE-CURRENT-STOP), so this player does too.
        let orchestrator = IOSPlaybackOrchestrator()
        let delegate = RecordingOrchestratorDelegate()
        orchestrator.delegate = delegate
        orchestrator.replaceQueue([makeTrack(id: "removed-a"), makeTrack(id: "removed-b")], currentIndex: 0)
        orchestrator.setQueue([makeTrack(id: "removed-b")])

        orchestrator.stop()
        XCTAssertEqual(orchestrator.playbackState.rawValue, State.stopped.rawValue)
        XCTAssertEqual(delegate.states.last, State.stopped.rawValue)
    }

    func test_theEndOfTheQueueNoLongerMeansToPlay() throws {
        // Same as the standard player and Android: at the end of the last song the player is
        // ended and playWhenReady is false (smart-music-player e2e ORDER-REPEAT-OFF).
        let url = try bundledAudioURL()
        let orchestrator = IOSPlaybackOrchestrator()
        orchestrator.setVolume(0)
        defer { orchestrator.stop() }
        orchestrator.replaceQueue([makeTrack(id: "queue-end-0", url: url, duration: 28.2)], currentIndex: 0)
        let playing = expectation(description: "song playing")
        orchestrator.play { _ in playing.fulfill() }
        wait(for: [playing], timeout: 10)
        let sought = expectation(description: "seek near the end")
        orchestrator.seek(to: max(0, orchestrator.duration - 1)) { _ in sought.fulfill() }
        wait(for: [sought], timeout: 10)

        let ended = XCTNSPredicateExpectation(
            predicate: NSPredicate { _, _ in orchestrator.state == .ended },
            object: nil
        )
        wait(for: [ended], timeout: 10)
        XCTAssertFalse(orchestrator.playWhenReady)
        XCTAssertEqual(orchestrator.playbackState.rawValue, State.ended.rawValue)
    }

    func test_seekAfterStopThenPauseStillLoadsTheSong() throws {
        // stop() then pause() reports paused (as on Android) with nothing loaded; the seek must
        // still load the song there instead of seeking an empty engine (fork PR 40 bot reviews).
        let url = try bundledAudioURL()
        let orchestrator = IOSPlaybackOrchestrator()
        orchestrator.setVolume(0)
        defer { orchestrator.stop() }
        orchestrator.replaceQueue([makeTrack(id: "stop-pause-seek-0", url: url, duration: 28.2)], currentIndex: 0)
        let playing = expectation(description: "song playing")
        orchestrator.play { _ in playing.fulfill() }
        wait(for: [playing], timeout: 10)
        orchestrator.stop()
        orchestrator.pause()
        XCTAssertEqual(orchestrator.state, .paused)

        let sought = expectation(description: "seek after stop and pause")
        orchestrator.seek(to: 7) { result in
            if case .failure(let error) = result { XCTFail("Seek after stop and pause failed: \(error)") }
            sought.fulfill()
        }
        wait(for: [sought], timeout: 10)
        XCTAssertEqual(orchestrator.currentIndex, 0)
        XCTAssertEqual(orchestrator.playbackState.rawValue, State.paused.rawValue)
        XCTAssertEqual(orchestrator.currentTime, 7, accuracy: 1)
    }

    func test_repeatOneStartsTheSameSongAgainAtItsEnd() throws {
        // As the standard player: with repeat one (SwiftAudioEx value 1) the end of a song starts it
        // again from 0 instead of moving on (smart-music-player e2e ORDER-REPEAT-ONE).
        let url = try bundledAudioURL()
        let orchestrator = IOSPlaybackOrchestrator()
        orchestrator.setVolume(0)
        orchestrator.repeatModeRawValue = { 1 }
        defer { orchestrator.stop() }
        orchestrator.replaceQueue([
            makeTrack(id: "repeat-one-0", url: url, duration: 28.2),
            makeTrack(id: "repeat-one-1", url: url, duration: 28.2)
        ], currentIndex: 0)
        let playing = expectation(description: "song playing")
        orchestrator.play { _ in playing.fulfill() }
        wait(for: [playing], timeout: 10)
        let sought = expectation(description: "seek near the end")
        orchestrator.seek(to: max(0, orchestrator.duration - 1)) { _ in sought.fulfill() }
        wait(for: [sought], timeout: 10)

        let restarted = XCTNSPredicateExpectation(
            predicate: NSPredicate { _, _ in
                orchestrator.state == .playingSingle && orchestrator.currentTime < 3
            },
            object: nil
        )
        wait(for: [restarted], timeout: 10)
        XCTAssertEqual(orchestrator.currentIndex, 0, "repeat one stays on the same song")
        XCTAssertTrue(orchestrator.playWhenReady)
    }

    func test_theLockScreenIsToldTheRealRateOnceASeekPlaysAgain() throws {
        // A seek while playing restarts AVPlayer fire-and-forget: it is often still waiting when the
        // seek's own Now Playing update goes out (rate 0). The lock screen then froze its clock
        // until another event (Dan's iPhone, a scrub on the lock screen). Once the engine really
        // plays, the last update must carry the playing rate.
        let url = try bundledAudioURL()
        let orchestrator = IOSPlaybackOrchestrator()
        let delegate = RecordingOrchestratorDelegate()
        orchestrator.delegate = delegate
        orchestrator.setVolume(0)
        defer { orchestrator.stop() }
        orchestrator.replaceQueue([makeTrack(id: "now-playing-0", url: url, duration: 28.2)], currentIndex: 0)
        let playing = expectation(description: "song playing")
        orchestrator.play { _ in playing.fulfill() }
        wait(for: [playing], timeout: 10)

        for position in [9.0, 3.0, 15.0] {
            let sought = expectation(description: "seek to \(position)")
            orchestrator.seek(to: position) { _ in sought.fulfill() }
            wait(for: [sought], timeout: 10)
            // Lets AVPlayer finish starting again and its change reach main.
            let settled = expectation(description: "playing again after the seek")
            settled.isInverted = true
            wait(for: [settled], timeout: 1.5)
            XCTAssertEqual(delegate.nowPlayingRates.last ?? 0, 1, accuracy: 0.01,
                           "Now Playing after the seek to \(position) must carry the playing rate")
        }
    }

    func test_skipToTheSongAlreadyPlayingGoesBackToItsStartWithoutLoadingAgain() throws {
        // Time to sound (2026-12-07): replaying the same song used to reset both engines and load
        // it again; the active engine already holds it, so going back to the start is enough.
        let url = try bundledAudioURL()
        let orchestrator = IOSPlaybackOrchestrator()
        orchestrator.setVolume(0)
        defer { orchestrator.stop() }
        // One song: no next song to preload, so the state settles.
        orchestrator.replaceQueue([makeTrack(id: "restart-0", url: url, duration: 28.2)], currentIndex: 0)
        let playing = expectation(description: "song playing")
        orchestrator.play { result in
            if case .failure(let error) = result { XCTFail("Playback failed: \(error)") }
            playing.fulfill()
        }
        wait(for: [playing], timeout: 10)
        let sought = expectation(description: "seek into the song")
        orchestrator.seek(to: 5) { _ in sought.fulfill() }
        wait(for: [sought], timeout: 10)
        let loadsBefore = orchestrator.activeLoadCount

        let restarted = expectation(description: "skip to the same song")
        orchestrator.skip(to: 0) { result in
            if case .failure(let error) = result { XCTFail("Skip failed: \(error)") }
            restarted.fulfill()
        }
        wait(for: [restarted], timeout: 10)
        XCTAssertEqual(orchestrator.activeRestartCount, 1)
        XCTAssertEqual(orchestrator.activeLoadCount, loadsBefore, "The song already held must not load again")
        XCTAssertLessThan(orchestrator.currentTime, 1)
        XCTAssertEqual(orchestrator.currentIndex, 0)
        XCTAssertTrue(orchestrator.playWhenReady)
        XCTAssertEqual(orchestrator.state, .playingSingle)
    }

    func test_skipToTheSongAlreadyPausedGoesBackToItsStartAndTheNextPlayStillReloads() throws {
        // Paused: the skip goes back to the start on the held item without loading. That item has
        // played and may have lived through a system event, so it is not trusted to start as it is:
        // the next play keeps the recovery reload (see test_realOrchestratorPlayAfterSystemEvent...).
        let url = try bundledAudioURL()
        let orchestrator = IOSPlaybackOrchestrator()
        orchestrator.setVolume(0)
        defer { orchestrator.stop() }
        orchestrator.replaceQueue([makeTrack(id: "restart-paused-0", url: url, duration: 28.2)], currentIndex: 0)
        let playing = expectation(description: "song playing")
        orchestrator.play { _ in playing.fulfill() }
        wait(for: [playing], timeout: 10)
        let sought = expectation(description: "seek into the song")
        orchestrator.seek(to: 5) { _ in sought.fulfill() }
        wait(for: [sought], timeout: 10)
        orchestrator.pause()
        orchestrator.checkpointForSystemEvent("audioRouteChange")
        let loadsBefore = orchestrator.activeLoadCount

        let restarted = expectation(description: "skip to the same song while paused")
        orchestrator.skip(to: 0) { result in
            if case .failure(let error) = result { XCTFail("Skip failed: \(error)") }
            restarted.fulfill()
        }
        wait(for: [restarted], timeout: 10)
        XCTAssertEqual(orchestrator.activeRestartCount, 1)
        XCTAssertEqual(orchestrator.activeLoadCount, loadsBefore)
        XCTAssertEqual(orchestrator.state, .paused)
        XCTAssertFalse(orchestrator.playWhenReady)
        XCTAssertLessThan(orchestrator.currentTime, 1, "The position, and its checkpoint, go back to the start")

        let played = expectation(description: "play after the restart")
        orchestrator.play { result in
            if case .failure(let error) = result { XCTFail("Play failed: \(error)") }
            played.fulfill()
        }
        wait(for: [played], timeout: 10)
        XCTAssertEqual(orchestrator.activeLoadCount, loadsBefore + 1, "An untrusted paused item keeps the recovery reload")
        XCTAssertLessThan(orchestrator.currentTime, 2, "The reload starts at the restarted position")
        XCTAssertEqual(orchestrator.state, .playingSingle)
    }

    func test_skipToTheSongAlreadyPlayingStillRestartsAfterACompletedCrossfade() throws {
        // A finished fade must not leave a mark that stops later restarts (review, 2026-12-08).
        let url = try bundledAudioURL()
        let outgoing = makeTrack(id: "restart-after-fade-0", url: url, duration: 28.2)
        let incoming = makeTrack(id: "restart-after-fade-1", url: url, duration: 28.2)
        let orchestrator = IOSPlaybackOrchestrator()
        orchestrator.setVolume(0)
        defer { orchestrator.stop() }
        orchestrator.replaceQueue([outgoing, incoming], currentIndex: 0)
        let played = expectation(description: "first song playing")
        orchestrator.play { _ in played.fulfill() }
        wait(for: [played], timeout: 10)
        let prepared = expectation(description: "fade target prepared")
        orchestrator.prepareCrossfade(previous: false, seekTo: 0) { result in
            if case .failure(let error) = result { XCTFail("Prepare failed: \(error)") }
            prepared.fulfill()
        }
        wait(for: [prepared], timeout: 10)
        let faded = expectation(description: "fade completed")
        orchestrator.crossFade(fadeDuration: 500, fadeInterval: 50, fadeToVolume: 1, waitUntil: 0) { result in
            if case .failure(let error) = result { XCTFail("Fade failed: \(error)") }
            faded.fulfill()
        }
        wait(for: [faded], timeout: 10)
        XCTAssertEqual(orchestrator.currentIndex, 1)
        let loadsBefore = orchestrator.activeLoadCount

        let restarted = expectation(description: "skip to the song the fade brought in")
        orchestrator.skip(to: 1) { result in
            if case .failure(let error) = result { XCTFail("Skip failed: \(error)") }
            restarted.fulfill()
        }
        wait(for: [restarted], timeout: 10)
        XCTAssertEqual(orchestrator.activeRestartCount, 1)
        XCTAssertEqual(orchestrator.activeLoadCount, loadsBefore)
        XCTAssertEqual(orchestrator.currentIndex, 1)
        XCTAssertEqual(orchestrator.state, .playingSingle)
    }

    func test_skipAskedToPlayStartsTheSongWithoutASeparatePlay() throws {
        // Time to sound (2026-12-07): the app skipped, waited, then called play(); the skip now
        // carries the play intent, so the song starts as soon as it is ready.
        let url = try bundledAudioURL()
        let orchestrator = IOSPlaybackOrchestrator()
        orchestrator.setVolume(0)
        defer { orchestrator.stop() }
        orchestrator.replaceQueue([makeTrack(id: "play-intent-0", url: url, duration: 28.2)], currentIndex: 0)
        XCTAssertFalse(orchestrator.playWhenReady)
        let started = expectation(description: "skip asked to play")
        orchestrator.skip(to: 0, playWhenReady: true) { result in
            if case .failure(let error) = result { XCTFail("Skip failed: \(error)") }
            started.fulfill()
        }
        wait(for: [started], timeout: 10)
        XCTAssertTrue(orchestrator.playWhenReady)
        XCTAssertEqual(orchestrator.state, .playingSingle)

        // Asked to load paused: the song already playing stops.
        let paused = expectation(description: "skip asked to load paused")
        orchestrator.skip(to: 0, playWhenReady: false) { result in
            if case .failure(let error) = result { XCTFail("Skip failed: \(error)") }
            paused.fulfill()
        }
        wait(for: [paused], timeout: 10)
        XCTAssertFalse(orchestrator.playWhenReady)
        XCTAssertEqual(orchestrator.state, .paused)
        XCTAssertEqual(orchestrator.activeRestartCount, 1)
        XCTAssertFalse(orchestrator.isActiveEnginePlaying)
    }

    func test_skipAskedToPlayAPausedHeldSongReloadsItAndSetsTheIntentAtOnce() throws {
        // A paused item may have lived through a system event: a skip asked to play it reloads it,
        // like play(), instead of starting it as it is. The intent is set from the skip's start.
        let url = try bundledAudioURL()
        let orchestrator = IOSPlaybackOrchestrator()
        orchestrator.setVolume(0)
        defer { orchestrator.stop() }
        orchestrator.replaceQueue([makeTrack(id: "play-intent-paused-0", url: url, duration: 28.2)], currentIndex: 0)
        let playing = expectation(description: "song playing")
        orchestrator.play { _ in playing.fulfill() }
        wait(for: [playing], timeout: 10)
        orchestrator.pause()
        orchestrator.checkpointForSystemEvent("audioRouteChange")
        let loadsBefore = orchestrator.activeLoadCount
        let restartsBefore = orchestrator.activeRestartCount

        let started = expectation(description: "skip asked to play the paused song")
        orchestrator.skip(to: 0, playWhenReady: true) { result in
            if case .failure(let error) = result { XCTFail("Skip failed: \(error)") }
            started.fulfill()
        }
        XCTAssertTrue(orchestrator.playWhenReady, "The intent holds from the skip's start, as on Android")
        wait(for: [started], timeout: 10)
        XCTAssertEqual(orchestrator.activeRestartCount, restartsBefore)
        XCTAssertEqual(orchestrator.activeLoadCount, loadsBefore + 1, "The paused item is reloaded, as play() does")
        XCTAssertEqual(orchestrator.state, .playingSingle)
    }

    func test_realOrchestratorQueueSyncPromotesRetainedIncomingCrossfadeTrack() throws {
        let fixtureURL = try bundledAudioURL()
        let outgoing = makeTrack(id: "crossfade-outgoing", url: fixtureURL, duration: 28.2)
        let incoming = makeTrack(id: "crossfade-incoming", url: fixtureURL, duration: 28.2)
        let nonCrossfadeNext = makeTrack(
            id: "crossfade-new-next",
            url: fixtureURL,
            duration: 0,
            isLiveStream: true
        )
        let orchestrator = IOSPlaybackOrchestrator()
        let delegate = RecordingOrchestratorDelegate()
        orchestrator.delegate = delegate
        orchestrator.replaceQueue([outgoing, incoming], currentIndex: 0)

        let played = expectation(description: "crossfade source playing")
        orchestrator.play { result in
            if case .failure(let error) = result {
                XCTFail("crossfade source failed to play: \(error)")
            }
            played.fulfill()
        }
        wait(for: [played], timeout: 10)

        let prepared = expectation(description: "crossfade target prepared")
        orchestrator.prepareCrossfade(previous: false, seekTo: 0) { result in
            if case .failure(let error) = result {
                XCTFail("crossfade target failed to prepare: \(error)")
            }
            prepared.fulfill()
        }
        wait(for: [prepared], timeout: 10)

        let started = expectation(description: "crossfade started")
        delegate.onCrossfadeState = { state, _ in
            if state == "started" { started.fulfill() }
        }
        let crossfadeFinished = expectation(description: "crossfade cancelled by queue sync")
        let crossfadeResult = ObjectBox<Result<Void, Error>>()
        orchestrator.crossFade(
            fadeDuration: 10_000,
            fadeInterval: 100,
            fadeToVolume: 1,
            waitUntil: 0
        ) {
            crossfadeResult.value = $0
            crossfadeFinished.fulfill()
        }
        wait(for: [started], timeout: 10)
        XCTAssertEqual(orchestrator.state, .crossfading)
        XCTAssertTrue(orchestrator.currentTrack === incoming)
        let activeTrackChangeCountBeforeQueueSync = delegate.activeTrackChanges.count

        orchestrator.setQueue([incoming, nonCrossfadeNext])
        wait(for: [crossfadeFinished], timeout: 2)

        if case .success = try XCTUnwrap(crossfadeResult.value) {
            XCTFail("queue sync unexpectedly completed the active crossfade")
        }
        XCTAssertTrue(orchestrator.currentTrack === incoming)
        XCTAssertEqual(orchestrator.currentIndex, 0)
        XCTAssertTrue(orchestrator.playWhenReady)
        XCTAssertEqual(orchestrator.state, .playingSingle)
        XCTAssertEqual(orchestrator.logicalEngineOutputVolume, 1, accuracy: 0.001)
        XCTAssertTrue(orchestrator.isEndObservationScheduled)
        XCTAssertEqual(
            delegate.activeTrackChanges.count,
            activeTrackChangeCountBeforeQueueSync + 1
        )
        XCTAssertEqual(delegate.activeTrackChanges.last!, 0)
        XCTAssertEqual(delegate.activeTrackLastIndexes.last!, 1)
        XCTAssertTrue(delegate.activeTrackLastTracks.last! === incoming)
        XCTAssertEqual(delegate.crossfadeEvents.filter {
            $0.state == "cancelled" && $0.errorCode == "queue_changed"
        }.count, 1)
        orchestrator.pause()
    }

    func test_awakenedScheduledCrossfadeTimerCannotRacePauseCancellation() throws {
        try assertAwakenedScheduledCrossfadeCancellation(.pause)
    }

    func test_awakenedScheduledCrossfadeTimerCannotRaceBackendSwapCancellation() throws {
        try assertAwakenedScheduledCrossfadeCancellation(.backendSwap)
    }

    func test_awakenedScheduledCrossfadeTimerCannotRaceQueueCancellation() throws {
        try assertAwakenedScheduledCrossfadeCancellation(.queueChange)
    }

    func test_awakenedScheduledCrossfadeTimerCannotRaceSeekCancellation() throws {
        try assertAwakenedScheduledCrossfadeCancellation(.seek)
    }

    func test_activeTrackRemapPayloadUsesCapturedPreviousTrack() throws {
        let fixtureURL = try bundledAudioURL()
        let retained = makeTrack(id: "payload-retained", url: fixtureURL, duration: 28.2)
        let unrelated = makeTrack(id: "payload-unrelated", url: fixtureURL, duration: 28.2)

        let body = orchestratedActiveTrackEventBody(
            index: 0,
            lastIndex: 1,
            lastTrack: retained,
            lastPosition: 4.25,
            queue: [retained, unrelated]
        )

        XCTAssertEqual(body["index"] as? Int, 0)
        XCTAssertEqual(body["lastIndex"] as? Int, 1)
        XCTAssertEqual((body["track"] as? [String: Any])?["id"] as? String, "payload-retained")
        XCTAssertEqual((body["lastTrack"] as? [String: Any])?["id"] as? String, "payload-retained")
    }

    func test_realCrossfadePreparationAndStartShareOneExclusiveSlot() throws {
        let fixtureURL = try bundledAudioURL()
        let first = makeTrack(id: "prepare-race-first", url: fixtureURL, duration: 28.2)
        let middle = makeTrack(id: "prepare-race-middle", url: fixtureURL, duration: 28.2)
        let third = makeTrack(id: "prepare-race-third", url: fixtureURL, duration: 28.2)
        let orchestrator = IOSPlaybackOrchestrator()
        orchestrator.replaceQueue([first, middle, third], currentIndex: 1)

        let played = expectation(description: "prepare race source playing")
        orchestrator.play { result in
            if case .failure(let error) = result {
                XCTFail("prepare race source failed to play: \(error)")
            }
            played.fulfill()
        }
        wait(for: [played], timeout: 10)

        let preparationFinished = expectation(description: "inflight preparation finishes")
        let preparedCrossfadeFinished = expectation(description: "prepared crossfade finishes")
        var preparationCompletionCount = 0
        let preparationResult = ObjectBox<Result<Void, Error>>()
        let preparedCrossfadeResult = ObjectBox<Result<Void, Error>>()
        orchestrator.prepareCrossfade(previous: true, seekTo: 0) { result in
            preparationCompletionCount += 1
            preparationResult.value = result
            orchestrator.crossFade(
                fadeDuration: 50,
                fadeInterval: 10,
                fadeToVolume: 1,
                waitUntil: 0
            ) {
                preparedCrossfadeResult.value = $0
                preparedCrossfadeFinished.fulfill()
            }
            preparationFinished.fulfill()
        }

        let overlappingCrossfadeFinished = expectation(description: "overlapping crossfade rejected")
        let overlappingCrossfadeResult = ObjectBox<Result<Void, Error>>()
        orchestrator.crossFade(
            fadeDuration: 50,
            fadeInterval: 10,
            fadeToVolume: 1,
            waitUntil: 0
        ) {
            overlappingCrossfadeResult.value = $0
            overlappingCrossfadeFinished.fulfill()
        }

        wait(
            for: [preparationFinished, overlappingCrossfadeFinished, preparedCrossfadeFinished],
            timeout: 10
        )
        XCTAssertEqual(preparationCompletionCount, 1)
        XCTAssertNoThrow(try XCTUnwrap(preparationResult.value).get())
        XCTAssertThrowsError(try XCTUnwrap(overlappingCrossfadeResult.value).get()) { error in
            XCTAssertEqual((error as NSError).userInfo["code"] as? String, "crossfade_in_progress")
        }
        XCTAssertNoThrow(try XCTUnwrap(preparedCrossfadeResult.value).get())
        orchestrator.pause()
    }

    func test_postCrossfadeMaintenanceCannotSupersedeExplicitPreparation() throws {
        let fixtureURL = try bundledAudioURL()
        let previous = makeTrack(id: "maintenance-previous", url: fixtureURL, duration: 28.2)
        let current = makeTrack(id: "maintenance-current", url: fixtureURL, duration: 28.2)
        let next = makeTrack(id: "maintenance-next", url: fixtureURL, duration: 28.2)
        var holdExplicitPrevious = false
        var explicitNativeStart: (() -> Void)?
        var maintenanceWorkItem: DispatchWorkItem?
        let maintenanceEntered = DispatchSemaphore(value: 0)
        let releaseMaintenance = DispatchSemaphore(value: 0)
        let explicitPrepareObservedBeforeRelease = expectation(
            description: "explicit native prepare observed before maintenance release"
        )
        let explicitPrepareStarted = expectation(description: "explicit native prepare started")
        let orchestrator = IOSPlaybackOrchestrator(
            standbyPrepareOperation: { engine, track, position, completion in
                if holdExplicitPrevious && track === previous {
                    explicitNativeStart = {
                        engine.prepare(track: track, position: position, completion: completion)
                    }
                    explicitPrepareObservedBeforeRelease.fulfill()
                    explicitPrepareStarted.fulfill()
                } else {
                    engine.prepare(track: track, position: position, completion: completion)
                }
            },
            standbyMaintenanceScheduler: { _, workItem in
                maintenanceWorkItem = workItem
            },
            standbyMaintenanceAfterValidationHook: {
                maintenanceEntered.signal()
                _ = releaseMaintenance.wait(timeout: .now() + 5)
            }
        )
        orchestrator.replaceQueue([previous, current, next], currentIndex: 0)

        let played = expectation(description: "maintenance source playing")
        orchestrator.play { result in
            if case .failure(let error) = result {
                XCTFail("maintenance source failed to play: \(error)")
            }
            played.fulfill()
        }
        wait(for: [played], timeout: 10)

        let firstPreparation = expectation(description: "first crossfade prepared")
        orchestrator.prepareCrossfade(previous: false, seekTo: 0) { result in
            if case .failure(let error) = result {
                XCTFail("first crossfade failed to prepare: \(error)")
            }
            firstPreparation.fulfill()
        }
        wait(for: [firstPreparation], timeout: 10)

        let firstCrossfade = expectation(description: "first crossfade completed")
        orchestrator.crossFade(
            fadeDuration: 50,
            fadeInterval: 10,
            fadeToVolume: 1,
            waitUntil: 0
        ) { result in
            if case .failure(let error) = result {
                XCTFail("first crossfade failed: \(error)")
            }
            firstCrossfade.fulfill()
        }
        wait(for: [firstCrossfade], timeout: 10)
        XCTAssertNotNil(maintenanceWorkItem)

        holdExplicitPrevious = true
        let maintenanceFinished = expectation(description: "maintenance work item returned")
        DispatchQueue.global(qos: .userInitiated).async {
            maintenanceWorkItem?.perform()
            maintenanceFinished.fulfill()
        }
        XCTAssertEqual(maintenanceEntered.wait(timeout: .now() + 2), .success)

        let explicitPreparation = expectation(description: "explicit preparation completed")
        let explicitResult = ObjectBox<Result<Void, Error>>()
        let explicitAttempted = DispatchSemaphore(value: 0)
        DispatchQueue.global(qos: .userInitiated).async {
            explicitAttempted.signal()
            orchestrator.prepareCrossfade(previous: true, seekTo: 2) {
                explicitResult.value = $0
                explicitPreparation.fulfill()
            }
        }
        XCTAssertEqual(explicitAttempted.wait(timeout: .now() + 2), .success)

        // Give an unlocked implementation ample time to admit the explicit command
        // while maintenance is paused after its guard. A locked implementation keeps
        // the command at the critical-section boundary until maintenance is released.
        let explicitStartedBeforeMaintenanceRelease = XCTWaiter.wait(
            for: [explicitPrepareObservedBeforeRelease],
            timeout: 0.25
        ) == .completed
        releaseMaintenance.signal()
        if !explicitStartedBeforeMaintenanceRelease {
            wait(for: [explicitPrepareStarted], timeout: 5)
        }
        explicitNativeStart?()

        wait(for: [maintenanceFinished, explicitPreparation], timeout: 10)
        XCTAssertNoThrow(try XCTUnwrap(explicitResult.value).get())

        holdExplicitPrevious = false
        let acceptedCrossfade = expectation(description: "crossfade accepted after preparation")
        let acceptedCrossfadeResult = ObjectBox<Result<Void, Error>>()
        orchestrator.crossFade(
            fadeDuration: 50,
            fadeInterval: 10,
            fadeToVolume: 1,
            waitUntil: 0
        ) {
            acceptedCrossfadeResult.value = $0
            acceptedCrossfade.fulfill()
        }
        wait(for: [acceptedCrossfade], timeout: 10)
        XCTAssertNoThrow(try XCTUnwrap(acceptedCrossfadeResult.value).get())
        orchestrator.pause()
    }

    func test_crossfadeRampCannotRewriteVolumeAfterConcurrentPromotion() throws {
        let fixtureURL = try bundledAudioURL()
        let outgoing = makeTrack(id: "ramp-race-outgoing", url: fixtureURL, duration: 28.2)
        let incoming = makeTrack(id: "ramp-race-incoming", url: fixtureURL, duration: 28.2)
        let replacement = makeTrack(
            id: "ramp-race-replacement",
            url: fixtureURL,
            duration: 0,
            isLiveStream: true
        )
        let rampEntered = DispatchSemaphore(value: 0)
        let releaseRamp = DispatchSemaphore(value: 0)
        let hookLock = NSLock()
        var shouldBlockRamp = true
        let orchestrator = IOSPlaybackOrchestrator(
            crossfadeRampAfterValidationHook: {
                hookLock.lock()
                let shouldBlock = shouldBlockRamp
                shouldBlockRamp = false
                hookLock.unlock()
                guard shouldBlock else { return }
                rampEntered.signal()
                _ = releaseRamp.wait(timeout: .now() + 5)
            }
        )
        let delegate = RecordingOrchestratorDelegate()
        orchestrator.delegate = delegate
        orchestrator.replaceQueue([outgoing, incoming], currentIndex: 0)

        let played = expectation(description: "ramp race source playing")
        orchestrator.play { result in
            if case .failure(let error) = result {
                XCTFail("ramp race source failed to play: \(error)")
            }
            played.fulfill()
        }
        wait(for: [played], timeout: 10)

        let prepared = expectation(description: "ramp race target prepared")
        orchestrator.prepareCrossfade(previous: false, seekTo: 0) { result in
            if case .failure(let error) = result {
                XCTFail("ramp race target failed to prepare: \(error)")
            }
            prepared.fulfill()
        }
        wait(for: [prepared], timeout: 10)

        let promotionFinished = DispatchSemaphore(value: 0)
        let controllerFinished = expectation(description: "ramp race controller finished")
        let observationLock = NSLock()
        var promotionCompletedBeforeRampRelease = false
        DispatchQueue.global(qos: .userInitiated).async {
            guard rampEntered.wait(timeout: .now() + 10) == .success else {
                releaseRamp.signal()
                controllerFinished.fulfill()
                return
            }
            DispatchQueue.global(qos: .userInitiated).async {
                orchestrator.setQueue([incoming, replacement])
                promotionFinished.signal()
            }
            let completedEarly = promotionFinished.wait(timeout: .now() + 0.25) == .success
            observationLock.lock()
            promotionCompletedBeforeRampRelease = completedEarly
            observationLock.unlock()
            releaseRamp.signal()
            if !completedEarly {
                _ = promotionFinished.wait(timeout: .now() + 5)
            }
            controllerFinished.fulfill()
        }

        let crossfadeFinished = expectation(description: "ramp race crossfade cancelled once")
        var crossfadeCompletionCount = 0
        let crossfadeResult = ObjectBox<Result<Void, Error>>()
        orchestrator.crossFade(
            fadeDuration: 10_000,
            fadeInterval: 100,
            fadeToVolume: 1,
            waitUntil: 0
        ) {
            crossfadeCompletionCount += 1
            crossfadeResult.value = $0
            crossfadeFinished.fulfill()
        }

        wait(for: [controllerFinished, crossfadeFinished], timeout: 15)
        observationLock.lock()
        let completedBeforeRelease = promotionCompletedBeforeRampRelease
        observationLock.unlock()
        XCTAssertFalse(completedBeforeRelease)
        XCTAssertEqual(crossfadeCompletionCount, 1)
        XCTAssertThrowsError(try XCTUnwrap(crossfadeResult.value).get())
        XCTAssertTrue(orchestrator.currentTrack === incoming)
        XCTAssertEqual(orchestrator.currentIndex, 0)
        XCTAssertEqual(orchestrator.logicalEngineOutputVolume, 1, accuracy: 0.001)
        XCTAssertEqual(delegate.crossfadeEvents.filter {
            $0.state == "cancelled" && $0.errorCode == "queue_changed"
        }.count, 1)
        orchestrator.pause()
    }

    func test_runningEventCannotFollowConcurrentCrossfadeCancellation() throws {
        let fixtureURL = try bundledAudioURL()
        let outgoing = makeTrack(id: "event-race-outgoing", url: fixtureURL, duration: 28.2)
        let incoming = makeTrack(id: "event-race-incoming", url: fixtureURL, duration: 28.2)
        let replacement = makeTrack(
            id: "event-race-replacement",
            url: fixtureURL,
            duration: 0,
            isLiveStream: true
        )
        let runningDeliveryEntered = DispatchSemaphore(value: 0)
        let releaseRunningDelivery = DispatchSemaphore(value: 0)
        let orchestrator = IOSPlaybackOrchestrator(
            crossfadeRunningBeforeDeliveryHook: {
                runningDeliveryEntered.signal()
                _ = releaseRunningDelivery.wait(timeout: .now() + 2)
            }
        )
        let delegate = RecordingOrchestratorDelegate()
        orchestrator.delegate = delegate
        orchestrator.replaceQueue([outgoing, incoming], currentIndex: 0)

        let played = expectation(description: "event race source playing")
        orchestrator.play { result in
            if case .failure(let error) = result { XCTFail("play failed: \(error)") }
            played.fulfill()
        }
        wait(for: [played], timeout: 10)

        let prepared = expectation(description: "event race target prepared")
        orchestrator.prepareCrossfade(previous: false, seekTo: 0) { result in
            if case .failure(let error) = result { XCTFail("prepare failed: \(error)") }
            prepared.fulfill()
        }
        wait(for: [prepared], timeout: 10)

        let queueMutationFinished = expectation(description: "event race queue mutation finished")
        DispatchQueue.global(qos: .userInitiated).async {
            guard runningDeliveryEntered.wait(timeout: .now() + 10) == .success else {
                releaseRunningDelivery.signal()
                queueMutationFinished.fulfill()
                return
            }
            orchestrator.setQueue([incoming, replacement])
            releaseRunningDelivery.signal()
            queueMutationFinished.fulfill()
        }

        let crossfadeFinished = expectation(description: "event race crossfade cancelled")
        let crossfadeResult = ObjectBox<Result<Void, Error>>()
        orchestrator.crossFade(
            fadeDuration: 10_000,
            fadeInterval: 100,
            fadeToVolume: 1,
            waitUntil: 0
        ) {
            crossfadeResult.value = $0
            crossfadeFinished.fulfill()
        }
        wait(for: [queueMutationFinished, crossfadeFinished], timeout: 15)

        XCTAssertThrowsError(try XCTUnwrap(crossfadeResult.value).get())
        let states = delegate.crossfadeEvents.map(\.state)
        let cancelledIndex = try XCTUnwrap(states.lastIndex(of: "cancelled"))
        XCTAssertFalse(states.dropFirst(cancelledIndex + 1).contains("running"))
        orchestrator.pause()
    }

    func test_crossfadeCommitClaimsSuccessBeforeConcurrentCancellation() throws {
        let fixtureURL = try bundledAudioURL()
        let outgoing = makeTrack(id: "terminal-race-outgoing", url: fixtureURL, duration: 28.2)
        let incoming = makeTrack(id: "terminal-race-incoming", url: fixtureURL, duration: 28.2)
        let replacement = makeTrack(
            id: "terminal-race-replacement",
            url: fixtureURL,
            duration: 0,
            isLiveStream: true
        )
        let finishCommitted = DispatchSemaphore(value: 0)
        let releaseFinishDelivery = DispatchSemaphore(value: 0)
        let orchestrator = IOSPlaybackOrchestrator(
            crossfadeFinishAfterCommitHook: {
                finishCommitted.signal()
                _ = releaseFinishDelivery.wait(timeout: .now() + 2)
            }
        )
        let delegate = RecordingOrchestratorDelegate()
        orchestrator.delegate = delegate
        orchestrator.replaceQueue([outgoing, incoming], currentIndex: 0)

        let played = expectation(description: "terminal race source playing")
        orchestrator.play { result in
            if case .failure(let error) = result { XCTFail("play failed: \(error)") }
            played.fulfill()
        }
        wait(for: [played], timeout: 10)

        let prepared = expectation(description: "terminal race target prepared")
        orchestrator.prepareCrossfade(previous: false, seekTo: 0) { result in
            if case .failure(let error) = result { XCTFail("prepare failed: \(error)") }
            prepared.fulfill()
        }
        wait(for: [prepared], timeout: 10)

        let queueMutationFinished = expectation(description: "terminal race queue mutation finished")
        DispatchQueue.global(qos: .userInitiated).async {
            guard finishCommitted.wait(timeout: .now() + 10) == .success else {
                releaseFinishDelivery.signal()
                queueMutationFinished.fulfill()
                return
            }
            orchestrator.setQueue([incoming, replacement])
            releaseFinishDelivery.signal()
            queueMutationFinished.fulfill()
        }

        let crossfadeFinished = expectation(description: "terminal race crossfade resolved")
        let crossfadeResult = ObjectBox<Result<Void, Error>>()
        orchestrator.crossFade(
            fadeDuration: 50,
            fadeInterval: 10,
            fadeToVolume: 1,
            waitUntil: 0
        ) {
            crossfadeResult.value = $0
            crossfadeFinished.fulfill()
        }
        wait(for: [queueMutationFinished, crossfadeFinished], timeout: 15)

        XCTAssertNoThrow(try XCTUnwrap(crossfadeResult.value).get())
        XCTAssertEqual(delegate.crossfadeEvents.filter { $0.state == "completed" }.count, 1)
        XCTAssertFalse(delegate.crossfadeEvents.contains { $0.state == "cancelled" })
        XCTAssertTrue(orchestrator.currentTrack === incoming)
        orchestrator.pause()
    }

    func test_staleStandbyInvocationCannotResetNewActiveLoad() throws {
        let fixtureURL = try bundledAudioURL()
        let first = makeTrack(id: "stale-native-first", url: fixtureURL, duration: 28.2)
        let second = makeTrack(id: "stale-native-second", url: fixtureURL, duration: 28.2)
        let third = makeTrack(id: "stale-native-third", url: fixtureURL, duration: 28.2)
        let staleInvocationEntered = DispatchSemaphore(value: 0)
        let releaseStaleInvocation = DispatchSemaphore(value: 0)
        let hookLock = NSLock()
        var blockNextInvocation = false
        var countStaleInvocations = false
        var staleNativeInvocationCount = 0
        let orchestrator = IOSPlaybackOrchestrator(
            standbyPrepareOperation: { engine, track, position, completion in
                hookLock.lock()
                let isStaleTarget = countStaleInvocations && track === third
                if isStaleTarget { staleNativeInvocationCount += 1 }
                hookLock.unlock()
                guard !isStaleTarget else {
                    completion(.failure(NSError(
                        domain: "RNTP-Stale-Native-Test",
                        code: 1,
                        userInfo: [NSLocalizedDescriptionKey: "Stale standby invocation executed."]
                    )))
                    return
                }
                engine.prepare(track: track, position: position, completion: completion)
            },
            standbyMaintenanceScheduler: { _, _ in },
            standbyPreparationBeforeNativeInvocationHook: {
                hookLock.lock()
                let shouldBlock = blockNextInvocation
                blockNextInvocation = false
                hookLock.unlock()
                guard shouldBlock else { return }
                staleInvocationEntered.signal()
                _ = releaseStaleInvocation.wait(timeout: .now() + 2)
            }
        )
        orchestrator.replaceQueue([first, second, third], currentIndex: 0)

        let played = expectation(description: "stale native source playing")
        orchestrator.play { result in
            if case .failure(let error) = result { XCTFail("play failed: \(error)") }
            played.fulfill()
        }
        wait(for: [played], timeout: 10)

        let prepared = expectation(description: "stale native first target prepared")
        orchestrator.prepareCrossfade(previous: false, seekTo: 0) { result in
            if case .failure(let error) = result { XCTFail("prepare failed: \(error)") }
            prepared.fulfill()
        }
        wait(for: [prepared], timeout: 10)

        let firstCrossfade = expectation(description: "stale native first crossfade completed")
        orchestrator.crossFade(
            fadeDuration: 50,
            fadeInterval: 10,
            fadeToVolume: 1,
            waitUntil: 0
        ) { result in
            if case .failure(let error) = result { XCTFail("crossfade failed: \(error)") }
            firstCrossfade.fulfill()
        }
        wait(for: [firstCrossfade], timeout: 10)

        hookLock.lock()
        blockNextInvocation = true
        countStaleInvocations = true
        hookLock.unlock()
        let stalePreparationCancelled = expectation(description: "stale preparation cancelled")
        orchestrator.prepareCrossfade(previous: false, seekTo: 0) { result in
            if case .success = result { XCTFail("stale preparation unexpectedly succeeded") }
            stalePreparationCancelled.fulfill()
        }

        let activeLoadFinished = expectation(description: "new active load retained callback")
        let activeLoadResult = ObjectBox<Result<Void, Error>>()
        DispatchQueue.global(qos: .userInitiated).async {
            guard staleInvocationEntered.wait(timeout: .now() + 10) == .success else {
                releaseStaleInvocation.signal()
                return
            }
            orchestrator.skip(to: 0, initialTime: 1) {
                activeLoadResult.value = $0
                activeLoadFinished.fulfill()
            }
            releaseStaleInvocation.signal()
        }

        wait(for: [stalePreparationCancelled, activeLoadFinished], timeout: 10)
        XCTAssertNoThrow(try XCTUnwrap(activeLoadResult.value).get())
        hookLock.lock()
        let staleInvocationCount = staleNativeInvocationCount
        hookLock.unlock()
        XCTAssertEqual(staleInvocationCount, 0)
        XCTAssertTrue(orchestrator.currentTrack === first)
        XCTAssertEqual(orchestrator.currentIndex, 0)
        orchestrator.pause()
    }

    func test_realStandardToPingPongSwapPublishesAuthorityBeforeActivationCallbacks() throws {
        let authority = PlaybackBackendAuthority()
        let sidecar = PlaybackTransitionGenerationSidecar()
        let player = QueuedAudioPlayer()
        let delegate = RecordingOrchestratorDelegate()
        let facadeBox = ObjectBox<PlaybackBackendFacade>()
        var trace: [String] = []

        let initial = StandardPlaybackBackend(
            player: player,
            transitionGenerationSidecar: sidecar,
            readinessTimeoutMs: { standardReadyTimeoutDefaultMs },
            seekTimeoutMs: { standardSeekTimeoutDefaultMs },
            automaticallyUpdateNowPlayingInfo: { false },
            onCommitted: { committed in
                XCTAssertTrue(authority.isAuthoritative(.standard, identity: committed))
                trace.append("standard.committed")
            },
            onActivated: { committed in
                XCTAssertTrue(authority.isAuthoritative(.standard, identity: committed))
                trace.append("standard.activated")
            },
            onDisposed: { _ in trace.append("standard.disposed") },
            initiallyAuthoritative: true,
            queueProvider: { [] }
        )
        let factory = IOSPlaybackBackendFactory { kind in
            XCTAssertEqual(kind.rawValue, PlaybackBackendKind.pingPong.rawValue)
            let orchestrator = IOSPlaybackOrchestrator()
            return PingPongPlaybackBackend(
                player: player,
                orchestrator: orchestrator,
                transitionGenerationSidecar: sidecar,
                onCommitted: { committed, _ in
                    XCTAssertTrue(authority.isAuthoritative(.pingPong, identity: committed))
                    XCTAssertTrue(facadeBox.value?.currentBackend.identity === committed)
                    committed.delegate = delegate
                    trace.append("pingPong.committed")
                },
                onActivated: { committed in
                    XCTAssertTrue(committed.delegate === delegate)
                    XCTAssertTrue(authority.isAuthoritative(.pingPong, identity: committed))
                    trace.append("pingPong.activated")
                },
                onDisposed: { _, _ in trace.append("pingPong.disposed") },
                incomingQueueProvider: { [] }
            )
        }
        let facade = PlaybackBackendFacade(initial: initial, factory: factory, authority: authority)
        facadeBox.value = facade

        XCTAssertEqual(Array(trace.prefix(2)), ["standard.committed", "standard.activated"])
        let finished = expectation(description: "real adapter swap")
        facade.setPlaybackBackend(.pingPong) { result in
            if case .failure(let error) = result {
                XCTFail("swap failed: \(error)")
            }
            finished.fulfill()
        }
        wait(for: [finished], timeout: 5)

        let committed = trace.firstIndex(of: "pingPong.committed")
        let activated = trace.firstIndex(of: "pingPong.activated")
        XCTAssertNotNil(committed)
        XCTAssertNotNil(activated)
        XCTAssertLessThan(committed!, activated!)
        XCTAssertEqual(facade.currentBackend.kind.rawValue, PlaybackBackendKind.pingPong.rawValue)
    }

    // Under crossfade the shared player never holds an item. SwiftAudioEx registers
    // `remoteCommands` with iOS only for a player with an item, so the app was never shown
    // in Control Center or on the lock screen (Dan's iPhone, 2026-12-26).
    // `applyRemoteCommands` registers them, and an empty list gives them up, item or not.
    func test_emptySharedPlayerRegistersAndGivesUpItsRemoteCommands() throws {
        let center = MPRemoteCommandCenter.shared()
        let player = QueuedAudioPlayer()
        XCTAssertNil(player.currentItem)
        // Off first: a fresh centre's commands may start enabled, which would hide the bug.
        center.playCommand.isEnabled = false
        center.pauseCommand.isEnabled = false

        player.applyRemoteCommands([.play, .pause])
        XCTAssertTrue(center.playCommand.isEnabled)
        XCTAssertTrue(center.pauseCommand.isEnabled)

        player.applyRemoteCommands([])
        XCTAssertFalse(center.playCommand.isEnabled)
        XCTAssertFalse(center.pauseCommand.isEnabled)
    }

    func test_uncommittedRealPingPongCandidateDoesNotOwnSharedControlSurface() throws {
        let player = QueuedAudioPlayer()
        player.remoteCommands = [.play, .pause]
        player.volume = 0.42
        player.playWhenReady = false
        player.automaticallyUpdateNowPlayingInfo = true
        let sentinel = player.remoteCommands.map { $0.description }
        let sentinelVolume = player.volume
        let sentinelPlayWhenReady = player.playWhenReady
        let sentinelAutoMetadata = player.automaticallyUpdateNowPlayingInfo
        let orchestrator = IOSPlaybackOrchestrator()
        var committedCount = 0
        var activatedCount = 0
        var disposedCount = 0
        let candidate = PingPongPlaybackBackend(
            player: player,
            orchestrator: orchestrator,
            transitionGenerationSidecar: PlaybackTransitionGenerationSidecar(),
            onCommitted: { _, _ in committedCount += 1 },
            onActivated: { _ in activatedCount += 1 },
            onDisposed: { _, _ in disposedCount += 1 },
            incomingQueueProvider: { [] }
        )

        XCTAssertNil(orchestrator.delegate)
        try candidate.prepareSilently(.empty)
        try candidate.restore(.empty)
        try candidate.prepareActivation(.empty)
        try candidate.stopAndMute()
        try candidate.dispose()

        XCTAssertEqual(player.remoteCommands.map { $0.description }, sentinel)
        XCTAssertEqual(player.volume, sentinelVolume, accuracy: 0.001)
        XCTAssertEqual(player.playWhenReady, sentinelPlayWhenReady)
        XCTAssertEqual(player.automaticallyUpdateNowPlayingInfo, sentinelAutoMetadata)
        XCTAssertEqual(committedCount, 0)
        XCTAssertEqual(activatedCount, 0)
        XCTAssertEqual(disposedCount, 1)
    }

    func test_standardReadinessRequiresStateIndexAndPosition() throws {
        let observations = [
            StandardPlaybackReadinessObservation(state: .loading, index: 2, position: 11),
            StandardPlaybackReadinessObservation(state: .ready, index: 2, position: 3),
            StandardPlaybackReadinessObservation(state: .paused, index: 2, position: 11.2)
        ]
        var observationIndex = 0

        try StandardPlaybackReadinessGate.wait(
            expectedIndex: 2,
            expectedPosition: 11,
            timeout: 1,
            observe: { observations[observationIndex] },
            waitForNextPoll: { observationIndex += 1 }
        )

        XCTAssertEqual(observationIndex, 2)
    }

    func test_standardReadinessRejectsFailureAndTimeout() {
        XCTAssertThrowsError(try StandardPlaybackReadinessGate.wait(
            expectedIndex: 0,
            expectedPosition: 8,
            timeout: 1,
            observe: {
                StandardPlaybackReadinessObservation(state: .failed, index: 0, position: 8)
            },
            waitForNextPoll: {}
        ))
        XCTAssertThrowsError(try StandardPlaybackReadinessGate.wait(
            expectedIndex: 0,
            expectedPosition: 8,
            timeout: 0,
            observe: {
                StandardPlaybackReadinessObservation(state: .buffering, index: 0, position: 8)
            },
            waitForNextPoll: {}
        ))
    }

    func test_realOrchestratorSeekCancellationWinsOverLateSuccessExactlyOnce() {
        var completeSeek: ((Result<Void, Error>) -> Void)?
        let orchestrator = IOSPlaybackOrchestrator { _, _, completion in
            completeSeek = completion
        }
        let track = Track(dictionary: [
            "id": "seek-race",
            "url": URL(fileURLWithPath: "/tmp/rntp-seek-race.m4a").absoluteString,
            "duration": 60.0
        ])!
        orchestrator.replaceQueue([track], currentIndex: 0)
        var results: [Result<Void, Error>] = []

        orchestrator.seek(to: 12) { results.append($0) }
        orchestrator.pause()

        XCTAssertEqual(results.count, 1)
        if case .success = results[0] { XCTFail("cancelled seek unexpectedly succeeded") }
        XCTAssertEqual(orchestrator.playbackState.rawValue, State.paused.rawValue)
        XCTAssertEqual(orchestrator.currentIndex, 0)

        completeSeek?(.success(()))

        XCTAssertEqual(results.count, 1)
        XCTAssertEqual(orchestrator.playbackState.rawValue, State.paused.rawValue)
        XCTAssertEqual(orchestrator.currentIndex, 0)
    }

    func test_realOrchestratorRemovingActiveTrackPublishesIdleAndNilTrack() {
        let orchestrator = IOSPlaybackOrchestrator()
        let delegate = RecordingOrchestratorDelegate()
        orchestrator.delegate = delegate
        let active = makeTrack(id: "active")
        let replacement = makeTrack(id: "replacement")
        orchestrator.replaceQueue([active], currentIndex: 0)
        orchestrator.play()

        orchestrator.setQueue([replacement])

        XCTAssertFalse(orchestrator.playWhenReady)
        XCTAssertEqual(orchestrator.currentIndex, -1)
        XCTAssertEqual(orchestrator.playbackState.rawValue, State.none.rawValue)
        XCTAssertEqual(delegate.activeTrackChanges.count, 1)
        XCTAssertNil(delegate.activeTrackChanges[0])
        XCTAssertEqual(delegate.states.last, State.none.rawValue)
    }

    private func assertAwakenedScheduledCrossfadeCancellation(
        _ mutation: ScheduledCrossfadeCancellationMutation
    ) throws {
        let fixtureURL = try bundledAudioURL()
        let outgoing = makeTrack(
            id: "scheduled-race-\(mutation.label)-outgoing",
            url: fixtureURL,
            duration: 28.2
        )
        let incoming = makeTrack(
            id: "scheduled-race-\(mutation.label)-incoming",
            url: fixtureURL,
            duration: 28.2
        )
        let replacement = makeTrack(
            id: "scheduled-race-\(mutation.label)-replacement",
            url: fixtureURL,
            duration: 28.2
        )
        let timerAwakened = DispatchSemaphore(value: 0)
        let releaseTimer = DispatchSemaphore(value: 0)
        let timerFinished = DispatchSemaphore(value: 0)
        let cancellationClaimed = DispatchSemaphore(value: 0)
        let releaseCancellation = DispatchSemaphore(value: 0)
        let mutationFinished = DispatchSemaphore(value: 0)
        let observationLock = NSLock()
        var timerAttemptedStart = false
        var barrierFailure: String?
        let orchestrator = IOSPlaybackOrchestrator(
            scheduledCrossfadeTimerHook: { check in
                timerAwakened.signal()
                if releaseTimer.wait(timeout: .now() + 10) != .success {
                    observationLock.lock()
                    barrierFailure = "timer was not released"
                    observationLock.unlock()
                }
                let attemptedStart = check()
                observationLock.lock()
                timerAttemptedStart = attemptedStart
                observationLock.unlock()
                timerFinished.signal()
            },
            scheduledCrossfadeCancellationAfterClaimHook: {
                cancellationClaimed.signal()
                if releaseCancellation.wait(timeout: .now() + 10) != .success {
                    observationLock.lock()
                    barrierFailure = "cancellation was not released"
                    observationLock.unlock()
                }
            }
        )
        let delegate = RecordingOrchestratorDelegate()
        orchestrator.delegate = delegate
        orchestrator.replaceQueue([outgoing, incoming], currentIndex: 0)

        let played = expectation(description: "scheduled race source playing \(mutation.label)")
        orchestrator.play { result in
            if case .failure(let error) = result { XCTFail("play failed: \(error)") }
            played.fulfill()
        }
        wait(for: [played], timeout: 10)
        let scheduledStartTime = orchestrator.currentTime * 1_000 + 100

        let controllerFinished = expectation(
            description: "scheduled race barrier finished \(mutation.label)"
        )
        DispatchQueue.global(qos: .userInitiated).async {
            guard timerAwakened.wait(timeout: .now() + 10) == .success else {
                observationLock.lock()
                barrierFailure = "scheduled timer did not awaken"
                observationLock.unlock()
                releaseTimer.signal()
                releaseCancellation.signal()
                controllerFinished.fulfill()
                return
            }
            DispatchQueue.global(qos: .userInitiated).async {
                switch mutation {
                case .pause:
                    orchestrator.pause()
                case .backendSwap:
                    orchestrator.settleActiveTransition()
                case .queueChange:
                    orchestrator.setQueue([outgoing, replacement])
                case .seek:
                    orchestrator.seek(to: 1) { _ in }
                }
                mutationFinished.signal()
            }
            if cancellationClaimed.wait(timeout: .now() + 10) != .success {
                observationLock.lock()
                barrierFailure = "scheduled cancellation did not claim the gate"
                observationLock.unlock()
            }
            let playbackDeadline = Date().addingTimeInterval(2)
            while orchestrator.currentTime * 1_000 < scheduledStartTime,
                  Date() < playbackDeadline {
                Thread.sleep(forTimeInterval: 0.005)
            }
            if orchestrator.currentTime * 1_000 < scheduledStartTime {
                observationLock.lock()
                barrierFailure = "playback did not reach the scheduled start time"
                observationLock.unlock()
            }
            releaseTimer.signal()
            if timerFinished.wait(timeout: .now() + 10) != .success {
                observationLock.lock()
                barrierFailure = "awakened timer did not finish its check"
                observationLock.unlock()
            }
            releaseCancellation.signal()
            if mutationFinished.wait(timeout: .now() + 10) != .success {
                observationLock.lock()
                barrierFailure = "cancelling mutation did not finish"
                observationLock.unlock()
            }
            controllerFinished.fulfill()
        }

        let crossfadeFinished = expectation(
            description: "scheduled race crossfade terminal \(mutation.label)"
        )
        let crossfadeResult = ObjectBox<Result<Void, Error>>()
        var completionCount = 0
        var statesAtCompletion: [(state: String, errorCode: String?)] = []
        orchestrator.crossFade(
            fadeDuration: 1_000,
            fadeInterval: 50,
            fadeToVolume: 1,
            waitUntil: scheduledStartTime
        ) { result in
            completionCount += 1
            crossfadeResult.value = result
            statesAtCompletion = delegate.crossfadeEvents
            crossfadeFinished.fulfill()
        }

        wait(for: [controllerFinished, crossfadeFinished], timeout: 20)
        observationLock.lock()
        let recordedBarrierFailure = barrierFailure
        let recordedStartAttempt = timerAttemptedStart
        observationLock.unlock()
        XCTAssertNil(recordedBarrierFailure)
        XCTAssertFalse(recordedStartAttempt)
        XCTAssertEqual(completionCount, 1)
        XCTAssertThrowsError(try XCTUnwrap(crossfadeResult.value).get())
        XCTAssertEqual(statesAtCompletion.map(\.state), ["scheduled", "cancelled"])
        XCTAssertEqual(statesAtCompletion.last?.errorCode, mutation.expectedErrorCode)
        XCTAssertEqual(delegate.crossfadeEvents.filter {
            $0.state == "cancelled" && $0.errorCode == mutation.expectedErrorCode
        }.count, 1)
        XCTAssertFalse(delegate.crossfadeEvents.contains {
            $0.state == "started" || $0.state == "running" || $0.state == "completed"
        })
        XCTAssertNotEqual(orchestrator.state, .crossfading)
        orchestrator.pause()
    }

    private func makeE2EProbeModule(crossfade: Bool) -> RNTrackPlayer {
        let module = onMain { () -> RNTrackPlayer in
            let module = RNTrackPlayer()
            module.setValue(RNTrackPlayerTestEventSink.shared, forKey: "callableJSModules")
            module.setupPlayer(config: ["crossfade": crossfade, "autoUpdateMetadata": false],
                resolve: { _ in }, reject: rejecting("setupPlayer"))
            return module
        }
        addTeardownBlock {
            self.awaitE2ECommand("reset") { module.reset(resolve: $0, reject: $1) }
        }
        return module
    }

    private func addE2EProbeTracks(_ module: RNTrackPlayer) throws {
        let url = try bundledAudioURL().absoluteString
        let tracks = ["probe-a", "probe-b"].map {
            ["id": $0, "url": url, "title": "probe-private-metadata", "duration": 28.2,
             "headers": ["X-Probe-Fixture": "probe-private-metadata"]] as [String: Any]
        }
        awaitE2ECommand("add") { module.add(trackDicts: tracks, before: -1, resolve: $0, reject: $1) }
    }

    private func awaitE2ECommand(
        _ name: String,
        _ operation: (@escaping RCTPromiseResolveBlock, @escaping RCTPromiseRejectBlock) -> Void
    ) {
        let finished = expectation(description: name)
        onMain { operation({ _ in finished.fulfill() }, rejecting(name, fulfilling: finished)) }
        wait(for: [finished], timeout: 15)
    }

    private func awaitE2EProbe(
        _ module: RNTrackPlayer,
        timeout: TimeInterval = 10,
        matching: @escaping ([String: Any]) -> Bool = { _ in true }
    ) throws -> [String: Any] {
        let finished = expectation(description: "getPlayerLifecycle physical observation")
        let deadline = ProcessInfo.processInfo.systemUptime + timeout
        var latest: [String: Any]?
        func read() {
            module.getPlayerLifecycle(resolve: { value in
                guard let lifecycle = value as? [String: Any], let probe = lifecycle["_e2e"] as? [String: Any] else {
                    finished.fulfill()
                    return
                }
                latest = probe
                if matching(probe) || ProcessInfo.processInfo.systemUptime >= deadline {
                    finished.fulfill()
                } else {
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.05) { read() }
                }
            }, reject: rejecting("getPlayerLifecycle", fulfilling: finished))
        }
        onMain { read() }
        wait(for: [finished], timeout: timeout + 3)
        let probe = try XCTUnwrap(latest, "RNTP_E2E_PROBES _e2e snapshot is missing from getPlayerLifecycle")
        XCTAssertTrue(matching(probe), "Physical observation did not reach its bounded condition: \(probe)")
        return probe
    }

    private func e2eEngines(_ probe: [String: Any], live: Bool = false) -> [[String: Any]] {
        probe[live ? "liveCrossfadeEngines" : "engines"] as? [[String: Any]] ?? []
    }

    private func e2eEngineIDs(_ probe: [String: Any], live: Bool = false) -> Set<String> {
        Set(e2eEngines(probe, live: live).compactMap { $0["id"] as? String })
    }

    private func e2eNumber(_ engine: [String: Any], _ key: String) -> Double {
        (engine[key] as? NSNumber)?.doubleValue ?? .nan
    }

    private func assertE2EProbeShape(_ probe: [String: Any]) {
        XCTAssertEqual(Set(probe.keys), Set(["schemaVersion", "backendId", "backendKind", "generation", "state", "currentIndex",
            "engineAId", "engineBId", "activeEngineId", "standbyEngineId", "activeEngineIndex", "standbyEngineIndex", "engines", "liveCrossfadeEngines"]))
        XCTAssertEqual(probe["schemaVersion"] as? Int, 1)
        XCTAssertNotNil(UUID(uuidString: probe["backendId"] as? String ?? ""))
        XCTAssertNotNil(probe["generation"] as? Int)
        XCTAssertNotNil(probe["state"] as? String)
        XCTAssertNotNil(probe["currentIndex"] as? Int)
        if probe["backendKind"] as? String == "pingPong" {
            let ids = e2eEngineIDs(probe)
            XCTAssertEqual(ids.count, 2)
            XCTAssertTrue(ids.contains(probe["engineAId"] as? String ?? ""))
            XCTAssertTrue(ids.contains(probe["engineBId"] as? String ?? ""))
            XCTAssertNotEqual(probe["engineAId"] as? String, probe["engineBId"] as? String)
            XCTAssertTrue(ids.contains(probe["activeEngineId"] as? String ?? ""))
            XCTAssertTrue(ids.contains(probe["standbyEngineId"] as? String ?? ""))
            XCTAssertNotEqual(probe["activeEngineId"] as? String, probe["standbyEngineId"] as? String)
        }
        let keys = Set(["id", "generation", "state", "volume", "observedRate", "timeControlStatus", "position", "duration", "currentItemPresent"])
        for engine in e2eEngines(probe) + e2eEngines(probe, live: true) {
            XCTAssertEqual(Set(engine.keys), keys)
            XCTAssertNotNil(UUID(uuidString: engine["id"] as? String ?? ""))
            // Standard exposes only a backend sidecar generation; the SDK's
            // native engine generation is unavailable. Registry entries are A/B.
            if probe["backendKind"] as? String == "standard",
               engine["id"] as? String == e2eEngines(probe).first?["id"] as? String {
                XCTAssertTrue(engine["generation"] is NSNull)
            } else {
                XCTAssertNotNil(engine["generation"] as? Int)
            }
            for key in ["volume", "observedRate", "position", "duration"] {
                XCTAssertTrue(engine[key] is NSNull || e2eNumber(engine, key).isFinite, "Nonfinite physical values must be null")
            }
            if let status = engine["timeControlStatus"] as? String {
                XCTAssertTrue(["paused", "waiting", "playing"].contains(status))
            } else {
                XCTAssertTrue(engine["timeControlStatus"] is NSNull)
            }
        }
        let serialized = (try? JSONSerialization.data(withJSONObject: probe)).flatMap { String(data: $0, encoding: .utf8) }
        XCTAssertNotNil(serialized)
        XCTAssertFalse(serialized?.contains("probe-private-metadata") ?? true)
        XCTAssertFalse(serialized?.contains("pure.m4a") ?? true)
        XCTAssertFalse(serialized?.contains("headers") ?? true)
    }

    private func makeStandardSeekFixture() throws -> StandardSeekFixture {
        let fixtureURL = try bundledAudioURL()
        let track = makeTrack(id: UUID().uuidString, url: fixtureURL, duration: 28.2)
        let loaded = expectation(description: "standard bundled fixture is loaded")
        let observer = NSObject()
        let readinessLock = NSLock()
        var reportedReady = false
        let player = onMain { QueuedAudioPlayer() }
        player.event.stateChange.addListener(observer) { state in
            guard state == .ready || state == .paused else { return }
            readinessLock.lock()
            let shouldReport = !reportedReady
            reportedReady = true
            readinessLock.unlock()
            if shouldReport { loaded.fulfill() }
        }
        onMain {
            player.automaticallyUpdateNowPlayingInfo = false
            player.remoteCommands = []
            player.add(items: [track], playWhenReady: false)
        }
        wait(for: [loaded], timeout: 10)
        player.event.stateChange.removeListener(observer)
        let fixture = onMain { () -> StandardSeekFixture in
            let gate = StandardSeekCallbackGate(forwarding: player)
            player.wrapper.delegate = gate
            let backend = StandardPlaybackBackend(
                player: player,
                transitionGenerationSidecar: PlaybackTransitionGenerationSidecar(),
                readinessTimeoutMs: { standardReadyTimeoutDefaultMs },
                seekTimeoutMs: { standardSeekTimeoutDefaultMs },
                automaticallyUpdateNowPlayingInfo: { false },
                onCommitted: { _ in },
                onActivated: { _ in },
                onDisposed: { _ in },
                initiallyAuthoritative: true,
                queueProvider: { player.items.compactMap { $0 as? Track } }
            )
            return StandardSeekFixture(player: player, backend: backend, gate: gate)
        }
        addTeardownBlock {
            self.onMain {
                try? fixture.backend.dispose()
                fixture.player.wrapper.delegate = fixture.player
                fixture.player.clear()
            }
        }
        return fixture
    }

    private func drainStandardSeekEvents(_ player: QueuedAudioPlayer) {
        // The SDK delivers seek events on its private serial queue. This marker
        // drains that queue and all prior main-thread completion work without a sleep.
        let drained = expectation(description: "SwiftAudioEx seek event queue drained")
        let observer = NSObject()
        let marker = -987654.0
        player.event.seek.addListener(observer) { event in
            if event.seconds == marker {
                DispatchQueue.main.async { drained.fulfill() }
            }
        }
        onMain { player.AVWrapper(seekTo: marker, didFinish: false) }
        wait(for: [drained], timeout: 5)
        player.event.seek.removeListener(observer)
    }

    /// DJE-350: a server that accepts the connection and never answers keeps the asset's
    /// `playable` load waiting. The load now fails at `prepareTimeoutMs` counted from prepare
    /// start (like Android), once, with the timeout code, instead of waiting without a limit.
    func test_enginePrepareFailsAtItsBudgetWhenTheServerNeverAnswers() throws {
        let server = try SilentHTTPServer()
        defer { server.stop() }
        let port = try XCTUnwrap(server.waitForPort(timeout: 5), "silent server did not start")
        let url = try XCTUnwrap(URL(string: "http://localhost:\(port)/silent.m4a"))
        let engine = IOSCrossfadeEngine(name: "silent-server")
        engine.prepareTimeoutMs = { 500 }

        let failed = expectation(description: "prepare failed")
        let result = ObjectBox<Result<Void, Error>>()
        var completions = 0
        let startedAt = Date()
        var elapsed: TimeInterval = 0
        engine.prepare(track: makeTrack(id: "silent", url: url, duration: 30), position: 0) {
            completions += 1
            elapsed = Date().timeIntervalSince(startedAt)
            result.value = $0
            failed.fulfill()
        }
        wait(for: [failed], timeout: 5)
        guard case .failure(let error as NSError) = try XCTUnwrap(result.value) else {
            return XCTFail("a server that never answers must fail the load")
        }
        XCTAssertEqual(error.domain, "RNTP-Crossfade")
        XCTAssertEqual(error.code, 5, "the load ends as a timeout, like Android's crossfade_prepare_timeout")
        XCTAssertGreaterThanOrEqual(elapsed, 0.45)
        XCTAssertLessThan(elapsed, 4, "the budget counts from prepare start, not from the item")
        XCTAssertEqual(engine.state, .failed)

        // The asset callback that `cancelLoading` triggers must not complete a second time.
        let settled = expectation(description: "late callbacks drained")
        DispatchQueue.main.asyncAfter(deadline: .now() + 1) { settled.fulfill() }
        wait(for: [settled], timeout: 3)
        XCTAssertEqual(completions, 1)
    }

    /// A reset before the budget ends (a new load, a stop) cancels the asset-stage timeout: the
    /// abandoned load never completes, so it cannot fail the engine's next load.
    func test_enginePrepareResetBeforeItsBudgetNeverCompletes() throws {
        let server = try SilentHTTPServer()
        defer { server.stop() }
        let port = try XCTUnwrap(server.waitForPort(timeout: 5), "silent server did not start")
        let url = try XCTUnwrap(URL(string: "http://localhost:\(port)/silent.m4a"))
        let engine = IOSCrossfadeEngine(name: "silent-reset")
        engine.prepareTimeoutMs = { 500 }

        let completed = expectation(description: "abandoned prepare completed")
        completed.isInverted = true
        engine.prepare(track: makeTrack(id: "silent-reset", url: url, duration: 30), position: 0) { _ in
            completed.fulfill()
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) { engine.reset() }
        wait(for: [completed], timeout: 1.5)
        XCTAssertEqual(engine.state, .idle)
    }

    private func makeTrack(id: String) -> Track {
        return Track(dictionary: [
            "id": id,
            "url": URL(fileURLWithPath: "/tmp/\(id).m4a").absoluteString,
            "duration": 60.0
        ])!
    }

    private func sourceFile(_ relativePath: String) throws -> String {
        var root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .deletingLastPathComponent()
        root.appendPathComponent(relativePath)
        return try String(contentsOf: root, encoding: .utf8)
    }

    private func bundledAudioURL() throws -> URL {
        return try XCTUnwrap(
            Bundle(for: IOSPlaybackBackendIntegrationTests.self)
                .url(forResource: "pure", withExtension: "m4a")
        )
    }

    private func makeTrack(
        id: String,
        url: URL,
        duration: Double,
        isLiveStream: Bool = false
    ) -> Track {
        return Track(dictionary: [
            "id": id,
            "url": url.absoluteString,
            "duration": duration,
            "isLiveStream": isLiveStream
        ])!
    }

    private func awaitBackendSwap(
        _ module: RNTrackPlayer,
        config: [String: Any]
    ) -> [String: Any]? {
        let finished = expectation(description: "swap \(config["type"] ?? "unknown")")
        var lifecycle: [String: Any]?
        onMain {
            module.setPlaybackBackend(
                config: config,
                resolve: {
                    lifecycle = $0 as? [String: Any]
                    finished.fulfill()
                },
                reject: rejecting("setPlaybackBackend", fulfilling: finished)
            )
        }
        wait(for: [finished], timeout: 20)
        return lifecycle
    }

    private func rejecting(
        _ operation: String,
        fulfilling expectation: XCTestExpectation? = nil
    ) -> RCTPromiseRejectBlock {
        return { code, message, error in
            XCTFail(
                "\(operation) rejected: code=\(String(describing: code)) " +
                "message=\(String(describing: message)) error=\(String(describing: error))"
            )
            expectation?.fulfill()
        }
    }

    private func onMain<Value>(_ operation: () throws -> Value) rethrows -> Value {
        if Thread.isMainThread { return try operation() }
        return try DispatchQueue.main.sync(execute: operation)
    }
}

private struct StandardSeekFixture {
    let player: QueuedAudioPlayer
    let backend: StandardPlaybackBackend
    let gate: StandardSeekCallbackGate
}

private final class StandardSeekResults {
    private let lock = NSLock()
    private var values: [Result<Void, Error>] = []

    func append(_ value: Result<Void, Error>) {
        lock.lock()
        values.append(value)
        lock.unlock()
    }

    var count: Int {
        lock.lock()
        defer { lock.unlock() }
        return values.count
    }

    var succeeded: Bool {
        lock.lock()
        defer { lock.unlock() }
        guard values.count == 1, case .success = values[0] else { return false }
        return true
    }

    var failed: Bool {
        lock.lock()
        defer { lock.unlock() }
        guard values.count == 1, case .failure = values[0] else { return false }
        return true
    }
}

// Retains the real AVFoundation callback before AudioPlayer publishes it on
// event.seek. The player, file, queue and Standard backend all remain real.
// No production seam or invented item/generation field is used.
private final class StandardSeekCallbackGate: AVPlayerWrapperDelegate {
    private weak var forward: AVPlayerWrapperDelegate?
    private let lock = NSLock()
    private var pending: [(seconds: Double, didFinish: Bool)] = []
    private var captured: [Double] = []
    private var captureHandler: ((Double) -> Void)?

    init(forwarding delegate: AVPlayerWrapperDelegate) { forward = delegate }

    var didCapture: ((Double) -> Void)? {
        get {
            lock.lock()
            defer { lock.unlock() }
            return captureHandler
        }
        set {
            lock.lock()
            captureHandler = newValue
            lock.unlock()
        }
    }

    var capturedSeconds: [Double] {
        lock.lock()
        defer { lock.unlock() }
        return captured
    }

    func AVWrapper(seekTo seconds: Double, didFinish: Bool) {
        lock.lock()
        pending.append((seconds, didFinish))
        captured.append(seconds)
        let handler = captureHandler
        lock.unlock()
        handler?(seconds)
    }

    func releaseFirst(seconds: Double) {
        lock.lock()
        let index = pending.firstIndex { $0.seconds == seconds }
        let event = index.map { pending.remove(at: $0) }
        lock.unlock()
        guard let event else {
            XCTFail("No retained native seek callback for \(seconds)")
            return
        }
        forward?.AVWrapper(seekTo: event.seconds, didFinish: event.didFinish)
    }

    func AVWrapper(didChangeState state: AVPlayerWrapperState) { forward?.AVWrapper(didChangeState: state) }
    func AVWrapper(secondsElapsed seconds: Double) { forward?.AVWrapper(secondsElapsed: seconds) }
    func AVWrapper(failedWithError error: Error?) { forward?.AVWrapper(failedWithError: error) }
    func AVWrapper(didUpdateDuration duration: Double) { forward?.AVWrapper(didUpdateDuration: duration) }
    func AVWrapper(didReceiveCommonMetadata metadata: [AVMetadataItem]) { forward?.AVWrapper(didReceiveCommonMetadata: metadata) }
    func AVWrapper(didReceiveChapterMetadata metadata: [AVTimedMetadataGroup]) { forward?.AVWrapper(didReceiveChapterMetadata: metadata) }
    func AVWrapper(didReceiveTimedMetadata metadata: [AVTimedMetadataGroup]) { forward?.AVWrapper(didReceiveTimedMetadata: metadata) }
    func AVWrapper(didChangePlayWhenReady playWhenReady: Bool) { forward?.AVWrapper(didChangePlayWhenReady: playWhenReady) }
    func AVWrapperItemDidPlayToEndTime() { forward?.AVWrapperItemDidPlayToEndTime() }
    func AVWrapperItemFailedToPlayToEndTime() { forward?.AVWrapperItemFailedToPlayToEndTime() }
    func AVWrapperItemPlaybackStalled() { forward?.AVWrapperItemPlaybackStalled() }
    func AVWrapperDidRecreateAVPlayer() { forward?.AVWrapperDidRecreateAVPlayer() }
}

private enum ScheduledCrossfadeCancellationMutation {
    case pause
    case backendSwap
    case queueChange
    case seek

    var label: String {
        switch self {
        case .pause: return "pause"
        case .backendSwap: return "backend-swap"
        case .queueChange: return "queue-change"
        case .seek: return "seek"
        }
    }

    var expectedErrorCode: String {
        switch self {
        case .pause: return "pause"
        case .backendSwap: return "backend_swap"
        case .queueChange: return "queue_changed"
        case .seek: return "seek"
        }
    }
}

private final class ObjectBox<Value> {
    var value: Value?
}

private enum RNTrackPlayerTestEventSink {
    static let shared = RCTCallableJSModules()
}

private final class RecordingEventObserver {
    private(set) var recorded: [(event: EventType, body: Any?)] = []

    func record(event: EventType, body: Any?) {
        recorded.append((event: event, body: body))
    }

    func reset() {
        recorded.removeAll()
    }

    func events(for event: EventType) -> [[String: Any]] {
        return recorded.compactMap { entry in
            guard entry.event == event else { return nil }
            return entry.body as? [String: Any]
        }
    }
}

private extension String {
    func substring(after marker: String) -> String {
        guard let range = range(of: marker) else { return "" }
        return String(self[range.upperBound...])
    }

    func substring(before marker: String) -> String {
        guard let range = range(of: marker) else { return self }
        return String(self[..<range.lowerBound])
    }
}

private struct StandardRebaseObservation {
    let queueReloadCount: Int
    let retainedTrackObject: Bool
    let position: Double
}

private struct PingPongRebaseObservation {
    let queueResetCount: Int
    let retainedTrackObject: Bool
    let position: Double
}

private final class RecordingOrchestratorDelegate: IOSPlaybackOrchestratorDelegate {
    var states: [String] = []
    var activeTrackChanges: [Int?] = []
    var activeTrackLastIndexes: [Int?] = []
    var activeTrackLastTracks: [Track?] = []
    var crossfadeEvents: [(state: String, errorCode: String?)] = []
    var onCrossfadeState: ((String, String?) -> Void)?

    func playbackOrchestrator(_ orchestrator: IOSPlaybackOrchestrator, didChangeState state: State) {
        states.append(state.rawValue)
    }

    func playbackOrchestrator(
        _ orchestrator: IOSPlaybackOrchestrator,
        didChangeActiveTrack index: Int?,
        lastIndex: Int?,
        lastTrack: Track?,
        lastPosition: Double
    ) {
        activeTrackChanges.append(index)
        activeTrackLastIndexes.append(lastIndex)
        activeTrackLastTracks.append(lastTrack)
    }

    func playbackOrchestrator(
        _ orchestrator: IOSPlaybackOrchestrator,
        didEndQueueAt index: Int,
        position: Double
    ) {}

    func playbackOrchestrator(
        _ orchestrator: IOSPlaybackOrchestrator,
        didEmitCrossfadeState state: String,
        fromIndex: Int,
        toIndex: Int,
        elapsedMs: Int?,
        fromVolume: Float?,
        toVolume: Float?,
        errorCode: String?
    ) {
        crossfadeEvents.append((state: state, errorCode: errorCode))
        onCrossfadeState?(state, errorCode)
    }

    /// The rate each Now Playing update published, in order.
    var nowPlayingRates: [Float] = []

    func playbackOrchestratorDidUpdateNowPlaying(_ orchestrator: IOSPlaybackOrchestrator) {
        nowPlayingRates.append(orchestrator.nowPlayingPlaybackRate)
    }

    var playbackErrors: [(code: String, message: String)] = []
    func playbackOrchestrator(_ orchestrator: IOSPlaybackOrchestrator, didFailPlayback code: String, message: String) {
        playbackErrors.append((code: code, message: message))
    }
}

/// A local HTTP server that accepts every connection and never answers (DJE-350): the asset's
/// `playable` load then waits for bytes that never come, like a phone in front of a silent server.
/// Connections are kept open until `stop()`, so the client sees silence rather than a reset.
private final class SilentHTTPServer {
    private let listener: NWListener
    private let queue = DispatchQueue(label: "silent-http-server")
    private var connections: [NWConnection] = []
    private let ready = DispatchSemaphore(value: 0)

    init() throws {
        // Loopback only: no firewall prompt on the Mac, and nothing outside the machine can connect.
        let parameters = NWParameters.tcp
        parameters.requiredInterfaceType = .loopback
        listener = try NWListener(using: parameters, on: .any)
        listener.newConnectionHandler = { [weak self] connection in
            guard let self = self else { return }
            self.connections.append(connection)
            connection.start(queue: self.queue)
            // Read the request so the client's send completes, then say nothing.
            connection.receive(minimumIncompleteLength: 1, maximumLength: 65_536) { _, _, _, _ in }
        }
        listener.stateUpdateHandler = { [weak self] state in
            if case .ready = state { self?.ready.signal() }
        }
        listener.start(queue: queue)
    }

    /// The port the system gave, once the listener is ready; nil if it did not start in time.
    func waitForPort(timeout: TimeInterval) -> UInt16? {
        guard ready.wait(timeout: .now() + timeout) == .success else { return nil }
        return listener.port?.rawValue
    }

    func stop() {
        queue.sync {
            connections.forEach { $0.cancel() }
            connections.removeAll()
        }
        listener.cancel()
    }
}
