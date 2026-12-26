// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import Security
import CryptoKit

struct VxSession: Codable {
    let id: UUID
    let userID, deviceID, token: String
    let matrixKey, storageKey: Data
    let start: Int64
    var recoveryConfirmed = false
    // Kept with this account until sign-out or local erasure.
    var voicePreferences: Data?
    var receipt: String?
    var lastCheck: Int64?
    var logCheckpoint: String?
    var conflict = false
    // Only a preference to hold operations. Never grants access.
    var maximumProtection: Bool?
    // Per-account restrictions for the embedded online tools only.
    var vguardToolRules: Data?
    init(_ response: Data) throws {
        let body = try vxObject(response,limit:16_384)
        userID = try vxText(body,"user_id",limit:255)
        deviceID = try vxText(body,"device_id",limit:256)
        token = try vxText(body,"access_token",limit:4096)
        guard VxMatrixRules.local(userID), VxMatrixRules.device(deviceID),
              token.utf8.allSatisfy({ (33...126).contains($0) }) else { throw VxFailure.invalid }
        id = UUID()
        matrixKey = SymmetricKey(size:.bits256).withUnsafeBytes { Data($0) }
        storageKey = SymmetricKey(size:.bits256).withUnsafeBytes { Data($0) }
        start = vxNow()
    }
    func expiry(now: Int64 = vxNow()/1000) -> Int64? {
        guard let receipt, let lastCheck, lastCheck <= now, let key = VxPass.issuer else { return nil }
        return try? VxPass.expiry(receipt,user:userID,issuer:key,now:now)
    }
}

enum VxPass {
    static let issuer: Data? = {
        guard let url = Bundle.main.url(forResource:"messenger-hardened-issuer.spki",withExtension:"b64"),
              let value = try? String(contentsOf:url,encoding:.ascii) else { return nil }
        return Data(base64Encoded:value.trimmingCharacters(in:.whitespacesAndNewlines))
    }()
    static func expiry(_ receipt: String, user: String, issuer: Data, now: Int64) throws -> Int64 {
        func decode(_ raw: String) throws -> Data {
            let s = raw.replacingOccurrences(of:"-",with:"+").replacingOccurrences(of:"_",with:"/")
            guard !raw.isEmpty, !raw.contains("="), !raw.contains("+"), !raw.contains("/") else { throw VxFailure.receipt }
            return try vxDecode(s+String(repeating:"=",count:(4-s.count%4)%4))
        }
        let parts = receipt.components(separatedBy:".")
        guard receipt.utf8.count <= 2048, parts.count == 3, parts[0] == "VXH1", now > 0 else { throw VxFailure.receipt }
        let signature = try P256.Signing.ECDSASignature(derRepresentation:decode(parts[2]))
        let issuerKey = try P256.Signing.PublicKey(derRepresentation:issuer)
        guard issuerKey.isValidSignature(signature,for:Data(("VXH1."+parts[1]).utf8)),
              let claims = String(data:try decode(parts[1]),encoding:.utf8)?.components(separatedBy:"\n"),
              claims.count == 4, claims[0] == "vellivex-messenger-hardened", claims[1] == user,
              let start = Int64(claims[2]), let end = Int64(claims[3]), String(start) == claims[2],
              String(end) == claims[3], start > 0, end > start, end-start <= 32*86_400, start <= now, now < end
        else { throw VxFailure.receipt }
        return end
    }
}

