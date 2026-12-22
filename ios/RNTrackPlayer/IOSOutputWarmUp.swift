//
//  IOSOutputWarmUp.swift
//  RNTrackPlayer
//
// Time to first sound, step 5b: keeps the audio output running with silence while the fan's
// finger is on a song, so the player's first sound does not wait for the output to start.
//
// Why: when nothing plays, the first AVPlayer start also starts the output device (CoreAudio's
// IO). Measured on the simulator bench (2026-12-09, alternated series): about 90 ms before the
// player reaches "playing" (timeControlStatus .playing at 152 ms from the touch instead of
// 243-252 ms). With the output already running, that start is gone. Android does the same with a
// silent AudioTrack (OutputWarmUp.kt).
//
// Choices a reader could not guess:
// - Silence through an AVAudioEngine, not a muted AVPlayer: nothing to load, and it starts at once.
// - It starts even when another app plays (app owner, 2026-12-09), with a session that mixes
//   with other apps (RNTrackPlayer.activateAudioSessionForWarmUp): a touch that turns into a
//   scroll does not pause the other app, as on Android, where the app's player takes no focus.
//   The player's own start sets the app's category back and pauses the other app, as before.
// - It never runs while the app's player means to play (play intent on a loading, buffering or
//   ready track, or playing; outputWarmUpWanted): its output already runs or is about to. Same rule as Android, where the
//   warm-up's focus would pause the player.
// - It ends on stop() (the finger left without playing), when the player itself plays (its own
//   output now runs; RNTrackPlayer.endOutputWarmUpIfPlaying, from both backends' state
//   publications), or after the app's maximum hold (`outputWarmUpMaxMs`), so a forgotten warm-up
//   never keeps the output on. An engine the system stopped (interruption, route change) no
//   longer holds the session at once (isOn, isHeld); the next start or stop cleans it up.
// - The engine is built at the first press: an app that never warms never builds it.
// - Off the main queue: its own serial queue starts and stops it and ends it on expiry (an engine
//   start or a session activation on main delayed the play command; bench e2a). A lock guards
//   only its flags, so the main queue's reads never wait for the engine.
// - It also holds the module's audio session decision (audioSessionAction), a pure function, so
//   the RNTrackPlayerBackendCore test target checks it without a session.
// - It logs through a closure (RNTrackPlayer passes IOSPlaybackLog), so the file builds alone in
//   the RNTrackPlayerBackendCore test target.

import AVFoundation
import Foundation

/// How long the output stays warm when nobody stops it, unless the app sets `outputWarmUpMaxMs`
/// (setupPlayer or updateOptions). Longer than a long press; short enough not to keep the output
/// on for nothing.
let outputWarmUpMaxDefaultMs = 10_000

/// Whether a press may warm the output: not while the player plays, nor while it means to play
/// (`playWhenReady`) a track it is still settling (`settling`: loading, buffering or ready), since
/// its output already runs or is about to. A play intent left over after the queue ended, failed
/// or stopped (`settling` false) does not count: nothing is about to play then. Same rule as
/// Android (outputWarmUpWanted).
func outputWarmUpWanted(playWhenReady: Bool, playing: Bool, settling: Bool) -> Bool {
    !playing && !(playWhenReady && settling)
}

/// What `RNTrackPlayer.configureAudioSession` does with the audio session.
enum AudioSessionAction: Equatable {
    /// The warm-up's mixing session (a press holds the output, the player does not mean to play).
    case warmUp
    /// The app's own session: there is a track and the player means to play it.
    case playback
    /// No track and no press: give the session back, so another app may resume.
    case deactivate
    /// Leave the session as it is.
    case keep
}

