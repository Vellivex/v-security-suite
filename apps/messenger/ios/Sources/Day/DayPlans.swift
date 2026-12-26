// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

enum DayProblem: Error, LocalizedError {
    case invalid, unavailable, stale, capacity
    var errorDescription: String? {
        switch self {
        case .invalid: return "Check the title, date and list. Each item needs a unique name."
        case .unavailable: return "Couldn’t unlock your saved plans. Nothing was replaced."
        case .stale: return "This item, chat or account changed. Reopen it and review the latest version."
        case .capacity: return "The private planner is full. Remove a completed item first."
        }
    }
}

enum DayCategory: String, Codable, CaseIterable {
    case todo = "To-do", shopping = "Shopping", reminder = "Reminder", diary = "Diary"
    case meeting = "Appointment", birthday = "Birthday", countdown = "Countdown"
    case habit = "Habit", goal = "Goal", notebook = "Notebook", chores = "Chores"
    case meals = "Meal plan", recipe = "Recipe", holiday = "Holiday", packing = "Packing"
    case presents = "Gift list", wish = "Wish list", memory = "Photo memory"

    var list: Bool { [.todo, .shopping, .goal, .chores, .packing, .presents, .wish].contains(self) }
    var shareable: Bool { self != .habit && self != .memory }
    var canRepeat: Bool { [.meeting,.reminder,.birthday,.habit,.meals].contains(self) }
    var icon: String {
        switch self {
        case .memory: return "photo"
        case .todo, .chores: return "checklist"
        case .shopping: return "cart"
        case .goal: return "flag"
        case .reminder, .countdown: return "clock"
        case .diary, .notebook: return "book.closed"
        case .meeting: return "calendar"
        case .birthday: return "birthday.cake"
        case .habit: return "repeat"
        case .meals, .recipe: return "fork.knife"
        case .holiday, .packing: return "suitcase"
        case .presents, .wish: return "gift"
        }
    }
}

enum DayRules {
    static func key() -> String { String(UUID().uuidString.lowercased().replacingOccurrences(of: "-", with: "").prefix(16)) }
    static func validKey(_ value: String) -> Bool {
        value.utf8.count == 16 && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }
    static func title(_ value: String, limit: Int = 100) -> Bool {
        (1...limit).contains(value.utf16.count) && value == value.trimmingCharacters(in: .whitespacesAndNewlines) &&
            value.unicodeScalars.allSatisfy { c in
                !CharacterSet.controlCharacters.contains(c) && ![0x7c, 0xfffd, 0x061c, 0x200e, 0x200f].contains(c.value) &&
                    !(0x2028...0x202e).contains(c.value) && !(0x2066...0x2069).contains(c.value)
            }
    }
    static func validNote(_ value: String) -> Bool {
        value.utf16.count <= 2_400 && value == value.trimmingCharacters(in: .whitespacesAndNewlines) &&
            value.unicodeScalars.allSatisfy { !CharacterSet.controlCharacters.contains($0) || $0.value == 10 }
    }
    static func validRows(_ rows: [DayCheck]) -> Bool {
        (1...40).contains(rows.count) && Set(rows.map { $0.name.lowercased() }).count == rows.count &&
            rows.allSatisfy { title($0.name) && ($0.assignee.isEmpty || title($0.assignee, limit: 40)) }
    }
}

struct DayCheck: Codable, Equatable {
    var name: String
    var checked = false
    var assignee = ""
    var line: String { (checked ? "☑ " : "☐ ") + name + (assignee.isEmpty ? "" : "\n↳ For " + assignee) }
}

struct DayEntry: Identifiable, Equatable, Codable {
    var id = UUID()
    var category: DayCategory = .todo
    var title = ""
    var rows = [DayCheck]()
    var date = Date()
    var note = ""
    var done = false
    var pinned = false
    var checkIns = [Date]()
    var photo: Data?
    var cycle: DayCycle?

    var complete: Bool {
        if category.list { return !rows.isEmpty && rows.allSatisfy(\.checked) }
        if category == .habit { return checkIns.contains { Calendar.current.isDateInToday($0) } }
        return done
    }

