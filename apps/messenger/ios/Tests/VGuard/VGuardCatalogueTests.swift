// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class VGuardCatalogueTests: XCTestCase {
    private func fixture() throws -> (Data, Date) {
        (try XCTUnwrap(VGuardUpdates.bundled()), try XCTUnwrap(VGuardCatalogue.Rows.day("2026-12-25")))
    }

    func testVGuardSignedBundleAndExactDomains() throws {
        let (data, now) = try fixture()
        let list = try XCTUnwrap(VGuardCatalogue.verify(data, at: now))
        XCTAssertEqual(list.serial, 2026122501)
        XCTAssertEqual(list.count, 1429)
        XCTAssertEqual(list.observed, "2026-10-20")
        XCTAssertEqual(list.digest, VGuardCatalogue.original)
        XCTAssertEqual(list.lookup("example.invalid", at: now), .absent)
        XCTAssertEqual(list.lookup("example.invalid", at: now.addingTimeInterval(-1)), .unavailable)
        let synthetic: Set<String> = [VGuardCatalogue.hash(Data("test.example".utf8))]
        XCTAssertEqual(VGuardCatalogue.match("TEST.Example.", domains: synthetic), .match)
        XCTAssertEqual(VGuardCatalogue.match("prefix.test.example", domains: synthetic), .absent)
        XCTAssertEqual(VGuardCatalogue.match("test.example.net", domains: synthetic), .absent)
    }

    func testVGuardRejectsURLsAddressesWildcardsAndOversizedHostnames() {
        let bad = ["", ".", "localhost", "a..b", "a.b..", ".org", "-a.example", "a-.example",
                   "a.example\t", "a.example\n", "  host.example", "🍎.example", "tést.example",
                   "127.0.0.1", "127.1", "::1", "0x7f.0x1", "[::1]", "example.org:123",
                   "user@example.org", "https://example.org", "*.example.org", "example.org/?name",
                   "host.example#id", "a_b.example", String(repeating: "a", count: 64) + ".example",
                   String(repeating: "a.", count: 127) + "b"]
        for item in bad { XCTAssertEqual(VGuardCatalogue.match(item, domains: []), .invalid) }
        XCTAssertEqual(VGuardCatalogue.normalize("xn--bcher-kva.example"), "xn--bcher-kva.example")
    }

    func testVGuardTamperingTruncationAndExpiredDownloads() throws {
        let (data, now) = try fixture()
        let current = try XCTUnwrap(VGuardCatalogue.verify(data, at: now))
        XCTAssertNil(VGuardCatalogue.verify(data, at: now.addingTimeInterval(-1), local: true))
        XCTAssertNil(VGuardCatalogue.verify(data, at: current.expires))
        let historical = try XCTUnwrap(VGuardCatalogue.verify(data, at: current.expires, local: true))
        XCTAssertFalse(historical.fresh(at: historical.expires))
        XCTAssertTrue(historical.fresh(at: historical.expires.addingTimeInterval(-1)))
        XCTAssertNil(VGuardCatalogue.verify(data.dropLast(), at: now))
        XCTAssertNil(VGuardCatalogue.verify(Data(repeating: 0, count: VGuardCatalogue.maximum + 1), at: now))
        for offset in [0, 9, 51, 110, data.count - 2, data.count / 2] {
            var changed = data
            changed[offset] ^= 1
            XCTAssertNil(VGuardCatalogue.verify(changed, at: now, local: true))
        }
    }

    func testVGuardAntiRollbackAndSerialConflicts() throws {
        let (data, now) = try fixture()
        let list = try XCTUnwrap(VGuardCatalogue.verify(data, at: now))
        XCTAssertTrue(list.permits(serial: list.serial, issued: list.issued, digest: list.digest))
        XCTAssertFalse(list.permits(serial: list.serial, issued: list.issued, digest: "changed"))
        XCTAssertFalse(list.permits(serial: list.serial - 1, issued: list.issued, digest: list.digest))
        XCTAssertFalse(list.permits(serial: list.serial + 1, issued: now.addingTimeInterval(-1), digest: "changed"))
        XCTAssertTrue(list.permits(serial: list.serial + 1, issued: now, digest: "changed"))
        XCTAssertNotNil(VGuardCatalogue.verify(data, at: now, current: list))
    }

    func testVGuardStrictSyntaxDatesOrderAndUniqueRows() throws {
        let commit = String(repeating: "a", count: 40)
        let cert = String(repeating: "C", count: 40)
        let domain = String(repeating: "b", count: 64)
        let valid = "VELLIVEX-VGUARD-1 2026122501 2026-12-25 2027-03-25 2026-10-20 \(commit)\nEchap CC-BY-4.0\nP org.example\nC \(cert)\nD \(domain)\n"
        XCTAssertNotNil(VGuardCatalogue.Rows.parse(Data(valid.utf8)))
        let substitutions = [("2026-12-25", "2026-02-30"), ("2027-03-25", "2027-03-26"),
                             ("2027-03-25", "2026-12-25"), ("2026-10-20", "2026-12-26"),
                             ("2026122501", "02026122501"), ("2026122501", "2026122500"),
                             ("Echap", "other"), ("P org.example", "P invalid"), ("\n", "\r\n"),
                             ("P org.example", "P org.example\nP org.example"), ("C \(cert)\n", ""),
                             ("P org.example", "P org.example\nP net.example"), ("D ", "X "),
                             (domain, domain.uppercased()), (cert, cert.lowercased()), ("C ", "C  ")]
        for (key, value) in substitutions {
            XCTAssertNil(VGuardCatalogue.Rows.parse(Data(valid.replacingOccurrences(of: key, with: value).utf8)))
        }
        XCTAssertNil(VGuardCatalogue.Rows.parse(Data((valid + "D \(domain)\n").utf8)))
    }

    func testVGuardUpdateRequiresConsentAndMatchingGrant() throws {
        func scope(_ user: String) throws -> VGuardScope {
            try XCTUnwrap(VGuardScope(account: (user, "device", true), visibleUser: user,
                                      expiry: 200, now: 100, ready: true, foreground: true, unlocked: true, captured: false))
        }
        let expected = try scope("owner")
        XCTAssertNil(VGuardUpdates.request(consent: false, expected: expected, current: expected))
        XCTAssertNil(VGuardUpdates.request(consent: true, expected: expected, current: nil))
        XCTAssertNil(VGuardUpdates.request(consent: true, expected: expected, current: try scope("other")))
        let request = try XCTUnwrap(VGuardUpdates.request(consent: true, expected: expected, current: expected))
        XCTAssertEqual(request.httpMethod, "GET")
        XCTAssertEqual(request.url?.absoluteString, VGuardUpdates.endpoint)
        XCTAssertEqual(request.url?.scheme, "https")
        XCTAssertNil(request.url?.query)
        XCTAssertNil(request.httpBody)
        XCTAssertFalse(request.httpShouldHandleCookies)
        XCTAssertEqual(request.value(forHTTPHeaderField: "User-Agent"), "VGuard")
        XCTAssertNil(request.value(forHTTPHeaderField: "Authorization"))
    }

    func testVGuardUpdateRejectsRedirectsWrongTargetsAndOversize() throws {
        let url = try XCTUnwrap(URL(string: VGuardUpdates.endpoint))
        func allows(_ url: URL, _ status: Int, _ bytes: Int) throws -> Bool {
            let response = try XCTUnwrap(HTTPURLResponse(url: url, statusCode: status, httpVersion: "HTTP/1.1",
                                                        headerFields: ["Content-Length": String(bytes)]))
            return VGuardUpdates.accepts(response)
        }
        XCTAssertTrue(try allows(url, 200, VGuardCatalogue.maximum))
        XCTAssertFalse(try allows(url, 200, VGuardCatalogue.maximum + 1))
        XCTAssertFalse(try allows(url.appending(path: "other"), 200, 12))
        for status in [204, 206, 301, 302, 307, 308, 403, 404, 500] {
            XCTAssertFalse(try allows(url, status, 32))
        }
    }
}
