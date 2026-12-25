// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CoreFoundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

enum VxFailure: Error, LocalizedError {
    case invalid, changed, offline, access, waiting, expired, busy, unsupported, receipt, size, storage
    var errorDescription: String? {
        switch self {
        case .invalid: return "The security check failed. Nothing was sent."
        case .changed: return "Contact or device keys have changed. Check both phones before continuing."
        case .offline: return "Couldn’t reach Messenger. Check your connection and try again."
        case .access: return "Check your sign-in and device recovery."
        case .waiting: return "Open this conversation on both phones to finish the secure connection."
        case .expired: return "This request has expired."
        case .busy: return "A previous operation needs to finish first."
        case .unsupported: return "This feature isn’t available in the iPhone test build."
        case .receipt: return "A current Hardened pass is required."
        case .size: return "This is too large to send."
        case .storage: return "Secure storage is unavailable. Unlock the phone and retry."
        }
    }
}

typealias VXJSON = [String: Any]
func vxObject(_ data: Data, limit: Int = 256 * 1024) throws -> VXJSON {
    guard (2...limit).contains(data.count), let value = try JSONSerialization.jsonObject(with: data) as? VXJSON
    else { throw VxFailure.invalid }
    return value
}
func vxData(_ value: Any) throws -> Data {
    guard JSONSerialization.isValidJSONObject(value) else { throw VxFailure.invalid }
    return try JSONSerialization.data(withJSONObject: value, options: [.withoutEscapingSlashes])
}
func vxText(_ object: VXJSON, _ key: String, limit: Int = 42_000) throws -> String {
    guard let text = object[key] as? String, (1...limit).contains(text.utf8.count) else { throw VxFailure.invalid }
    return text
}
func vxInt(_ value: Any?) throws -> Int64 {
    guard let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID(),
          !["d","f"].contains(String(cString: number.objCType)),
          let exact = Int64(number.stringValue) else { throw VxFailure.invalid }
    return exact
}
func vxNow() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
func vxDigest(_ value: String) -> String { Data(SHA256.hash(data: Data(value.utf8))).base64EncodedString() }
func vxDecode(_ s: String, size: Int? = nil) throws -> Data {
    guard !s.isEmpty, s.utf8.count <= 100_000, let bytes = Data(base64Encoded: s), bytes.base64EncodedString() == s,
          size == nil || bytes.count == size else { throw VxFailure.invalid }
    return bytes
}
// org.json on the Android device escapes every slash, including slashes in base64.
func vxArray(_ fields: [String]) throws -> String {
    String(decoding: try JSONSerialization.data(withJSONObject: fields), as: UTF8.self)
}

struct VxPair: Equatable, Codable {
    let owner, peer, room, mine, other, tag, continuity: String
    var initiator: Bool { owner.utf8.lexicographicallyPrecedes(peer.utf8) }
    func boundTag() throws -> String { try vxDigest(vxArray(["Vellivex automatic 1",room,tag])) }
}

enum VxDirectory {
    static func keyBytes(_ raw: String, length: Int = 32) throws -> Data {
        let padded = raw + String(repeating: "=", count: (4 - raw.utf8.count % 4) % 4)
        let data = try vxDecode(padded, size: length)
        guard data.contains(where: { $0 != 0 }), raw == data.base64EncodedString().replacingOccurrences(of: "=", with: "") || raw == padded else { throw VxFailure.invalid }
        return data
    }
    static func digits(_ owner: String, _ ownKey: String, _ peer: String, _ peerKey: String) throws -> String {
        let a = try keyBytes(ownKey), b = try keyBytes(peerKey)
        guard owner != peer, a != b else { throw VxFailure.invalid }
        var input = Data("VELLIVEX:CONTACT:1/".utf8)
        for (id,key) in [(owner,a),(peer,b)].sorted(by: { $0.0.utf8.lexicographicallyPrecedes($1.0.utf8) }) {
            guard (1...255).contains(id.utf8.count), id.hasPrefix("@"), id.contains(":") else { throw VxFailure.invalid }
            input.append(contentsOf: [0,0,0,UInt8(id.utf8.count)])
            input.append(contentsOf: id.utf8)
            input.append(key)
        }
        return SHA256.hash(data: input).map { String(format:"%02X",$0) }.joined()
    }

