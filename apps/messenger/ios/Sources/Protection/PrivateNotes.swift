// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UIKit

/// Explicitly local. Never enters chat delivery, media, scheduled text or
/// message search. The account store supplies encryption and removal on logout.
struct PrivateNotebook: Codable, Equatable {
    enum Lifetime: Int64, CaseIterable, Codable {
        case keep = 0, minutes = 300_000, day = 86_400_000, week = 604_800_000
        var label: String {
            switch self {
            case .keep: return "Keep until deleted"
            case .minutes: return "5 minutes"
            case .day: return "1 day"
            case .week: return "1 week"
            }
        }
    }
    struct Entry: Codable, Equatable, Identifiable {
        let id: UUID
        let body: String
        let created: Int64
        let lifetime: Lifetime
        var expiry: Int64? {
            guard lifetime != .keep else { return nil }
            let sum = created.addingReportingOverflow(lifetime.rawValue)
            return sum.overflow ? 0 : sum.partialValue
        }
        func active(_ now: Int64) -> Bool {
            guard now > 0, created > 0 else { return false }
            guard let expiry else { return true }
            return created <= now && now < expiry
        }
    }

    enum Change {
        case append(String, Lifetime)
        case delete(UUID)
        case prune
    }

    static let limit = 250
    private static let key = "private-notes-v1"
    let owner: UUID
    private(set) var revision: UUID?
    private(set) var entries = [Entry]()

    static func accepts(_ text: String) -> Bool {
        (1...4096).contains(text.utf8.count) && !text.utf8.contains(0) &&
            !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    static func read(store: VxStore, session: VxSession) throws -> Self {
        guard let value = try store.load(Self.self, key: key, session: session) else {
            return Self(owner: session.id)
        }
        guard value.owner == session.id, value.revision != nil, value.entries.count <= limit,
              Set(value.entries.map(\.id)).count == value.entries.count,
              value.entries.allSatisfy({ Self.accepts($0.body) && $0.created > 0 && $0.expiry != 0 })
        else { throw VxFailure.storage }
        return value
    }

    func applying(_ change: Change, now: Int64) throws -> Self {
        guard now > 0 else { throw VxFailure.invalid }
        var next = self
        next.entries.removeAll { $0.expiry.map { now >= $0 } ?? false }
        switch change {
        case .append(let text, let lifetime):
            guard Self.accepts(text), next.entries.count < Self.limit else { throw VxFailure.size }
            let note = Entry(id: UUID(), body: text, created: now, lifetime: lifetime)
            guard note.active(now) else { throw VxFailure.invalid }
            next.entries.insert(note, at: 0)
        case .delete(let id):
            guard entries.contains(where: { $0.id == id }) else { throw VxFailure.changed }
            next.entries.removeAll { $0.id == id }
        case .prune:
            if next.entries.count == entries.count { return self }
        }
        next.revision = UUID()
        return next
    }

    func commit(_ change: Change, store: VxStore, session: VxSession, now: Int64) throws -> Self {
        guard session.id == owner else { throw VxFailure.access }
        let saved = try Self.read(store: store, session: session)
        guard saved.revision == revision else { throw VxFailure.changed }
        let next = try saved.applying(change, now: now)
        if next.revision != revision { try store.write(next, key: Self.key, session: session) }
        return next
    }
}

@MainActor struct PrivateNotes: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    @Environment(\.scenePhase) private var scene
    @State private var book: PrivateNotebook?
    @State private var draft = ""
    @State private var lifetime = PrivateNotebook.Lifetime.keep
    @State private var pending: UUID?
    @State private var issue = false

    private var account: UUID? {
        guard scene == .active && !UIScreen.main.isCaptured else { return nil }
        return model.notesSession(protection)
    }

    private func clear() {
        book = nil
        draft = ""
        pending = nil
        lifetime = .keep
        issue = false
    }

    private func load() {
        clear()
        guard account != nil else { return }
        do { book = try model.readNotes(protection) }
        catch { issue = true }
    }

