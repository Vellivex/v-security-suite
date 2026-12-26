// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// VVAULT v1 is the passphrase envelope used by MessengerVVault on Android
/// and apps/vault/crypto.js. This type carries ciphertext only. Validation
/// here is structural, so VRelay never needs a passphrase or a private key.
struct VVaultPackage: Equatable, Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    enum Failure: Error { case invalid, tooLarge, unavailable }
    static let inputLimit = 200_000
    static let plaintextLimit = 128 * 1024
    static let rounds = 600_000
    static let aad = Data("VVAULT:1:PBKDF2-SHA256:600000:AES-256-GCM".utf8)

    let salt: Data
    let iv: Data
    let ciphertext: Data
    var description: String { "VVault encrypted package" }
    var debugDescription: String { description }

    init(salt: Data, iv: Data, ciphertext: Data) throws {
        guard salt.count == 16, iv.count == 12, (16...(Self.plaintextLimit + 16)).contains(ciphertext.count)
        else { throw Failure.invalid }
        self.salt = salt
        self.iv = iv
        self.ciphertext = ciphertext
    }

    init(_ input: String) throws {
        guard (1...Self.inputLimit).contains(input.utf8.count) else { throw Failure.tooLarge }
        var reader = VVaultReader(bytes: Array(input.utf8))
        let fields = try reader.parse()
        guard fields["format"] == "VVAULT", fields["cipher"] == "AES-256-GCM",
              fields["kdf"] == "PBKDF2-SHA256" else { throw Failure.invalid }

        func decode(_ key: String, limit: Int) throws -> Data {
            guard let value = fields[key], value.utf8.count <= ((limit + 2) / 3) * 4,
                  let bytes = Data(base64Encoded: value), bytes.base64EncodedString() == value
            else { throw Failure.invalid }
            return bytes
        }

        try self.init(salt: decode("salt", limit: 16), iv: decode("iv", limit: 12),
                      ciphertext: decode("ciphertext", limit: Self.plaintextLimit + 16))
    }

    /// Emit just the fixed fields and canonical base64. No original file names,
    /// extra metadata, input whitespace or unreviewed JSON can follow a pass.
    var text: String {
        """
        {"format":"VVAULT","version":1,"kdf":"PBKDF2-SHA256","iterations":600000,"cipher":"AES-256-GCM","salt":"\(salt.base64EncodedString())","iv":"\(iv.base64EncodedString())","ciphertext":"\(ciphertext.base64EncodedString())"}
        """
    }

    var fitsChat: Bool { (try? chatContent()) != nil }

    func chatContent() throws -> Data {
        guard ciphertext.count < VCipherTransfer.byteLimit else { throw Failure.tooLarge }
        let data = try JSONSerialization.data(withJSONObject: ["msgtype": "m.text", "body": text],
                                              options: [.withoutEscapingSlashes])
        guard data.count <= VCipherTransfer.byteLimit else { throw Failure.tooLarge }
        return data
    }

    static func chatPackage(_ input: String) -> Self? {
        guard input.utf8.count <= VCipherTransfer.byteLimit, let item = try? Self(input),
              item.fitsChat else { return nil }
        return item
    }

    static func readFile(_ url: URL) throws -> Self {
        guard url.isFileURL else { throw Failure.invalid }
        let resource = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
        guard resource.isRegularFile == true, resource.isSymbolicLink != true,
              let size = resource.fileSize, (1...Self.inputLimit).contains(size) else { throw Failure.invalid }
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        var bytes = Data()
        defer { bytes.resetBytes(in: bytes.indices) }
        while true {
            try Task.checkCancellation()
            guard let part = try file.read(upToCount: min(8_192, Self.inputLimit - bytes.count + 1)),
                  !part.isEmpty else { break }
            guard bytes.count + part.count <= Self.inputLimit else { throw Failure.tooLarge }
            bytes.append(part)
        }
        let text = String(decoding: bytes, as: UTF8.self)
        guard bytes.count == size, text.utf8.elementsEqual(bytes) else { throw Failure.invalid }
        return try Self(text)
    }
}

/// Only the direct, reviewed courier route can carry a larger package. The
/// independent validators keep V Cipher public cards and envelopes separate
/// from VVault, and neither accepts an offline identity backup.
enum StudioCourier {
    static func recognizes(_ value: String) -> Bool {
        guard value.utf8.count <= VCipherTransfer.byteLimit,
              value.utf8.first(where: { ![9, 10, 13, 32].contains($0) }) == 123 else { return false }
        return VVaultPackage.chatPackage(value) != nil || (try? VCipherTransfer(value)) != nil
    }

    static func chatContent(_ value: String) throws -> Data {
        if let vault = VVaultPackage.chatPackage(value) { return try vault.chatContent() }
        return try VCipherTransfer.chatContent(value)
    }
}

/// A flat object parser keeps duplicate members visible, including escaped
/// spellings. Foundation handles JSON strings and exact decimal tokens.
private struct VVaultReader {
    private static let strings = Set(["format", "kdf", "cipher", "salt", "iv", "ciphertext"])
    let bytes: [UInt8]
    private var offset = 0

    init(bytes: [UInt8]) { self.bytes = bytes }

    private mutating func whitespace() {
        while offset < bytes.count, [9, 10, 13, 32].contains(bytes[offset]) { offset += 1 }
    }

    private mutating func consume(_ token: UInt8) -> Bool {
        whitespace()
        guard offset < bytes.count, bytes[offset] == token else { return false }
        offset += 1
        return true
    }

    private mutating func string() throws -> String {
        guard consume(34) else { throw VVaultPackage.Failure.invalid }
        let start = offset - 1
        while offset < bytes.count {
            let byte = bytes[offset]
            offset += 1
            if byte == 92 { offset += 1 }
            if byte == 34 {
                let token = Data(bytes[start..<offset])
                guard let decoded = try? JSONDecoder().decode(String.self, from: token),
                      decoded.utf8.allSatisfy({ (33...126).contains($0) }) else { throw VVaultPackage.Failure.invalid }
                return decoded
            }
        }
        throw VVaultPackage.Failure.invalid
    }

    private mutating func number(_ expected: Int) throws {
        whitespace()
        let start = offset
        while offset < bytes.count, (48...57).contains(bytes[offset]) || [43, 45, 46, 69, 101].contains(bytes[offset]) {
            offset += 1
        }
        guard (1...32).contains(offset - start),
              let value = try? JSONDecoder().decode(Decimal.self, from: Data(bytes[start..<offset])),
              value == Decimal(expected) else { throw VVaultPackage.Failure.invalid }
    }

    mutating func parse() throws -> [String: String] {
        var result = [String: String]()
        guard consume(123) else { throw VVaultPackage.Failure.invalid }
        repeat {
            let key = try string()
            guard result.count < 8, result[key] == nil, consume(58) else { throw VVaultPackage.Failure.invalid }
            if key == "version" || key == "iterations" {
                try number(key == "version" ? 1 : VVaultPackage.rounds)
                result[key] = ""
            } else {
                guard Self.strings.contains(key) else { throw VVaultPackage.Failure.invalid }
                result[key] = try string()
            }
        } while consume(44)
        guard result.count == 8, consume(125) else { throw VVaultPackage.Failure.invalid }
        whitespace()
        guard offset == bytes.count else { throw VVaultPackage.Failure.invalid }
        return result
    }
}