    // Matrix canonical signed JSON uses Unicode code point ordering, with neither
    // locale-aware sorting nor slash escaping. Strip only top-level unsigned keys.
    static func signedBytes(_ object: VXJSON) throws -> Data {
        func canonical(_ value: Any, depth: Int) throws -> String {
            guard depth <= 16 else { throw VxFailure.invalid }
            if let item = value as? VXJSON {
                let fields = try item.keys.sorted { $0.utf8.lexicographicallyPrecedes($1.utf8) }.map {
                    try canonical($0,depth: depth+1) + ":" + canonical(item[$0] as Any, depth: depth+1)
                }
                return "{" + fields.joined(separator:",") + "}"
            }
            if let items = value as? [Any] {
                return try "[" + items.map { try canonical($0,depth: depth+1) }.joined(separator:",") + "]"
            }
            if let s = value as? String {
                return String(decoding: try vxData([s]).dropFirst().dropLast(), as: UTF8.self)
            }
            if value is NSNull { return "null" }
            if let number = value as? NSNumber, CFGetTypeID(number) == CFBooleanGetTypeID() { return number.boolValue ? "true" : "false" }
            let n = try vxInt(value)
            guard (-9_007_199_254_740_991...9_007_199_254_740_991).contains(n) else { throw VxFailure.invalid }
            return String(n)
        }
        let bytes = try Data(canonical(object.filter { !["unsigned","signatures"].contains($0.key) },depth:0).utf8)
        guard bytes.count <= 65536 else { throw VxFailure.size }
        return bytes
    }

    static func bind(owner: String, device: String, ownerKey: String, peer: String, peerKey: String, room: String, reply: Data,
                     conference: Bool = false) throws -> VxPair {
        let root = try vxObject(reply), users = Set([owner,peer])
        guard root["failures"] == nil || (root["failures"] as? VXJSON)?.isEmpty == true,
              conference ? (try? vxDecode(room,size:32)) != nil : room.hasPrefix("!"), users.count == 2 else { throw VxFailure.invalid }
        func record(_ name: String, _ user: String) throws -> VXJSON {
            guard let values = root[name] as? VXJSON, Set(values.keys) == users,
                  let value = values[user] as? VXJSON else { throw VxFailure.invalid }
            return value
        }
        func signingKey(_ item: VXJSON, _ user: String, _ usage: String) throws -> String {
            guard item["user_id"] as? String == user, item["usage"] as? [String] == [usage],
                  let keys = item["keys"] as? [String:String], keys.count == 1,
                  let (name,key) = keys.first, name == "ed25519:" + key.replacingOccurrences(of:"=",with:"") else { throw VxFailure.invalid }
            _ = try keyBytes(key)
            return key
        }
        func verify(_ item: VXJSON, _ user: String, _ key: String, _ id: String? = nil) throws {
            let name = id ?? key.replacingOccurrences(of:"=",with:"")
            guard let sig = ((item["signatures"] as? VXJSON)?[user] as? VXJSON)?["ed25519:"+name] as? String,
                  try Curve25519.Signing.PublicKey(rawRepresentation: keyBytes(key))
                    .isValidSignature(keyBytes(sig,length:64),for:signedBytes(item)) else { throw VxFailure.invalid }
        }
        func side(_ user: String, _ pinned: String) throws -> (String,String) {
            let master = try signingKey(record("master_keys",user),user,"master")
            let signer = try record("self_signing_keys",user)
            let selfKey = try signingKey(signer,user,"self_signing")
            guard try keyBytes(master) == keyBytes(pinned), try keyBytes(master) != keyBytes(selfKey) else { throw VxFailure.changed }
            try verify(signer,user,master)
            let list = try record("device_keys",user)
            guard list.count == 1, let (id,value) = list.first, let item = value as? VXJSON,
                  (1...256).contains(id.utf8.count), id.utf8.allSatisfy({ (33...126).contains($0) }),
                  id != selfKey.replacingOccurrences(of:"=",with:""), item["user_id"] as? String == user,
                  item["device_id"] as? String == id, item["dehydrated"] == nil || item["dehydrated"] as? Bool == false,
                  let algorithms = item["algorithms"] as? [String], algorithms.contains("m.olm.v1.curve25519-aes-sha2"),
                  algorithms.contains("m.megolm.v1.aes-sha2"), let keys = item["keys"] as? [String:String],
                  let ed = keys["ed25519:"+id], let curve = keys["curve25519:"+id],
                  try keyBytes(ed) != keyBytes(selfKey), try keyBytes(ed) != keyBytes(master) else { throw VxFailure.changed }
            try verify(item,user,selfKey)
            try verify(item,user,ed,id)
            return try (id, vxArray([user,id,keyBytes(ed).base64EncodedString(),keyBytes(curve).base64EncodedString()]))
        }
        let a = try side(owner,ownerKey), b = try side(peer,peerKey)
        guard a.0 == device else { throw VxFailure.changed }
        let code = try digits(owner,ownerKey,peer,peerKey)
        let sides = [a.1,b.1].sorted()
        return try VxPair(owner:owner,peer:peer,room:room,mine:a.0,other:b.0,
                          tag:vxDigest(vxArray(["Vellivex paired text 1",room,code] + sides)),
                          continuity:vxDigest(vxArray(["Vellivex automatic trust 1",code] + sides)))
    }
}
