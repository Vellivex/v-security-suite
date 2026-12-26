// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

enum LifePublisher: String, CaseIterable, Identifiable {
    case alerts = "GOV.UK Emergency Alerts", defence = "UK Ministry of Defence", un = "UN News"
    var id: String { rawValue }

    var feed: String {
        switch self {
        case .alerts: return "https://www.gov.uk/alerts/feed.atom"
        case .defence: return "https://www.gov.uk/government/organisations/ministry-of-defence.atom"
        case .un: return "https://news.un.org/feed/subscribe/en/news/topic/peace-and-security/feed/rss.xml"
        }
    }

    func article(_ text: String) -> URL? {
        let prefix: String
        switch self {
        case .alerts: prefix = "https://www.gov.uk/alerts/"
        case .defence: prefix = "https://www.gov.uk/government/"
        case .un: prefix = "https://news.un.org/en/story/"
        }
        guard text.utf8.count <= 900, text.hasPrefix(prefix), text.count > prefix.count,
              let url = URL(string:text), url.absoluteString == text,
              text.dropFirst(prefix.count).utf8.allSatisfy({
                  (48...57).contains($0) || (65...90).contains($0) || (97...122).contains($0) ||
                  [45,46,47,95].contains($0)
              }), !url.path.contains("//"),
              !url.path.split(separator:"/").contains(where:{ $0 == "." || $0 == ".." }) else { return nil }
        return url
    }

    func request(consent: Bool, authorised: Bool) -> URLRequest? {
        guard consent, authorised, let url = URL(string:feed) else { return nil }
        var result = URLRequest(url:url,cachePolicy:.reloadIgnoringLocalCacheData,timeoutInterval:8)
        result.httpShouldHandleCookies = false
        result.httpMethod = "GET"
        result.setValue("application/atom+xml, application/rss+xml, application/xml, text/xml",forHTTPHeaderField:"Accept")
        result.setValue("VellivexFeedReader/1",forHTTPHeaderField:"User-Agent")
        return result
    }

    func accepts(_ response: HTTPURLResponse) -> Bool {
        response.statusCode == 200 && response.url?.absoluteString == feed &&
            response.expectedContentLength <= Int64(LifeFeed.limit)
    }
}

enum LifeTopic: String {
    case test = "Test notice", stopped = "Sending stopped", bulletin = "UK alert bulletin"
    case correction = "Correction or withdrawal", nuclear = "Nuclear topic · report", conflict = "Russia and NATO · report"

    static func match(_ source: LifePublisher, _ body: String) -> LifeTopic? {
        let text = body.lowercased()
        func matches(_ pattern: String) -> Bool {
            text.range(of:"\\b(" + pattern + ")\\b",options:.regularExpression) != nil
        }
        let correction = matches("corrected|correction|withdrawn|retraction|retracted|cancelled|false alarm")
        if source == .alerts {
            if matches("test|testing|exercise|drill") { return .test }
            if text.contains("stopped:") || text.contains("stopped sending") { return .stopped }
            return correction ? .correction : .bulletin
        }
        let nuclear = matches("nuclear|atomic")
        guard nuclear || (matches("nato|north atlantic treaty organi[sz]ation|article 5") &&
                          matches("russia\\w*|moscow|kremlin")) else { return nil }
        if correction { return .correction }
        guard matches("(attack|strik|detonat|missile|weapon|warhead|bomb|inva|conflict|clash|force)\\w*|struck|war|combat|article 5")
        else { return nil }
        return nuclear ? .nuclear : .conflict
    }
}

struct LifeStory: Equatable, Identifiable {
    let publisher: LifePublisher
    let topic: LifeTopic
    let title: String
    let url: URL
    let date: Date
    var id: URL { url }
}

final class LifeFeed: NSObject, XMLParserDelegate {
    static let limit = 384 * 1_024
    private let publisher: LifePublisher
    private let now: Date
    private var article: String?
    private var depth = 0
    private var itemDepth = 0
    private var count = 0
    private var fields = [String:String]()
    private var body = ""
    private var stories = [LifeStory]()
    private var invalid = false
    private let iso = ISO8601DateFormatter()
    private let precise = ISO8601DateFormatter()
    private let rfc = DateFormatter()

    private init(_ publisher: LifePublisher, now: Date) {
        self.publisher = publisher
        self.now = now
        super.init()
        precise.formatOptions = [.withInternetDateTime,.withFractionalSeconds]
        rfc.locale = Locale(identifier:"en_US_POSIX")
        rfc.timeZone = TimeZone(secondsFromGMT:0)
        rfc.dateFormat = "EEE, d MMM yyyy HH:mm:ss Z"
    }

