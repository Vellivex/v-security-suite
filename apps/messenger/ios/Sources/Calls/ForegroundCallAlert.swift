// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import SwiftUI

extension ForegroundCallSignal {
    func effective(maximum: Bool) -> Self {
        maximum && self == .ring ? .tap : self
    }

    /// A banner has no relay connection to observe early hang-up. Signal
    /// once there. Only the live call review may repeat an opted-in alert.
    func pulse(at index: Int, review: Bool, foreground: Bool, captured: Bool,
               expires: Int64, now: Int64) -> Bool {
        guard self != .quiet, foreground, !captured, now > 0, expires > now,
              expires - now <= CallInvitation.lifetime + 10_000 else { return false }
        return (0..<(self == .ring && review ? 4 : 1)).contains(index)
    }
}

@MainActor enum ForegroundCallAlert {
    // This short UI sound has no caller information. Never write a ringtone
    // to disk, change an audio route or start a recording session to signal.
    static let tone: Data = {
        var data = Data()
        func word<T: FixedWidthInteger>(_ value: T) {
            withUnsafeBytes(of: value.littleEndian) { data.append(contentsOf: $0) }
        }
        let rate = 16_000, frames = 4_800
        data.append(contentsOf: "RIFF".utf8)
        word(UInt32(36 + frames * 2))
        data.append(contentsOf: "WAVEfmt ".utf8)
        word(UInt32(16))
        word(UInt16(1))
        word(UInt16(1))
        word(UInt32(rate))
        word(UInt32(rate * 2))
        word(UInt16(2))
        word(UInt16(16))
        data.append(contentsOf: "data".utf8)
        word(UInt32(frames * 2))
        for i in 0..<frames {
            let phase = Double(i % 2400)
            let gain = max(0, min(1, min(phase / 100, (1700 - phase) / 400)))
            word(Int16(5_500 * gain * sin(2 * Double.pi * 720 * phase / Double(rate))))
        }
        return data
    }()

    static func play(review: Bool, expires: Int64,
                     signal: @MainActor () -> ForegroundCallSignal) async {
        var player: AVAudioPlayer?
        defer { player?.stop() }
        for index in 0..<4 {
            guard !Task.isCancelled else { return }
            let mode = signal()
            let active = UIApplication.shared.applicationState == .active &&
                UIApplication.shared.isProtectedDataAvailable
            guard mode.pulse(at:index,review:review,foreground:active,captured:UIScreen.main.isCaptured,
                             expires:expires,now:CallInvitation.now) else { return }
            UIImpactFeedbackGenerator(style:.medium).impactOccurred()
            let session = AVAudioSession.sharedInstance()
            if mode == .ring, session.category == .ambient || session.category == .soloAmbient,
               !session.isOtherAudioPlaying {
                player = try? AVAudioPlayer(data:tone)
                _ = player?.play()
            }
            guard mode == .ring else { return }
            do { try await Task.sleep(for:.milliseconds(review ? 2_800 : 350)) }
            catch { return }
        }
    }
}

extension View {
    @MainActor func foregroundCallAlert(model: VxMessenger, invitation: VxForegroundInvite) -> some View {
        task(id:invitation.id) { @MainActor in
            await ForegroundCallAlert.play(review:false,expires:invitation.expires) {
                guard !model.maximumRequested, model.ready, !model.lockedOut,
                      !model.calls.visible, !model.conference.busy,
                      model.pendingCall?.id == invitation.id, !model.blocked.contains(invitation.peer),
                      model.selected?.id != invitation.roomID else { return .quiet }
                return (try? model.voicePreferences().incomingAlert) ?? .quiet
            }
        }
    }
}
