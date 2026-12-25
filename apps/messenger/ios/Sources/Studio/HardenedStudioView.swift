// SPDX-License-Identifier: AGPL-3.0-only
import AVKit
import PhotosUI
import SwiftUI

@MainActor
struct HardenedStudioView: View {
    private let onUse: ((StudioOutput) -> Void)?
    @StateObject private var studio = StudioSession()
    @State private var pick: PhotosPickerItem?
    @State private var activity: StudioActivity?
    @State private var position = 0.0
    @AppStorage("studio.note.voice") private var noteVoice = StudioVoice.lower
    @AppStorage("studio.video.voice") private var videoVoice = StudioVoice.muted
    @Environment(\.scenePhase) private var phase

    init(onUse: ((StudioOutput) -> Void)? = nil) { self.onUse = onUse }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                if studio.recording {
                    recording
                } else if studio.busy {
                    ProgressView(studio.input == nil ? "Preparing…" : "Rendering on this iPhone…")
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 64)
                } else if let output = studio.result {
                    preview(output)
                } else if let input = studio.input {
                    editor(input)
                } else {
                    start
                }
                if let error = studio.error {
                    Label(error, systemImage: "exclamationmark.triangle").font(.callout)
                }
                if studio.input != nil || studio.recording || studio.busy {
                    Button(studio.busy ? "Cancel" : "Discard and start again", role: .destructive) { studio.reset() }
                        .frame(maxWidth: .infinity)
                }
            }
            .padding()
            .frame(maxWidth: 600)
            .frame(maxWidth: .infinity)
        }
        .navigationTitle("Privacy studio")
        .sheet(item: $activity) { item in item }
        .onChange(of: pick) { _, value in
            guard let value else { return }
            position = 0
            pick = nil
            studio.load(value, videoVoice: videoVoice)
        }
        .onChange(of: studio.options.voice) { _, preset in
            if studio.input?.kind == .note, preset.cents != nil { noteVoice = preset }
            if studio.input?.kind == .video {
                // Retaining someone's natural voice always needs a fresh choice.
                videoVoice = preset == .original ? .muted : preset
            }
        }
        .onChange(of: phase) { _, new in
            if new != .active { studio.player?.pause() }
            if new == .background || (new != .active && studio.recording) { studio.reset() }
        }
        .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.interruptionNotification)) { _ in
            if studio.recording { studio.reset() }
        }
        .onDisappear { if activity == nil { studio.reset() } }
    }

    private var start: some View {
        VStack(alignment: .leading, spacing: 20) {
            Image(systemName: "waveform.and.mic")
                .font(.system(size: 38, weight: .medium)).foregroundStyle(.tint)
            Text("Make a private copy").font(.title2.bold())
            Text("Change a voice, mask a face or cover sensitive details. Review the new copy before sharing. Your original stays where it is.")
                .foregroundStyle(.secondary)
            Button { studio.record(preset: noteVoice) } label: {
                Label("Record a voice note", systemImage: "mic.fill").frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            PhotosPicker(selection: $pick, matching: .any(of: [.images, .videos]), preferredItemEncoding: .current) {
                Label("Choose a photo or video", systemImage: "photo.on.rectangle").frame(maxWidth: .infinity)
            }
            .buttonStyle(.bordered)
            Divider()
            Text("Recording defaults").font(.headline)
            voiceMenu(label: "Voice notes", voice: $noteVoice, video: false)
            voiceMenu(label: "Video sound", voice: $videoVoice, video: true, originals: false)
            Text("Up to 2 minutes and 100 MB per source. Processing stays on this phone. Photos may download the item you select from iCloud. An effect can still leave you recognisable.")
                .font(.footnote).foregroundStyle(.secondary)
        }
    }

    private var recording: some View {
        VStack(spacing: 20) {
            Image(systemName: "waveform.circle.fill").font(.system(size: 56)).foregroundStyle(.red)
            Text("Recording").font(.headline)
            Text("\(studio.seconds / 60):\(String(format: "%02d", studio.seconds % 60))")
                .font(.largeTitle.monospacedDigit())
            ProgressView(value: Double(studio.seconds), total: StudioInput.durationLimit)
            Text("The voice effect is applied after recording.").font(.callout)
            Button("Stop and edit", systemImage: "stop.fill") { studio.finish() }.buttonStyle(.borderedProminent)
        }
        .frame(maxWidth: .infinity)
    }

    private func voiceMenu(label: String, voice: Binding<StudioVoice>, video: Bool, originals: Bool = true) -> some View {
        LabeledContent(label) {
            Picker(label, selection: voice) {
                ForEach(StudioVoice.allCases.filter {
                    $0.cents != nil || (video && ($0 == .muted || originals))
                }, id: \.self) { option in
                    Text(option.rawValue).tag(option)
                }
            }
            .labelsHidden()
            .pickerStyle(.menu)
        }
    }

    @ViewBuilder
    private func editor(_ input: StudioInput) -> some View {
        if let poster = studio.poster {
            Label("Original · choose what to hide", systemImage: "eye").font(.headline)
            StudioMaskCanvas(image: poster, active: studio.options.mask == .area, regions: $studio.options.regions)
            if input.kind == .video {
                Slider(value: $position, in: 0...1, onEditingChanged: { moving in
                    if !moving { studio.seek(to: position) }
                }).accessibilityLabel("Choose reference frame")
            }
            Picker("Hide", selection: $studio.options.mask) {
                ForEach(StudioMask.allCases.filter { $0 != .none || input.kind == .video }, id: \.self) {
                    Text($0.rawValue).tag($0)
                }
            }.pickerStyle(.segmented)
            if studio.options.mask != .none {
                Picker("Treatment", selection: $studio.options.treatment) {
                    ForEach(StudioTreatment.allCases, id: \.self) { Text($0.rawValue).tag($0) }
                }.pickerStyle(.segmented)
            }
            if studio.options.mask == .area {
                Text("Drag across the image to cover up to eight areas. Areas stay fixed throughout a video.")
                    .font(.callout)
                Button("Undo last area", systemImage: "arrow.uturn.backward") { _ = studio.options.regions.popLast() }
                    .disabled(studio.options.regions.isEmpty)
            } else if studio.options.mask == .faces {
                Text("Each frame is checked separately. Frames with no detections are fully masked. The detector may still miss a face beside another person.")
                    .font(.callout)
            } else if studio.options.mask == .none {
                Text("The entire picture will remain visible.").font(.callout.bold())
            }
        }
        if input.kind != .photo {
            voiceMenu(label: input.kind == .video ? "Video sound" : "Voice effect",
                      voice: $studio.options.voice, video: input.kind == .video)
            if studio.options.voice == .original {
                Text("Your original sound and voice will be audible.").font(.callout.bold())
            }
        }
        Text("Blur can leave clues. Prefer a solid cover for sensitive details. A changed voice can still be identified.")
            .font(.footnote).foregroundStyle(.secondary)
        Button { studio.render() } label: {
            Label("Create preview", systemImage: "wand.and.stars").frame(maxWidth: .infinity)
        }
        .buttonStyle(.borderedProminent)
        .disabled(!studio.options.applicable(to: input.kind))
    }

    @ViewBuilder
    private func preview(_ output: StudioRender) -> some View {
        Label("Edited copy", systemImage: "checkmark.seal").font(.headline)
        if let image = studio.photo {
            Image(decorative: image, scale: 1).resizable().scaledToFit().clipShape(RoundedRectangle(cornerRadius: 14))
                .accessibilityLabel("Review your masked photo")
        } else if let player = studio.player {
            if output.kind == .video {
                StudioPlayer(player: player).frame(height: 320).clipShape(RoundedRectangle(cornerRadius: 14))
            } else {
                Label("\(studio.options.voice.rawValue) · \(studio.seconds) seconds", systemImage: "waveform")
                    .font(.title3).padding(.vertical)
            }
            HStack {
                Button("Play from start", systemImage: "play.fill") {
                    player.seek(to: .zero)
                    player.play()
                }
                Button("Pause", systemImage: "pause.fill") { player.pause() }
            }.buttonStyle(.bordered)
        }
        if output.kind == .video && studio.options.voice == .original {
            Text("This copy includes the original audio.").font(.callout.bold())
        }
        Text("Listen and check the whole copy. Shared files can be saved or forwarded by others.")
            .font(.callout).foregroundStyle(.secondary)
        Toggle("I reviewed this copy", isOn: $studio.reviewed)
        if let onUse {
            Button("Use edited copy in chat", systemImage: "message") { studio.handoff(onUse) }
                .buttonStyle(.borderedProminent).disabled(!studio.reviewed)
        }
        Button("Share edited copy", systemImage: "square.and.arrow.up") {
            guard studio.reviewed else { return }
            studio.player?.pause()
            activity = StudioActivity(render: output)
        }.buttonStyle(.bordered).disabled(!studio.reviewed)
        Button("Edit again", systemImage: "slider.horizontal.3") { studio.discardPreview() }
    }
}

