// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

struct VxCopyRequest: Identifiable, CustomStringConvertible {
    enum Payload {
        case text(String,UUID?)
        case media(StudioOutput)
    }
    let id = UUID()
    let source: VxPair
    let room: VxMatrixRoom
    let payload: Payload
    var description: String { "Private copy request" }
    var isMedia: Bool { if case .media = payload { return true }; return false }
}

@MainActor struct VxSeparateCopiesView: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    let request: VxCopyRequest
    let consumed: () -> Void
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @AppStorage(ProtectionReadPreference.key) private var hidden = false
    @State private var visible = false
    @State private var selected = [VxMatrixRoom]()
    @State private var reviewed: VxSeparateCopies?
    @State private var working = false
    @State private var attempted = false
    @State private var released = false
    @State private var sent = 0
    @State private var notice: String?

    private var available: Bool {
        guard visible, !hidden, phase == .active, protection.isUnlocked, !protection.captured,
              model.interactionsAvailable, model.chat?.verified == true, model.chat?.pair == request.source,
              request.room.id == request.source.room, request.room.peer == request.source.peer,
              model.selected?.id == request.room.id, !model.blocked.contains(request.source.peer) else { return false }
        switch request.payload {
        case .media(let output): return !output.isCourier && (!output.requiresHardened || model.entitlementCurrent)
        case .text(let text,let revision):
            return VxScheduledText.valid(text) && (released || revision == nil || model.textDraft(request.room.id)?.id == revision)
        }
    }
    private var choices: [VxMatrixRoom] {
        VxSeparateCopies.candidates(model.matrix.rooms,source:request.source,blocked:model.blocked)
    }
    private var recipients: [VxMatrixRoom] { [request.room] + selected }
    private var unchanged: Bool {
        selected.allSatisfy { selection in choices.contains { $0.id == selection.id && $0.peer == selection.peer } }
    }
    private var current: Bool { available && unchanged }

    private func review() {
        guard current, !attempted, !working, !selected.isEmpty else { return }
        working = true
        notice = nil
        Task {
            defer { working = false }
            do {
                reviewed = try await model.reviewCopies(recipients,source:request.source,visible:{ current })
            } catch {
                notice = "Open each verified chat first. Check its message timer, pending sends and contact code."
            }
        }
    }
    private func submit(_ copies: VxSeparateCopies) {
        guard current, !attempted, !working, copies == reviewed, !model.busy else { return }
        working = true
        notice = nil
        Task {
            defer { working = false }
            await model.perform {
                guard current, !attempted else { return }
                attempted = true
                do {
                    switch request.payload {
                    case .text(let text,_):
                        try await model.enqueueCopies(recipients,source:request.source,reviewed:copies,text:text,
                                                      visible:{ current })
                        released = true
                        consumed()
                        notice = "Queued \(copies.targets.count) private texts. Review or cancel unsent copies in Scheduled texts."
                    case .media(let output):
                        // Clear the original send button before the first
                        // request. A failure cannot restart this batch.
                        consumed()
                        try await model.sendMediaCopies(recipients,source:request.source,reviewed:copies,
                                                       attachment:output,visible:{ current },accepted:{ sent = $0 })
                        notice = "Sent \(sent) separate encrypted copies."
                    }
                } catch {
                    notice = request.isMedia
                        ? "Stopped after \(sent) confirmed sends. Check the next chat before trying again. Later contacts were skipped."
                        : "Couldn’t confirm the queue. Review Scheduled texts before trying again."
                }
            }
        }
    }
    private func lifetime(_ millis: Int64) -> String {
        if millis == 0 { return "No timer" }
        return "Disappears after " + VxRosterCompose.label(millis)
    }
    @ViewBuilder private var picker: some View {
        Section("Choose up to four more contacts") {
            if choices.isEmpty { Text("No other verified chats are available.") }
            ForEach(choices) { room in
                let checked = selected.contains { $0.id == room.id }
                Button {
                    if checked { selected.removeAll { $0.id == room.id } }
                    else if selected.count < 4 { selected.append(room) }
                } label: {
                    Label(room.peer,systemImage:checked ? "checkmark.circle.fill" : "circle")
                }.disabled(!checked && selected.count >= 4)
            }
            if !unchanged {
                Text("A contact changed. Check the recipients again.")
                Button("Clear selection") { selected = [] }
            }
            Button("Review \(recipients.count) recipients",action:review)
                .disabled(!current || selected.isEmpty || model.delivering || model.busy || !model.channelReady)
        }.disabled(working)
    }
    @ViewBuilder private func confirmation(_ copies: VxSeparateCopies) -> some View {
        Section("Separate encrypted copies") {
            ForEach(copies.targets.indices,id:\.self) { index in
                let target = copies.targets[index]
                VStack(alignment:.leading,spacing:5) {
                    Text(verbatim:target.pair.peer).font(.body.monospaced())
                    Text(lifetime(copies.duration(for:target))).font(.footnote).foregroundStyle(.secondary)
                    if request.isMedia && index < sent { Label("Sent",systemImage:"checkmark.circle.fill") }
                }
            }
            if !attempted {
                Text(request.isMedia
                     ? "Each file is encrypted and uploaded separately. A failed copy stops the remaining sends."
                     : "Keep Messenger open and unlocked. You may leave this chat. Each copy waits for its own checks and stops if the contact or timer changes.")
                    .font(.footnote)
                Button(request.isMedia ? "Send separate files" : "Queue separate texts") { submit(copies) }
                    .disabled(!current || working || model.busy || model.delivering || !model.channelReady)
                Button("Change recipients") { reviewed = nil; notice = nil }.disabled(working)
            }
        }
    }
    var body: some View {
        NavigationStack {
            List {
                if available {
                    Section("This chat") {
                        Text(verbatim:request.source.peer).font(.body.monospaced())
                        switch request.payload {
                        case .text(let value,_):
                            ProtectedMessageText(text:value)
                            if !hidden && !model.maximumRequested, let warning = ShareCarefully.notice(value) {
                                Text(verbatim:warning).font(.caption).foregroundStyle(.orange)
                            }
                        case .media(let output): Label(output.filename,systemImage:"paperclip")
                        }
                        Text("Recipients see your own message. They cannot see who else receives a copy.")
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                    if let reviewed { confirmation(reviewed) }
                    else { picker }
                    if working { ProgressView(attempted ? "Sending…" : "Checking contacts…") }
                    if let notice { Text(notice) }
                }
            }
            .privacySensitive()
            .navigationTitle("Send separate copies")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button(attempted ? "Done" : "Cancel") { dismiss() }.disabled(working) }
        }
        .interactiveDismissDisabled(working)
        .onAppear { visible = true }
        .onDisappear { visible = false; selected = []; reviewed = nil }
        .onChange(of:available) { _,value in if !value { dismiss() } }
    }
}
