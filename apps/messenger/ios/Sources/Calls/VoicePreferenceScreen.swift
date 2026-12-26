// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

@MainActor struct VoicePreferenceScreen: View {
    @ObservedObject var model: VxMessenger
    @State private var saved: VoicePreferences?
    @State private var draft = VoicePreferences(account:UUID())
    @State private var account: UUID?
    @State private var status = ""
    @State private var reset = false
    private var entitled: Bool { model.entitlementCurrent }

    var body: some View {
        Form {
            if let saved {
                Section {
                    Toggle("Always relay one-to-one calls",isOn:$draft.relayOnly)
                    Toggle("Use less data for video calls",isOn:$draft.reduceCallVideo)
                    Picker("Incoming call alert",selection:$draft.incomingAlert) {
                        ForEach(ForegroundCallSignal.allCases,id:\.self) { signal in
                            Text(signal.rawValue).tag(signal)
                        }
                    }
                } header: { Text("One-to-one calls") }
                footer: {
                    Text("With relay only, your contact cannot see your IP address. The relay can. Calls stop if the relay is unavailable. Maximum Protection always requires the relay and suppresses sound. Alerts work only while Messenger is open and unlocked.")
                }
                Section {
                    callVoice("Voice calls",choice:$draft.voiceCall)
                    callVoice("Video calls",choice:$draft.videoCall)
                    Toggle("Blur the whole picture in video calls",isOn:$draft.blur)
                        .disabled(!entitled && !draft.blur)
                } header: { Text("Direct and group calls") }
                footer: {
                    Text("Review each call before you start or answer. Changing a choice during a call leaves these defaults unchanged.")
                }
                Section {
                    if saved.needsRecordingReview {
                        Label("Earlier recording settings were shared on this phone. Choose and save new defaults for this account.",
                              systemImage:"exclamationmark.triangle").foregroundStyle(.orange)
                    }
                    recordingVoice("Voice notes",choice:$draft.note,video:false)
                    recordingVoice("Videos",choice:$draft.clip,video:true)
                } header: { Text("Recordings") }
                footer: {
                    Text("Use Privacy studio for saved effects. With Original selected, Standard media keeps natural sound. Privacy studio still starts with Lower for notes and Mute for videos.")
                }
                Section {
                    if !entitled {
                        Text("New effects require Hardened access. You can switch to Original or turn off blur here. Saved effects stay selected if access expires.")
                    }
                    Text("Deep and Bright shift pitch further than Lower and Higher. You may still be recognisable. Check each preview before sharing.")
                    Button("Save defaults") { save(saved) }
                        .disabled(model.busy || (draft == saved && !saved.needsRecordingReview))
                } footer: {
                    Text("Saved for this account on this iPhone. Signing out removes these choices.")
                }
            } else if account != nil {
                Section {
                    Button("Try again") { load() }
                    Button("Reset saved choices",role:.destructive) { reset = true }
                }
            }
            if !status.isEmpty { Text(status).font(.callout) }
        }
        .navigationTitle("Voice and camera")
        .navigationBarTitleDisplayMode(.inline)
        .privacySensitive()
        .onAppear { load() }
        .onChange(of:model.voiceAccount) { _,_ in load() }
        .onChange(of:draft) { _,_ in if let saved, draft != saved { status = "" } }
        .confirmationDialog("Reset all voice and camera choices?",isPresented:$reset,titleVisibility:.visible) {
            Button("Reset voice, camera and call settings",role:.destructive) {
                guard let account else { return }
                do { try model.resetUnreadableVoices(account:account); load() }
                catch { status = "Couldn’t reset saved choices. Unlock this iPhone and try again." }
            }
        } message: {
            Text("Call alerts return to Tap. You’ll choose a route for each call outside Maximum Protection. Calls and Standard media will use your natural voice, with no preset blur.")
        }
    }

    private func callVoice(_ label: String, choice: Binding<CallVoice>) -> some View {
        Picker(label,selection:choice) {
            ForEach(CallVoice.allCases,id:\.self) { voice in
                Text(voice.rawValue).tag(voice).disabled(!entitled && voice != .original)
            }
        }
    }

    private func recordingVoice(_ label: String, choice: Binding<StudioVoice>, video: Bool) -> some View {
        Picker(label,selection:choice) {
            ForEach(StudioVoice.allCases.filter { video || $0 != .muted },id:\.self) { voice in
                Text(voice.rawValue).tag(voice).disabled(!entitled && voice != .original)
            }
        }
    }

    private func load() {
        account = model.voiceAccount
        do {
            draft = try model.voicePreferences()
            saved = draft
            status = ""
        } catch {
            saved = nil
            status = "Couldn’t read saved choices. Try again before resetting them."
        }
    }

    private func save(_ old: VoicePreferences) {
        do {
            try model.saveVoicePreferences(draft,replacing:old)
            load()
            if saved != nil { status = "Saved on this iPhone." }
        } catch let issue as VoicePreferenceIssue { status = issue.message }
        catch { status = "Couldn’t save. Finish any call, check access and try again." }
    }
}
