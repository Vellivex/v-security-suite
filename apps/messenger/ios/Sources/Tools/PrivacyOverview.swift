// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

@MainActor struct PrivacyOverview: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    @AppStorage(ProtectionReadPreference.key) private var hold = false

    var body: some View {
        List {
            Section("Lock and screen") {
                setting("App Lock",protection.isEnabled)
                setting("Biometric unlock",protection.biometricEnabled)
                setting("Hold to read",hold || model.maximumRequested)
                setting("Shuffled PIN",protection.shuffledPINEnabled)
                setting("Shuffled typing",protection.shuffledTextEnabled)
                setting("Maximum Protection",model.maximumRequested)
                if model.maximumRequested { Text(model.maximumStatus.explanation).font(.footnote) }
                NavigationLink { ProtectionSettings(protection:protection,hardened:model.hardened) } label: {
                    Label("Review protection",systemImage:"lock.shield")
                }
            }
            Section {
                if let preferences = try? model.voicePreferences() {
                    setting("Always relay direct calls",model.maximumRequested || preferences.relayOnly)
                    let mode = preferences.incomingAlert.effective(maximum:model.maximumRequested)
                    LabeledContent("Incoming calls",value:mode.rawValue)
                } else { Text("Check saved voice and camera settings.") }
                NavigationLink { VoicePreferenceScreen(model:model) } label: {
                    Label("Review voice and camera",systemImage:"waveform")
                }
                NavigationLink { CallPermissionSettings() } label: { Label("Call permissions",systemImage:"phone") }
            } header: { Text("Calling") } footer: {
                Text("A direct connection can reveal your network address to the other person. With relay only, the relay can see it.")
            }
            Section {
                NavigationLink { LinkedDevicesView(model:model,protection:protection) } label: {
                    Label("Review linked devices",systemImage:"iphone.gen3")
                }
                if model.entitlementCurrent {
                    NavigationLink { VGuardScreen(model:model,protection:protection) } label: {
                        Label("Review device and network",systemImage:"shield")
                    }
                }
            } footer: {
                Text("These settings describe Messenger on this phone. A screenshot may already have been saved before iOS tells Messenger. External cameras cannot be blocked.")
            }
        }
        .navigationTitle("Privacy dashboard").navigationBarTitleDisplayMode(.inline).privacySensitive()
    }
    private func setting(_ title: String, _ on: Bool) -> some View {
        LabeledContent(title,value:on ? "On" : "Off")
    }
}
