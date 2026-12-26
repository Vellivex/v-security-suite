// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

struct VxInteractionDraft: Identifiable, CustomStringConvertible {
    enum Mode {
        case reply(String), edit(String,String), forward(VxForwardIntent,VxPair,String)
    }
    let id = UUID()
    let mode: Mode
    var description: String { "Private message editor" }
    var title: String {
        switch mode {
        case .reply: return "Reply"
        case .edit: return "Edit message"
        case .forward: return "Review forward"
        }
    }
}

@MainActor struct VxDirectActions: View {
    @ObservedObject var model: VxMessenger
    let room: String
    let item: VxDirectItem
    @Binding var editor: VxInteractionDraft?
    @State private var day = false

    private var permanent: Bool {
        guard let state = model.chat, (state.personalTimer ?? 0) == 0 else { return false }
        guard let ref = state.lastTimer else { return state.timers.isEmpty }
        return state.timers[ref] == 0
    }
    private func send(_ kind: VxDirectAction.Kind) {
        let action = VxDirectAction(target:item.id,kind:kind)
        Task { await model.perform { try await model.sendInteraction(action,room:room) } }
    }
    var body: some View {
        Menu {
            Button("Reply",systemImage:"arrowshape.turn.up.left") {
                editor = VxInteractionDraft(mode:.reply(item.id))
            }
            if model.forwarding == nil {
                Button("Forward",systemImage:"arrowshape.turn.up.right") {
                    do { try model.beginForward(item,room:room) }
                    catch { model.notice = model.explain(error) }
                }
            }
            if let text = item.text,
               DaySuggestion.eligible(text,allowed:item.row.canRespond,concealed:!model.interactionsAvailable) {
                Button("Add to My Day",systemImage:"calendar.badge.plus") { day = true }
            }
            if permanent {
                if item.row.own, !item.row.forwarded, let text = item.text {
                    Button("Edit",systemImage:"pencil") {
                        editor = VxInteractionDraft(mode:.edit(item.id,text))
                    }
                }
                Menu("React",systemImage:"face.smiling") {
                    ForEach(VxDirectAction.emoji,id:\.self) { emoji in
                        let active = item.mine.contains(emoji)
                        Button(active ? "Remove " + emoji : emoji) { send(.reaction(emoji,!active)) }
                    }
                }
                if item.pinned {
                    Button("Unpin for both",systemImage:"pin.slash") { send(.pin(false,0)) }
                } else {
                    Menu("Pin for both",systemImage:"pin") {
                        Button("24 hours") { send(.pin(true,86_400_000)) }
                        Button("7 days") { send(.pin(true,604_800_000)) }
                        Button("30 days") { send(.pin(true,2_592_000_000)) }
                        Button("Until unpinned") { send(.pin(true,0)) }
                    }
                }
            } else {
                Text("Reactions, edits and pins need the timer off.")
            }
        } label: {
            Image(systemName:"ellipsis.circle").font(.body).frame(minWidth:34,minHeight:30)
        }
        .accessibilityLabel("Message actions")
        .disabled(!model.channelReady || model.delivering || model.busy || !model.interactionsAvailable)
        .sheet(isPresented:$day) {
            if let pair = model.chat?.pair, pair.room == room, model.interactionsAvailable {
                DayMessageEditor(model:model,pair:pair,id:item.id)
            }
        }
    }
}

@MainActor struct VxInteractionEditor: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    let room: String
    let draft: VxInteractionDraft
    let close: () -> Void
    @AppStorage(ProtectionReadPreference.key) private var concealed = false
    @State private var text = ""

    private var available: Bool {
        guard model.interactionsAvailable, !concealed, protection.isUnlocked,
              model.selected?.id == room, let chat = model.chat, chat.verified, chat.pair.room == room
        else { return false }
        switch draft.mode {
        case .reply(let target), .edit(let target,_):
            return chat.receipts.contains { $0.id == target && $0.canRespond }
        case .forward(let intent,let pair,_):
            return model.forwarding == intent && pair == chat.pair && intent.current(vxNow())
        }
    }
    private var valid: Bool {
        switch draft.mode {
        case .reply: return VxScheduledText.valid(text)
        case .edit(_,let previous): return text != previous && VxScheduledText.valid(text)
        case .forward: return true
        }
    }
    private func submit() {
        guard available, valid else { return }
        let value = text
        Task {
            await model.perform {
                guard available else { throw VxFailure.changed }
                switch draft.mode {
                case .reply(let target):
                    try await model.sendInteraction(VxDirectAction(target:target,kind:.reply(value)),room:room)
                case .edit(let target,_):
                    try await model.sendInteraction(VxDirectAction(target:target,kind:.edit(value)),room:room)
                case .forward(let intent,let pair,let reviewed):
                    try await model.sendForward(intent,to:pair,reviewed:reviewed)
                }
                close()
            }
            if model.chat?.pendingLine != nil { close() }
        }
    }
    var body: some View {
        NavigationStack {
            ScrollView {
                if available {
                    VStack(alignment:.leading,spacing:16) {
                        if case .forward(_,let recipient,let reviewed) = draft.mode {
                            Text("Forward to").font(.headline)
                            Text(verbatim:recipient.peer).font(.body.monospaced())
                            ProtectedMessageText(text:reviewed)
                            Text("The recipient sees a forwarded label. The original chat and sender are omitted.")
                                .font(.footnote).foregroundStyle(.secondary)
                        } else {
                            ProtectedTextComposer(text:$text,protection:protection,hardened:model.hardened,prompt:draft.title)
                            if case .edit = draft.mode {
                                Text("The other person may still have a copy of the original.")
                                    .font(.footnote).foregroundStyle(.secondary)
                            }
                        }
                        if let notice = model.notice { Text(notice).font(.footnote) }
                    }.padding()
                }
            }
            .privacySensitive()
            .navigationTitle(draft.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement:.cancellationAction) { Button("Cancel",action:close) }
                ToolbarItem(placement:.confirmationAction) {
                    Button("Send",action:submit)
                        .disabled(!available || !valid || model.busy || model.delivering || !model.channelReady)
                }
            }
        }
        .onAppear { if case .edit(_,let previous) = draft.mode { text = previous } }
        .onChange(of:available,initial:true) { _,ok in if !ok { text = ""; close() } }
        .onDisappear { text = "" }
    }
}
