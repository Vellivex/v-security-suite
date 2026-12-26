// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import SwiftUI
import UIKit
import UniformTypeIdentifiers

struct VCipherFrames: View {
    let transfer: VCipherTransfer
    @Environment(\.scenePhase) private var phase
    @State private var playback = VCipherPlayback()
    private var page: Int { playback.page }
    @State private var image: CGImage?

    var body: some View {
        VStack(spacing: 12) {
            Group {
                if let image {
                    Image(decorative: image, scale: 1)
                        .interpolation(.none)
                        .resizable()
                        .scaledToFit()
                        .accessibilityLabel("V Cipher QR frame \(page + 1)")
                } else {
                    ProgressView()
                }
            }
            .aspectRatio(1, contentMode: .fit)
            .frame(maxWidth: 420)
            .padding(6)
            .background(.white, in: RoundedRectangle(cornerRadius: 12))
            HStack {
                Button("Previous") { playback.move(to: page - 1, total: transfer.frames.count) }.disabled(page == 0)
                Spacer()
                Text("\(page + 1) of \(transfer.frames.count)").monospacedDigit().font(.subheadline)
                Spacer()
                Button("Next") { playback.move(to: page + 1, total: transfer.frames.count) }.disabled(page >= transfer.frames.count - 1)
            }
            .buttonStyle(.bordered)
            if transfer.frames.count > 1 {
                Button {
                    playback.toggle(total: transfer.frames.count)
                } label: {
                    Label(playback.playing ? "Pause" : "Play frames", systemImage: playback.playing ? "pause.fill" : "play.fill")
                }
                .buttonStyle(.bordered)
            }
        }
        .onDisappear { playback.stop() }
        .onChange(of: phase) { _, new in if new != .active { playback.stop() } }
        .onReceive(NotificationCenter.default.publisher(for: UIScreen.capturedDidChangeNotification)) { _ in
            playback.stop()
        }
        .task(id: playback.playing) {
            while playback.playing && !Task.isCancelled {
                do { try await Task.sleep(for: .milliseconds(1500)) } catch { return }
                guard !Task.isCancelled else { return }
                playback.tick(total: transfer.frames.count,
                    visible: phase == .active && UIApplication.shared.applicationState == .active &&
                        !UIScreen.main.isCaptured && image != nil)
            }
        }
        .task(id: page) {
            image = nil
            guard transfer.frames.indices.contains(page) else { return }
            image = VCipherQR.image(transfer.frames[page])
        }
    }
}

struct VCipherCapture: View {
    var relay: Bool
    let accept: (VCipherTransfer) -> Void
    @Environment(\.scenePhase) private var phase
    @State private var collecting = VCipherTransfer.Collector()
    @State private var access = VCipherCameraAccess()
    private var camera: Bool { access.running }
    private var visible: Bool {
        phase == .active && UIApplication.shared.applicationState == .active && !UIScreen.main.isCaptured
    }
    @State private var picking = false
    @State private var notice: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            if camera {
                VCipherScanner(read: { value in
                    if camera && visible { read(value, frameOnly: true) }
                }, unavailable: {
                    access.stop()
                    notice = "Camera unavailable. Check the camera permission in Settings."
                })
                .aspectRatio(1, contentMode: .fit)
                .clipShape(RoundedRectangle(cornerRadius: 16))
                .accessibilityLabel("Point at the next V Cipher frame")
            }
            Button(action: toggleCamera) {
                Label(camera ? "Stop camera" : "Scan QR frames", systemImage: camera ? "camera.fill" : "qrcode.viewfinder")
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(access.pending != nil)
            if relay && !camera {
                HStack {
                    Button("Open file", systemImage: "doc") { picking = true }
                    PasteButton(payloadType: String.self) { strings in
                        guard strings.count == 1, let item = strings.first else { return }
                        read(item, frameOnly: false)
                    }
                }
                .buttonStyle(.bordered)
            }
            if collecting.received > 0 {
                ProgressView(value: Double(collecting.received), total: Double(collecting.total))
                Text("\(collecting.received) of \(collecting.total) frames collected • Finish within five minutes.")
                    .font(.footnote)
                Button("Clear frames", role: .destructive) { reset() }
            }
            if let notice { Text(notice).font(.callout).foregroundStyle(.secondary) }
        }
        .fileImporter(isPresented: $picking, allowedContentTypes: [.plainText, .json, .data]) { result in
            guard relay, case .success(let url) = result else { return }
            let access = url.startAccessingSecurityScopedResource()
            defer { if access { url.stopAccessingSecurityScopedResource() } }
            do {
                let handle = try FileHandle(forReadingFrom: url)
                defer { try? handle.close() }
                guard let bytes = try handle.read(upToCount: VCipherTransfer.byteLimit + 1),
                      let value = String(data: bytes, encoding: .utf8) else { throw VCipherTransfer.Failure.invalid }
                read(value, frameOnly: false)
            } catch { notice = "Couldn’t read a V Cipher transfer." }
        }
        .onChange(of: phase) { _, new in
            if new == .background { reset() }
            else if new != .active { access.stop() }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIScreen.capturedDidChangeNotification)) { _ in
            if UIScreen.main.isCaptured { reset() }
        }
        .task(id: collecting.received > 0) {
            while collecting.received > 0 && !Task.isCancelled {
                do { try await Task.sleep(for: .seconds(1)) } catch { return }
                if !Task.isCancelled && collecting.expireIfNeeded() {
                    access.stop()
                    notice = "The collection expired. Scan again from the first frame."
                    return
                }
            }
        }
        .onDisappear { reset() }
    }

    private func toggleCamera() {
        if camera { access.stop(); return }
        guard let token = access.request(visible: visible) else { return }
        Task { @MainActor in
            let allowed = await AVCaptureDevice.requestAccess(for: .video)
            guard access.complete(token, granted: allowed, visible: visible) else { return }
            notice = allowed ? nil : "Allow camera access in Settings to scan QR frames."
        }
    }

    private func read(_ value: String, frameOnly: Bool) {
        do {
            let transfer: VCipherTransfer
            if frameOnly || value.hasPrefix("VCQR1|") {
                notice = nil
                guard let complete = try collecting.add(value) else { return }
                transfer = complete
            } else {
                guard collecting.received == 0 else { throw VCipherTransfer.Failure.sequence }
                transfer = try VCipherTransfer(value)
            }
            reset()
            accept(transfer)
        } catch VCipherTransfer.Failure.sequence {
            notice = "Different or conflicting frames. Clear this collection to start another."
        } catch VCipherTransfer.Failure.expired {
            notice = "The collection expired. Scan again from the first frame."
        } catch {
            notice = "Use only public V Cipher cards or encrypted messages. Check the frames and try again."
        }
    }

    private func reset() {
        access.stop()
        collecting = VCipherTransfer.Collector()
        notice = nil
    }
}

