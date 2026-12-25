// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CryptoKit

/// No hostname, user ID, network address or device data leaves the process.
/// The public catalogue contains exact SHA-256 domain digests only for iOS.
struct VGuardCatalogue: Sendable {
    static let maximum = 262_144
    static let floor: Int64 = 2026122501
    static let original = "41fb11ab2c71a273d8fa6a385b79d9cfc6f39a87e2382a8fc75734d92046a210"
    private static let key = "BPuSJpSRToTiyaOwE838d8zZQAReCKs6yCqPymMZz3gTrRQvdIDEMa8vILAIcXnaBxe0xiE3K/mGHm0kRDMLXGQ="
    let serial: Int64
    let issued: Date
    let expires: Date
    let observed: String
    let expiryText: String
    let digest: String
    private let domains: Set<String>
    var count: Int { domains.count }

    enum Finding: Equatable, Sendable {
        case match, absent, invalid, unavailable
    }

    /// Reject URLs, IPs, ports, wildcards, Unicode lookalikes and empty labels.
    /// Punycode must be provided explicitly. Never extract a host from a URL.
    static func normalize(_ input: String) -> String? {
        guard input.utf8.count <= 254, input.utf8.allSatisfy({ $0 < 128 }) else { return nil }
        var host = input.lowercased()
        if host.last == "." { host.removeLast() }
        let parts = host.split(separator: ".", omittingEmptySubsequences: false)
        guard host.utf8.count <= 253, parts.count > 1, let last = parts.last,
              last.utf8.contains(where: { (97...122).contains($0) }) else { return nil }
        if last.hasPrefix("0x") && last.dropFirst(2).allSatisfy(\.isHexDigit) { return nil }
        for part in parts {
            guard (1...63).contains(part.utf8.count), part.first != "-", part.last != "-",
                  part.utf8.allSatisfy({ $0 == 45 || (48...57).contains($0) || (97...122).contains($0) })
            else { return nil }
        }
        return host
    }

    static func hash(_ value: Data) -> String {
        SHA256.hash(data: value).map { String(format: "%02x", $0) }.joined()
    }

    func lookup(_ input: String, at date: Date = Date()) -> Finding {
        guard date >= issued else { return .unavailable }
        return Self.match(input, domains: domains)
    }

    static func match(_ input: String, domains: Set<String>) -> Finding {
        guard let host = normalize(input) else { return .invalid }
        return domains.contains(hash(Data(host.utf8))) ? .match : .absent
    }

    func fresh(at date: Date = Date()) -> Bool { issued <= date && date < expires }

    /// The envelope is authenticated before interpreting its metadata or rows.
    /// Only the bundled or previously verified local file may be historical.
    static func verify(_ data: Data, at date: Date, local: Bool = false,
                       current: Self? = nil) -> Self? {
        guard !data.isEmpty, data.count <= maximum, data.last == 10,
              let split = data.firstIndex(of: 10), data.distance(from: data.startIndex, to: split) <= 110,
              let header = String(data: data[..<split], encoding: .ascii),
              header.hasPrefix("VGUARD1 "), let der = Data(base64Encoded: String(header.dropFirst(8))),
              "VGUARD1 " + der.base64EncodedString() == header,
              let signature = try? P256.Signing.ECDSASignature(derRepresentation: der),
              signature.derRepresentation == der, let bytes = Data(base64Encoded: key),
              let issuer = try? P256.Signing.PublicKey(x963Representation: bytes) else { return nil }
        let body = Data(data[data.index(after: split)...])
        guard issuer.isValidSignature(signature, for: body),
              let rows = Rows.parse(body), rows.issued <= date, local || date < rows.expires else { return nil }
        let digest = hash(body)
        guard rows.serial > floor || (rows.serial == floor && digest == original) else { return nil }
        if let current {
            guard current.permits(serial: rows.serial, issued: rows.issued, digest: digest) else { return nil }
        }
        return Self(serial: rows.serial, issued: rows.issued, expires: rows.expires,
                    observed: rows.observed, expiryText: rows.expiryText, digest: digest, domains: rows.domains)
    }

    func permits(serial: Int64, issued: Date, digest: String) -> Bool {
        serial >= self.serial && issued >= self.issued &&
            (serial != self.serial || digest == self.digest)
    }

    /// Separately testable syntax. Unauthenticated rows cannot create a catalogue.
    struct Rows {
        let serial: Int64
        let issued, expires: Date
        let observed, expiryText: String
        let domains: Set<String>

        static func day(_ date: Substring) -> Date? {
            let parts = date.split(separator: "-", omittingEmptySubsequences: false)
            guard parts.map(\.count) == [4, 2, 2], parts.allSatisfy({ $0.allSatisfy(\.isNumber) }),
                  let year = Int(parts[0]), let month = Int(parts[1]), let day = Int(parts[2]),
                  let zone = TimeZone(secondsFromGMT: 0) else { return nil }
            var calendar = Calendar(identifier: .gregorian)
            calendar.timeZone = zone
            let partsUTC = DateComponents(year: year, month: month, day: day)
            guard partsUTC.isValidDate(in: calendar) else { return nil }
            return calendar.date(from: partsUTC)
        }

        static func parse(_ data: Data) -> Self? {
            guard data.count <= VGuardCatalogue.maximum, data.last == 10,
                  data.allSatisfy({ $0 == 10 || (32...126).contains($0) }),
                  let text = String(data: data, encoding: .ascii) else { return nil }
            let lines = text.dropLast().split(separator: "\n", omittingEmptySubsequences: false)
            guard lines.count >= 5, lines[1] == "Echap CC-BY-4.0" else { return nil }
            let fields = lines[0].split(separator: " ", omittingEmptySubsequences: false)
            guard fields.count == 6, fields[0] == "VELLIVEX-VGUARD-1",
                  let serial = Int64(fields[1]), serial >= VGuardCatalogue.floor, String(serial) == fields[1],
                  let issued = day(fields[2]), let expires = day(fields[3]), let observed = day(fields[4]),
                  observed <= issued, issued < expires, expires.timeIntervalSince(issued) <= 90 * 86400,
                  fields[5].count == 40, fields[5].allSatisfy({ $0.isHexDigit && !$0.isUppercase })
            else { return nil }
            var group = -1
            var previous: Substring = ""
            var domains = Set<String>()
            for line in lines.dropFirst(2) {
                guard (3...257).contains(line.count), line.dropFirst().first == " ",
                      let first = line.first, let index = [Character("P"), "C", "D"].firstIndex(of: first),
                      index == group || index == group + 1 else { return nil }
                let value = line.dropFirst(2)
                guard index != group || previous < value else { return nil }
                group = index
                previous = value
                switch index {
                case 0:
                    let parts = value.split(separator: ".", omittingEmptySubsequences: false)
                    guard parts.count > 1, parts.allSatisfy({ part in
                        part.first?.isLetter == true && part.allSatisfy { $0.isLetter || $0.isNumber || $0 == "_" }
                    }) else { return nil }
                case 1:
                    guard value.count == 40, value.allSatisfy({ $0.isHexDigit && !$0.isLowercase }) else { return nil }
                default:
                    guard value.count == 64, value.allSatisfy({ $0.isHexDigit && !$0.isUppercase }) else { return nil }
                    domains.insert(String(value))
                }
            }
            guard group == 2 else { return nil }
            return Self(serial: serial, issued: issued, expires: expires, observed: String(fields[4]),
                        expiryText: String(fields[3]), domains: domains)
        }
    }
}
