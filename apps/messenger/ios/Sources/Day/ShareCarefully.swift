// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Advisory review for one visible draft. No network, contact lookup or
/// logging. Callers must preview changes and ask before replacing a draft.
enum ShareCarefully {
    private static let fields: Set<String> = ["gclid","fbclid","msclkid","dclid","mc_cid","mc_eid","igshid",
        "utm_source","utm_medium","utm_campaign","utm_content","utm_term","utm_id","utm_source_platform"]
    private static let link = try? NSRegularExpression(pattern:#"(?i)https?://[^\s<>"']+"#)
    private static let mail = try? NSRegularExpression(pattern:#"[\p{L}0-9._%+\-]{1,64}@[\p{L}0-9.\-]{1,120}\.[\p{L}]{2,24}"#)
    private static let phone = try? NSRegularExpression(pattern:#"(?<!\w)\+?(?:[0-9][ ().\-]{0,3}){6,15}[0-9](?!\w)"#)

    static func notice(_ text: String) -> String? {
        guard (1...4096).contains(text.utf8.count) else { return nil }
        let all = NSRange(text.startIndex...,in:text)
        var labels = [String]()
        if mail?.firstMatch(in:text,range:all) != nil { labels.append("email") }
        if phone?.firstMatch(in:text,range:all) != nil { labels.append("phone number") }
        for match in link?.matches(in:text,range:all) ?? [] {
            guard let r = Range(match.range,in:text),
                  let query = URLComponents(string:String(text[r]))?.queryItems else { continue }
            if query.contains(where:{ fields.contains($0.name.lowercased()) }) { labels.append("tracking link"); break }
        }
        return labels.isEmpty ? nil : "Share carefully · Check for " + labels.joined(separator:", ")
    }

    private static func mask(_ text: String) -> String {
        let value = mail?.stringByReplacingMatches(in:text,range:NSRange(text.startIndex...,in:text),withTemplate:"[email]") ?? text
        return phone?.stringByReplacingMatches(in:value,range:NSRange(value.startIndex...,in:value),withTemplate:"[number]") ?? value
    }

    private static func cleaned(_ word: String) -> String {
        var url = word
        while let last = url.last, ".,!)]".contains(last) { url.removeLast() }
        guard url.utf8.count <= 2048, let parts = URLComponents(string:url),
              parts.host?.isEmpty == false, parts.user == nil, parts.password == nil, parts.fragment == nil,
              parts.string == url, let query = parts.percentEncodedQuery, !query.isEmpty,
              !query.contains(";"), !query.contains("?") else { return word }
        for pair in query.split(separator:"&",omittingEmptySubsequences:false) {
            guard let split = pair.firstIndex(of:"="), fields.contains(pair[..<split].lowercased()) else { return word }
        }
        return String(url.prefix(while:{ $0 != "?" })) + word.dropFirst(url.count)
    }

    static func suggestion(_ text: String) -> String? {
        guard (1...4096).contains(text.utf8.count), let link else { return nil }
        var cursor = text.startIndex
        var result = ""
        for match in link.matches(in:text,range:NSRange(text.startIndex...,in:text)) {
            guard let r = Range(match.range,in:text) else { return nil }
            result += mask(String(text[cursor..<r.lowerBound]))
            let left = r.lowerBound == text.startIndex || text[text.index(before:r.lowerBound)].isWhitespace
            let right = r.upperBound == text.endIndex || text[r.upperBound].isWhitespace
            let word = String(text[r])
            result += left && right ? cleaned(word) : word
            cursor = r.upperBound
        }
        result += mask(String(text[cursor...]))
        return result != text && result.utf8.count <= 4096 ? result : nil
    }
}
