// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

// Interoperate with the existing Android HistoryWriter (Tink streaming
// AES256_GCM_HKDF_1MB, zero first segment offset). CryptoKit supplies all
// primitives. Authenticate the final segment before parsing any rows.
enum HistoryArchive {
    enum Failure: Error { case invalid, limit, empty }
    static let maximumBytes = 32 * 1024 * 1024
    private static let block = 1024 * 1024
    private static let header = 40
    private static let limit = 16_000_000

    struct Row: Equatable, Identifiable, Sendable {
        let room, title, event, sender: String
        let at: Int64
        let text: String
        var attachment: String? = nil
        var id: String { room + "\0" + event }
        func check() throws {
            let plain: (String) -> Bool = { $0.rangeOfCharacter(from: .controlCharacters) == nil }
            guard room.hasPrefix("!"), (2...512).contains(room.utf16.count), plain(room),
                  event.hasPrefix("$"), (2...512).contains(event.utf16.count), plain(event),
                  title.utf16.count <= 256, at >= 0, VxMatrixRules.local(sender),
                  text.utf16.count <= 16_384,
                  !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || attachment != nil
            else { throw Failure.invalid }
        }
    }
    struct Snapshot: Equatable, Sendable {
        let rows: [Row]
        let media, unavailable: Int
    }

    static func newCode() -> String {
        SymmetricKey(size: .bits256).withUnsafeBytes { bytes in
            bytes.map { String(format:"%02x", $0) }.joined()
        }
    }

    private static func key(_ code: String, owner: String, salt: Data) throws -> SymmetricKey {
        guard code.utf8.count <= 256, VxMatrixRules.local(owner) else { throw Failure.invalid }
        let digits = code.utf8.filter { ![9,10,13,32,45].contains($0) }
        guard digits.count == 64, digits.allSatisfy({ (48...57).contains($0) ||
            (65...70).contains($0) || (97...102).contains($0) }) else { throw Failure.invalid }
        var raw = Data()
        defer { raw.resetBytes(in: raw.indices) }
        for i in stride(from:0, to:64, by:2) {
            guard let byte = UInt8(String(decoding:digits[i...i+1],as:UTF8.self),radix:16) else { throw Failure.invalid }
            raw.append(byte)
        }
        let binding = Data(("Vellivex Messenger private history v1\0" + owner).utf8)
        return HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data:raw), salt:salt,
                                      info:binding, outputByteCount:32)
    }
    private static func nonce(_ prefix: Data, _ number: UInt32, _ last: Bool) throws -> AES.GCM.Nonce {
        var bytes = prefix
        bytes.appendNumber(number)
        bytes.append(last ? 1 : 0)
        return try AES.GCM.Nonce(data:bytes)
    }
    static func export(_ snapshot: Snapshot, owner: String, code: String) throws -> Data {
        guard !snapshot.rows.isEmpty else { throw Failure.empty }
        guard snapshot.rows.count <= 50_000, snapshot.media == 0, (0...Int(Int32.max)).contains(snapshot.unavailable)
        else { throw Failure.limit }
        var plain = Data()
        defer { plain.resetBytes(in: plain.indices) }
        plain.appendNumber(UInt32(1))
        var unique = Set<String>()
        for row in snapshot.rows {
            try Task.checkCancellation()
            try row.check()
            guard row.attachment == nil, unique.insert(row.id).inserted else { throw Failure.invalid }
            plain.append(1)
            for field in [row.room,row.title,row.event,row.sender] { try plain.appendJava(field) }
            plain.appendNumber(row.at)
            try plain.appendJava(row.text)
            plain.append(0)
            guard plain.count - 4 <= limit else { throw Failure.limit }
        }
        plain.append(0)
        for count in [snapshot.rows.count, 0, snapshot.unavailable] { plain.appendNumber(UInt32(count)) }
        let salt = SymmetricKey(size:.bits256).withUnsafeBytes { Data($0) }
        let prefix = SymmetricKey(size:.bits128).withUnsafeBytes { Data($0.prefix(7)) }
        let material = try key(code, owner:owner, salt:salt)
        var out = Data([UInt8(header)]) + salt + prefix
        var index: UInt32 = 0
        var start = 0
        while start < plain.count {
            try Task.checkCancellation()
            let stop = min(plain.count,start+block-16-(index == 0 ? header : 0))
            let iv = try nonce(prefix,index,stop == plain.count)
            let sealed = try AES.GCM.seal(plain[start..<stop],using:material,nonce:iv)
            out.append(sealed.ciphertext)
            out.append(sealed.tag)
            start = stop
            index += 1
        }
        return out
    }

    static func open(_ file: Data, owner: String, code: String) throws -> Snapshot {
        guard (header+17...maximumBytes).contains(file.count), file.first == UInt8(header) else { throw Failure.invalid }
        let salt = Data(file.dropFirst().prefix(32))
        let prefix = Data(file.dropFirst(33).prefix(7))
        let material = try key(code,owner:owner,salt:salt)
        var plain = Data()
        defer { plain.resetBytes(in:plain.indices) }
        var index: UInt32 = 0
        var start = file.startIndex + header
        while start < file.endIndex {
            try Task.checkCancellation()
            let stop = min(file.endIndex,start+block-(index == 0 ? header : 0))
            guard stop-start > 16 else { throw Failure.invalid }
            let iv = try nonce(prefix,index,stop == file.endIndex)
            let sealed = try AES.GCM.SealedBox(nonce:iv,ciphertext:file[start..<(stop-16)],tag:file[(stop-16)..<stop])
            var piece = try AES.GCM.open(sealed,using:material)
            plain.append(piece)
            piece.resetBytes(in:piece.indices)
            start = stop
            index += 1
        }
        return try parse(plain)
    }

    private static func parse(_ bytes: Data) throws -> Snapshot {
        var input = HistoryReader(data:bytes)
        guard try input.uint(4) == 1 else { throw Failure.invalid }
        var rows = [Row](), seen = Set<String>()
        var media = 0, total = 0
        while true {
            try Task.checkCancellation()
            let offset = input.offset
            let tag = try input.uint(1)
            if tag == 0 { break }
            guard rows.count < 50_000, tag == 1 else { throw Failure.invalid }
            var row = try Row(room:input.java(), title:input.java(), event:input.java(),
                              sender:input.java(), at:input.uint(8), text:input.java())
            let flag = try input.uint(1)
            if flag == 1 {
                guard ["Image","Gif","Video","File","Audio","Voice"].contains(try input.java()) else { throw Failure.invalid }
                let name = try input.java(), type = try input.java()
                let size = try input.uint(4), duration = try input.uint(8)
                guard (1...256).contains(name.utf16.count), (1...128).contains(type.utf16.count),
                      (1...12*1024*1024).contains(size), duration == -1 || (1...86_400_000).contains(duration)
                else { throw Failure.invalid }
                row.attachment = name
                media += 1
                total += input.offset - offset
                // Read-only text preview. Bytes never reach a file handler or external viewer.
                _ = try input.take(Int(size))
            } else {
                guard flag == 0 else { throw Failure.invalid }
                total += input.offset - offset
            }
            try row.check()
            guard total <= limit, seen.insert(row.id).inserted else { throw Failure.invalid }
            rows.append(row)
        }
        guard !rows.isEmpty, try input.uint(4) == rows.count, try input.uint(4) == media else { throw Failure.invalid }
        let missing = try input.uint(4)
        guard missing <= Int32.max, input.offset == bytes.count else { throw Failure.invalid }
        return Snapshot(rows:rows,media:media,unavailable:Int(missing))
    }
}

