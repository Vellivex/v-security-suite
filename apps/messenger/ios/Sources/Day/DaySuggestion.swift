// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Local, review-only suggestions for the currently visible revision. No
/// contact lookup, persistent message index or alarm scheduling.
struct DaySuggestion: Equatable {
    let kind: DayCategory
    var date: Date?

    private static let day = try? NSRegularExpression(pattern:#"\b(today|tomorrow|sunday|monday|tuesday|wednesday|thursday|friday|saturday)\b"#)
    private static let clock = try? NSRegularExpression(pattern:#"(?<![\d:/])([01]?[0-9]|2[0-3])(?::([0-5][0-9]))?\s*(am|pm)?\b"#)
    private static let action = try? NSRegularExpression(pattern:#"\b(remember|remind|need to|don’t forget|don't forget|pay|collect|call|bring|deadline|due)\b"#)
    private static let shopping = try? NSRegularExpression(pattern:#"\b(buy|shopping|groceries|pick up)\b"#)
    private static let meeting = try? NSRegularExpression(pattern:#"\b(meet|meeting|appointment|lunch|dinner|doctor|dentist|booked|booking)\b"#)

    static func infer(_ body: String, now: Date, calendar: Calendar = .current) -> Self? {
        guard (1...4096).contains(body.utf16.count) else { return nil }
        let text = body.lowercased() as NSString
        let range = NSRange(location:0,length:text.length)
        func matches(_ pattern: NSRegularExpression?) -> Bool {
            pattern?.firstMatch(in:text as String,range:range) != nil
        }
        let days = day?.matches(in:text as String,range:range) ?? []
        let times = (clock?.matches(in:text as String,range:range) ?? []).filter {
            $0.range(at:2).length > 0 || $0.range(at:3).length > 0
        }
        let kind: DayCategory
        if matches(meeting) { kind = .meeting }
        else if matches(shopping) { kind = .shopping }
        else if !days.isEmpty || !times.isEmpty { kind = .reminder }
        else if matches(action) { kind = .todo }
        else { return nil }
        let base = Self(kind:kind)
        guard !kind.list, days.count == 1, times.count == 1 else { return base }
        func part(_ n: Int) -> String {
            let field = times[0].range(at:n)
            return field.length > 0 ? text.substring(with:field) : ""
        }
        guard var hour = Int(part(1)) else { return base }
        if !part(3).isEmpty {
            guard (1...12).contains(hour) else { return base }
            hour = hour % 12 + (part(3) == "pm" ? 12 : 0)
        }
        let dayName = text.substring(with:days[0].range)
        let weekdays = ["sunday","monday","tuesday","wednesday","thursday","friday","saturday"]
        let delta: Int
        if let index = weekdays.firstIndex(of:dayName) {
            delta = (index + 7 - calendar.component(.weekday,from:now)) % 7 + 1
        } else { delta = dayName == "tomorrow" ? 1 : 0 }
        guard let day = calendar.date(byAdding:.day,value:delta,to:now) else { return base }
        let start = calendar.startOfDay(for:day).addingTimeInterval(-1)
        let parts = DateComponents(hour:hour,minute:Int(part(2)) ?? 0,second:0)
        guard let first = calendar.nextDate(after:start,matching:parts,matchingPolicy:.strict,repeatedTimePolicy:.first),
              first > now, calendar.isDate(first,inSameDayAs:day),
              first == calendar.nextDate(after:start,matching:parts,matchingPolicy:.strict,repeatedTimePolicy:.last)
        else { return base }
        return Self(kind:kind,date:first)
    }

    static func eligible(_ text: String, allowed: Bool, concealed: Bool) -> Bool {
        guard allowed, !concealed, (1...4096).contains(text.utf8.count) else { return false }
        return !["\nVP1 ","\nVA1 ","\nVX1 "].contains { text.contains($0) }
    }

    static func draft(_ kind: DayCategory, text: String, proposed: Date? = nil, now: Date = Date()) -> DayEntry {
        let clean = String(text.replacingOccurrences(of:"\r\n",with:"\n").unicodeScalars.filter {
            (!CharacterSet.controlCharacters.contains($0) || $0.value == 10) &&
                ![0x061c,0x200e,0x200f,0xfffd].contains($0.value) &&
                !(0x2028...0x202e).contains($0.value) && !(0x2066...0x2069).contains($0.value)
        }).trimmingCharacters(in:.whitespacesAndNewlines)
        func shortened(_ input: String, to limit: Int) -> String {
            var result = ""
            for char in input {
                if result.utf16.count + String(char).utf16.count > limit { break }
                result.append(char)
            }
            return result.trimmingCharacters(in:.whitespacesAndNewlines)
        }
        let lines = clean.replacingOccurrences(of:"|",with:"·").split(separator:"\n")
            .map { String($0).trimmingCharacters(in:.whitespaces) }.filter { !$0.isEmpty }
        let title = shortened(lines.first ?? "",to:100)
        var entry = DayEntry(category:kind,title:DayRules.title(title) ? title : kind.rawValue,
                             date:proposed ?? now.addingTimeInterval(1800))
        if kind.list {
            if lines.count > 1 { entry.title = kind.rawValue }
            var seen = Set<String>()
            for line in lines where entry.rows.count < 40 {
                let body = line.hasPrefix("☐ ") || line.hasPrefix("☑ ") ? String(line.dropFirst(2)) : line
                let name = shortened(body,to:100)
                if DayRules.title(name), seen.insert(name.lowercased()).inserted { entry.rows.append(DayCheck(name:name)) }
            }
        } else if title != clean { entry.note = shortened(clean,to:2400) }
        return entry
    }
}
