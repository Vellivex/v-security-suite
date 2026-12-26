// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class LifeWorldTests: XCTestCase {
    private let now = ISO8601DateFormatter().date(from:"2026-12-26T12:00:00Z")!
    private let article = "https://www.gov.uk/alerts/example"

    private func entry(_ title: String, date: String = "2026-12-26T11:00:00Z", url: String? = nil) -> String {
        "<entry><title>\(title)</title><updated>\(date)</updated><link rel=\"alternate\" href=\"\(url ?? article)\"/></entry>"
    }

    func testNoRequestWithoutConsentAndAuthorisationAndNoRedirects() throws {
        for source in LifePublisher.allCases {
            XCTAssertNil(source.request(consent:false,authorised:true))
            XCTAssertNil(source.request(consent:true,authorised:false))
            let request = try XCTUnwrap(source.request(consent:true,authorised:true))
            XCTAssertFalse(request.httpShouldHandleCookies)
            XCTAssertNil(request.httpBody)
            XCTAssertNil(request.value(forHTTPHeaderField:"Authorization"))
            let url = try XCTUnwrap(request.url)
            XCTAssertEqual(url.absoluteString,source.feed)
            XCTAssertNil(url.query)
            XCTAssertEqual(url.scheme,"https")
            let redirect = try XCTUnwrap(HTTPURLResponse(url:url,statusCode:302,httpVersion:nil,headerFields:nil))
            XCTAssertFalse(source.accepts(redirect))
            let oversized = try XCTUnwrap(HTTPURLResponse(url:url,statusCode:200,httpVersion:nil,
                                                         headerFields:["Content-Length":String(LifeFeed.limit+1)]))
            XCTAssertFalse(source.accepts(oversized))
        }
    }

    func testArticlesAreFixedOriginWithoutTrackingOrPathEscapes() {
        XCTAssertEqual(LifePublisher.alerts.article(article)?.absoluteString,article)
        for invalid in ["http://www.gov.uk/alerts/example","https://www.gov.uk:443/alerts/example",
                        "https://www.gov.uk.example/alerts/example","https://www.gov.uk@other.invalid/alerts/example",
                        article + "?tag=1",article + "#section",article + "/%2e%2e/",article + "/../escape"] {
            XCTAssertNil(LifePublisher.alerts.article(invalid))
        }
        XCTAssertNil(LifePublisher.un.article(article))
        XCTAssertNil(LifePublisher.defence.article(article))
    }

    func testNewestMatchingAtomUpdateWinsAndStaleOrFutureResultsAreExcluded() throws {
        let xml = "<?xml version=\"1.0\" encoding=\"utf-8\"?><feed xmlns=\"http://www.w3.org/2005/Atom\">" +
            entry("Drill") + entry("Stopped sending",date:"2026-12-26T11:01:00Z") +
            entry("Old",date:"2026-12-19T11:59:59Z",url:article+"-old") +
            entry("Future",date:"2026-12-26T12:05:01Z",url:article+"-future") +
            entry("Other site",url:"https://news.un.org/en/story/1234") + "</feed>"
        let result = try LifeFeed.read(.alerts,data:Data(xml.utf8),now:now)
        XCTAssertEqual(result.count,1)
        XCTAssertEqual(result.first?.topic,.stopped)
        XCTAssertEqual(result.first?.title,"Stopped sending")
    }

    func testTopicLabelsAndRSSDoNotTurnUnrelatedStoriesIntoWarnings() throws {
        let rss = """
        <rss><channel><item>
        <title><![CDATA[Conference discusses nuclear weapons]]></title>
        <guid>https://news.un.org/en/story/2026/12/123</guid>
        <pubDate>Sat, 26 Dec 2026 11:10:00 +0000</pubDate></item></channel></rss>
        """
        let stories = try LifeFeed.read(.un,data:Data(rss.utf8),now:now)
        XCTAssertEqual(stories.first?.topic,.nuclear)
        XCTAssertNil(LifeTopic.match(.un,"Nuclear energy"))
        XCTAssertNil(LifeTopic.match(.defence,"NATO conference"))
        XCTAssertEqual(LifeTopic.match(.un,"NATO meeting on conflict with Russia"),.conflict)
        XCTAssertEqual(LifeTopic.match(.un,"Correction on atomic research"),.correction)
        XCTAssertEqual(LifeTopic.match(.alerts,"Testing an exercise"),.test)
        XCTAssertEqual(LifeTopic.match(.alerts,"Withdrawn"),.correction)
    }

    func testEmptyMalformedOversizedOrExternalDocumentsFailClosed() {
        let deep = String(repeating:"<d>",count:24) + String(repeating:"</d>",count:24)
        let good = "<feed>" + entry("Test") + "</feed>"
        for xml in ["<feed/>","<rss/>",good + "\u{0000}","<!DOCTYPE feed>" + good,
                    "<!ENTITY text 'abc'>" + good,"<feed>" + deep + entry("Test") + "</feed>"] {
            XCTAssertThrowsError(try LifeFeed.read(.alerts,data:Data(xml.utf8),now:now))
        }
        XCTAssertThrowsError(try LifeFeed.read(.alerts,data:Data(repeating:32,count:LifeFeed.limit+1),now:now))
    }
}
