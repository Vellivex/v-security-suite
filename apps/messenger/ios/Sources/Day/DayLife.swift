// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

enum LifeModule: String, CaseIterable, Codable, Identifiable {
    case messages = "Messages", today = "Today", tasks = "Tasks", shopping = "Shopping"
    case money = "Money", family = "Family", games = "Games", memories = "Memories"
    case alerts = "Alerts", business = "Business"
    var id: String { rawValue }
    var icon: String {
        switch self {
        case .messages: return "bubble.left.and.bubble.right.fill"
        case .today: return "calendar"
        case .tasks: return "checklist"
        case .shopping: return "cart.fill"
        case .money: return "sterlingsign.circle.fill"
        case .family: return "house.fill"
        case .games: return "gamecontroller.fill"
        case .memories: return "photo.fill"
        case .alerts: return "bell.fill"
        case .business: return "briefcase.fill"
        }
    }

    var kinds: [DayCategory] {
        switch self {
        case .tasks: return [.todo,.goal,.habit,.notebook,.reminder]
        case .shopping: return [.shopping,.wish]
        case .family: return [.meals,.recipe,.birthday,.chores,.holiday,.packing,.presents,.wish]
        case .memories: return [.memory]
        case .today: return [.meeting,.reminder,.diary,.birthday,.habit,.meals,.countdown]
        default: return []
        }
    }

    func detail(_ book: DayArchive, now: Date = Date()) -> String {
        switch self {
        case .messages: return "Open inbox"
        case .alerts: return "World Alerts · Hardened"
        case .games: return book.hideGames ? "Shortcuts hidden" : "Play or practise"
        case .money, .business:
            let rows = book.office.rows.filter { $0.kind.business == (self == .business) }
            let due = rows.filter { $0.due(now) }.count
            if due > 0 { return "\(due) due" }
            if rows.isEmpty { return self == .money ? "Budgets and bills" : "Quotes and jobs" }
            return "\(rows.count) saved"
        case .today:
            let plans = book.entries.filter { $0.occurs(on:now) && !$0.complete }.count
            let business = book.office.rows.filter { $0.kind.canFinish && !$0.done &&
                Calendar.current.isDate($0.date,inSameDayAs:now) }.count
            return plans + business > 0 ? "\(plans + business) planned" : "Calendar and diary"
        case .shopping:
            let count = book.entries.filter { kinds.contains($0.category) }.reduce(0) {
                $0 + $1.rows.filter { !$0.checked }.count
            }
            return count > 0 ? "\(count) to get" : "Make a list"
        case .tasks, .family, .memories:
            let count = book.entries.filter { kinds.contains($0.category) && (self != .tasks || !$0.complete) }.count
            if count > 0 { return self == .tasks ? "\(count) open" : "\(count) saved" }
            return self == .tasks ? "Habits and goals" : self == .family ? "Meals and plans" : "Add a photo"
        }
    }
}

enum DayCycle: String, Codable, CaseIterable {
    case once = "Once", daily = "Daily", weekly = "Weekly", monthly = "Monthly", yearly = "Yearly"

    // Always move from the original date. A clipped February does not move
    // the following March payment permanently to the 28th.
    func occurs(anchor: Date, on date: Date, calendar: Calendar) -> Bool {
        let start = calendar.startOfDay(for:anchor), day = calendar.startOfDay(for:date)
        guard start <= day else { return false }
        switch self {
        case .once: return start == day
        case .daily: return true
        case .weekly: return calendar.component(.weekday,from:start) == calendar.component(.weekday,from:day)
        case .monthly,.yearly:
            guard let days = calendar.range(of:.day,in:.month,for:day) else { return false }
            if self == .yearly && calendar.component(.month,from:start) != calendar.component(.month,from:day) {
                return false
            }
            return min(calendar.component(.day,from:start),days.count) == calendar.component(.day,from:day)
        }
    }