private extension Data {
    mutating func appendNumber<T:FixedWidthInteger>(_ value: T) {
        Swift.withUnsafeBytes(of:value.bigEndian) { append(contentsOf:$0) }
    }
    // Android DataOutputStream.writeUTF uses modified UTF-8 over UTF-16 units.
    mutating func appendJava(_ value: String) throws {
        var buffer = Data()
        for unit in value.utf16 {
            switch unit {
            case 1...127: buffer.append(UInt8(unit))
            case 0...2047:
                buffer.append(UInt8(192 | (unit >> 6)))
                buffer.append(UInt8(128 | (unit & 63)))
            default:
                buffer.append(UInt8(224 | (unit >> 12)))
                buffer.append(UInt8(128 | ((unit >> 6) & 63)))
                buffer.append(UInt8(128 | (unit & 63)))
            }
        }
        guard let size = UInt16(exactly:buffer.count) else { throw HistoryArchive.Failure.limit }
        appendNumber(size)
        append(buffer)
    }
}

private struct HistoryReader {
    let data: Data
    var offset = 0
    mutating func take(_ length: Int) throws -> Data.SubSequence {
        guard length >= 0, length <= data.count - offset else { throw HistoryArchive.Failure.invalid }
        defer { offset += length }
        return data[offset..<(offset+length)]
    }
    mutating func uint(_ length: Int) throws -> Int64 {
        try take(length).reduce(Int64.zero) { ($0 << 8) | Int64($1) }
    }
    mutating func java() throws -> String {
        let size = Int(try uint(2))
        let part = try take(size)
        var cursor = part.startIndex
        var units = [UInt16]()
        func next() throws -> UInt16 {
            guard cursor < part.endIndex else { throw HistoryArchive.Failure.invalid }
            defer { cursor += 1 }
            return UInt16(part[cursor])
        }
        func continuation() throws -> UInt16 {
            let value = try next()
            guard value & 192 == 128 else { throw HistoryArchive.Failure.invalid }
            return value & 63
        }
        while cursor < part.endIndex {
            let first = try next()
            switch first {
            case 1...127: units.append(first)
            case 192...223:
                let unit = try (first & 31) << 6 | continuation()
                guard unit == 0 || unit >= 128 else { throw HistoryArchive.Failure.invalid }
                units.append(unit)
            case 224...239:
                let unit = try (first & 15) << 12 | continuation() << 6 | continuation()
                guard unit >= 2048 else { throw HistoryArchive.Failure.invalid }
                units.append(unit)
            default: throw HistoryArchive.Failure.invalid
            }
        }
        let value = String(decoding:units,as:UTF16.self)
        guard value.utf16.elementsEqual(units) else { throw HistoryArchive.Failure.invalid }
        return value
    }
}
