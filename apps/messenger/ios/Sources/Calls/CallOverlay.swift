// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import AVFoundation
import UIKit
import Combine

@MainActor struct CallOverlay: View {
    @ObservedObject var coordinator: CallCoordinator
    @Environment(\.scenePhase) private var scene
    @State private var access = CallAccess.current
    @State private var silenced = false
    private var needsCamera: Bool { coordinator.video && !coordinator.choices.withoutCamera }
    private var hasAccess: Bool { access.permits(mic: true, video: needsCamera) }
    private let accent = Color(red: 0.40, green: 0.91, blue: 0.83)
    private var title: String {
        let medium = coordinator.video ? "video" : "voice"
        return coordinator.incoming ? "Incoming \(medium) call" : "Private \(medium) call"
    }

    private var expanded: Bool {
        coordinator.expandedVideo && coordinator.video && coordinator.stage == .connected && !coordinator.paused
    }

    var body: some View {
        Group {
            if coordinator.visible {
                VStack(spacing: 12) {
                    switch coordinator.stage {
                    case .failed:
                        Spacer()
                        Image(systemName: "phone.down.circle").font(.system(size: 50)).foregroundStyle(accent)
                        Text("Call ended").font(.title2.bold())
                        Text(coordinator.status).multilineTextAlignment(.center)
                        Button("Done", action: coordinator.dismiss).buttonStyle(.borderedProminent)
                        Spacer()
                    case .review:
                        review
                    default:
                        live
                    }
                }
                .foregroundStyle(.white)
                .padding(.horizontal, expanded ? 0 : 16).padding(.vertical, expanded ? 0 : 10)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .background(Color(red: 0.043, green: 0.075, blue: 0.118).ignoresSafeArea())
                .tint(accent)
                .environment(\.colorScheme, .dark)
                .accessibilityAddTraits(.isModal)
                .privacySensitive()
                .onDisappear { if coordinator.visible { coordinator.interrupt() } }
            }
        }
        .onChange(of: scene) { _, phase in
            if phase == .active {
                access = .current
                if coordinator.stage == .review { coordinator.checkRelay() }
            } else { coordinator.invalidateReadiness() }
            if phase == .background || (phase == .inactive && coordinator.browser != nil) { coordinator.interrupt() }
        }
        .onChange(of: coordinator.stage) { previous, current in
            if current == .idle || current == .failed { silenced = false }
            if previous == .review, current != .idle && current != .failed { silenced = true }
        }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification)
            .receive(on: DispatchQueue.main)) { note in
            guard coordinator.browser != nil,
                  let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
                  AVAudioSession.InterruptionType(rawValue: raw) == .began else { return }
            coordinator.interrupt()
        }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.routeChangeNotification)
            .receive(on: DispatchQueue.main)) { note in
            guard coordinator.browser != nil else { return }
            if let raw = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt,
               AVAudioSession.RouteChangeReason(rawValue: raw) == .oldDeviceUnavailable {
                // Stop if headphones disappear rather than continue over the speaker.
                coordinator.interrupt()
            } else {
                coordinator.refreshAudio()
            }
        }
        .onReceive(Publishers.MergeMany([
            UIApplication.willResignActiveNotification,
            AVAudioSession.mediaServicesWereLostNotification,
            AVAudioSession.mediaServicesWereResetNotification
        ].map { NotificationCenter.default.publisher(for: $0) }).receive(on: DispatchQueue.main)) { _ in
            if coordinator.browser != nil { coordinator.interrupt() }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIScreen.capturedDidChangeNotification)) { _ in
            if UIScreen.main.isCaptured { coordinator.interrupt() }
        }
    }

    private var heading: some View {
        VStack(spacing: 6) {
            Label(title, systemImage: coordinator.video ? "video.fill" : "phone.fill")
                .font(.subheadline.weight(.semibold)).foregroundStyle(accent)
            ProtectedMessageText(text:coordinator.peerID, maximum:coordinator.maximum)
                .font(.title3.bold()).lineLimit(2).minimumScaleFactor(0.8)
            if !coordinator.status.isEmpty {
                Text(coordinator.status).font(.callout).foregroundStyle(.secondary).multilineTextAlignment(.center)
            }
            if let detail = coordinator.detail {
                Text(detail).font(.footnote).foregroundStyle(.secondary).multilineTextAlignment(.center)
            }
            if let seconds = coordinator.elapsedSeconds {
                HStack {
                    Text(verbatim: String(format: "%02d:%02d", seconds / 60, seconds % 60)).monospacedDigit()
                    Text(coordinator.audio.output.rawValue)
                }.font(.subheadline.weight(.medium))
                if coordinator.audio.unchanged {
                    Text("iPhone could not confirm the change. Check your audio output.")
                        .font(.footnote).multilineTextAlignment(.center)
                }
            }
        }
    }

    @ViewBuilder private var review: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                heading.frame(maxWidth: .infinity)
                if coordinator.incoming, coordinator.incomingSignal == .ring, !silenced {
                    Button("Silence alert", systemImage:"bell.slash") { silenced = true }
                        .buttonStyle(.bordered).frame(maxWidth:.infinity)
                }
                if coordinator.video && coordinator.incoming {
                    Toggle("Keep my camera off", isOn: Binding(
                        get: { coordinator.choices.withoutCamera }, set: { coordinator.keepCameraOff($0) }))
                }
                if !hasAccess {
                    CallPermissionSettings(camera: needsCamera, embedded: true, refreshed: { access = .current })
                }
                routePanel
                mediaPanel
                Label("Keep Messenger open. Leaving this screen or sharing your display ends the call.",
                      systemImage: "lock.fill").font(.footnote).foregroundStyle(.secondary)
            }.padding(.vertical, 6)
        }
        .onAppear { access = .current }
        .onChange(of: coordinator.choices.route, initial:true) { _,_ in
            if scene == .active { coordinator.checkRelay() }
        }
        .task(id:silenced) { @MainActor in
            guard coordinator.incoming, !silenced, scene == .active else { return }
            await ForegroundCallAlert.play(review:true, expires:coordinator.invitationExpiry) {
                guard !silenced, scene == .active else { return .quiet }
                return coordinator.incomingSignal
            }
        }
        Button {
            coordinator.start()
        } label: {
            Text(coordinator.incoming ? (coordinator.choices.withoutCamera ? "Answer without camera" : "Answer") :
                 (coordinator.video ? "Start video call" : "Start voice call"))
                .font(.headline).frame(maxWidth: .infinity, minHeight: 40)
        }
        .buttonStyle(.borderedProminent).foregroundStyle(.black).disabled(!hasAccess || !coordinator.canStart)
        Button(coordinator.incoming ? "Decline" : "Cancel", role: .destructive, action: coordinator.dismiss)
            .frame(minHeight: 34)
    }

    private var routePanel: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(coordinator.relayOnly ? "Relay required" : "Choose a connection").font(.headline)
            if coordinator.relayOnly {
                Label(coordinator.maximum ? "Maximum Protection" : "Always relay one-to-one calls",
                      systemImage:"lock.fill").font(.callout).foregroundStyle(accent)
            }
            ForEach(coordinator.relayOnly ? [CallRoute.relay] : [.relay, .direct, .discover], id: \.self) { route in
                let checked = coordinator.choices.route == route
                Button {
                    coordinator.choices.route = route
                } label: {
                    HStack(alignment: .top, spacing: 12) {
                        Image(systemName: checked ? "checkmark.circle.fill" : "circle")
                            .font(.title3).foregroundStyle(accent)
                        VStack(alignment: .leading, spacing: 4) {
                            Text(route.rawValue).font(.body.weight(.semibold))
                            Text(explanation(route)).font(.footnote).foregroundStyle(.secondary)
                        }
                        Spacer(minLength: 0)
                    }
                    .padding(12)
                    .background(.white.opacity(checked ? 0.12 : 0.055), in: RoundedRectangle(cornerRadius: 14))
                }
                .buttonStyle(.plain).accessibilityAddTraits(checked ? .isSelected : [])
            }
            if coordinator.choices.route == .relay {
                Text(coordinator.readiness.message).font(.footnote)
                if coordinator.readiness == .unavailable {
                    Button("Check relay again", action:coordinator.checkRelay).buttonStyle(.bordered)
                }
            }
        }
    }

    private func explanation(_ route: CallRoute) -> String {
        switch route {
        case .direct:
            return "Your contact may see your IP address. Some networks block direct calls."
        case .discover:
            return "Cloudflare helps find a route. Cloudflare and your contact may see your IP address."
        case .relay:
            return "Hides your IP from your contact. The relay sees it. Capacity is shared and limited. If unavailable, the call stops."
        }
    }

    private var mediaPanel: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Before you connect").font(.headline)
            if let issue = coordinator.mediaIssue {
                Label(issue.message,systemImage:"exclamationmark.triangle").font(.callout).foregroundStyle(.orange)
            } else if coordinator.hardened {
                HStack {
                    Label("Voice effect", systemImage: "waveform")
                    Spacer()
                    Picker("Voice effect", selection: $coordinator.choices.voice) {
                        ForEach(CallVoice.allCases, id: \.self) { voice in Text(voice.rawValue).tag(voice) }
                    }
                    .pickerStyle(.menu).labelsHidden()
                }
                if coordinator.video && !coordinator.choices.withoutCamera {
                    Toggle("Blur my whole picture", isOn: $coordinator.choices.blur)
                }
                Text("Changes here apply to this call only. Voice effects and blur can still leave you recognisable.")
                    .font(.footnote).foregroundStyle(.secondary)
            } else {
                Text(needsCamera ? "Original voice and unmasked camera" : "Original voice")
                    .font(.callout)
            }
            if coordinator.video && !coordinator.choices.withoutCamera {
                Toggle("Use less data", isOn: $coordinator.choices.saveData)
                Button { coordinator.preview(camera: true) } label: { Label("Preview camera", systemImage: "video") }
                    .buttonStyle(.bordered).disabled(!access.camera || !coordinator.canPreview)
            }
            Button { coordinator.preview(camera: false) } label: { Label("Record a voice preview", systemImage: "waveform") }
                .buttonStyle(.bordered).disabled(!access.microphone || !coordinator.canPreview)
            Text("Previews stay on this phone. Your 2½ second sample plays back once.")
                .font(.footnote).foregroundStyle(.secondary)
        }
        .padding(14).background(.white.opacity(0.055), in: RoundedRectangle(cornerRadius: 16))
    }

    @ViewBuilder private var live: some View {
        if !expanded { heading }
        if let browser = coordinator.browser {
            CallSurface(browser: browser).id(ObjectIdentifier(browser))
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .clipShape(RoundedRectangle(cornerRadius: expanded ? 0 : 18))
                .overlay(alignment: .bottom) {
                    if expanded {
                        HStack {
                            Button(action: coordinator.toggleVideoSize) {
                                Image(systemName: "arrow.down.right.and.arrow.up.left")
                                    .frame(width: 48, height: 48).background(.black.opacity(0.72), in: Circle())
                            }.accessibilityLabel("Show call controls")
                            Button(role: .destructive, action: coordinator.dismiss) {
                                Image(systemName: "phone.down.fill")
                                    .frame(width: 48, height: 48).background(.red, in: Circle())
                            }.accessibilityLabel("End call")
                        }.font(.title3).buttonStyle(.plain).foregroundStyle(.white).padding(.bottom, 8)
                    }
                }
                .overlay {
                    if (!coordinator.video && coordinator.stage != .preview) ||
                       (coordinator.stage == .preview && !coordinator.previewCamera) {
                        Image(systemName: coordinator.muted ? "mic.slash.fill" : "waveform")
                            .font(.system(size: 58)).foregroundStyle(accent)
                    }
                }
        } else {
            Spacer()
            ProgressView().tint(accent)
            Spacer()
        }
        if coordinator.stage == .preview {
            Button("Stop preview", action: { coordinator.endPreview() }).buttonStyle(.bordered)
        } else if !expanded {
            if coordinator.paused { Button("Resume sound", action: coordinator.resumePlayback).buttonStyle(.bordered) }
            if coordinator.stage == .connected || coordinator.stage == .connecting { controls }
            Button(role: .destructive, action: coordinator.dismiss) {
                Label(coordinator.stage == .authorizing ? "Cancel" : "End call", systemImage: "phone.down.fill")
                    .font(.headline).frame(maxWidth: .infinity, minHeight: 40)
            }.buttonStyle(.borderedProminent).tint(.red)
        }
    }

    private var controls: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 10) {
                Button(coordinator.muted ? "Unmute" : "Mute", action: coordinator.mute)
                if coordinator.audio.output.builtIn {
                    Button(coordinator.audio.output == .speaker ? "Use earpiece" : "Use speaker",
                           action: coordinator.toggleSpeaker).disabled(coordinator.stage != .connected)
                }
                if coordinator.video && coordinator.stage == .connected && !coordinator.paused {
                    Button("Full screen", action: coordinator.toggleVideoSize)
                }
                if coordinator.video && !coordinator.choices.withoutCamera {
                    Button(coordinator.camera ? "Camera off" : "Camera on", action: coordinator.toggleCamera)
                        .disabled(!coordinator.camera && coordinator.stage != .connected)
                    if coordinator.camera {
                        Button("Flip", action: coordinator.switchCamera).disabled(coordinator.stage != .connected)
                        if coordinator.choices.blur && coordinator.hardened {
                            Button("Edit blur", action: coordinator.editMask).disabled(coordinator.stage != .connected)
                        }
                    }
                }
                if coordinator.hardened {
                    Menu("Voice · " + coordinator.choices.voice.rawValue) {
                        ForEach(CallVoice.allCases, id: \.self) { voice in
                            Button(voice.rawValue) { coordinator.changeVoice(voice) }
                        }
                    }
                    .disabled(coordinator.switchingVoice || coordinator.stage != .connected)
                }
            }.buttonStyle(.bordered).controlSize(.large)
        }
    }
}
