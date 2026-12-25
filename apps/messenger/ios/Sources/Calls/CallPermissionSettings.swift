// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import SwiftUI

// A system permission sheet may briefly lock Messenger. Make it possible to
// prepare permissions before an incoming invitation, without starting capture.
@MainActor struct CallPermissionSettings: View {
    let camera: Bool
    private let embedded: Bool

    private let refreshed: () -> Void

    init(camera: Bool = true, embedded: Bool = false, refreshed: @escaping () -> Void = {}) {
        self.camera = camera
        self.embedded = embedded
        self.refreshed = refreshed
    }
    @Environment(\.scenePhase) private var phase
    @Environment(\.openURL) private var openURL
    @State private var micAccess = AVCaptureDevice.authorizationStatus(for: .audio)
    @State private var videoAccess = AVCaptureDevice.authorizationStatus(for: .video)
    @State private var requesting = false

    var body: some View {
        if embedded {
            permissions
        } else {
            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    Image(systemName: "phone.badge.checkmark").font(.largeTitle).foregroundStyle(.tint)
                    Text("Set up the microphone for calls and the camera for video. You can change either later in iPhone Settings.")
                        .font(.callout)
                    permissions.padding().background(.thinMaterial, in: RoundedRectangle(cornerRadius: 18))
                    Label("Changing permissions here never starts recording or places a call.", systemImage: "lock.fill")
                        .font(.footnote).foregroundStyle(.secondary)
                }.padding()
            }.navigationTitle("Call permissions").navigationBarTitleDisplayMode(.inline)
        }
    }

    private var permissions: some View {
        VStack(alignment: .leading, spacing: 12) {
            if embedded { Text("Call permissions").font(.headline) }
            row(.audio, title: "Microphone", permission: micAccess)
            if camera { row(.video, title: "Camera", permission: videoAccess) }
            if micAccess != .authorized || (camera && videoAccess != .authorized) {
                Text("Grant access before a call. A system prompt can lock Messenger. Unlock it and reopen the conversation to continue.")
                    .font(.footnote).foregroundStyle(.secondary)
            } else {
                Text("You still choose when to preview, call or answer.").font(.footnote).foregroundStyle(.secondary)
            }
        }
        .onAppear(perform: refresh)
        .onChange(of: phase) { _, state in if state == .active { refresh() } }
    }

    @ViewBuilder private func row(_ type: AVMediaType, title: String, permission: AVAuthorizationStatus) -> some View {
        HStack {
            Label(title, systemImage: type == .audio ? "mic" : "video")
            Spacer()
            switch permission {
            case .authorized: Label("Allowed", systemImage: "checkmark").font(.callout)
            case .notDetermined:
                Button("Allow") {
                    requesting = true
                    Task {
                        _ = await AVCaptureDevice.requestAccess(for: type)
                        refresh()
                        requesting = false
                    }
                }.buttonStyle(.bordered).accessibilityLabel("Allow \(title.lowercased())")
                    .disabled(requesting || phase != .active || UIScreen.main.isCaptured)
            case .denied:
                Button("Settings") {
                    if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
                }.buttonStyle(.bordered).accessibilityLabel("Open settings for \(title.lowercased())")
            default: Text("Restricted").font(.callout)
            }
        }
    }

    private func refresh() {
        micAccess = AVCaptureDevice.authorizationStatus(for: .audio)
        videoAccess = AVCaptureDevice.authorizationStatus(for: .video)
        refreshed()
    }
}
