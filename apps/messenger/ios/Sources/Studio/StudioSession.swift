// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import PhotosUI
import SwiftUI

@MainActor
final class StudioSession: ObservableObject {
    @Published private(set) var recording = false
    @Published private(set) var seconds = 0
    @Published private(set) var input: StudioInput?
    @Published private(set) var poster: CGImage?
    @Published private(set) var result: StudioRender?
    @Published private(set) var photo: CGImage?
    @Published private(set) var player: AVPlayer?
    @Published private(set) var busy = false
    @Published private(set) var error: String?
    @Published var options = StudioOptions() {
        didSet { if oldValue != options { discardPreview() } }
    }
    @Published var reviewed = false

    private var job: Task<Void, Never>?
    private var posterJob: Task<Void, Never>?
    private var recorder: AVAudioRecorder?
    private var take: StudioInput?
    private var priorAudio: (AVAudioSession.Category, AVAudioSession.Mode, AVAudioSession.CategoryOptions)?

    func load(_ item: PhotosPickerItem, videoVoice: StudioVoice) {
        loadSource(item, editorVoice: videoVoice)
    }

    func importStandard(_ item: PhotosPickerItem) { loadSource(item, editorVoice: nil) }

    private func loadSource(_ item: PhotosPickerItem, editorVoice: StudioVoice?) {
        reset()
        busy = true
        job = Task {
            defer { if !Task.isCancelled { busy = false } }
            do {
                guard let source = try await item.loadTransferable(type: StudioInput.self) else { throw StudioError.input }
                try Task.checkCancellation()
                if let videoVoice = editorVoice {
                    let frame = try await StudioRenderer.poster(source)
                    try Task.checkCancellation()
                    options = StudioOptions(voice: source.kind == .video && videoVoice != .original ? videoVoice : .muted)
                    poster = frame
                }
                input = source
            } catch { fail(error) }
        }
    }

    func seek(to time: Double) {
        guard let input, input.kind == .video else { return }
        posterJob?.cancel()
        posterJob = Task {
            do {
                let image = try await StudioRenderer.poster(input, time: time)
                try Task.checkCancellation()
                poster = image
            } catch { fail(error) }
        }
    }

    func record(preset: StudioVoice) { recordSource(editorVoice: preset) }

    func recordStandard() { recordSource(editorVoice: nil) }

    private func recordSource(editorVoice: StudioVoice?) {
        reset()
        busy = true
        job = Task {
            let allowed = await AVAudioApplication.requestRecordPermission()
            guard !Task.isCancelled else { return }
            // iOS may finish the initial permission callback just before restoring
            // active state. An abandoned or background session cannot begin a take.
            if allowed {
                for _ in 0..<12 where UIApplication.shared.applicationState == .inactive {
                    try? await Task.sleep(for: .milliseconds(75))
                    guard !Task.isCancelled else { return }
                }
            }
            busy = false
            guard allowed, UIApplication.shared.applicationState == .active else {
                fail(StudioError.microphone)
                return
            }
            do {
                let dir = try StudioDirectory()
                let audio = AVAudioSession.sharedInstance()
                priorAudio = (audio.category, audio.mode, audio.categoryOptions)
                try audio.setCategory(.record, mode: .default)
                try audio.setActive(true)
                let file = dir.file("take.m4a")
                let settings: [String: Any] = [
                    AVFormatIDKey: kAudioFormatMPEG4AAC, AVSampleRateKey: 44_100,
                    AVNumberOfChannelsKey: 1, AVEncoderBitRateKey: 96_000
                ]
                let capture = try AVAudioRecorder(url: file, settings: settings)
                guard capture.prepareToRecord(), capture.record(forDuration: StudioInput.durationLimit) else {
                    throw StudioError.microphone
                }
                recorder = capture
                take = StudioInput(directory: dir, url: file, kind: .note)
                try dir.protect(file)
                recording = true
                if let preset = editorVoice {
                    options = StudioOptions(voice: preset.cents == nil ? .lower : preset)
                }
                while !Task.isCancelled, recording {
                    try await Task.sleep(for: .milliseconds(200))
                    if !capture.isRecording {
                        guard seconds >= Int(StudioInput.durationLimit) - 1 else { throw StudioError.microphone }
                        finish()
                        return
                    }
                    seconds = Int(capture.currentTime)
                }
            } catch {
                if !Task.isCancelled {
                    releaseRecorder()
                    fail(StudioError.microphone)
                }
            }
        }
    }

    func finish() {
        guard recording, let take else { return }
        job?.cancel()
        let length = max(recorder?.currentTime ?? 0, Double(seconds))
        releaseRecorder()
        guard length >= 0.5 else { error = StudioError.duration.errorDescription; return }
        input = take
        seconds = Int(length.rounded())
    }

    private func releaseRecorder() {
        recorder?.stop()
        recorder = nil
        take = nil
        recording = false
        if let (category, mode, options) = priorAudio {
            let audio = AVAudioSession.sharedInstance()
            try? audio.setActive(false, options: .notifyOthersOnDeactivation)
            try? audio.setCategory(category, mode: mode, options: options)
            priorAudio = nil
        }
    }

    func render() {
        guard let input, options.applicable(to: input.kind), !busy else { return }
        discardPreview()
        busy = true
        let settings = options
        job = Task {
            defer { if !Task.isCancelled { busy = false } }
            do {
                let candidate = try await StudioRenderer.render(input, options: settings)
                try Task.checkCancellation()
                guard options == settings else { return }
                if candidate.kind == .photo {
                    photo = try StudioRenderer.sourcePhoto(candidate.url)
                } else {
                    let asset = try StudioRenderer.restrictedAsset(candidate.url, movie: candidate.kind == .video)
                    let movie = AVPlayer(playerItem: AVPlayerItem(asset: asset))
                    movie.allowsExternalPlayback = false
                    player = movie
                }
                result = candidate
            } catch { fail(error) }
        }
    }

    func handoff(_ use: @escaping (StudioOutput) -> Void) {
        guard reviewed, let result, !busy else { return }
        player?.pause()
        do {
            let output = try StudioOutput(render: result)
            reset()
            use(output)
        } catch { fail(error) }
    }

    func discardPreview() {
        player?.pause()
        player = nil
        photo = nil
        result = nil
        reviewed = false
        error = nil
    }

    func reset() {
        job?.cancel()
        posterJob?.cancel()
        releaseRecorder()
        discardPreview()
        seconds = 0
        poster = nil
        input = nil
        busy = false
    }

    private func fail(_ problem: Error) {
        guard !Task.isCancelled else { return }
        error = (problem as? StudioError ?? .output).errorDescription
    }
}
