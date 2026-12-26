// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

struct LifeAlarm: Equatable, Identifiable {
    static let prefix = "life.once."
    let id: String
    let label: String
    let date: Date
    let kind: String

    static func identifier(_ uuid: UUID,business: Bool) -> String {
        prefix + (business ? "b." : "p.") + uuid.uuidString
    }

    static func upcoming(_ book: DayArchive,now: Date,calendar: Calendar = .current) -> [Self] {
        var proposals = [Self]()
        for entry in book.entries where eligible(entry) && !entry.done {
            let date: Date
            if entry.date > now { date = entry.date }
            else if let next = entry.cycle?.next(anchor:entry.date,after:now,calendar:calendar) { date = next }
            else { continue }
            proposals.append(Self(id:identifier(entry.id,business:false),label:entry.title,date:date,
                                  kind:entry.category.rawValue))
        }
        // A bill is advanced only when the user actually records a payment.
        for item in book.office.rows where item.kind.canFinish && !item.done && item.date > now {
            proposals.append(Self(id:identifier(item.id,business:true),label:item.title,date:item.date,
                                  kind:item.kind.rawValue))
        }
        return proposals.sorted { $0.date < $1.date }
    }

    private static func eligible(_ item: DayEntry) -> Bool {
        [.meeting,.reminder,.birthday,.countdown,.meals].contains(item.category)
    }

    // Editing, completing and removing an item revoke its existing reminder.
    // A new date always requires a fresh choice.
    static func revoked(_ before: DayArchive,_ after: DayArchive) -> [String] {
        let plans = Dictionary(uniqueKeysWithValues:after.entries.filter(eligible).map { ($0.id,$0) })
        let records = Dictionary(uniqueKeysWithValues:after.office.rows.filter { $0.kind.canFinish }.map { ($0.id,$0) })
        var removed = before.entries.filter { eligible($0) && plans[$0.id] != $0 }.map {
            identifier($0.id,business:false)
        }
        removed += before.office.rows.filter { $0.kind.canFinish && records[$0.id] != $0 }.map {
            identifier($0.id,business:true)
        }
        return removed
    }
}