    static func read(_ publisher: LifePublisher, data: Data, now: Date) throws -> [LifeStory] {
        guard (1...limit).contains(data.count), let text = String(data:data,encoding:.utf8),
              !text.utf8.contains(0), text.range(of:"<!DOCTYPE",options:.caseInsensitive) == nil,
              text.range(of:"<!ENTITY",options:.caseInsensitive) == nil else { throw DayProblem.invalid }
        // Strip the XML declaration after decoding so the parser cannot
        // reinterpret preflighted bytes using another declared encoding.
        var xml = text[...]
        if xml.first == "\u{feff}" { xml = xml.dropFirst() }
        if xml.hasPrefix("<?xml "), let end = xml.range(of:"?>") { xml = xml[end.upperBound...] }
        guard !xml.contains("<?xml") else { throw DayProblem.invalid }
        let feed = LifeFeed(publisher,now:now)
        let parser = XMLParser(data:Data(xml.utf8))
        parser.shouldResolveExternalEntities = false
        parser.externalEntityResolvingPolicy = .never
        parser.shouldProcessNamespaces = true
        parser.delegate = feed
        guard parser.parse(), parser.parserError == nil, !feed.invalid, feed.count > 0, feed.depth == 0
        else { throw DayProblem.invalid }
        var seen = Set<URL>()
        let unique = feed.stories.sorted { $0.date > $1.date }.filter { seen.insert($0.url).inserted }
        return Array(unique.prefix(30))
    }

    func parser(_ parser: XMLParser, didStartElement elementName: String, namespaceURI: String?,
                qualifiedName qName: String?, attributes attributeDict: [String:String] = [:]) {
        depth += 1
        let atom = publisher != .un
        guard depth <= 24, depth != 1 || elementName == (atom ? "feed" : "rss") else {
            invalid = true; parser.abortParsing(); return
        }
        if (atom && depth == 2 && elementName == "entry") || (!atom && depth == 3 && elementName == "item") {
            count += 1
            if count > 500 { invalid = true; parser.abortParsing(); return }
            itemDepth = depth
            fields = [:]
            article = nil
        } else if itemDepth > 0 && depth == itemDepth + 1 {
            body = ""
            if atom, elementName == "link", (attributeDict["rel"] ?? "alternate") == "alternate" {
                article = attributeDict["href"]
            }
        }
    }

    func parser(_ parser: XMLParser, foundCharacters string: String) {
        guard itemDepth != 0, depth > itemDepth else { return }
        if body.utf8.count < 12_000 { body += String(decoding:string.utf8.prefix(12_000 - body.utf8.count),as:UTF8.self) }
    }

    func parser(_ parser: XMLParser, foundCDATA data: Data) {
        if let value = String(data:data,encoding:.utf8) { self.parser(parser,foundCharacters:value) }
    }

    func parser(_ parser: XMLParser, didEndElement elementName: String, namespaceURI: String?, qualifiedName qName: String?) {
        defer { depth -= 1 }
        guard itemDepth > 0 else { return }
        if depth == itemDepth + 1, ["title","pubDate","updated","published","guid","link",
                                     "description","summary","content"].contains(elementName) {
            fields[elementName] = body.replacingOccurrences(of:"[\\s\\p{Z}\\p{Cf}\\p{Cc}]+",with:" ",
                                                          options:.regularExpression).trimmingCharacters(in:.whitespaces)
        }
        if depth == itemDepth {
            if let story = story() { stories.append(story) }
            itemDepth = 0
        }
    }

    private func story() -> LifeStory? {
        let path = publisher == .un ? (fields["guid"] ?? fields["link"]) : article
        let dates = ["updated","pubDate","published"].compactMap { field -> Date? in
            guard let string = fields[field], string.utf8.count <= 100 else { return nil }
            return iso.date(from:string) ?? precise.date(from:string) ?? rfc.date(from:string)
        }
        guard let path, let url = publisher.article(path),
              let title = fields["title"], (1...400).contains(title.utf16.count), !title.contains("<"), !title.contains(">"),
              let date = dates.max(), (-604_800...300).contains(date.timeIntervalSince(now)) else { return nil }
        let content = ["title","summary","description","content"].compactMap { fields[$0] }.joined(separator:" ")
        guard let topic = LifeTopic.match(publisher,content) else { return nil }
        return LifeStory(publisher:publisher,topic:topic,title:title,url:url,date:date)
    }
}

// No background session, redirects, cookies, saved credentials or disk cache.
private final class LifeDirect: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

enum LifeWorld {
    static func fetch(_ publisher: LifePublisher, consent: Bool, authorised: @escaping @MainActor () -> Bool) async throws -> [LifeStory] {
        try Task.checkCancellation()
        guard let request = publisher.request(consent:consent,authorised:await authorised()) else { throw DayProblem.stale }
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil
        config.httpShouldSetCookies = false
        config.urlCache = nil
        config.urlCredentialStorage = nil
        config.timeoutIntervalForResource = 18
        let session = URLSession(configuration:config,delegate:LifeDirect(),delegateQueue:nil)
        defer { session.invalidateAndCancel() }
        let (stream,response) = try await session.bytes(for:request)
        guard let http = response as? HTTPURLResponse, publisher.accepts(http) else { throw DayProblem.unavailable }
        var data = Data()
        for try await byte in stream {
            guard data.count < LifeFeed.limit else { throw DayProblem.capacity }
            if data.count % 8192 == 0 {
                try Task.checkCancellation()
                guard await authorised() else { throw DayProblem.stale }
            }
            data.append(byte)
        }
        try Task.checkCancellation()
        guard await authorised() else { throw DayProblem.stale }
        return try LifeFeed.read(publisher,data:data,now:Date())
    }
}
