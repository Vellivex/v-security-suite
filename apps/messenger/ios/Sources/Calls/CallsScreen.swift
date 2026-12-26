// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UIKit

@MainActor struct CallsScreen: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var matrix: VxMatrixTransport
    @ObservedObject var calls: CallCoordinator
    @ObservedObject var protection: DeviceProtection
    let returnToChat: () -> Void
    @Environment(\.scenePhase) private var phase
    @AppStorage(ProtectionReadPreference.key) private var concealed = false
    @State private var filter = ""
    @State private var entry = ""
    @State private var createFor: VxMatrixRoom?
    @State private var linkStatus = ""
    @State private var showRelayTest = false

    private var visible: Bool {
        phase == .active && protection.isUnlocked && !protection.captured && !UIScreen.main.isCaptured &&
        model.ready && !model.lockedOut && !model.maximumRequested && !calls.visible && !model.conference.busy
    }
    private var contacts: [VxMatrixRoom] {
        matrix.rooms.filter { $0.trusted && !$0.invited && VxMatrixRules.local($0.peer) &&
            VxMatrixRules.validRoom($0.id) && !model.blocked.contains($0.peer) }
    }
    private var available: Bool {
        visible && model.selected == nil && !model.busy && !model.delivering && model.forwarding == nil &&
            (model.pendingCall?.expires ?? 0) <= vxNow()
    }
    private var resolved: VxMatrixRoom? {
        guard visible, !concealed, let link = try? DirectCallLink(entry) else { return nil }
        return link.resolve(contacts,now:vxNow(),blocked:model.blocked)
    }
    private func current(_ room: VxMatrixRoom) -> VxPair? {
        guard available, contacts.contains(room), let chat = try? model.savedRoom(room.id), chat.verified,
              chat.pair.owner == model.userID, chat.pair.room == room.id, chat.pair.peer == room.peer
        else { return nil }
        return chat.pair
    }
    private func review(_ room: VxMatrixRoom, video: Bool, fromLink: Bool) {
        guard let session = model.voiceAccount, let pair = current(room), !fromLink || resolved == room else {
            model.notice = "Check the contact code and return to the chat list first."
            return
        }
        let source = fromLink ? (try? DirectCallLink(entry)) : nil
        entry = ""
        returnToChat()
        Task { @MainActor in
            await model.perform {
                guard session == model.voiceAccount, model.selected == nil, model.forwarding == nil,
                      !model.delivering, !model.maximumRequested, self.visible, contacts.contains(room),
                      (model.pendingCall?.expires ?? 0) <= vxNow() else { throw VxFailure.changed }
                try await model.choose(room)
                guard model.selected == room, model.chat?.pair == pair, model.channelReady, !model.maximumRequested,
                      !model.delivering, calls.stage == .idle, model.voiceAccount == session, self.visible,
                      model.permits(.call), (!fromLink || source?.resolve(contacts,now:vxNow(),blocked:model.blocked) == room)
                else { throw VxFailure.changed }
                // Only the normal review screen. No capture, route or invitation here.
                calls.dial(roomID:room.id,peerID:room.peer,video:video)
            }
        }
    }
    private func copy(_ room: VxMatrixRoom, _ duration: DirectCallLink.Duration) {
        guard !concealed, current(room) != nil,
              let link = try? DirectCallLink(room:room.id,duration:duration,now:vxNow()),
              ProtectionClipboard.copy(link.url) else {
            linkStatus = "Couldn’t create a link. Check your contact comparison."
            return
        }
        linkStatus = "Copied locally for 30 seconds. The link lasts " + duration.label + "."
    }
    private func row(_ room: VxMatrixRoom, link: Bool = false) -> some View {
        HStack {
            VStack(alignment:.leading,spacing:3) {
                ProtectedMessageText(text:room.title.isEmpty ? room.peer : room.title).font(.headline)
                if !room.title.isEmpty { ProtectedMessageText(text:room.peer).font(.caption).foregroundStyle(.secondary) }
            }
            Spacer()
            Button { review(room,video:false,fromLink:link) } label: {
                Image(systemName:"phone").frame(width:32,height:44)
            }.accessibilityLabel("Review voice call")
            Button { review(room,video:true,fromLink:link) } label: {
                Image(systemName:"video").frame(width:32,height:44)
            }.accessibilityLabel("Review video call")
            if !link && !concealed {
                Button { createFor = room } label: { Image(systemName:"link").frame(width:32,height:44) }
                    .accessibilityLabel("Create a call link")
            }
        }.buttonStyle(.borderless).disabled(!available)
    }
    @ViewBuilder private var links: some View {
        Section {
            TextField("Paste a Vellivex call link",text:$entry)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
                .onChange(of:entry) { _,value in
                    if value.utf8.count > 160 { entry = ""; linkStatus = "Check the link and try again." }
                    else if !value.isEmpty { linkStatus = "" }
                }
            if let resolved { row(resolved,link:true) }
            else if !entry.isEmpty { Text("No matching current conversation.").foregroundStyle(.secondary) }
            if !linkStatus.isEmpty { Text(linkStatus).font(.footnote) }
        } header: { Text("Call links") } footer: {
            Text("Links find existing one-to-one chats on this phone. Review the contact and route before calling.")
        }
    }
    @ViewBuilder private func recents(_ owner: String) -> some View {
        Section {
            Toggle("Remember recent calls",isOn:Binding(
                get:{ calls.shortcuts.enabled(owner) },set:{ calls.rememberCalls($0) }
            ))
            ForEach(calls.shortcuts.list(owner,available:contacts,blocked:model.blocked)) { room in row(room) }
        } footer: { Text("Up to eight connected conversations in memory. Switching away, locking or turning this off clears them.") }
    }
    var body: some View {
        NavigationStack {
            List {
                if visible, let owner = model.userID {
                    if model.selected != nil {
                        Button("Return to the open chat") { returnToChat() }
                        Text("Go back to the chat list before starting a different call.").font(.footnote)
                    }
                    if !concealed {
                        recents(owner)
                        links
                    }
                    Section("Contacts") {
                        if !concealed {
                            ProtectedTextComposer(text:$filter,protection:protection,hardened:model.entitlementCurrent,prompt:"Find a contact")
                        }
                        ForEach(contacts.filter { concealed || filter.isEmpty || $0.title.localizedCaseInsensitiveContains(filter) ||
                            $0.peer.localizedCaseInsensitiveContains(filter) }) { room in row(room) }
                        if contacts.isEmpty { Text("Compare contact codes in Chats to get started.") }
                    }
                    Section {
                        NavigationLink { PrivateGroupsHome(model:model,protection:protection) } label: {
                            Label("Private group calls",systemImage:"person.3")
                        }.disabled(!available || !model.groupsAvailable)
                        NavigationLink { VoicePreferenceScreen(model:model) } label: {
                            Label("Voice, camera and relay",systemImage:"waveform")
                        }
                        Button { showRelayTest = true } label: {
                            Label("Test relay audio", systemImage:"waveform.path")
                        }.disabled(!available)
                        NavigationLink { CallPermissionSettings() } label: { Label("Permissions",systemImage:"lock") }
                    } footer: { Text("Incoming alerts require Messenger to stay open and unlocked.") }
                }
            }
            .scrollContentBackground(.hidden).background(VxBackdrop())
            .navigationTitle("Calls").privacySensitive()
            .sheet(isPresented:$showRelayTest) {
                if let owner = model.userID {
                    CallRelayTestScreen(model:model,calls:calls,protection:protection,owner:owner)
                }
            }
            .confirmationDialog("Call link lifetime",isPresented:Binding(
                get:{createFor != nil},set:{if !$0 {createFor = nil}}
            ),presenting:createFor) { room in
                ForEach(DirectCallLink.Duration.allCases,id:\.rawValue) { duration in
                    Button("Copy for " + duration.label) { copy(room,duration) }
                }
            } message: { _ in Text("Only share with the intended contact. Other apps could read a pasted link.") }
            .onChange(of:visible) { _,show in if !show { showRelayTest = false; clear() } }
            .onChange(of:concealed) { _,_ in clear() }
            .onDisappear { clear() }
        }
    }

    private func clear() {
        entry = ""; filter = ""; createFor = nil; linkStatus = ""
    }
}
