// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

@MainActor struct HardenedScreen: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    var body: some View {
        NavigationStack {
            List {
                Section {
                    VStack(alignment:.leading,spacing:13) {
                        Image(systemName:"shield.lefthalf.filled").font(.system(size:32)).foregroundStyle(Brand.ice)
                        Text(model.hardened ? "Hardened is active" : "Additional privacy tools").font(.title2.bold())
                        if let expiry = model.expiry {
                            Text("Signed access until \(Date(timeIntervalSince1970:Double(expiry)).formatted(date:.abbreviated,time:.shortened))")
                        } else {
                            Text("Check for access already assigned to this test account. This build has no checkout.")
                        }
                        Button("Check access") { Task { await model.perform { try await model.refreshPass() } } }
                            .buttonStyle(.bordered).disabled(model.busy)
                    }.padding(.vertical,10)
                }.listRowBackground(Brand.panel)
                if model.entitlementCurrent {
                    Section("VGuard") {
                        NavigationLink {
                            VGuardScreen(model: model, protection: protection)
                        } label: {
                            Label("Device and connection checks", systemImage: "shield.lefthalf.filled")
                        }.accessibilityIdentifier("vguard-entry")
                        Text("Check iPhone settings, Messenger access and your network. Some checks need your help.")
                    }
                }
                if model.maximumRequested && model.maximumScope(protection) == nil {
                    // A lapsed account can only release a hold, never start a scan.
                    VGuardMaximumControls(model: model, protection: protection)
                }
                Section {
                    NavigationLink { PrivacyOverview(model:model,protection:protection) } label: {
                        Label("Privacy dashboard",systemImage:"checklist")
                    }
                    if model.entitlementCurrent && !model.maximumRequested {
                        NavigationLink { LifeAlertsView(model:model) } label: {
                            Label("World Alerts",systemImage:"globe")
                        }
                        NavigationLink { OnlineToolsScreen(model:model,protection:protection) } label: {
                            Label("Online tools",systemImage:"square.grid.2x2")
                        }
                    }
                }
                Section("Media") {
                    NavigationLink {
                        if !model.maximumRequested && model.hardened && model.calls.stage == .idle { HardenedStudioView() }
                    } label: { Label("Voice and media studio",systemImage:"waveform.badge.mic") }
                        .disabled(model.maximumRequested || !model.hardened)
                    Text("Change your voice in notes and videos. Choose a mask before sharing a photo or video. Start from a chat to send the result.")
                    Text("For calls, select a voice and camera treatment on the review screen before you ring or answer. Effects can still leave you recognisable.")
                }
                Section("Offline messages") {
                    NavigationLink {
                        if !model.maximumRequested && model.hardened { VCipherView() }
                    } label: { Label("V Cipher courier",systemImage:"qrcode") }
                        .disabled(model.maximumRequested || !model.hardened)
                    Text("Use a separate offline phone for Vault. Choose Open offline Vault before signing in on that phone. Keep the keys and original text there.")
                }
                if model.entitlementCurrent && !model.maximumRequested {
                    Section("Passphrase packages") {
                        NavigationLink { VVaultView(model:model,protection:protection,relay:false) } label: {
                            Label("VVault",systemImage:"lock.doc")
                        }
                        NavigationLink { VVaultView(model:model,protection:protection,relay:true) } label: {
                            Label("VRelay",systemImage:"arrow.left.arrow.right")
                        }
                        Text("Keep the passphrase separate from your package. VRelay checks its format without opening it.")
                    }
                }
                Section("On this iPhone") {
                    NavigationLink { PrivateNotes(model: model, protection: protection) } label: {
                        Label("Private notes", systemImage:"note.text")
                    }
                    NavigationLink {
                        ProtectionSettings(protection:protection,hardened:model.hardened)
                    } label: { Label("PIN, keyboard and erasure",systemImage:"lock.shield") }
                    Text("The emergency PIN works only while Hardened access is current. Local deletion cannot erase someone else’s copies. A server request may wait for connectivity.")
                }
            }
            .navigationTitle("Hardened")
            .scrollContentBackground(.hidden).background(VxBackdrop())
        }
    }
}