    func next(anchor: Date, after: Date, calendar: Calendar) -> Date? {
        let unit: Calendar.Component
        switch self {
        case .once: return nil
        case .daily: unit = .day
        case .weekly: unit = .weekOfYear
        case .monthly: unit = .month
        case .yearly: unit = .year
        }
        if after < anchor { return anchor }
        let passed = max(0,calendar.dateComponents([unit],from:anchor,to:after).value(for:unit) ?? 0)
        for index in passed...(passed+2) {
            if let date = calendar.date(byAdding:unit,value:index,to:anchor), date > after { return date }
        }
        return nil
    }
}

extension DayEntry {
    func occurs(on day: Date, calendar: Calendar = .current) -> Bool {
        guard !category.list else { return false }
        return (cycle ?? .once).occurs(anchor:date,on:day,calendar:calendar)
    }
}

extension DayArchive {
    var office: LifeOffice {
        get { records ?? LifeOffice() }
        set { records = newValue }
    }
    func shows(_ module: LifeModule) -> Bool {
        hidden?.contains(module) != true
    }
    mutating func display(_ module: LifeModule, visible: Bool) {
        var updated = hidden ?? []
        if visible { updated.remove(module) } else { updated.insert(module) }
        hidden = updated
    }
}

// Manual GBP records only. Arithmetic uses integer pence. The maximum
// combined value of all allowed invoices fits in 64 bits.
enum LifeGBP {
    static let maximum: Int64 = 9_999_999_999
    static func parse(_ text: String) -> Int64? {
        var value = text.trimmingCharacters(in:.whitespaces)
        if value.first == "£" { value.removeFirst(); value = value.trimmingCharacters(in:.whitespaces) }
        let parts = value.split(separator:".",omittingEmptySubsequences:false)
        guard (1...2).contains(parts.count), (1...8).contains(parts[0].utf8.count),
              parts.allSatisfy({ $0.utf8.allSatisfy({ (48...57).contains($0) }) }),
              let whole = Int64(parts[0]) else { return nil }
        guard parts.count == 2 else { return whole * 100 }
        guard (1...2).contains(parts[1].count), let cents = Int64(parts[1]) else { return nil }
        return whole * 100 + cents * (parts[1].count == 1 ? 10 : 1)
    }
    static func input(_ amount: Int64) -> String {
        let pence = amount.magnitude % 100
        return String(amount.magnitude / 100) + (pence < 10 ? ".0" : ".") + String(pence)
    }
    static func display(_ amount: Int64) -> String {
        let positive = input(amount)
        var result = String(positive.suffix(3))
        for (n,char) in positive.dropLast(3).reversed().enumerated() {
            if n > 0, n % 3 == 0 { result = "," + result }
            result = String(char) + result
        }
        return (amount < 0 ? "−£" : "£") + result
    }
    static func split(_ amount: Int64, count: Int) -> [Int64]? {
        guard (2...24).contains(count), amount >= Int64(count), amount <= maximum else { return nil }
        let each = amount / Int64(count), extra = Int(amount % Int64(count))
        return (0..<count).map { each + ($0 < extra ? 1 : 0) }
    }
}

enum LifeKind: String, CaseIterable, Codable, Identifiable {
    case budget = "Budget", expense = "Expense", bill = "Bill", split = "Split bill"
    case debt = "IOU", saving = "Savings goal"
    case customer = "Customer", quote = "Quote", invoice = "Invoice", meeting = "Appointment"
    case followUp = "Follow-up", cost = "Business expense", hours = "Timesheet"
    case price = "Saved price", reply = "Quick reply"
    var id: String { rawValue }
    var business: Bool { ![.budget,.expense,.bill,.split,.debt,.saving].contains(self) }
    var document: Bool { self == .quote || self == .invoice }
    var amount: Bool { !business || [.cost,.hours,.price].contains(self) }
    var tracked: Bool { self == .debt || self == .saving }
    var canFinish: Bool { [.bill,.invoice,.meeting,.followUp].contains(self) }
    var dated: Bool { canFinish || [.expense,.cost,.hours,.split,.quote].contains(self) }
    var customerField: Bool { document || [.meeting,.followUp,.hours].contains(self) }
    var canBudget: Bool { self == .expense || self == .bill }
}

