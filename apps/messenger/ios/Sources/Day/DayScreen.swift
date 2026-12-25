// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

@MainActor
final class DayLibrary: ObservableObject {
    @Published private(set) var book = DayArchive()
    @Published private(set) var ready = false
    @Published var notice: String?
    private var owner: String?

    func load(_ model: VxMessenger) {
        owner = model.userID
        book = DayArchive()
        ready = false
        do {
            guard owner != nil else { throw DayProblem.unavailable }
            book = try DayArchive.decode(model.readDay())
            ready = true
            notice = nil
        } catch { notice = DayProblem.unavailable.localizedDescription }
    }

    @discardableResult
    func change(_ model: VxMessenger, _ action: (inout DayArchive) throws -> Void) -> Bool {
        do {
            guard ready, owner != nil, owner == model.userID else { throw DayProblem.stale }
            var latest = try DayArchive.decode(model.readDay())
            try action(&latest)
            try model.writeDay(latest.encode())
            book = latest
            notice = nil
            return true
        } catch {
            notice = (error as? DayProblem ?? .unavailable).localizedDescription
            return false
        }
    }
}

private struct DayDraft: Identifiable {
    let id = UUID()
    var row: DayCheck
}

struct DayEditor: View {
    let original: DayEntry?
    let save: (DayEntry) -> Bool
    @State private var entry: DayEntry
    @State private var drafts: [DayDraft]
    @State private var failed = false
    @Environment(\.dismiss) private var dismiss

    init(item: DayEntry?, save: @escaping (DayEntry) -> Bool) {
        original = item
        self.save = save
        _entry = State(initialValue: item ?? DayEntry())
        _drafts = State(initialValue: (item?.rows.isEmpty == false ? item?.rows ?? [] : [DayCheck(name: "")]).map { DayDraft(row: $0) })
    }

    private var cleaned: DayEntry {
        var item = entry
        item.title = item.title.trimmingCharacters(in: .whitespacesAndNewlines)
        item.note = item.category.list ? "" : item.note.trimmingCharacters(in: .whitespacesAndNewlines)
        item.rows = item.category.list ? drafts.map { draft in
            var row = draft.row
            row.name = row.name.trimmingCharacters(in: .whitespacesAndNewlines)
            row.assignee = row.assignee.trimmingCharacters(in: .whitespacesAndNewlines)
            return row
        } : []
        return item
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    if original == nil {
                        Picker("Type", selection: $entry.category) {
                            ForEach(DayCategory.allCases, id: \.self) { Text($0.rawValue).tag($0) }
                        }
                    }
                    TextField("Title", text: $entry.title)
                    Toggle("Pin to top", isOn: $entry.pinned)
                }
                if entry.category.list {
                    Section {
                        ForEach($drafts) { $draft in
                            HStack {
                                Button { draft.row.checked.toggle() } label: {
                                    Image(systemName: draft.row.checked ? "checkmark.circle.fill" : "circle")
                                }.buttonStyle(.borderless).accessibilityLabel("Toggle item")
                                VStack {
                                    TextField("Item", text: $draft.row.name)
                                    TextField("For someone (optional)", text: $draft.row.assignee).font(.footnote)
                                }
                            }
                        }.onDelete { drafts.remove(atOffsets: $0) }
                        Button("Add item", systemImage: "plus") { drafts.append(DayDraft(row: DayCheck(name: ""))) }
                            .disabled(drafts.count >= 40)
                    } footer: { Text("Use up to 40 unique entries. Swipe to remove an item.") }
                } else {
                    Section {
                        DatePicker("Date", selection: $entry.date)
                        TextField("Notes", text: $entry.note, axis: .vertical).lineLimit(3...12)
                    } footer: { Text("Dates appear here only. This build does not schedule system alerts.") }
                }
                if !cleaned.valid {
                    Text("Use a title and item names up to 100 characters, names of people up to 40, and notes up to 2,400.")
                        .font(.footnote)
                }
                if failed { Text("Couldn’t save. Close this editor and reopen the latest version.") }
            }
            .navigationTitle(original == nil ? "New plan" : "Edit plan")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") { if save(cleaned) { dismiss() } else { failed = true } }.disabled(!cleaned.valid)
                }
            }
        }
    }
}

@MainActor
struct DayScreen: View {
    @ObservedObject var model: VxMessenger
    @StateObject private var library = DayLibrary()
    @State private var scope = "Open"
    @State private var query = ""
    @State private var creating = false
    @State private var editing: DayEntry?
    @State private var removing: DayEntry?
    @State private var playing: DayActivity?