/// The session the player needs, read by `configureAudioSession`. `warmUpHeld`: a press holds
/// the warm-up's output; `meansToPlay`: the player plays or means to play a track it settles
/// (playerMeansToPlay); `hasItem`: the player has a track; `playIntent`: its play-when-ready.
///
/// A held warm-up with no track yet is never deactivated (DJE-268, 2026-12-22). A tap's play
/// command sets the play intent while the ping-pong orchestrator has no current track
/// (`currentIndex` stays -1 until the load is prepared, after every `setQueue`). Deactivating
/// then stopped the running warm-up output and blocked the main queue about 550 ms (iPhone 15
/// Pro: setActive(false) waits for the IO to stop) before the player was even created: the first
/// sound after a queue change came about 0.66 s after the command instead of about 0.1 s. With a
/// play intent it takes the app's session at once (the output keeps running, and the warm-up's
/// mixing category never outlives the command); without one it is kept as it is. Android never
/// stops its warm-up at the play command either (it ends it at playing), so both phones now
/// behave the same.
func audioSessionAction(warmUpHeld: Bool, meansToPlay: Bool, hasItem: Bool, playIntent: Bool) -> AudioSessionAction {
    if warmUpHeld && !meansToPlay { return .warmUp }
    if playIntent && (hasItem || warmUpHeld) { return .playback }
    if !hasItem && !warmUpHeld { return .deactivate }
    return .keep
}

/// What keeps the output running. The real one plays silence through an AVAudioEngine; tests use
/// a fake.
protocol IOSSilentOutput: AnyObject {
    /// Starts playing silence; false when the output could not start (the warm-up is then off).
    func start() -> Bool
    func stop()
    /// False once the output stopped on its own (the system stopped the engine).
    var isRunning: Bool { get }
}

/// Plays a looping second of silence through the engine's main mixer.
final class IOSSilentEngineOutput: IOSSilentOutput {
    // Built at the first start. start() and stop() run on the warm-up's work queue only;
    // isRunning is also read from the main queue, so `built` is set and read under its own lock.
    private let builtLock = NSLock()
    private var built: (engine: AVAudioEngine, node: AVAudioPlayerNode)?
    private var silence: AVAudioPCMBuffer?
    private let log: (String) -> Void

    init(log: @escaping (String) -> Void = { _ in }) {
        self.log = log
    }

    var isRunning: Bool {
        builtLock.lock()
        let engine = built?.engine
        builtLock.unlock()
        return engine?.isRunning ?? false
    }

    func start() -> Bool {
        builtLock.lock()
        let (engine, node) = built ?? {
            let parts = (engine: AVAudioEngine(), node: AVAudioPlayerNode())
            parts.engine.attach(parts.node)
            built = parts
            return parts
        }()
        builtLock.unlock()
        let format = engine.mainMixerNode.outputFormat(forBus: 0)
        guard format.sampleRate > 0, format.channelCount > 0 else {
            log("output_warm_up no_output_format")
            return false
        }
        // Built again only when the output format changed (another route).
        if silence?.format != format {
            guard let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(format.sampleRate)) else {
                return false
            }
            buffer.frameLength = buffer.frameCapacity
            // A new buffer is not promised to hold zeros.
            if let channels = buffer.floatChannelData {
                for channel in 0..<Int(format.channelCount) {
                    channels[channel].initialize(repeating: 0, count: Int(buffer.frameLength))
                }
            }
            engine.disconnectNodeOutput(node)
            engine.connect(node, to: engine.mainMixerNode, format: format)
            silence = buffer
        }
        do {
            try engine.start()
        } catch {
            log("output_warm_up start_failed error=\(error.localizedDescription)")
            return false
        }
        if let silence {
            node.scheduleBuffer(silence, at: nil, options: .loops)
        }
        node.play()
        return true
    }

    func stop() {
        builtLock.lock()
        let parts = built
        builtLock.unlock()
        parts?.node.stop()
        parts?.engine.stop()
    }
}

/// Off, or on until stop(), the player's own start, or the maximum hold.
///
/// The module asks with request() and release(): both return at once and the work (audio session,
/// engine start or stop) runs in order on the work queue. Starting the engine and activating the
/// session take tens of milliseconds; on the main queue they delayed the play command that
/// follows a short tap (bench e2a, 2026-12-09: about 73 ms, which ate most of the gain).
/// start() and stop() are the synchronous steps that queue runs (tests call them directly).
final class IOSOutputWarmUp {
    private let output: IOSSilentOutput
    private let workQueue: DispatchQueue
    private let expiryQueue: DispatchQueue
    // Guards the flags only, never the output's slow calls, so a read from the main queue
    // (isHeld) never waits for an engine start.
    private let lock = NSLock()
    private var on = false
    /// The latest ask was request() (not release()); its number tells a queued start or an
    /// expiry whether a newer ask came since.
    private var requested = false
    private var generation = 0
    private var expiry: DispatchWorkItem?
    private let log: (String) -> Void
    /// Called on the expiry queue when the maximum hold ended the warm-up (the module then
    /// settles its audio session).
    var onExpired: () -> Void = {}

