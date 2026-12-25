// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import MatrixRustSDK

@main @MainActor struct VellivexApp: App {
    @StateObject private var protection = DeviceProtection()
    var body: some Scene {
        WindowGroup {
            ProtectionGate(protection:protection,hardened:false,eraseLocal:{ throw VxFailure.access }) {
                NavigationStack {
                    List {
                        Section {
                            ProtectionMark()
                            Text("Offline security checks").font(.title2.bold())
                            Text("This engineering build tests device security on an iPhone. It has no connected account.")
                        }
                        NavigationLink("Device protection") { ProtectionSettings(protection:protection,hardened:false) }
                    }
                    .navigationTitle("Vellivex")
                }
            }.tint(ProtectionStyle.aqua).preferredColorScheme(.dark)
        }
    }
}
