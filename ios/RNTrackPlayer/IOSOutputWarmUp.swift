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
// - It starts even when another app plays (app owner, 2026-12-09): the session is activated as
//   for playback, so a touch that turns into a scroll may pause the other app's audio, as on
//   Android, where the warm-up takes the audio focus.
// - It ends on stop() (the finger left without playing), when the player itself plays (its own
//   output now runs; RNTrackPlayer.configureAudioSession), or after the app's maximum hold
//   (`outputWarmUpMaxMs`), so a forgotten warm-up never keeps the output on.
// - Locked: the module's queue starts and stops it, the main queue ends it on expiry, and the
//   state publishers ask whether it runs.
// - It logs through a closure (RNTrackPlayer passes IOSPlaybackLog), so the file builds alone in
//   the RNTrackPlayerBackendCore test target.

import AVFoundation
import Foundation

/// How long the output stays warm when nobody stops it, unless the app sets `outputWarmUpMaxMs`
/// (setupPlayer or updateOptions). Longer than a long press; short enough not to keep the output
/// on for nothing.
let outputWarmUpMaxDefaultMs = 10_000

/// What keeps the output running. The real one plays silence through an AVAudioEngine; tests use
/// a fake.
protocol IOSSilentOutput: AnyObject {
    /// Starts playing silence; false when the output could not start (the warm-up is then off).
    func start() -> Bool
    func stop()
}

/// Plays a looping second of silence through the engine's main mixer.
final class IOSSilentEngineOutput: IOSSilentOutput {
    private let engine = AVAudioEngine()
    private let node = AVAudioPlayerNode()
    private var silence: AVAudioPCMBuffer?
    private let log: (String) -> Void

    init(log: @escaping (String) -> Void = { _ in }) {
        self.log = log
        engine.attach(node)
    }

    func start() -> Bool {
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
        node.stop()
        engine.stop()
    }
}

/// Off, or on until stop(), the player's own start, or the maximum hold.
final class IOSOutputWarmUp {
    private let output: IOSSilentOutput
    private let expiryQueue: DispatchQueue
    private let lock = NSLock()
    private var on = false
    private var expiry: DispatchWorkItem?
    private let log: (String) -> Void
    /// Called on the expiry queue when the maximum hold ended the warm-up (the module then
    /// settles its audio session).
    var onExpired: () -> Void = {}

    init(output: IOSSilentOutput, expiryQueue: DispatchQueue = .main, log: @escaping (String) -> Void = { _ in }) {
        self.output = output
        self.expiryQueue = expiryQueue
        self.log = log
    }

    var isOn: Bool {
        lock.lock()
        defer { lock.unlock() }
        return on
    }

    /// Starts the silent output, or keeps it on, for at most `maxHoldMs` from now. Returns
    /// whether it runs.
    @discardableResult
    func start(maxHoldMs: Int) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if !on {
            guard output.start() else { return false }
            on = true
            log("output_warm_up started")
        }
        expiry?.cancel()
        let item = DispatchWorkItem { [weak self] in
            guard let self, self.end(reason: "expired") else { return }
            self.onExpired()
        }
        expiry = item
        expiryQueue.asyncAfter(deadline: .now() + .milliseconds(maxHoldMs), execute: item)
        return true
    }

    /// Ends the warm-up; nothing when it is off.
    func stop(reason: String = "stopped") {
        _ = end(reason: reason)
    }

    /// True when this call ended it.
    private func end(reason: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        expiry?.cancel()
        expiry = nil
        guard on else { return false }
        on = false
        output.stop()
        log("output_warm_up ended reason=\(reason)")
        return true
    }
}