    private var items: [DayEntry] {
        library.book.entries.filter { item in
            let wanted = scope == "All" || (scope == "Open" && !item.complete) ||
                (scope == "Done" && item.complete) ||
                (scope == "Today" && !item.category.list && Calendar.current.isDateInToday(item.date))
            let words = [item.title, item.category.rawValue, item.note] + item.rows.map(\.line)
            return wanted && (query.isEmpty || words.contains { $0.localizedCaseInsensitiveContains(query) })
        }.sorted { left, right in
            if left.pinned != right.pinned { return left.pinned }
            return left.date < right.date
        }
    }

    var body: some View {
        NavigationStack {
            List {
                if let notice = library.notice { Text(notice) }
                if library.ready {
                    Section {
                        Picker("Show", selection: $scope) {
                            ForEach(["Open", "Today", "Done", "All"], id: \.self) { Text($0).tag($0) }
                        }.pickerStyle(.segmented)
                        if items.isEmpty {
                            Label("No matching plans", systemImage: "checklist").foregroundStyle(.secondary)
                        }
                        ForEach(items) { item in entryRow(item) }
                        Button("New plan", systemImage: "plus.circle.fill") { creating = true }
                    } footer: {
                        Text("Private to this account on this iPhone. To share a copy, open Tasks and games inside a direct chat.")
                    }
                    Section("Games") {
                        Toggle("Hide games", isOn: Binding(get: { library.book.hideGames }, set: { enabled in
                            library.change(model) { $0.hideGames = enabled }
                        }))
                        if !library.book.hideGames {
                            ForEach(DayActivity.allCases.filter(\.game)) { kind in
                                Button { playing = kind } label: {
                                    HStack {
                                        Label(kind.rawValue, systemImage: kind.icon)
                                        Spacer()
                                        if let best = library.book.best[kind.rawValue] {
                                            Text("Best \(best)").font(.caption).foregroundStyle(.secondary)
                                        }
                                    }
                                }
                            }
                            Text("Practise solo or play Four in a row together on this phone. Chat challenges are separate.")
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                    }
                } else { Button("Reload plans") { library.load(model) } }
            }
            .navigationTitle("My day")
            .searchable(text: $query, prompt: "Search private plans")
            .toolbar { Button("Add", systemImage: "plus") { creating = true }.disabled(!library.ready) }
            .sheet(isPresented: $creating) {
                DayEditor(item: nil) { item in library.change(model) { try $0.update(item, replacing: nil) } }
            }
            .sheet(item: $editing) { old in
                DayEditor(item: old) { item in library.change(model) { try $0.update(item, replacing: old) } }
            }
            .sheet(item: $playing) { kind in
                DayGameView(kind: kind, key: DayRules.key(), moves: "", solo: true) { score in
                    if let points = Int(score), kind != .stars {
                        library.change(model) { $0.best[kind.rawValue] = max(points, $0.best[kind.rawValue] ?? 0) }
                    }
                }
            }
            .alert("Delete private plan?", isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }),
                   presenting: removing) { old in
                Button("Delete", role: .destructive) {
                    library.change(model) { archive in
                        guard archive.entries.contains(old) else { throw DayProblem.stale }
                        archive.entries.removeAll { $0.id == old.id }
                    }
                }
                Button("Cancel", role: .cancel) {}
            } message: { _ in Text("Copies shared in chats will remain there.") }
            .onAppear { library.load(model) }
            .onChange(of: model.userID) { _, _ in
                editing = nil
                playing = nil
                creating = false
                removing = nil
                query = ""
                library.load(model)
            }
        }
    }

    private func entryRow(_ item: DayEntry) -> some View {
        HStack {
            Button {
                var changed = item
                changed.toggle()
                library.change(model) { try $0.update(changed, replacing: item) }
            } label: {
                Image(systemName: item.complete ? "checkmark.circle.fill" : "circle").font(.title2)
            }.buttonStyle(.borderless).accessibilityLabel(item.complete ? "Reopen" : "Complete")
            Button { editing = item } label: {
                VStack(alignment: .leading, spacing: 4) {
                    Text(verbatim: item.title).font(.headline).strikethrough(item.complete).foregroundStyle(.primary)
                    Label(item.category.rawValue + " · " + item.detail, systemImage: item.category.icon)
                        .font(.caption).foregroundStyle(.secondary)
                }.frame(maxWidth: .infinity, alignment: .leading)
            }.buttonStyle(.plain)
            if item.pinned { Image(systemName: "pin.fill").foregroundStyle(.tint) }
        }
        .swipeActions {
            Button("Delete", role: .destructive) { removing = item }
        }
    }
}