    private func change(_ action: PrivateNotebook.Change) {
        guard let book, account == book.owner else { clear(); return }
        do {
            self.book = try model.changeNotes(protection, snapshot: book, action: action)
            issue = false
            if case .append = action { draft = "" }
        } catch { issue = true }
    }

    @ViewBuilder private func composer(_ notes: PrivateNotebook) -> some View {
        Section {
            ProtectedTextComposer(text: $draft, protection: protection,
                                  hardened: model.entitlementCurrent, prompt: "Write a private note")
            Picker("Keep for", selection: $lifetime) {
                ForEach(PrivateNotebook.Lifetime.allCases, id: \.rawValue) { item in
                    Text(item.label).tag(item)
                }
            }
            if draft.utf8.count > 4096 { Text("Use up to 4,096 bytes per note.").foregroundStyle(.orange) }
            if notes.entries.count >= PrivateNotebook.limit {
                Text("Delete a note before saving another. This iPhone holds up to 250 notes.").foregroundStyle(.orange)
            }
            Button("Save on this iPhone", systemImage: "lock.fill") { change(.append(draft, lifetime)) }
                .disabled(!PrivateNotebook.accepts(draft) || notes.entries.count >= PrivateNotebook.limit)
                .accessibilityIdentifier("private-note-save")
        } footer: {
            Text("Only saved notes are encrypted and kept on this iPhone. No sync or backup. Signing out removes them. Leaving clears the draft. Timed notes hide at expiry and clear from storage on the next successful review.")
        }
    }

    @ViewBuilder private func row(_ note: PrivateNotebook.Entry) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            ProtectedMessageText(text: note.body, maximum: model.maximumRequested)
                .frame(maxWidth: .infinity, alignment: .leading)
            HStack {
                VStack(alignment: .leading) {
                    Text(Date(timeIntervalSince1970: Double(note.created) / 1_000), format: .dateTime.day().month().hour().minute())
                    if let deadline = note.expiry {
                        Text("Expires \(Date(timeIntervalSince1970: Double(deadline) / 1_000).formatted(date: .abbreviated, time: .shortened))")
                    }
                }.font(.caption).foregroundStyle(.secondary)
                Spacer()
                Button(role: .destructive) { pending = note.id } label: {
                    Image(systemName: "trash").frame(width: 44, height: 44)
                }.buttonStyle(.borderless).accessibilityLabel("Delete this note")
            }
        }.padding(.vertical, 3)
    }

    var body: some View {
        List {
            if issue {
                Text("Couldn’t confirm the saved notes. Reload to see the latest copy and discard your draft.")
                Button("Reload notes", action: load)
            }
            if let book, book.owner == account {
                composer(book)
                Section("Saved here") {
                    let entries = book.entries.filter { $0.active(max(model.clock, vxNow())) }
                    if entries.isEmpty { Text("No notes yet.").foregroundStyle(.secondary) }
                    ForEach(entries) { note in row(note) }
                }
            } else if !issue {
                Text(model.maximumRequested ? model.maximumStatus.explanation : "Private notes are unavailable right now.")
            }
        }
        .privacySensitive()
        .navigationTitle("Private notes")
        .scrollContentBackground(.hidden).background(VxBackdrop())
        .onChange(of: account, initial: true) { _, _ in load() }
        .onChange(of: model.clock) { _, now in
            guard !issue, let book, book.entries.contains(where: { $0.expiry.map { now >= $0 } ?? false }) else { return }
            change(.prune)
        }
        .onDisappear { clear() }
        .confirmationDialog("Delete this note from this iPhone?", isPresented: Binding(
            get: { pending != nil }, set: { if !$0 { pending = nil } }
        ), presenting: pending) { id in
            Button("Delete note", role: .destructive) { change(.delete(id)) }
            Button("Cancel", role: .cancel) { pending = nil }
        }
    }
}