private struct StudioMaskCanvas: View {
    let image: CGImage
    let active: Bool
    @Binding var regions: [CGRect]
    @State private var pending: CGRect?

    var body: some View {
        Image(decorative: image, scale: 1).resizable().scaledToFit()
            .overlay {
                if active {
                    GeometryReader { proxy in
                        let size = proxy.size
                        ZStack(alignment: .topLeading) {
                            Color.clear
                            ForEach(Array((regions + [pending].compactMap { $0 }).enumerated()), id: \.offset) { _, box in
                                Rectangle()
                                    .fill(.black.opacity(0.56))
                                    .overlay { Rectangle().stroke(.white, lineWidth: 2) }
                                    .frame(width: box.width * size.width, height: box.height * size.height)
                                    .offset(x: box.minX * size.width, y: box.minY * size.height)
                            }
                        }
                        .contentShape(Rectangle())
                        .gesture(DragGesture(minimumDistance: 2).onChanged { value in
                            guard size.width > 0, size.height > 0, regions.count < StudioOptions.maxRegions else { return }
                            let rect = CGRect(x: value.startLocation.x / size.width, y: value.startLocation.y / size.height,
                                              width: value.translation.width / size.width,
                                              height: value.translation.height / size.height)
                                .standardized.intersection(StudioOptions.bounds)
                            pending = StudioOptions.valid(rect) ? rect : nil
                        }.onEnded { _ in
                            if let pending, regions.count < StudioOptions.maxRegions { regions.append(pending) }
                            pending = nil
                        })
                    }
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 14))
            .accessibilityLabel("Unedited reference image")
    }
}