@MainActor struct AccountScreen: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    @State private var logout = false
    @State private var copied = false
    var body: some View {
        NavigationStack {
            List {
                Section("Your Vellivex ID") {
                    Text(model.userID ?? "").font(.body.monospaced())
                    Button(copied ? "Copied for 30 seconds" : "Copy contact ID",systemImage:"doc.on.doc") {
                        guard !model.maximumRequested else { return }
                        copied = ProtectionClipboard.copy(model.userID ?? "")
                    }.disabled(model.maximumRequested)
                    LabeledContent("This phone",value:model.deviceID)
                    NavigationLink { LinkedDevicesView(model:model,protection:protection) } label: {
                        Label("Linked devices",systemImage:"iphone.gen3")
                    }
                    NavigationLink { ContactSettings(model:model) } label: {
                        Label("Username and contact link",systemImage:"at")
                    }.disabled(model.maximumRequested)
                }
                Section("Privacy") {
                    NavigationLink { PrivateNotes(model: model, protection: protection) } label: {
                        Label("Private notes", systemImage:"note.text")
                    }
                    NavigationLink {
                        ProtectionSettings(protection:protection,hardened:model.hardened)
                    } label: { Label("Device protection",systemImage:"lock.shield") }
                    NavigationLink { VoicePreferenceScreen(model:model) } label: {
                        Label("Voice and camera",systemImage:"waveform")
                    }
                    if !model.maximumRequested {
                        NavigationLink { HistoryScreen(model:model,protection:protection) } label: {
                            Label("Chat backups",systemImage:"lock.doc")
                        }
                    }
                    NavigationLink { CallPermissionSettings() } label: { Label("Call permissions",systemImage:"video") }
                    NavigationLink { SecurityDetails(model:model) } label: { Label("Encryption and screen privacy",systemImage:"checkmark.shield") }
                    if protection.isEnabled { Button("Lock now",systemImage:"lock.fill") { protection.lock() } }
                }
                if !model.blocked.isEmpty {
                    Section("Blocked on this phone") {
                        ForEach(model.blocked.sorted(),id:\.self) { user in
                            VStack(alignment:.leading) {
                                Text(user).font(.footnote.monospaced())
                                Button("Unblock") { Task { await model.perform { try model.setBlock(user,false) } } }
                            }
                        }
                    }
                }
                Section {
                    Button("Sign out",role:.destructive) { logout = true }.disabled(!protection.canSignOut || model.busy)
                    if !protection.canSignOut {
                        Text("Finish pending account changes and turn off the emergency PIN before signing out.").font(.footnote)
                    }
                } footer: {
                    Text("Vellivex Messenger · iPhone test build 27\nThis version is for disposable test accounts.")
                }
            }
            .scrollContentBackground(.hidden).background(VxBackdrop())
            .navigationTitle("Settings")
            .confirmationDialog("Delete this phone’s Messenger data and sign out?",isPresented:$logout,titleVisibility:.visible) {
                Button("Delete local messages and sign out",role:.destructive) {
                    if protection.canSignOut { Task { await model.perform { try await model.logout() } } }
                }
            } message: { Text("Your local message history and device keys will be removed. Keep your recovery key. Other devices and recipients keep their copies.") }
        }
    }
}

@MainActor private struct SecurityDetails: View {
    @ObservedObject var model: VxMessenger
    var body: some View {
        List {
            Section("What is checked") {
                Text("Each direct conversation requires one signed device on each account. Messages use a Signal protocol session and a sealed mailbox. Compare contact codes in person or over another trusted channel to unlock messages, files and calls.")
                Text("The server still sees account activity, network addresses and timing. A direct call may reveal your network address to the other person. Choose Relay only to avoid a direct connection.")
            }
            Section("Public key log") {
                Text(model.lockedOut ? "Conflict detected. Delivery is blocked." :
                       model.logSize.map { "Last signed log checked on this phone · \($0) entries" } ?? "No signed checkpoint checked this session.")
                Text("The app compares the log with saved checkpoints and signed checkpoints from contacts.")
                Text(VxLog.requiresWitness
                     ? "This build requires a current witness signature and matching public entries for both accounts."
                     : "Some accounts may have no published entry. This build has no independent witness.")
            }
            Section("Screen privacy") {
                Text("Messenger hides its content in the app switcher and when iOS reports active capture. An individual screenshot can still be taken. A compromised phone or an external camera can defeat these protections.")
                Text("To enable the offline keyboard, open iPhone Settings, then General, Keyboard, Keyboards and Add New Keyboard. Vellivex Keyboard requests no open access. iOS can switch to the system keyboard in secure fields.")
            }
            Section("Software") {
                NavigationLink("Signal library licence") {
                    ScrollView {
                        Text(licence).font(.caption.monospaced()).padding()
                    }.navigationTitle("AGPL v3")
                }
                Text("Includes libsignal, Matrix Rust SDK, and Vellivex call components with Element Call media protection. This build is for interoperability testing.")
            }
        }.navigationTitle("Security").navigationBarTitleDisplayMode(.inline)
    }
    private var licence: String {
        guard let file = Bundle.main.url(forResource:"libsignal-AGPL-3.0",withExtension:"txt") else { return "AGPL-3.0-only" }
        return (try? String(contentsOf:file,encoding:.utf8)) ?? "AGPL-3.0-only"
    }
}
