// SPDX-License-Identifier: AGPL-3.0-only
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif
import Foundation

/// A courier for the public formats in apps/cipher/protocol.js and MessengerCipherRelay.
/// Structural checks and the frame digest do not authenticate people. Only the offline
/// Vault verifies a sender and opens a message. No passphrases or private keys belong here.
struct VCipherTransfer: Sendable {
    static let byteLimit = 24_576
    static let chunkSize = 360

    enum Failure: Error {
        case invalid, sequence, expired, checksum
    }

    enum Kind: String, Sendable {
        case message = "Encrypted message"
        case card = "Public contact card"
    }

    let text: String
    let kind: Kind
    let frames: [String]

    /// Keep the ordinary chat text cap. Only canonical, complete courier packages
    /// can use the larger non-disappearing envelope accepted by Android.
    static func chatContent(_ text: String) throws -> Data {
        let checked = try VCipherTransfer(text)
        let message = try JSONSerialization.data(withJSONObject: ["msgtype": "m.text", "body": checked.text],
                                                 options: [.withoutEscapingSlashes])
        guard message.count <= byteLimit else { throw Failure.invalid }
        return message
    }

    init(_ input: String) throws {
        guard (1...Self.byteLimit).contains(input.utf8.count) else { throw Failure.invalid }
        let trimmed = input.trimmingCharacters(in: CharacterSet(charactersIn: " \n\r\t"))
        let data = Data(trimmed.utf8)
        var reader = VCipherReader(bytes: Array(data))
        let fields = try reader.parse()
        switch fields["type"] {
        case .string("VCMESSAGE2"):
            guard fields.count == 8, case .string(let id) = fields["id"],
                  Self.isDigest(id, count: 32) else { throw Failure.invalid }
            for (key, range) in ["from": 32...32, "to": 32...32, "iv": 12...12,
                                 "wrapped": 384...384, "cipher": 16...6_000, "signature": 64...64] {
                guard case .string(let value) = fields[key] else { throw Failure.invalid }
                _ = try Self.decode(value, length: range)
            }
            kind = .message
        case .string("PLCONTACT1"):
            guard data.count <= 5_000, fields.count == 3,
                  case .object(let enc) = fields["enc"], case .object(let sig) = fields["sig"],
                  enc.count == 6, case .string("RSA") = enc["kty"], case .string("AQAB") = enc["e"],
                  case .string("RSA-OAEP-256") = enc["alg"], case .flag = enc["ext"],
                  case .operation("encrypt") = enc["key_ops"], case .string(let n) = enc["n"],
                  sig.count == 6, case .string("EC") = sig["kty"], case .string("P-256") = sig["crv"],
                  case .flag = sig["ext"], case .operation("verify") = sig["key_ops"],
                  case .string(let x) = sig["x"], case .string(let y) = sig["y"]
            else { throw Failure.invalid }
            let modulus = try Self.jwk(n, length: 384)
            guard let first = modulus.first, first >= 128 else { throw Failure.invalid }
            var point = Data([4])
            point.append(try Self.jwk(x, length: 32))
            point.append(try Self.jwk(y, length: 32))
            // Reject invalid public points using the system implementation.
            guard (try? P256.Signing.PublicKey(x963Representation: point)) != nil else { throw Failure.invalid }
            kind = .card
        default:
            throw Failure.invalid
        }

        text = trimmed
        let encoded = Array(data.base64EncodedData())
        let digest = Self.digest(data)
        let total = (encoded.count + Self.chunkSize - 1) / Self.chunkSize
        guard (1...96).contains(total) else { throw Failure.invalid }
        frames = (0..<total).map { index in
            let start = index * Self.chunkSize
            let chunk = String(decoding: encoded[start..<min(start + Self.chunkSize, encoded.count)], as: UTF8.self)
            return "VCQR1|\(digest)|\(total)|\(index)|\(chunk)"
        }
    }

    private static func jwk(_ value: String, length: Int) throws -> Data {
        guard !value.contains("+"), !value.contains("/"), !value.contains("=") else { throw Failure.invalid }
        let encoded = value.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        let padding = String(repeating: "=", count: (4 - encoded.utf8.count % 4) % 4)
        return try decode(encoded + padding, length: length...length)
    }

    private static func decode(_ value: String, length: ClosedRange<Int>) throws -> Data {
        guard let data = Data(base64Encoded: value), length.contains(data.count),
              data.base64EncodedString() == value else { throw Failure.invalid }
        return data
    }