struct LifeLine: Codable, Equatable {
    var title: String
    var count: Int
    var price: Int64
    var valid: Bool {
        DayRules.title(title,limit:96) && (1...999).contains(count) && (0...LifeGBP.maximum).contains(price)
    }
    var total: Int64 { valid ? Int64(count) * price : 0 }
}

struct LifeShare: Codable, Equatable {
    var name: String
    var settled = false
}

struct LifeEntry: Identifiable, Codable, Equatable, CustomStringConvertible {
    let kind: LifeKind
    var id = UUID()
    var title = ""
    var note = ""
    var pence: Int64 = 0
    var progress: Int64 = 0
    var receivable = false
    var minutes = 0
    var date = Date()
    var zone = TimeZone.current.identifier
    var cycle = DayCycle.once
    var anchor: Date?
    var done = false
    var budget: UUID?
    var shares = [LifeShare]()
    var customer = ""
    var seller = ""
    var serial = 0
    var issued = Date()
    var lines = [LifeLine]()
    var message = ""
    var description: String { "Private Life record" }

    var reference: String {
        guard kind.document else { return "" }
        return (kind == .invoice ? "INV-" : "Q-") + String(format:"%05d",serial)
    }
    var valid: Bool {
        func text(_ value: String, _ limit: Int) -> Bool {
            value.utf16.count <= limit && DayRules.validNote(value) &&
                value.unicodeScalars.allSatisfy { !(0x2028...0x202e).contains($0.value) &&
                    !(0x2066...0x2069).contains($0.value) && $0.value != 0x200b && $0.value != 0xfeff }
        }
        guard DayRules.title(title,limit:96), text(note,800), text(customer,256),
              text(seller,256), text(message,700), (0...LifeGBP.maximum).contains(pence),
              kind.amount ? pence > 0 || kind == .hours : pence == 0,
              progress >= 0 && progress <= pence, kind.tracked || progress == 0,
              !receivable || kind == .debt, kind.canFinish || !done,
              kind == .hours ? (1...1440).contains(minutes) : minutes == 0,
              kind.customerField || customer.isEmpty, kind.canBudget || budget == nil,
              (1...7_258_118_400).contains(date.timeIntervalSince1970), TimeZone(identifier:zone) != nil
        else { return false }
        if cycle != .once {
            guard kind == .bill, let anchor, anchor <= date, anchor.timeIntervalSince1970 > 0 else { return false }
        } else if anchor != nil { return false }
        if kind == .split {
            guard LifeGBP.split(pence,count:shares.count) != nil, shares.first?.settled == false,
                  shares.allSatisfy({ DayRules.title($0.name,limit:40) }),
                  Set(shares.map { $0.name.lowercased() }).count == shares.count else { return false }
        } else if !shares.isEmpty { return false }
        if kind.document {
            return (1...9_999_999).contains(serial) && !customer.isEmpty && !seller.isEmpty &&
                issued.timeIntervalSince1970 > 0 && issued <= date && (1...12).contains(lines.count) &&
                lines.allSatisfy(\.valid) && lines.contains { $0.price > 0 }
        }
        return serial == 0 && lines.isEmpty && seller.isEmpty && (kind == .reply ? !message.isEmpty : message.isEmpty)
    }

    var total: Int64 {
        if kind.document { return lines.reduce(0) { $0 + $1.total } }
        if kind == .hours { return (pence * Int64(minutes) + 30) / 60 }
        return pence
    }
    var remaining: Int64 {
        if kind.tracked { return pence - progress }
        if kind == .split, let parts = LifeGBP.split(pence,count:shares.count) {
            return shares.indices.filter { $0 > 0 && !shares[$0].settled }.reduce(0) { $0 + parts[$1] }
        }
        return done ? 0 : total
    }
    var calendar: Calendar {
        var calendar = Calendar(identifier:.gregorian)
        calendar.timeZone = TimeZone(identifier:zone) ?? .current
        return calendar
    }
    func due(_ now: Date) -> Bool { kind.canFinish && !done && date <= now }
    func inMonth(_ month: Date) -> Bool {
        let target = Calendar.current.dateComponents([.year,.month],from:month)
        let value = calendar.dateComponents([.year,.month],from:date)
        return value.year == target.year && value.month == target.month
    }
}

