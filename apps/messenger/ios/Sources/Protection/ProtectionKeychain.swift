// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import Security
import CommonCrypto

protocol ProtectionStoring {
    func read() throws -> ProtectionRecord?
    func save(_ record: ProtectionRecord) throws
    func remove() throws
}

/// One install-local, non-synchronizing item. Missing and inaccessible are
/// deliberately different. A locked Keychain must never look like a new install.
struct ProtectionKeychain: ProtectionStoring {
    private let service: String

    init(service: String = "com.vellivex.messenger.device-protection.v1") { self.service = service }

    private var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: service,
         kSecAttrAccount as String: "device",
         kSecAttrSynchronizable as String: false]
    }

    func read() throws -> ProtectionRecord? {
        var attributes = query
        attributes[kSecReturnData as String] = true
        attributes[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(attributes as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let bytes = result as? Data,
              let state = try? JSONDecoder().decode(ProtectionRecord.self, from: bytes) else {
            throw ProtectionFailure.storage
        }
        return try state.checked()
    }

    func save(_ record: ProtectionRecord) throws {
        let fields: [String: Any] = [
            kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
            kSecValueData as String: try JSONEncoder().encode(record.checked())
        ]
        var status = SecItemUpdate(query as CFDictionary, fields as CFDictionary)
        if status == errSecItemNotFound {
            let attributes = query.merging(fields) { _, replacement in replacement }
            status = SecItemAdd(attributes as CFDictionary, nil)
        }
        guard status == errSecSuccess else { throw ProtectionFailure.storage }
    }

    func remove() throws {
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw ProtectionFailure.storage }
    }
}

enum ProtectionDerivation {
    static func salt() throws -> Data {
        var bytes = [UInt8](repeating: 0, count: 32)
        let status = bytes.withUnsafeMutableBytes { buffer in
            SecRandomCopyBytes(kSecRandomDefault, buffer.count, buffer.baseAddress!)
        }
        guard status == errSecSuccess else { throw ProtectionFailure.storage }
        return Data(bytes)
    }

    static func token(_ pin: String, salt: Data) throws -> Data {
        guard ProtectionRecord.valid(pin), salt.count == 32 else { throw ProtectionFailure.invalidPIN }
        var input = pin.utf8.map { CChar(bitPattern: $0) }
        var output = [UInt8](repeating: 0, count: 32)
        defer {
            _ = input.withUnsafeMutableBytes { $0.initializeMemory(as: UInt8.self, repeating: 0) }
            _ = output.withUnsafeMutableBytes { $0.initializeMemory(as: UInt8.self, repeating: 0) }
        }
        let status = input.withUnsafeBufferPointer { password in
            salt.withUnsafeBytes { (bytes: UnsafeRawBufferPointer) in
                output.withUnsafeMutableBufferPointer { result in
                    CCKeyDerivationPBKDF(CCPBKDFAlgorithm(kCCPBKDF2), password.baseAddress!, password.count,
                        bytes.bindMemory(to: UInt8.self).baseAddress!, bytes.count,
                        CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256), 600_000, result.baseAddress!, result.count)
                }
            }
        }
        guard status == kCCSuccess else { throw ProtectionFailure.storage }
        return Data(output)
    }
}
