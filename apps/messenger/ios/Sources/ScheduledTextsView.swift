// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

@MainActor struct ScheduledTextsView: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    let room: VxMatrixRoom?
    let initial: String
    let saved: (String?) -> Void
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scene
    @State private var panel = UUID()
    @State private var rows = [VxScheduledText]()
    @State private var reviewed: VxScheduleTarget?
    @State private var editing: VxScheduledText?
    @State private var removing: VxScheduledText?
    @State private var text = ""
    @State private var when = Date.now.addingTimeInterval(3600)
    @State private var otherScreens = false
    @AppStorage(ProtectionReadPreference.key) private var concealed = false
    @State private var working = false
    @State private var note: String?
    @State private var loaded = false

    private var visible: Bool {
        protection.isUnlocked && scene == .active && !model.lockedOut && model.userID != nil &&
            !model.maximumRequested && !model.calls.visible && !model.conference.busy
    }

    private var canEdit: Bool {
        guard let reviewed, let room else { return false }
        return visible && model.channelReady && !model.busy && model.selected?.id == room.id &&
            model.chat?.verified == true && model.chat?.pair == reviewed.pair &&
            !model.blocked.contains(room.peer) && model.calls.stage == .idle
    }

    private var chosen: Int64? { VxScheduledText.minute(when) }

    private func duration(_ milliseconds: Int64) -> String {
        let formatter = DateComponentsFormatter()
        formatter.allowedUnits = [.day,.hour,.minute,.second]
        formatter.unitsStyle = .full
        return formatter.string(from:Double(milliseconds)/1000) ?? "\(milliseconds/1000) seconds"
    }

    private func refresh() async {
        guard visible, !working else { return }
        working = true
        defer { working = false }
        note = nil
        reviewed = nil
        do {
            rows = try model.reviewSchedules(panel)
            loaded = true
            if let room {
                guard model.chat?.verified == true else {
                    note = "Compare contact codes in this chat before scheduling a message."
                    return
                }
                let target = try await model.reviewScheduleTarget(room,panel:panel)
                guard visible, !Task.isCancelled else { return }
                reviewed = target
            }
        } catch { note = model.explain(error) }
    }

    private func submit() async {
        guard !working, canEdit, let room, let reviewed, let chosen, chosen > vxNow() else { return }
        working = true
        defer { working = false }
        do {
            try await model.saveSchedule(text,when:chosen,room:room,reviewed:reviewed,replacing:editing,
                                         otherScreens:otherScreens,panel:panel)
            guard visible else { return }
            saved(editing == nil ? initial : nil)
        } catch {
            self.reviewed = nil
            note = "Couldn’t confirm the schedule. Check the conversation and review the list before trying again."
        }
    }

    private func cancel(_ entry: VxScheduledText) {
        do {
            try model.cancelSchedule(entry,panel:panel)
            rows = try model.reviewSchedules(panel)
            if editing?.id == entry.id { restoreComposer() }
            note = nil
        } catch { note = "The entry may have changed. Refresh the list before trying again." }
    }

    private func restoreComposer() {
        text = initial
        editing = nil
        otherScreens = false
        when = Date.now.addingTimeInterval(3600)
    }

    private func close() {
        model.closeSchedules(panel)
        reviewed = nil
        editing = nil
        removing = nil
        rows.removeAll()
        text = ""
    }

    @ViewBuilder private var editor: some View {
        if let room, let reviewed {
            Section {
                Text(room.peer).font(.callout.monospaced()).textSelection(.disabled)
                ProtectedTextComposer(text:$text,protection:protection,hardened:model.hardened,prompt:"Text message")
                DatePicker("Send after",selection:$when,displayedComponents:[.date,.hourAndMinute])
                Text(TimeZone.current.identifier).font(.caption).foregroundStyle(.secondary)
                Toggle("Send from other Messenger screens",isOn:$otherScreens)
                    .accessibilityIdentifier("schedule-other-screens")
                Text(otherScreens ? "Keep Messenger open and unlocked. You can leave this chat." :
                     "Keep this verified chat open and unlocked.").font(.footnote).foregroundStyle(.secondary)
                if chosen == nil {
                    Text("This time occurs twice or is unavailable. Choose another time.").foregroundStyle(.orange)
                } else if (chosen ?? 0) <= model.clock {
                    Text("Choose a future time.").foregroundStyle(.orange)
                }
                if !text.isEmpty && !VxScheduledText.valid(text) {
                    Text("Use ordinary text up to 4,096 UTF-8 bytes.").foregroundStyle(.orange)
                }
                Button(editing == nil ? "Schedule text" : "Save changes") { Task { await submit() } }
                    .disabled(!canEdit || working || model.delivering || (chosen ?? 0) <= model.clock ||
                              !VxScheduledText.valid(text) || (editing?.when == chosen && editing?.body == text &&
                              (editing?.otherScreens == true) == otherScreens))
                    .accessibilityIdentifier("confirm-schedule")
                if editing != nil {
                    Button("Stop editing") { restoreComposer() }
                }
            } header: { Text(editing == nil ? "New scheduled text" : "Edit scheduled text") }
              footer: {
                  let effective = editing?.duration ?? reviewed.duration
                  if effective == 0 { Text("Disappearing messages are off.") }
                  else { Text("Disappears \(duration(effective)) after sending.") }
              }
            .disabled(working)
        }
    }

    @ViewBuilder private func row(_ item: VxScheduledText, reader: ScrollViewProxy) -> some View {
        let current = canEdit && item.target == reviewed
        VStack(alignment:.leading,spacing:8) {
            Text(model.blocked.contains(item.target.pair.peer) ? "Blocked contact" : item.target.pair.peer)
                .font(.subheadline.monospaced()).lineLimit(1).truncationMode(.middle)
            Text(Date(timeIntervalSince1970:Double(item.when)/1000),format:.dateTime.day().month().year().hour().minute())
                .font(.headline.monospacedDigit())
            switch item.status {
            case .pending:
                Text(item.otherScreens == true ? "While Messenger is open and unlocked" : "Only with this chat open")
                    .font(.footnote).foregroundStyle(.secondary)
                if current, let body = item.body {
                    ProtectedMessageText(text:body, maximum:model.maximumRequested).lineLimit(3)
                    Button("Edit text or time") {
                        editing = item
                        otherScreens = item.otherScreens == true
                        text = body
                        when = Date(timeIntervalSince1970:Double(max(item.when,vxNow()+60_000))/1000)
                        reader.scrollTo("new-schedule",anchor:.top)
                    }.buttonStyle(.borderless).disabled(concealed)
                    if concealed { Text("Turn off Hold to read to edit a saved text.").font(.caption) }
                } else {
                    Text("Open the verified chat to review or edit this text.").font(.footnote)
                }
            case .held:
                Text("Stopped. Check the contact and timers before scheduling a new text.").font(.footnote)
            case .unconfirmed:
                Text("Delivery unconfirmed. Check the chat before sending again.").font(.footnote)
            }
            Button(item.status == .pending ? "Cancel scheduled text" : "Remove record",role:.destructive) {
                removing = item
            }.buttonStyle(.borderless)
        }.padding(.vertical,6).disabled(working || model.delivering)
    }

    var body: some View {
        ScrollViewReader { reader in
            List {
                if visible {
                    Section {
                        Text("Keep Messenger open, unlocked and online. Sending pauses during calls, while reviewing this list and in Maximum Protection.")
                        Text("A contact or timer change stops delivery. Drafts expire 24 hours after their scheduled time.")
                    }.font(.footnote).foregroundStyle(.secondary).id("new-schedule")
                    if working { ProgressView("Checking…") }
                    if let note { Text(note).foregroundStyle(.orange) }
                    editor
                    Section("On this iPhone") {
                        if loaded && rows.isEmpty { Text("No scheduled texts.") }
                        ForEach(rows) { item in row(item,reader:reader) }
                        Button("Refresh schedule") { Task { await refresh() } }.disabled(working)
                    }
                }
            }
        }
        .navigationTitle("Scheduled texts")
        .navigationBarTitleDisplayMode(.inline)
        .privacySensitive()
        .task { restoreComposer(); await refresh() }
        .onDisappear { close() }
        .onChange(of:visible) { _,active in if !active { close(); dismiss() } }
        .onChange(of:concealed) { _,enabled in if enabled && editing != nil { restoreComposer() } }
        .onChange(of:model.clock) { _,now in
            if !working, rows.contains(where:{ $0.action(now:now,matching:$0.target) == .hold }) {
                if let editing, editing.action(now:now,matching:editing.target) == .hold { restoreComposer() }
                rows.removeAll()
                Task { await refresh() }
            }
        }
        .confirmationDialog("Remove this scheduled entry?",isPresented:Binding(get:{ removing != nil },
            set:{ if !$0 { removing = nil } }),titleVisibility:.visible,presenting:removing) { item in
            Button(item.status == .pending ? "Cancel scheduled text" : "Remove record",role:.destructive) {
                cancel(item)
            }
        } message: { item in
            Text(item.status == .unconfirmed ? "Removing the record cannot recall a message." :
                "This removes the entry from this iPhone.")
        }
    }
}