struct VCipherView: View {
    let onUse: ((StudioOutput) -> Void)?
    @State private var transfer: VCipherTransfer?
    @State private var invalid: Bool
    @State private var activity: StudioActivity?
    @Environment(\.scenePhase) private var phase

    init(initialPackage: String? = nil, onUse: ((StudioOutput) -> Void)? = nil) {
        let item = initialPackage.flatMap { try? VCipherTransfer($0) }
        self.onUse = onUse
        _transfer = State(initialValue: item)
        _invalid = State(initialValue: initialPackage != nil && item == nil)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                Label("Two phones", systemImage: "iphone.and.arrow.forward")
                    .font(.headline)
                    .foregroundStyle(.tint)
                Text("Keep keys and conversation secrets on the offline Vault phone. This iPhone carries encrypted messages and public contact cards only.")
                    .foregroundStyle(.secondary)
                if let transfer {
                    Text(transfer.kind.rawValue).font(.title3.bold())
                    VCipherFrames(transfer: transfer).id(transfer.frames.first)
                    Text("Show every frame to the other phone. The format is valid. Only the Vault can check the sender.")
                        .font(.callout)
                    if let onUse {
                        Button("Use in chat", systemImage: "message") {
                            onUse(StudioOutput(transfer: transfer))
                        }.buttonStyle(.borderedProminent)
                    }
                    Button("Share package", systemImage: "square.and.arrow.up") {
                        activity = StudioActivity(transfer: transfer)
                    }.buttonStyle(.bordered)
                    Button("Clear transfer", role: .destructive) { self.transfer = nil }
                } else {
                    if invalid { Text("This message is not a valid V Cipher transfer.").foregroundStyle(.secondary) }
                    VCipherCapture(relay: true) { item in
                        transfer = item
                        invalid = false
                    }
                }
                Divider()
                DisclosureGroup("Set up the other phone") {
                    VStack(alignment: .leading, spacing: 10) {
                        Text("Install Vellivex on a separate iPhone and open Offline Vault. Alternatively, scan this setup QR with that phone’s camera and install the offline web files.")
                        if let image = VCipherQR.image("https://www.vellivex.com/apps/cipher/vault") {
                            Image(decorative: image, scale: 1).interpolation(.none).resizable()
                                .scaledToFit().frame(maxWidth: 200)
                                .accessibilityLabel("Vellivex web Vault setup address")
                        }
                        Text("Disconnect that phone before creating keys. Exchange public cards and compare fingerprints through another trusted channel. Share the conversation secret separately.")
                        Text("Use the Vault to seal a message and this relay to scan and carry it. The recipient shows the frames to their own offline Vault.")
                    }
                    .font(.callout)
                    .padding(.top, 12)
                }
                Text("Experimental. Sender and recipient fingerprints can link transfers. A shared copy can outlive this session.")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
            .padding()
            .frame(maxWidth: 600)
            .frame(maxWidth: .infinity)
        }
        .navigationTitle("V Cipher")
        .sheet(item: $activity) { item in item }
        .onChange(of: phase) { _, new in if new == .background { transfer = nil } }
    }
}
