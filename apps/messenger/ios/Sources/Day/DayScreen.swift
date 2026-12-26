// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

@MainActor
final class DayLibrary: ObservableObject {
    @Published private(set) var book = DayArchive()
    @Published private(set) var ready = false
    @Published var notice: String?
    private var owner: UUID?

    func load(_ model: VxMessenger) {
        owner = model.voiceAccount
        book = DayArchive()
        ready = false
        do {
            guard owner != nil, !model.maximumRequested else { throw DayProblem.unavailable }
            book = try DayArchive.decode(model.readDay())
            ready = true
            notice = nil
        } catch { notice = DayProblem.unavailable.localizedDescription }
    }

    @discardableResult
    func change(_ model: VxMessenger, _ action: (inout DayArchive) throws -> Void) -> Bool {
        do {
            guard ready, owner != nil, owner == model.voiceAccount, !model.maximumRequested else { throw DayProblem.stale }
            var latest = try DayArchive.decode(model.readDay())
            let before = latest
            try action(&latest)
            try model.writeDay(latest.encode())
            LifeReminderCenter.cancel(LifeAlarm.revoked(before,latest))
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
    @State private var busy = false
    private let categories: [DayCategory]
    @Environment(\.dismiss) private var dismiss

    init(item: DayEntry?, seed: DayEntry? = nil, categories: [DayCategory] = DayCategory.allCases,
         save: @escaping (DayEntry) -> Bool) {
        original = item
        self.save = save
        self.categories = categories
        let initial = item ?? seed ?? DayEntry(category:categories.first ?? .todo)
        _entry = State(initialValue: initial)
        _drafts = State(initialValue: (initial.rows.isEmpty ? [DayCheck(name:"")] : initial.rows).map { DayDraft(row:$0) })
    }

    private var cleaned: DayEntry {
        var item = entry
        item.title = item.title.trimmingCharacters(in: .whitespacesAndNewlines)
        if item.category != .memory { item.photo = nil }
        if !item.category.canRepeat { item.cycle = nil }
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
                            ForEach(categories, id: \.self) { Text($0.rawValue).tag($0) }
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
                    if entry.category == .memory { DayMemoryPicker(photo:$entry.photo,busy:$busy) }
                    Section {
                        DatePicker("Date", selection: $entry.date)
                        if entry.category.canRepeat {
                            Picker("Repeat",selection:Binding(get:{ entry.cycle ?? .once },set:{ entry.cycle = $0 == .once ? nil : $0 })) {
                                ForEach(DayCycle.allCases,id:\.self) { cycle in Text(cycle.rawValue).tag(cycle) }
                            }
                        }
                        TextField("Notes", text: $entry.note, axis: .vertical).lineLimit(3...12)
                    } footer: { Text("Repeated dates appear in the private calendar. Only the original date is included in a shared plan. Optional local reminders are available in Today.") }
                }
                if !cleaned.valid && (entry.category != .memory || entry.photo != nil) {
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
                    Button("Save") { if save(cleaned) { dismiss() } else { failed = true } }.disabled(!cleaned.valid || busy)
                }
            }
        }
    }
}