struct VxStore {
    private let service: String
    init(service: String = "com.vellivex.messenger.iphone.account.v1") { self.service = service }
    private var query: [String:Any] {
        [kSecClass as String:kSecClassGenericPassword,kSecAttrService as String:service,
         kSecAttrAccount as String:"session",kSecAttrSynchronizable as String:false]
    }
    func read() throws -> VxSession? {
        var q = query
        q[kSecReturnData as String] = true
        q[kSecReturnAttributes as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var item: CFTypeRef?
        let status = SecItemCopyMatching(q as CFDictionary,&item)
        if status == errSecItemNotFound { return nil }
        // Read the protection attributes with the session. An unexpected
        // accessibility class is a storage failure, never a new login.
        guard status == errSecSuccess, let fields = item as? [String:Any],
              let accessibility = fields[kSecAttrAccessible as String] as? String,
              accessibility == (kSecAttrAccessibleWhenUnlockedThisDeviceOnly as String),
              (fields[kSecAttrSynchronizable as String] as? Bool) != true,
              let data = fields[kSecValueData as String] as? Data else { throw VxFailure.storage }
        let session = try JSONDecoder().decode(VxSession.self,from:data)
        guard session.matrixKey.count == 32, session.storageKey.count == 32 else { throw VxFailure.storage }
        return session
    }
    func save(_ session: VxSession, fresh: Bool = false) throws {
        let properties: [String:Any] = [
            kSecAttrAccessible as String:kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
            kSecValueData as String:try JSONEncoder().encode(session)]
        if fresh {
            guard SecItemAdd(query.merging(properties) { _,new in new } as CFDictionary,nil) == errSecSuccess
            else { throw VxFailure.storage }
        } else {
            guard try read()?.id == session.id,
                  SecItemUpdate(query as CFDictionary,properties as CFDictionary) == errSecSuccess else { throw VxFailure.storage }
        }
    }
    func directory(_ session: VxSession) throws -> URL {
        var directory = try FileManager.default.url(for:.applicationSupportDirectory,in:.userDomainMask,appropriateFor:nil,create:true)
            .appendingPathComponent("Vellivex-"+session.id.uuidString,isDirectory:true)
        try FileManager.default.createDirectory(at:directory,withIntermediateDirectories:true,
                                                attributes:[.protectionKey:FileProtectionType.complete])
        var options = URLResourceValues()
        options.isExcludedFromBackup = true
        try directory.setResourceValues(options)
        return directory
    }
    private func file(_ key: String, _ session: VxSession) throws -> URL {
        let name = SHA256.hash(data:Data(key.utf8)).map { String(format:"%02x",$0) }.joined()
        return try directory(session).appendingPathComponent(name+".vx")
    }
    func load<T: Decodable>(_ type: T.Type, key: String, session: VxSession) throws -> T? {
        // A retained in-memory snapshot cannot outlive an account removal
        // or replace the current device's Keychain access check.
        guard try read()?.id == session.id else { throw VxFailure.access }
        let url = try file(key,session)
        guard FileManager.default.fileExists(atPath:url.path) else { return nil }
        let sealed = try AES.GCM.SealedBox(combined:Data(contentsOf:url))
        let bytes = try AES.GCM.open(sealed,using:SymmetricKey(data:session.storageKey),authenticating:Data((session.id.uuidString+key).utf8))
        return try JSONDecoder().decode(type,from:bytes)
    }
    func write<T: Encodable>(_ value: T, key: String, session: VxSession) throws {
        guard try read()?.id == session.id else { throw VxFailure.access }
        let bytes = try JSONEncoder().encode(value)
        guard bytes.count <= 16*1024*1024, let box = try AES.GCM.seal(bytes,using:SymmetricKey(data:session.storageKey),
            authenticating:Data((session.id.uuidString+key).utf8)).combined else { throw VxFailure.storage }
        try box.write(to:file(key,session),options:[.atomic,.completeFileProtection])
    }
    // A UUID is sufficient to resume removal after a power loss. Never persist
    // the keychain token, decryption keys or the account name in this marker.
    private func removalMarker() throws -> URL {
        let name = SHA256.hash(data:Data(service.utf8)).prefix(12).map { String(format:"%02x",$0) }.joined()
        return try FileManager.default.url(for:.applicationSupportDirectory,in:.userDomainMask,appropriateFor:nil,create:true)
            .appendingPathComponent(".vx-retire-"+name)
    }
    func finishRemoval() throws {
        let marker = try removalMarker()
        guard FileManager.default.fileExists(atPath:marker.path) else { return }
        guard let uuid = UUID(uuidString:try String(contentsOf:marker,encoding:.ascii)) else { throw VxFailure.storage }
        if let account = try read() {
            guard account.id == uuid else { throw VxFailure.changed }
            let status = SecItemDelete(query as CFDictionary)
            guard status == errSecSuccess || status == errSecItemNotFound else { throw VxFailure.storage }
        }
        let root = marker.deletingLastPathComponent().appendingPathComponent("Vellivex-"+uuid.uuidString,isDirectory:true)
        if FileManager.default.fileExists(atPath:root.path) { try FileManager.default.removeItem(at:root) }
        try FileManager.default.removeItem(at:marker)
    }
    func erase(_ session: VxSession) throws {
        try finishRemoval()
        if let actual = try read(), actual.id != session.id { throw VxFailure.changed }
        var marker = try removalMarker()
        try Data(session.id.uuidString.utf8).write(to:marker,options:[.atomic,.completeFileProtection])
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try marker.setResourceValues(values)
        try finishRemoval()
    }
}
