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
    @EnvironmentObject private var messenger: VxMessenger
    @State private var preferences: VoicePreferences?
    @State private var defaultIssue: VoicePreferenceIssue?
    @State private var noteVoice = StudioVoice.lower
    @State private var videoVoice = StudioVoice.muted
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
        .onAppear { loadDefaults() }
        .onChange(of: messenger.entitlementCurrent) { _, current in
            if !current { revoke(.expired) }
            else { loadDefaults() }
        }
        .onChange(of: messenger.userID) { _, _ in revoke(.changed) }
        .onChange(of: pick) { _, value in
            guard let value else { return }
            position = 0
            pick = nil
            guard checkAccess(), videoVoice != .original else { return }
            studio.load(value, videoVoice: videoVoice)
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

    private func loadDefaults() {
        guard studio.input == nil, !studio.busy, !studio.recording else { return }
        do {
            let saved = try messenger.voicePreferences()
            noteVoice = try saved.studioVoice(for:.note,entitled:messenger.entitlementCurrent)
            videoVoice = try saved.studioVoice(for:.video,entitled:messenger.entitlementCurrent)
            preferences = saved
            defaultIssue = nil
        } catch let issue as VoicePreferenceIssue { revoke(issue) }
        catch { revoke(.unavailable) }
    }

    private func revoke(_ issue: VoicePreferenceIssue) {
        preferences = nil
        defaultIssue = issue
        activity = nil
        studio.reset()
    }

    private func checkAccess() -> Bool {
        guard messenger.entitlementCurrent else { revoke(.expired); return false }
        guard messenger.calls.stage == .idle, !messenger.conference.busy, !UIScreen.main.isCaptured,
              let preferences, (try? messenger.voicePreferences()) == preferences
        else { revoke(.changed); return false }
        return true
    }

    private var start: some View {
        VStack(alignment: .leading, spacing: 20) {
            Image(systemName: "waveform.and.mic")
                .font(.system(size: 38, weight: .medium)).foregroundStyle(.tint)
            Text("Make a private copy").font(.title2.bold())
            Text("Change a voice, mask a face or cover sensitive details. Review the new copy before sharing. Your original stays where it is.")
                .foregroundStyle(.secondary)
            if let defaultIssue {
                Label(defaultIssue.message,systemImage:"exclamationmark.triangle").foregroundStyle(.orange)
                Button("Try again") { loadDefaults() }
            } else if preferences != nil {
                Button {
                    guard checkAccess(), noteVoice.cents != nil else { return }
                    studio.record(preset:noteVoice)
                } label: {
                    Label("Record a voice note", systemImage: "mic.fill").frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                PhotosPicker(selection: $pick, matching: .any(of: [.images, .videos]), preferredItemEncoding: .current) {
                    Label("Choose a photo or video", systemImage: "photo.on.rectangle").frame(maxWidth: .infinity)
                }
                .buttonStyle(.bordered)
                Divider()
                Text("For this edit").font(.headline)
                voiceMenu(label: "Voice notes", voice: $noteVoice, video: false)
                voiceMenu(label: "Video sound", voice: $videoVoice, video: true, originals: false)
            }
            NavigationLink("Voice and camera defaults") { VoicePreferenceScreen(model:messenger) }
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

    @State private var editingEnd = false
    @State private var scrubbing = false

    private func timeLabel(_ point: StudioMovement.Keyframe?, label: String) -> String {
        guard let point else { return label }
        return label + String(format: " · %.2f s", point.time.seconds)
    }

    private func instructions(_ path: StudioMovement) -> String {
        if path.start == nil { return "Choose a starting frame and drag a box over the detail." }
        guard let time = studio.frameTime, !scrubbing else { return "Choose a frame with the slider." }
        if !path.canDraw(at: time, editingEnd: editingEnd) {
            return editingEnd ? "Move the slider past the start. Drag the box at its new position."
                : "Move the slider before the end. Drag the box at its starting position."
        }
        return editingEnd ? "Drag to set the end position on this frame." : "Drag to change the start position on this frame."
    }

    private func addArea(_ box: CGRect, on displayed: StudioVideoFrame?) {
        guard !scrubbing, !studio.selectingFrame, studio.options.mask == .area,
              studio.options.regions.count < StudioOptions.maxRegions, StudioOptions.valid(box),
              displayed == studio.frameTime else { return }
        if var path = studio.options.movement {
            guard let displayed, displayed.sourceID == studio.input?.sourceID,
                  path.canDraw(at: displayed, editingEnd: editingEnd) else { return }
            let point = StudioMovement.Keyframe(time: displayed, area: box)
            if editingEnd { path.end = point }
            else {
                path.start = point
                if path.end == nil { editingEnd = true }
            }
            studio.options.movement = path
        } else {
            studio.options.regions.append(box)
        }
    }

    private var canDraw: Bool {
        guard !scrubbing, !studio.selectingFrame, studio.options.mask == .area,
              studio.options.regions.count < StudioOptions.maxRegions else { return false }
        if studio.input?.kind == .photo { return true }
        guard let time = studio.frameTime else { return false }
        return studio.options.movement?.canDraw(at: time, editingEnd: editingEnd) ?? true
    }

    private func movingArea(at frame: StudioVideoFrame?) -> CGRect? {
        guard let path = studio.options.movement, let frame else { return nil }
        if path.ready { return try? path.area(at: frame) }
        return path.start?.time == frame ? path.start?.area : nil
    }

    @ViewBuilder private func referenceImage(_ poster: CGImage, video: Bool) -> some View {
        let displayed = studio.frameTime
        if let path = studio.options.movement {
            Picker("Position to edit", selection: $editingEnd) {
                Text(timeLabel(path.start, label: "Start")).tag(false)
                Text(timeLabel(path.end, label: "End")).tag(true)
            }
            .pickerStyle(.segmented)
            .disabled(path.start == nil)
            .onChange(of: editingEnd) { _, end in
                guard let selected = end ? path.end : path.start else { return }
                position = selected.time.seconds / selected.time.duration
                studio.seek(to: position)
            }
            Text(instructions(path)).font(.callout)
        }
        StudioMaskCanvas(image: poster, active: canDraw,
                         regions: studio.options.mask == .area ? studio.options.regions : [],
                         moving: movingArea(at: displayed)) { addArea($0, on: displayed) }
            .id(displayed?.seconds)
            .opacity(video && (scrubbing || displayed == nil) ? 0.4 : 1)
            .overlay { if studio.selectingFrame { ProgressView() } }
        if video {
            HStack {
                Slider(value: $position, in: 0...1, onEditingChanged: { moving in
                    scrubbing = moving
                    if !moving { studio.seek(to: position) }
                })
                .accessibilityLabel("Choose reference frame")
                .onDisappear { scrubbing = false }
                if let displayed {
                    Text(verbatim: String(format: "%.2f s", scrubbing ? position * displayed.duration : displayed.seconds))
                        .font(.callout.monospacedDigit())
                }
            }
        }
    }

    @ViewBuilder private func areaControls(video: Bool) -> some View {
        if studio.options.movement != nil {
            Text("The dashed box moves in a straight line between the two positions. It stays in place before and after the move. Fixed areas stay covered. Check the full preview.")
                .font(.callout)
            Button(role: .destructive) { studio.options.movement = nil } label: {
                Label("Remove moving area", systemImage: "trash")
            }
        } else {
            Text(video ? "Drag to cover fixed areas. For a moving detail, add the fixed areas first. You can use up to eight areas in total."
                       : "Drag across the image to cover up to eight areas.").font(.callout)
            if video {
                Button("Add moving area", systemImage: "rectangle.dashed") {
                    editingEnd = false
                    studio.options.movement = StudioMovement()
                }
                .disabled(studio.options.regions.count >= StudioOptions.maxRegions || studio.frameTime == nil)
            }
            Button("Undo last area", systemImage: "arrow.uturn.backward") { _ = studio.options.regions.popLast() }
                .disabled(studio.options.regions.isEmpty)
        }
    }

    @ViewBuilder
    private func editor(_ input: StudioInput) -> some View {
        if let poster = studio.poster {
            Label("Original · choose what to hide", systemImage: "eye").font(.headline)
            referenceImage(poster, video: input.kind == .video)
            Picker("Hide", selection: $studio.options.mask) {
                ForEach(StudioMask.allCases.filter { $0 != .none || input.kind == .video }, id: \.self) {
                    Text($0.rawValue).tag($0)
                }
            }.pickerStyle(.segmented)
            .disabled(studio.options.movement != nil)
            if studio.options.mask != .none {
                Picker("Treatment", selection: $studio.options.treatment) {
                    ForEach(StudioTreatment.allCases, id: \.self) { Text($0.rawValue).tag($0) }
                }.pickerStyle(.segmented)
            }
            if studio.options.mask == .area {
                areaControls(video: input.kind == .video)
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
        Button { if checkAccess() { studio.render() } } label: {
            Label("Create preview", systemImage: "wand.and.stars").frame(maxWidth: .infinity)
        }
        .buttonStyle(.borderedProminent)
        .disabled(scrubbing || !studio.canRender)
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
        if studio.options.movement != nil {
            Text("Check the moving area throughout. It follows the path you drew and can miss changes in direction.")
                .font(.callout.bold())
        }
        Text("Listen and check the whole copy. Shared files can be saved or forwarded by others.")
            .font(.callout).foregroundStyle(.secondary)
        Toggle("I reviewed this copy", isOn: $studio.reviewed)
        if let onUse {
            Button("Use edited copy in chat", systemImage: "message") { if checkAccess() { studio.handoff(onUse) } }
                .buttonStyle(.borderedProminent).disabled(!studio.reviewed)
        }
        Button("Share edited copy", systemImage: "square.and.arrow.up") {
            guard studio.reviewed, checkAccess() else { return }
            studio.player?.pause()
            activity = StudioActivity(render: output)
        }.buttonStyle(.bordered).disabled(!studio.reviewed)
        Button("Edit again", systemImage: "slider.horizontal.3") { studio.discardPreview() }
    }
}

private struct StudioMaskCanvas: View {
    let image: CGImage
    let active: Bool
    let regions: [CGRect]
    let moving: CGRect?
    let add: (CGRect) -> Void
    @GestureState private var pending: CGRect? = nil

    private func selection(_ value: DragGesture.Value, size: CGSize) -> CGRect? {
        guard active, size.width > 0, size.height > 0 else { return nil }
        let rect = CGRect(x: value.startLocation.x / size.width, y: value.startLocation.y / size.height,
                          width: value.translation.width / size.width, height: value.translation.height / size.height)
            .standardized.intersection(StudioOptions.bounds)
        return StudioOptions.valid(rect) ? rect : nil
    }

    private func overlayBox(_ box: CGRect, size: CGSize, dashed: Bool = false) -> some View {
        Rectangle()
            .fill(.black.opacity(0.56))
            .overlay {
                Rectangle().stroke(dashed ? Color.cyan : Color.white,
                                   style: StrokeStyle(lineWidth: 2, dash: dashed ? [6, 3] : []))
            }
            .frame(width: box.width * size.width, height: box.height * size.height)
            .offset(x: box.minX * size.width, y: box.minY * size.height)
    }

    var body: some View {
        Image(decorative: image, scale: 1).resizable().scaledToFit()
            .overlay {
                GeometryReader { proxy in
                    let size = proxy.size
                    ZStack(alignment: .topLeading) {
                        Color.clear
                        ForEach(Array(regions.enumerated()), id: \.offset) { _, box in
                            overlayBox(box, size: size)
                        }
                        if let moving { overlayBox(moving, size: size, dashed: true) }
                        if let pending { overlayBox(pending, size: size) }
                    }
                    .contentShape(Rectangle())
                    .gesture(DragGesture(minimumDistance: 2)
                        .updating($pending) { value, state, _ in state = selection(value, size: size) }
                        .onEnded { value in
                            if let box = selection(value, size: size) { add(box) }
                        })
                    .allowsHitTesting(active)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 14))
            .accessibilityLabel("Unedited reference image")
    }
}
