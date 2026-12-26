// SPDX-License-Identifier: AGPL-3.0-only
import AVKit
import PhotosUI
import SwiftUI

/// Standard media has its own preview, user acknowledgement and export type.
/// A saved effect requires explicit consent to use original audio here.
/// Use Privacy studio to apply it. The two export paths remain separate.
@MainActor
struct StandardMediaView: View {
    let onUse: (StudioOutput) -> Void
    @EnvironmentObject private var messenger: VxMessenger
    @StateObject private var capture = StudioSession()
    @State private var preferences: VoicePreferences?
    @State private var originalNote = false
    @State private var originalVideo = false
    @Environment(\.scenePhase) private var phase
    @State private var pick: PhotosPickerItem?
    @State private var preview: StandardMediaRender?
    @State private var photo: CGImage?
    @State private var player: AVPlayer?
    @State private var reviewed = false
    @State private var error: String?

    init(onUse: @escaping (StudioOutput) -> Void) {
        self.onUse = onUse
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                Label("Standard media", systemImage: "photo.on.rectangle").font(.title2.bold())
                Text("Faces, surroundings and natural voices can identify you. Standard media uses no masks or voice effects. Recipients can save or forward the copy.")
                    .font(.callout)
                if capture.recording {
                    Label("Recording · \(capture.seconds)s", systemImage: "mic.fill")
                        .foregroundStyle(.red).monospacedDigit()
                    Button("Stop and review", systemImage: "stop.fill") { capture.finish() }
                        .buttonStyle(.borderedProminent)
                } else if let preview {
                    review(preview)
                } else if capture.input != nil || capture.busy {
                    if error == nil { ProgressView("Preparing a copy on this iPhone…") }
                } else {
                    if let preferences, !preferences.needsRecordingReview {
                        if preferences.needsOriginalConsent(for:.note) || preferences.needsOriginalConsent(for:.video) {
                            if messenger.entitlementCurrent {
                                NavigationLink("Use saved effects in Privacy studio") {
                                    HardenedStudioView(onUse:onUse)
                                }
                            } else {
                                Text("Saved effects need Hardened access. You can still choose original sound for one item.")
                                    .font(.footnote)
                            }
                        }
                    } else {
                        Text("Review your saved choices before recording or keeping the sound in a video.")
                        NavigationLink("Voice and camera defaults") { VoicePreferenceScreen(model:messenger) }
                    }
                    if let protection = messenger.stickerProtection, let scope = messenger.stickerScope {
                        NavigationLink {
                            StudioReactionPicker(scope:scope,protection:protection,onUse:onUse)
                        } label: { Label("GIFs and stickers",systemImage:"face.smiling") }
                    }
                    NavigationLink {
                        StudioDocumentPicker(onUse:onUse)
                    } label: { Label("Choose a PDF or text file",systemImage:"doc.text") }
                    PhotosPicker(selection: $pick, matching: .any(of: [.images, .videos]),
                                 preferredItemEncoding: .current) {
                        Label("Choose a photo or video", systemImage: "photo").frame(maxWidth: .infinity)
                    }.buttonStyle(.borderedProminent)
                    if let preferences, preferences.needsOriginalConsent(for:.note), !preferences.needsRecordingReview {
                        Text("Your saved voice is " + preferences.note.rawValue + ".").font(.footnote)
                        Toggle("Use my original voice for this note",isOn:$originalNote)
                    }
                    Button {
                        guard active, approved(.note,verify:true) else { changed(); return }
                        capture.recordStandard()
                    } label: {
                        Label("Record a voice note", systemImage: "mic").frame(maxWidth: .infinity)
                    }.buttonStyle(.bordered).disabled(!approved(.note))
                    Text("Choose up to 100 MB and two minutes. Photos may download the selected item from iCloud. A still photo or clip of up to 12 MB can go into chat after review.")
                        .font(.footnote).foregroundStyle(.secondary)
                }
                if let issue = error ?? capture.error {
                    Label(issue, systemImage: "exclamationmark.triangle").font(.callout)
                }
                if capture.busy || capture.recording || capture.input != nil {
                    Button("Discard", role: .destructive) { reset() }
                }
            }
            .frame(maxWidth: 560, alignment: .leading).padding()
        }
        .navigationTitle("Standard media")
        .navigationBarTitleDisplayMode(.inline)
        .privacySensitive()
        .onAppear { loadDefaults() }
        .onChange(of: messenger.userID) { _,_ in reset(); loadDefaults() }
        .onChange(of: capture.error) { _,issue in if issue != nil { originalNote = false } }
        .onChange(of: pick) { _, selected in
            guard let selected else { return }
            reset()
            if active { capture.importStandard(selected) }
        }
        .task(id: capture.input?.url) {
            guard let input = capture.input, active else { return }
            do {
                let copy = try await StudioRenderer.standardCopy(input)
                try Task.checkCancellation()
                guard active, capture.input?.url == input.url else { return }
                let item = copy.derivative
                if item.kind == .photo {
                    photo = try StudioRenderer.sourcePhoto(item.url)
                } else {
                    let asset = try StudioRenderer.restrictedAsset(item.url, movie: item.kind == .video)
                    let local = AVPlayer(playerItem: AVPlayerItem(asset: asset))
                    local.allowsExternalPlayback = false
                    player = local
                }
                preview = copy
            } catch {
                if !Task.isCancelled && capture.input?.url == input.url {
                    self.error = "Couldn’t prepare this copy. Try a different photo or a shorter recording."
                }
            }
        }
        .onChange(of: phase) { _, next in
            if next != .active { reset() }
            else { loadDefaults() }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIScreen.capturedDidChangeNotification)) { _ in
            if UIScreen.main.isCaptured { reset() }
        }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification)) { _ in
            if capture.recording { reset() } else { player?.pause() }
        }
        .onDisappear { reset() }
    }

    private var active: Bool {
        phase == .active && UIApplication.shared.applicationState == .active && !UIScreen.main.isCaptured &&
            messenger.calls.stage == .idle && !messenger.conference.busy
    }

    private func loadDefaults() {
        preferences = try? messenger.voicePreferences()
        originalNote = false
        originalVideo = false
    }

    private func approved(_ kind: StudioKind, audio: Bool = true, verify: Bool = false) -> Bool {
        if kind == .photo || (kind == .video && !audio) { return true }
        guard let preferences else { return false }
        return preferences.permitsOriginal(kind,hasAudio:audio,
            confirmed:kind == .note ? originalNote : originalVideo,
            current:try? messenger.voicePreferences(verify:verify))
    }

    private func changed() {
        reset()
        loadDefaults()
        error = "Check your voice settings and review this item again."
    }

    @ViewBuilder private func review(_ copy: StandardMediaRender) -> some View {
        if let photo {
            Image(decorative: photo, scale: 1).resizable().scaledToFit()
                .accessibilityLabel("Photo preview without a mask")
        } else if let player {
            StudioPlayer(player: player)
                .frame(height: copy.derivative.kind == .video ? 300 : 100)
            Label(copy.hasAudio ? "Natural sound included" : "Silent video",
                  systemImage: copy.hasAudio ? "speaker.wave.2" : "speaker.slash")
            HStack {
                Button("Play from start") { if active { player.seek(to: .zero); player.play() } }
                Button("Pause") { player.pause() }
            }.buttonStyle(.bordered)
        }
        if copy.derivative.kind == .video && copy.hasAudio {
            if let preferences, !preferences.needsRecordingReview {
                if preferences.needsOriginalConsent(for:.video) {
                    Text("Your saved video sound is " + preferences.clip.rawValue + ".").font(.footnote)
                    Toggle("Keep the original soundtrack for this video",isOn:$originalVideo)
                        .onChange(of:originalVideo) { _,_ in reviewed = false }
                }
            } else {
                Text("Discard this video and review Voice and camera in Settings before keeping the original sound.")
            }
        }
        Toggle("I reviewed this standard copy", isOn: $reviewed)
            .disabled(!approved(copy.derivative.kind,audio:copy.hasAudio))
        Button("Add to chat", systemImage: "message") {
            guard active, reviewed, preview?.derivative.url == copy.derivative.url else { return }
            guard approved(copy.derivative.kind,audio:copy.hasAudio,verify:true) else { changed(); return }
            do {
                let output = try StudioOutput(standard: copy)
                reset()
                onUse(output)
            } catch { self.error = "Couldn’t attach this copy. Please record or select it again." }
        }.buttonStyle(.borderedProminent)
            .disabled(!reviewed || !active || !approved(copy.derivative.kind,audio:copy.hasAudio))
        Text("Review the recipient in chat before sending.").font(.footnote).foregroundStyle(.secondary)
    }

    private func reset() {
        pick = nil
        originalNote = false
        originalVideo = false
        reviewed = false
        error = nil
        player?.pause()
        player = nil
        photo = nil
        preview = nil
        capture.reset()
    }
}