    var detail: String {
        if category.list { return "\(rows.filter(\.checked).count) of \(rows.count) done" }
        if category == .habit { return "\(checkIns.count) check-ins" }
        if category == .countdown {
            let calendar = Calendar.current
            let days = calendar.dateComponents([.day], from: calendar.startOfDay(for: Date()),
                                                to: calendar.startOfDay(for: date)).day ?? 0
            return days == 0 ? "Today" : days > 0 ? "In \(days) days" : "\(abs(days)) days ago"
        }
        return date.formatted(date: .abbreviated, time: .shortened)
    }

    var valid: Bool {
        guard DayRules.title(title), checkIns.count <= 366,
              (category == .memory ? photo.map(DayMemory.valid) == true : photo == nil),
              cycle == nil || (category.canRepeat && cycle != .once),
              checkIns.isEmpty || category == .habit,
              (category != .habit && !category.list) || !done else { return false }
        if category.list { return note.isEmpty && DayRules.validRows(rows) }
        let earliest: Double = category == .birthday ? -25_568 * 86_400 : 0.001
        return rows.isEmpty && (earliest...253_402_300_799).contains(date.timeIntervalSince1970) &&
            DayRules.validNote(note)
    }

    mutating func toggle(at now: Date = Date(), calendar: Calendar = .current) {
        if category.list {
            let next = !complete
            for index in rows.indices { rows[index].checked = next }
        } else if category == .habit {
            if let found = checkIns.firstIndex(where: { calendar.isDate($0, inSameDayAs: now) }) {
                checkIns.remove(at: found)
            } else {
                checkIns.append(now)
                if checkIns.count > 366 { checkIns.removeFirst(checkIns.count - 366) }
            }
        } else { done.toggle() }
    }
}

struct DayArchive: Codable, Equatable {
    var entries = [DayEntry]()
    var hideGames = false
    var best = [String: Int]()
    var records: LifeOffice?
    var hidden: Set<LifeModule>?
    static let maximumBytes = 4 * 1024 * 1024

    static func decode(_ bytes: Data?) throws -> DayArchive {
        guard let bytes else { return DayArchive() }
        guard bytes.count <= Self.maximumBytes, let value = try? JSONDecoder().decode(Self.self, from: bytes),
              value.valid else { throw DayProblem.unavailable }
        return value
    }

    var valid: Bool {
        entries.count <= 500 && Set(entries.map(\.id)).count == entries.count && entries.allSatisfy(\.valid) &&
            entries.reduce(0, { $0 + ($1.photo?.count ?? 0) }) <= DayMemory.album &&
            office.valid && best.count <= 24 && best.allSatisfy { title,value in
                title.utf8.count <= 48 && (0...(title == DayActivity.cup.rawValue ? 3000 : 1000)).contains(value)
            }
    }

    func encode() throws -> Data {
        guard valid else { throw DayProblem.invalid }
        let data = try JSONEncoder().encode(self)
        guard data.count <= Self.maximumBytes else { throw DayProblem.capacity }
        return data
    }

    mutating func update(_ item: DayEntry, replacing original: DayEntry?) throws {
        guard item.valid else { throw DayProblem.invalid }
        let photos = entries.reduce(0) { $0 + ($1.photo?.count ?? 0) }
        guard photos - (original?.photo?.count ?? 0) + (item.photo?.count ?? 0) <= DayMemory.album
            else { throw DayProblem.capacity }
        if let original {
            guard original.id == item.id, original.category == item.category, let index = entries.firstIndex(of: original) else { throw DayProblem.stale }
            entries[index] = item
        } else {
            guard !entries.contains(where: { $0.id == item.id }) else { throw DayProblem.stale }
            guard entries.count < 500 else { throw DayProblem.capacity }
            entries.insert(item, at: 0)
        }
    }
}

/// Temporary keys are public round IDs. Local item IDs, history and pins never
/// appear on the wire. The Android client compares the entire canonical post.
struct DayPlanPost: Equatable {
    let category: DayCategory
    let title: String
    let key: String
    var rows: [DayCheck] = []
    var moment = ""
    var note = ""
    var update = false

    var text: String {
        let header = category.rawValue + (update ? " update · " : " · ") + title
        let detail = category.list ? rows.map(\.line).joined(separator: "\n") : moment + (note.isEmpty ? "" : "\n" + note)
        return header + "\n" + detail + "\nVP1 " + key
    }