struct LifeOffice: Equatable, Codable {
    private(set) var rows = [LifeEntry]()
    private(set) var nextNumber = 1
    var valid: Bool {
        guard rows.count <= 750, Set(rows.map(\.id)).count == rows.count, rows.allSatisfy(\.valid),
              (1...10_000_000).contains(nextNumber) else { return false }
        let numbers = rows.filter { $0.kind.document }.map(\.serial)
        let budgets = Set(rows.filter { $0.kind == .budget }.map(\.id))
        for kind in [LifeKind.budget,.customer] {
            let titles = rows.filter { $0.kind == kind }.map { $0.title.lowercased() }
            if Set(titles).count != titles.count { return false }
        }
        return Set(numbers).count == numbers.count && numbers.allSatisfy { $0 < nextNumber } &&
            rows.allSatisfy { $0.budget.map(budgets.contains) ?? true }
    }

    func spent(_ budget: UUID, in month: Date) -> Int64 {
        rows.filter { $0.kind == .expense && $0.budget == budget && $0.inMonth(month) }.reduce(0) { $0 + $1.total }
    }

    mutating func replace(_ prior: LifeEntry?, with entry: LifeEntry?) throws {
        var copy = self
        guard prior != nil || entry != nil else { throw DayProblem.invalid }
        if let prior {
            guard let index = copy.rows.firstIndex(of:prior),
                  entry == nil || (entry?.id == prior.id && entry?.kind == prior.kind && entry?.serial == prior.serial)
            else { throw DayProblem.stale }
            copy.rows.remove(at:index)
            if prior.kind == .budget && entry == nil {
                for i in copy.rows.indices where copy.rows[i].budget == prior.id { copy.rows[i].budget = nil }
            }
        } else if let entry, entry.kind.document {
            guard entry.serial == nextNumber else { throw DayProblem.stale }
            copy.nextNumber += 1
        }
        if let entry { copy.rows.insert(entry,at:0) }
        guard copy.rows.count <= 750 else { throw DayProblem.capacity }
        guard copy.valid else { throw DayProblem.invalid }
        self = copy
    }

    mutating func paid(_ original: LifeEntry, at now: Date) throws {
        guard original.kind == .bill, !original.done, rows.contains(original) else { throw DayProblem.stale }
        var copy = self, changed = original
        if let anchor = original.anchor,
           let next = original.cycle.next(anchor:anchor,after:original.date,calendar:original.calendar) {
            changed.date = next
        } else { changed.done = true }
        let expense = LifeEntry(kind:.expense,title:original.title,pence:original.pence,date:now,
                                zone:original.zone,budget:original.budget)
        try copy.replace(original,with:changed)
        try copy.replace(nil,with:expense)
        self = copy
    }
}

extension LifeOffice {
    func newRecord(_ kind: LifeKind, at now: Date = Date()) -> LifeEntry {
        var row = LifeEntry(kind:kind,date:now,issued:now)
        if kind.document {
            row.serial = nextNumber
            row.date = row.calendar.date(byAdding:.day,value:14,to:now) ?? now
            row.seller = rows.first(where:{ $0.kind.document })?.seller ?? ""
        }
        return row
    }

    func invoice(from quote: LifeEntry, at now: Date = Date()) throws -> LifeEntry {
        guard quote.kind == .quote, rows.contains(quote) else { throw DayProblem.stale }
        var row = newRecord(.invoice,at:now)
        row.title = quote.title
        row.customer = quote.customer
        row.seller = quote.seller
        row.lines = quote.lines
        row.message = quote.message
        return row
    }

    func total(_ kind: LifeKind, in month: Date? = nil, outstanding: Bool = false) -> Int64 {
        rows.filter { $0.kind == kind && (month == nil || $0.inMonth(month ?? .now)) }
            .reduce(0) { $0 + (outstanding ? $1.remaining : $1.total) }
    }
}
