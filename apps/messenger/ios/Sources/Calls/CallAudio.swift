// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
#if canImport(AVFoundation)
import AVFoundation
#endif

enum CallOutput: String {
    case receiver = "Earpiece", speaker = "Speaker", accessory = "Audio accessory", unknown = "System audio"
    var builtIn: Bool { self == .receiver || self == .speaker }
}

@MainActor protocol CallAudioDevice: AnyObject {
    var output: CallOutput { get }
    func setSpeaker(_ enabled: Bool) throws
    func releaseRoute()
}

struct CallAudioState: Equatable {
    private(set) var output = CallOutput.unknown
    private(set) var unchanged = false

    mutating func refresh(_ current: CallOutput) {
        if output != current { unchanged = false }
        output = current
    }

    @MainActor mutating func toggle(active: Bool, on device: CallAudioDevice) {
        guard active else { return }
        // A stale tap must never switch newly connected headphones to speaker.
        let current = device.output
        guard current == output, current.builtIn else { refresh(current); return }
        let enabling = current == .receiver
        do {
            try device.setSpeaker(enabling)
            output = device.output
            unchanged = output != (enabling ? .speaker : .receiver)
        } catch {
            output = device.output
            unchanged = true
        }
    }
}

#if canImport(AVFoundation)
/// WebKit owns microphone capture. Only a deliberate tap in a connected call
/// may adjust audio routing. Never activate a session here or name accessories.
@MainActor final class CallPhoneAudio: CallAudioDevice {
    private var prior: (AVAudioSession.Category, AVAudioSession.Mode, AVAudioSession.CategoryOptions)?
    private var overrideSet = false

    var output: CallOutput {
        let ports = AVAudioSession.sharedInstance().currentRoute.outputs
        guard ports.count == 1, let port = ports.first else { return .unknown }
        switch port.portType {
        case .builtInReceiver: return .receiver
        case .builtInSpeaker: return .speaker
        default: return .accessory
        }
    }

    func setSpeaker(_ enabled: Bool) throws {
        guard output == (enabled ? .receiver : .speaker) else { throw CallFailure.denied }
        let audio = AVAudioSession.sharedInstance()
        if audio.category != .playAndRecord || (!enabled && audio.categoryOptions.contains(.defaultToSpeaker)) {
            let previous = (audio.category, audio.mode, audio.categoryOptions)
            try audio.setCategory(.playAndRecord, mode: .voiceChat, options: [])
            if prior == nil { prior = previous }
        }
        guard output.builtIn else { throw CallFailure.denied }
        try audio.overrideOutputAudioPort(enabled ? .speaker : .none)
        overrideSet = enabled
    }

    func releaseRoute() {
        guard overrideSet || prior != nil else { return }
        let audio = AVAudioSession.sharedInstance()
        if overrideSet { try? audio.overrideOutputAudioPort(.none) }
        if let prior, audio.category == .playAndRecord, audio.mode == .voiceChat {
            try? audio.setCategory(prior.0, mode: prior.1, options: prior.2)
        }
        overrideSet = false
        prior = nil
    }
}
#endif