    init(
        output: IOSSilentOutput,
        workQueue: DispatchQueue = DispatchQueue(label: "rntp.output-warm-up", qos: .userInitiated),
        expiryQueue: DispatchQueue? = nil,
        log: @escaping (String) -> Void = { _ in }
    ) {
        self.output = output
        self.workQueue = workQueue
        self.expiryQueue = expiryQueue ?? workQueue
        self.log = log
    }

    /// Whether the silence runs now (false once the system stopped the engine; the next start
    /// or stop cleans it up).
    var isOn: Bool {
        lock.lock()
        defer { lock.unlock() }
        return on && output.isRunning
    }

    /// Whether the warm-up holds the audio session: asked for (its start may still be queued) or
    /// running. The module keeps the session active meanwhile. Not once the system stopped the
    /// engine (an interruption): the session is then left to the module's usual rules.
    var isHeld: Bool {
        lock.lock()
        defer { lock.unlock() }
        if on && !output.isRunning { return false }
        return requested || on
    }

    /// Asks for the warm-up for at most `maxHoldMs`, without waiting. On the work queue, unless a
    /// release() came meanwhile: `beforeStart` (the module activates the session), then start();
    /// `onFailed` runs there when the output could not start.
    func request(maxHoldMs: Int, beforeStart: @escaping () -> Void = {}, onFailed: @escaping () -> Void = {}) {
        lock.lock()
        requested = true
        generation += 1
        let mine = generation
        lock.unlock()
        workQueue.async { [weak self] in
            guard let self, self.isLatestRequest(mine) else { return }
            beforeStart()
            if !self.start(maxHoldMs: maxHoldMs, generation: mine) {
                self.dropRequest(mine)
                onFailed()
            }
        }
    }

    /// Ends the warm-up without waiting: on the work queue, after any queued start, then `then`.
    func release(reason: String = "stopped", then: @escaping () -> Void = {}) {
        lock.lock()
        requested = false
        generation += 1
        lock.unlock()
        workQueue.async { [weak self] in
            self?.stop(reason: reason)
            then()
        }
    }

    /// Starts the silent output, or keeps it on, for at most `maxHoldMs` from now. Returns
    /// whether it runs. Synchronous: the work queue's step (tests call it directly).
    @discardableResult
    func start(maxHoldMs: Int) -> Bool {
        lock.lock()
        let mine = generation
        lock.unlock()
        return start(maxHoldMs: maxHoldMs, generation: mine)
    }

    private func start(maxHoldMs: Int, generation armedBy: Int) -> Bool {
        lock.lock()
        let stoppedBySystem = on && !output.isRunning
        lock.unlock()
        if stoppedBySystem {
            stop(reason: "output_stopped")
        }
        lock.lock()
        let mustStart = !on
        lock.unlock()
        if mustStart {
            guard output.start() else { return false }
            lock.lock()
            on = true
            lock.unlock()
            log("output_warm_up started")
        }
        let item = DispatchWorkItem { [weak self] in
            guard let self, self.end(reason: "expired") else { return }
            self.dropRequest(armedBy)
            self.onExpired()
        }
        lock.lock()
        expiry?.cancel()
        expiry = item
        lock.unlock()
        expiryQueue.asyncAfter(deadline: .now() + .milliseconds(maxHoldMs), execute: item)
        return true
    }

    /// Ends the warm-up; nothing when it is off. Synchronous: the work queue's step.
    func stop(reason: String = "stopped") {
        _ = end(reason: reason)
    }

    /// True when this call ended it. The output stops outside the lock.
    private func end(reason: String) -> Bool {
        lock.lock()
        expiry?.cancel()
        expiry = nil
        guard on else {
            lock.unlock()
            return false
        }
        on = false
        lock.unlock()
        output.stop()
        log("output_warm_up ended reason=\(reason)")
        return true
    }

    private func isLatestRequest(_ mine: Int) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return requested && generation == mine
    }

    /// The ask numbered `mine` is over (its start failed or its hold expired), unless a newer
    /// ask came since.
    private func dropRequest(_ mine: Int) {
        lock.lock()
        if generation == mine { requested = false }
        lock.unlock()
    }
}
