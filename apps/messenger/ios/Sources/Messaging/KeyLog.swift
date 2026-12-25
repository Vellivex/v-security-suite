// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

// Pinned C2SP log. A locally observed prefix or a signed checkpoint from a
// contact can constrain later views. The log does not have an independent witness.
struct VxLog {
    enum Status { case absent, match, revoked, changed }
    enum Issue: Error { case conflict, stale }
    private static let origin = "messenger.vellivex.com/keys/v1"
    private static let pin = "Ac2JjldT3S2fs1vMyinW7fAj/XhL9MYYtclTJ81v1af+"
    private static let zero = Data(repeating:0,count:32)
    let checkpoint: String
    let count: Int
    private let leaves: Data
    private let latest: [Data:Data]
    private let key: Data
    private static func hash(_ bytes: Data) -> Data { Data(SHA256.hash(data:bytes)) }
    private static func head(_ note: String, key: Data) throws -> (Int,Data) {
        guard note.utf8.count <= 32768, note.hasSuffix("\n"), key.count == 33, key.first == 1 else { throw VxFailure.invalid }
        let rows = note.dropLast().split(separator:"\n",omittingEmptySubsequences:false).map(String.init)
        guard (5...36).contains(rows.count), rows[0] == origin, rows[3].isEmpty,
              let size = Int(rows[1]), (0...1024).contains(size), String(size) == rows[1] else { throw VxFailure.invalid }
        let digest = try vxDecode(rows[2],size:32)
        let id = hash(Data((origin+"\n").utf8)+key).prefix(4)
        let message = Data((rows.prefix(3).joined(separator:"\n")+"\n").utf8)
        let publicKey = try Curve25519.Signing.PublicKey(rawRepresentation:Data(key.dropFirst()))
        var logged = false
        for row in rows.dropFirst(4) {
            let parts = row.components(separatedBy:" ")
            guard parts.count == 3, parts[0] == "—",
                  parts[1].range(of:"^[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,199}$",options:.regularExpression) != nil
            else { throw VxFailure.invalid }
            let bytes = try vxDecode(parts[2])
            guard bytes.count > 4 else { throw VxFailure.invalid }
            if parts[1] == origin, bytes.prefix(4) == id {
                guard !logged, bytes.count == 68, publicKey.isValidSignature(bytes.suffix(64),for:message) else { throw VxFailure.invalid }
                logged = true
            }
        }
        guard logged else { throw VxFailure.invalid }
        return (size,digest)
    }
    private static func root(_ bytes: Data, _ size: Int, _ offset: Int = 0) -> Data {
        if size == 0 { return hash(Data()) }
        if size == 1 { return hash(Data([0])+bytes[(65*offset)..<(65*offset+65)]) }
        var pivot = 1
        while pivot*2 < size { pivot *= 2 }
        return hash(Data([1])+root(bytes,pivot,offset)+root(bytes,size-pivot,offset+pivot))
    }
    init(response: Data, previous: String?) throws {
        try self.init(response:response,previous:previous,signingKey:vxDecode(Self.pin,size:33))
    }
    // Tests exercise the identical proof validation with ephemeral signers.
    init(response: Data, previous: String?, signingKey: Data) throws {
        let json = try vxObject(response,limit:131072)
        guard json.count == 2, let raw = json["leaves"] as? String, let data = Data(base64Encoded:raw),
              data.base64EncodedString() == raw else { throw VxFailure.invalid }
        let note = try vxText(json,"checkpoint",limit:32768)
        let (size,digest) = try Self.head(note,key:signingKey)
        guard data.count == size*65, Self.root(data,size) == digest else { throw VxFailure.invalid }
        var map = [Data:Data](), revisions = [Data:Int]()
        for start in stride(from:0,to:data.count,by:65) {
            let op = data[start], id = Data(data[(start+1)..<(start+33)]), next = Data(data[(start+33)..<(start+65)])
            let old = map[id] ?? Self.zero, n = (revisions[id] ?? 0)+1
            guard id != Self.zero, next != old, n <= 32,
                  (op == 1 && next != Self.zero && n < 32) || (op == 2 && next == Self.zero) else { throw VxFailure.invalid }
            map[id] = next
            revisions[id] = n
        }
        guard size + map.values.filter({ $0 != Self.zero }).count <= 1024 else { throw VxFailure.invalid }
        key = signingKey
        count = size
        checkpoint = note
        leaves = data
        latest = map
        if let previous { try compare(previous) }
    }
    func compare(_ other: String) throws {
        let (size,root) = try Self.head(other,key:key)
        guard size <= count else { throw Issue.stale }
        guard Self.root(leaves,size) == root else { throw Issue.conflict }
    }
    func status(_ user: String, master: String) throws -> Status {
        guard user.range(of:"^@vx_[0-9a-f]{32}:messenger[.]vellivex[.]com$",options:.regularExpression) != nil else { throw VxFailure.invalid }
        let tag = Self.hash(Data("Vellivex/Account/v1\0".utf8)+Data(user.utf8))
        let target = try Self.hash(Data("Vellivex/Master/v1\0".utf8)+tag+VxDirectory.keyBytes(master))
        guard let stored = latest[tag] else { return .absent }
        if stored == Self.zero { return .revoked }
        return stored == target ? .match : .changed
    }
    func requireCurrent(_ user: String, master: String) throws {
        switch try status(user,master:master) {
        case .absent,.match: return
        case .revoked,.changed: throw VxFailure.changed
        }
    }
}