    private static func digest(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    private static func isDigest(_ value: String, count: Int) -> Bool {
        value.utf8.count == count && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }

    struct Collector {
        private var parts = [Int: String]()
        private var digest = ""
        private var start: TimeInterval = 0
        private var last: TimeInterval = 0
        private(set) var total = 0
        var received: Int { parts.count }

        @discardableResult
        mutating func expireIfNeeded(now: TimeInterval = ProcessInfo.processInfo.systemUptime) -> Bool {
            guard !parts.isEmpty else { return false }
            guard now.isFinite, now >= last, now - start <= 300 else {
                self = Collector()
                return true
            }
            return false
        }

        mutating func add(_ frame: String, now: TimeInterval = ProcessInfo.processInfo.systemUptime) throws -> VCipherTransfer? {
            guard now.isFinite, frame.utf8.count <= 470 else { throw Failure.invalid }
            let fields = frame.split(separator: "|", omittingEmptySubsequences: false).map(String.init)
            guard fields.count == 5, fields[0] == "VCQR1", VCipherTransfer.isDigest(fields[1], count: 64),
                  let count = Int(fields[2]), (1...96).contains(count), String(count) == fields[2],
                  let index = Int(fields[3]), (0..<count).contains(index), String(index) == fields[3],
                  (1...chunkSize).contains(fields[4].utf8.count),
                  index == count - 1 || fields[4].utf8.count == chunkSize,
                  fields[4].utf8.allSatisfy({ (65...90).contains($0) || (97...122).contains($0) ||
                      (48...57).contains($0) || [43, 47, 61].contains($0) }) else { throw Failure.invalid }

            if !parts.isEmpty {
                if expireIfNeeded(now: now) { throw Failure.expired }
                guard fields[1] == digest, total == count, parts[index] == nil || parts[index] == fields[4]
                else { throw Failure.sequence }
            } else {
                start = now
                digest = fields[1]
                total = count
            }
            last = now
            parts[index] = fields[4]
            guard parts.count == count else { return nil }
            defer { self = Collector() }
            let value = (0..<count).compactMap { parts[$0] }.joined()
            let data = try VCipherTransfer.decode(value, length: 1...byteLimit)
            guard VCipherTransfer.digest(data) == digest, let text = String(data: data, encoding: .utf8)
            else { throw Failure.checksum }
            return try VCipherTransfer(text)
        }
    }
}

/// A bounded reader for the two courier shapes. Foundation dictionary decoding alone
/// collapses duplicate field names, including JSON-escaped spellings of a name.
private struct VCipherReader {
    enum Value {
        case string(String), flag, operation(String), object([String: Value])
    }
    let bytes: [UInt8]
    var position = 0
    private let invalid = VCipherTransfer.Failure.invalid

    mutating func parse() throws -> [String: Value] {
        let result = try object(depth: 0)
        guard position == bytes.count else { throw invalid }
        return result
    }

    private mutating func take(_ value: UInt8) -> Bool {
        while position < bytes.count && [9, 10, 13, 32].contains(bytes[position]) { position += 1 }
        guard position < bytes.count, bytes[position] == value else { return false }
        position += 1
        return true
    }

    private mutating func string() throws -> String {
        guard take(34) else { throw invalid }
        let start = position - 1
        while position < bytes.count {
            let current = bytes[position]
            position += 1
            if current == 92 { position += 1 }
            if current == 34 {
                guard let value = try? JSONDecoder().decode(String.self, from: Data(bytes[start..<position])),
                      value.utf8.allSatisfy({ $0 >= 33 && $0 <= 126 }) else { throw invalid }
                return value
            }
        }
        throw invalid
    }

    private mutating func object(depth: Int) throws -> [String: Value] {
        guard depth <= 1, take(123) else { throw invalid }
        var result = [String: Value]()
        repeat {
            let key = try string()
            guard result[key] == nil, result.count < 8, take(58) else { throw invalid }
            if take(91) {
                result[key] = .operation(try string())
                guard take(93) else { throw invalid }
            } else if take(116) {
                guard bytes[position...].starts(with: [114, 117, 101]) else { throw invalid }
                position += 3
                result[key] = .flag
            } else if position < bytes.count, bytes[position] == 123 {
                result[key] = .object(try object(depth: depth + 1))
            } else {
                result[key] = .string(try string())
            }
        } while take(44)
        guard take(125) else { throw invalid }
        return result
    }
}