@MainActor
struct DayOrganizer: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var library: DayLibrary
    let section: LifeModule?
    @State private var date = Date()
    @State private var scope = "Open"
    @State private var query = ""
    @State private var creating = false
    @State private var editing: DayEntry?
    @State private var removing: DayEntry?
    @State private var playing: DayActivity?
    @State private var practiceKey = DayRules.key()
    @State private var tournament = false
    @State private var reminders = false

    private var kinds: [DayCategory] {
        guard let section, !section.kinds.isEmpty else { return DayCategory.allCases }
        return section.kinds
    }

    private var items: [DayEntry] {
        library.book.entries.filter { item in
            if section == .today {
                guard item.occurs(on:date) else { return false }
            } else if !kinds.contains(item.category) { return false }
            let wanted = scope == "All" || (scope == "Open" && !item.complete) ||
                (scope == "Done" && item.complete) ||
                (scope == "Today" && item.occurs(on:Date()))
            let words = [item.title, item.category.rawValue, item.note] + item.rows.map(\.line)
            return wanted && (query.isEmpty || words.contains { $0.localizedCaseInsensitiveContains(query) })
        }.sorted { left, right in
            if left.pinned != right.pinned { return left.pinned }
            return left.date < right.date
        }
    }

    var body: some View {
        Group {
            List {
                if let notice = library.notice { Text(notice) }
                if library.ready && (section == .today || section == nil) {
                    Button("Local reminders",systemImage:"bell") { reminders = true }
                }
                if library.ready && section == .today {
                    Section {
                        DatePicker("Calendar",selection:$date,displayedComponents:.date).datePickerStyle(.graphical)
                        Button("Today") { date = Date() }
                    }
                    calendarRecords
                }
                if library.ready && section != .games {
                    Section {
                        Picker("Show", selection: $scope) {
                            ForEach(section == .today ? ["Open","Done","All"] : ["Open","Today","Done","All"], id: \.self) { Text($0).tag($0) }
                        }.pickerStyle(.segmented)
                        if items.isEmpty {
                            Label("No matching plans", systemImage: "checklist").foregroundStyle(.secondary)
                        }
                        ForEach(items) { item in entryRow(item) }
                        Button("New plan", systemImage: "plus.circle.fill") { creating = true }
                    } footer: {
                        Text("Private to this account on this iPhone. To share a copy, open Tasks and games inside a direct chat.")
                    }
                }
                if library.ready && (section == nil || section == .games) {
                    Section("Games") {
                        Toggle("Hide games", isOn: Binding(get: { library.book.hideGames }, set: { enabled in
                            library.change(model) { $0.hideGames = enabled }
                        }))
                        if !library.book.hideGames {
                            Button("Pass and play · 2 to 8 players",systemImage:"trophy") { tournament = true }
                            ForEach(DayActivity.allCases.filter(\.game)) { kind in
                                Button { practiceKey = DayRules.key(); playing = kind } label: {
                                    HStack {
                                        Label(kind.rawValue, systemImage: kind.icon)
                                        Spacer()
                                        if let best = library.book.best[kind.rawValue] {
                                            Text("Best \(best)").font(.caption).foregroundStyle(.secondary)
                                        }
                                    }
                                }
                            }
                            Text("Practise solo or take turns on this iPhone. Open a verified chat to send a challenge.")
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                    }
                }
                if !library.ready { Button("Reload plans") { library.load(model) } }
            }
            .navigationTitle(section?.rawValue ?? "My day")
            .searchable(text: $query, prompt: "Search private plans")
            .toolbar {
                if section != .games {
                    Button("Add", systemImage: "plus") { creating = true }.disabled(!library.ready)
                }
            }
            .sheet(isPresented: $creating) {
                DayEditor(item:nil,seed:seed,categories:kinds) { item in library.change(model) { try $0.update(item,replacing:nil) } }
            }
            .sheet(item: $editing) { old in
                DayEditor(item: old) { item in library.change(model) { try $0.update(item, replacing: old) } }
            }
            .sheet(isPresented:$reminders) { LifeAlarmView(model:model,library:library) }
            .sheet(isPresented:$tournament) { DayTournamentView() }
            .sheet(item: $playing) { kind in
                DayGameView(kind: kind, key: practiceKey, moves: "", solo: true) { score in
                    if let points = kind.points(score,course:practiceKey), kind != .draw {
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
            .onAppear {
                if section == .today || section == .memories { scope = "All" }
                library.load(model)
            }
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

    private var seed: DayEntry {
        let start = section == .today ? date : Date()
        return DayEntry(category:kinds.first ?? .todo,date:start)
    }

    @ViewBuilder private var calendarRecords: some View {
        let records = library.book.office.rows.filter {
            $0.kind.canFinish && !$0.done && Calendar.current.isDate($0.date,inSameDayAs:date)
        }.sorted { $0.date < $1.date }
        if !records.isEmpty {
            Section("Money and business") {
                ForEach(records) { entry in
                    NavigationLink {
                        LifeOfficeView(model:model,library:library,business:entry.kind.business)
                    } label: {
                        VStack(alignment:.leading) {
                            ProtectedMessageText(text:entry.title)
                            Text(entry.kind.rawValue + " · " + entry.date.formatted(date:.omitted,time:.shortened))
                                .font(.caption).foregroundStyle(.secondary)
                        }
                    }
                }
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
                HStack {
                    if let data = item.photo, let image = UIImage(data:data) {
                        Image(uiImage:image).resizable().scaledToFill().frame(width:52,height:52)
                            .clipShape(RoundedRectangle(cornerRadius:10)).accessibilityLabel("Private photo")
                    }
                    VStack(alignment: .leading, spacing: 4) {
                    Text(verbatim:item.title).font(.headline).strikethrough(item.complete).foregroundStyle(.primary)
                    if let cycle = item.cycle { Text(cycle.rawValue).font(.caption).foregroundStyle(.tint) }
                    Label(item.category.rawValue + " · " + item.detail, systemImage: item.category.icon)
                        .font(.caption).foregroundStyle(.secondary)
                    }.frame(maxWidth: .infinity, alignment: .leading)
                }
            }.buttonStyle(.plain)
            if item.pinned { Image(systemName: "pin.fill").foregroundStyle(.tint) }
        }
        .swipeActions {
            Button("Delete", role: .destructive) { removing = item }
        }
    }
}
