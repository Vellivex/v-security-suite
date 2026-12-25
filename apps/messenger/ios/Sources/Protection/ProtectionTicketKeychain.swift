// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import Security

struct ProtectionTicketKeychain: ProtectionTicketStoring {
    private var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: "com.vellivex.messenger.removal-v1",
         kSecAttrAccount as String: "receipt",
         kSecAttrSynchronizable as String: false]
    }

    func readTicket() throws -> ProtectionTicket? {
        var options = query
        options[kSecReturnData as String] = true
        options[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(options as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = result as? Data else { throw ProtectionFailure.storage }
        return try JSONDecoder().decode(ProtectionTicket.self, from: data)
    }

    func writeTicket(_ ticket: ProtectionTicket?) throws {
        guard let ticket else {
            let status = SecItemDelete(query as CFDictionary)
            guard status == errSecSuccess || status == errSecItemNotFound else { throw ProtectionFailure.storage }
            return
        }
        let fields: [String: Any] = [kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
                                       kSecValueData as String: try JSONEncoder().encode(ticket)]
        var status = SecItemUpdate(query as CFDictionary, fields as CFDictionary)
        if status == errSecItemNotFound {
            status = SecItemAdd(query.merging(fields) { _, new in new } as CFDictionary, nil)
        }
        guard status == errSecSuccess else { throw ProtectionFailure.storage }
    }
}