    static func share(_ entry: DayEntry, key: String = DayRules.key()) -> DayPlanPost? {
        guard entry.valid, entry.category.shareable else { return nil }
        let moment = entry.category.list ? "" : ISO8601DateFormatter().string(from: entry.date)
        let post = DayPlanPost(category: entry.category, title: entry.title, key: key, rows: entry.rows,
                               moment: moment, note: entry.note)
        return parse(post.text) == post ? post : nil
    }

    func privateCopy() -> DayEntry? {
        var entry = DayEntry(category: category, title: title, rows: rows, note: note)
        if !category.list {
            let format = ISO8601DateFormatter()
            format.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
            guard let time = ISO8601DateFormatter().date(from: moment) ?? format.date(from: moment) else { return nil }
            entry.date = time
        }
        return entry.valid ? entry : nil
    }

    static func parse(_ value: String) -> DayPlanPost? {
        guard (26...4096).contains(value.utf8.count), !value.contains("||") else { return nil }
        let lines = value.components(separatedBy: "\n")
        guard lines.count >= 3, let end = lines.last, end.hasPrefix("VP1 "),
              let marker = lines[0].range(of: " · "), !lines.dropLast().contains(where: { $0.hasPrefix("VP1 ") }) else {
            return nil
        }
        let key = String(end.dropFirst(4))
        let prefix = String(lines[0][..<marker.lowerBound])
        let update = prefix.hasSuffix(" update")
        let title = String(lines[0][marker.upperBound...])
        guard DayRules.validKey(key), DayRules.title(title),
              let category = DayCategory(rawValue: update ? String(prefix.dropLast(7)) : prefix),
              category.shareable, !update || category.list else { return nil }
        var post = DayPlanPost(category: category, title: title, key: key, update: update)
        if category.list {
            var index = 1
            while index < lines.count - 1 {
                let line = lines[index]
                guard line.hasPrefix("☑ ") || line.hasPrefix("☐ ") else { return nil }
                index += 1
                var row = DayCheck(name: String(line.dropFirst(2)), checked: line.hasPrefix("☑ "))
                if index < lines.count - 1 && lines[index].hasPrefix("↳ For ") {
                    row.assignee = String(lines[index].dropFirst(6))
                    index += 1
                }
                post.rows.append(row)
            }
            guard DayRules.validRows(post.rows) else { return nil }
        } else {
            post.moment = lines[1]
            post.note = lines.dropFirst(2).dropLast().joined(separator: "\n")
            guard post.moment.utf8.count <= 42, post.privateCopy() != nil else { return nil }
        }
        return post.text.utf8.elementsEqual(value.utf8) ? post : nil
    }

    func delta(_ changed: [DayCheck]) -> DayPlanPost? {
        guard category.list, DayRules.validRows(changed),
              Set(rows.map(\.name)).isSubset(of: Set(changed.map(\.name))) else { return nil }
        var post = self
        post.rows = changed.filter { !rows.contains($0) }
        post.update = true
        return Self.parse(post.text)
    }
}

struct DayEvent: Equatable {
    let id: String
    let own: Bool
    let text: String
}

struct DaySharedPlan: Identifiable {
    var id: String
    var post: DayPlanPost

    static func collect(_ messages: [DayEvent]) -> [DaySharedPlan] {
        var seen = Set<String>()
        let parsed = messages.compactMap { event -> (DayEvent, DayPlanPost)? in
            guard seen.insert(event.id).inserted, let post = DayPlanPost.parse(event.text) else { return nil }
            return (event, post)
        }
        let all = Dictionary(grouping: parsed, by: { $0.1.key })
        var rounds = [DaySharedPlan]()
        for (event, root) in parsed where !root.update {
            guard let rows = all[root.key], rows.filter({ !$0.1.update }).count == 1 else { continue }
            var current = root
            for (_, update) in rows.drop(while: { $0.0.id != event.id }).dropFirst() {
                guard update.update, update.title == root.title, update.category == root.category else { continue }
                var merged = current.rows
                for row in update.rows {
                    if let index = merged.firstIndex(where: { $0.name == row.name }) { merged[index] = row }
                    else { merged.append(row) }
                }
                if DayRules.validRows(merged) { current.rows = merged }
            }
            rounds.append(DaySharedPlan(id: event.id, post: current))
        }
        return rounds.reversed()
    }
}
