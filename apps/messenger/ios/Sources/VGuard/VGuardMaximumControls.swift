// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

@MainActor
struct VGuardMaximumControls: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    @State private var request: Change?

    private struct Change: Identifiable {
        let id = UUID()
        let enable: Bool
        let scope: VGuardScope?
    }

    var body: some View {
        Section("Maximum Protection") {
            Label(model.maximumStatus.explanation, systemImage: model.maximumReady ? "shield.checkered" : "shield")
                .font(.headline)
            if !model.maximumRequested {
                Text("Compare contact codes before turning this on. Use local private notes, existing verified one-to-one chats and relay calls. Group chats, invitations, files, retries, contact links, copying your ID and Start fresh are held on this iPhone. Optional list downloads switch off.")
                Text("A proxy or an unavailable network check pauses chats. Changing network type closes the conversation and clears its draft. Your normal PIN is required to turn this mode off.")
            } else {
                Text("Reopen a verified chat after the connection changes. Calls need a working relay. Group chats, new contacts, attachments, retries and Start fresh are unavailable.")
                if model.maximumStatus == .otherDevice || model.maximumStatus == .deviceUnavailable {
                    Button("Check signed-in devices again") { model.checkMaximumDevice(retry: true) }
                        .accessibilityIdentifier("vguard-device-retry")
                    Text("Wait at least ten seconds between checks. The regular PIN still lets you turn off this mode.")
                        .font(.footnote)
                }
            }
            Text("Messenger asks its server for signed-in devices about every four minutes while open. Another device, a failed check or a result at least five minutes old pauses chats and calls. The server supplies the device list.")
                .font(.callout)
            Text("Maximum Protection requires Hold to read and turns off message search. Hold a message to reveal its text. Release to hide it.")
            if !protection.isEnabled {
                Text("First set your Messenger PIN under Hardened → PIN, keyboard and erasure.").foregroundStyle(.orange)
            } else {
                Button(model.maximumRequested ? "Return to standard settings" : "Enable Maximum Protection") {
                    request = Change(enable: !model.maximumRequested, scope: VGuardPhone.scope(model, protection))
                }
                .buttonStyle(.borderedProminent)
                .disabled(model.busy || protection.busy || (!model.maximumRequested && !model.mayEnableMaximum(protection)))
                .accessibilityIdentifier("vguard-maximum")
            }
            Text("Applies to Messenger on this iPhone. Account checks and encrypted sync continue. Does not filter other apps or certify this device.").font(.footnote)
            if !model.maximumRequested && protection.isEnabled && !model.mayEnableMaximum(protection) {
                Text("Close calls and chats. Finish pending account changes. Check access and resolve any contact log warning.").font(.footnote)
            }
        }
        .sheet(item: $request) { choice in
            VGuardMaximumPIN(model: model, protection: protection, enable: choice.enable, expected: choice.scope)
        }
    }
}

@MainActor
private struct VGuardMaximumPIN: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    let enable: Bool
    let expected: VGuardScope?
    @Environment(\.dismiss) private var dismiss
    @State private var issue: String?
    @State private var job: Task<Void, Never>?

    var body: some View {
        NavigationStack {
            ScrollView {
                ProtectionPINEntry(title: "Enter your normal PIN",
                    action: enable ? "Enable Maximum Protection" : "Use standard settings",
                    shuffled: protection.shuffledPINEnabled, blockedUntil: protection.retryAt,
                    busy: job != nil || protection.busy, note: issue) { pin in
                    guard job == nil else { return }
                    job = Task { @MainActor in
                        defer { job = nil }
                        do {
                            try await model.changeMaximum(enable, expected: expected,
                                                          protection: protection, pin: pin)
                            dismiss()
                        } catch let problem as ProtectionFailure {
                            issue = problem.message
                        } catch {
                            issue = "Settings unchanged. Check access, close open chats and try again."
                        }
                    }
                }.padding()
            }
            .navigationTitle("Maximum Protection").navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("Cancel") { job?.cancel(); dismiss() }.disabled(job != nil) }
            .privacySensitive()
        }
        .interactiveDismissDisabled(job != nil)
        .onDisappear { job?.cancel() }
    }
}
