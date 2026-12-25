// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

// A successful callback alone cannot open Messenger. Read an installation-
// specific Keychain item protected by the current biometric enrolment.
protocol ProtectionBiometricStoring: AnyObject {
    var available: Bool { get }
    func enrol(_ tag: UUID) throws
    @MainActor func read(_ tag: UUID) async -> Bool
    func remove(_ tag: UUID)
    @MainActor func cancel()
}

import LocalAuthentication
import Security

final class ProtectionBiometricKeychain: ProtectionBiometricStoring {
    @MainActor private var current: LAContext?
    var available: Bool {
        LAContext().canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics,error:nil)
    }

    private static func request(_ tag: UUID) -> [String:Any] {
        [kSecClass as String:kSecClassGenericPassword,
         kSecAttrService as String:"com.vellivex.messenger.biometry.v1",
         kSecAttrAccount as String:tag.uuidString,
         kSecAttrSynchronizable as String:false]
    }

    func enrol(_ tag: UUID) throws {
        guard available,
              let access = SecAccessControlCreateWithFlags(nil,kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly,
                                                          .biometryCurrentSet,nil)
        else { throw ProtectionFailure.biometry }
        var query = Self.request(tag)
        let context = LAContext()
        context.interactionNotAllowed = true
        defer { context.invalidate() }
        query[kSecUseAuthenticationContext as String] = context
        query[kSecAttrAccessControl as String] = access
        query[kSecValueData as String] = Self.marker(tag)
        guard SecItemAdd(query as CFDictionary,nil) == errSecSuccess else { throw ProtectionFailure.biometry }
    }

    // This marker identifies this specific grant. No PIN or message key
    // is given to Local Authentication or copied into the convenience item.
    private static func marker(_ tag: UUID) -> Data {
        Data(("Vellivex Messenger local unlock " + tag.uuidString).utf8)
    }

    @MainActor func read(_ tag: UUID) async -> Bool {
        guard current == nil, available else { return false }
        let context = LAContext()
        context.localizedReason = "Unlock Vellivex Messenger"
        context.localizedFallbackTitle = ""
        context.touchIDAuthenticationAllowableReuseDuration = 0
        current = context
        defer {
            context.invalidate()
            if current === context { current = nil }
        }
        // The system prompt blocks SecItemCopyMatching. Keep the shield,
        // app lifecycle notifications and the cancel button responsive.
        let valid = await Task.detached(priority:.userInitiated) {
            var query = Self.request(tag)
            query[kSecUseAuthenticationContext as String] = context
            query[kSecMatchLimit as String] = kSecMatchLimitOne
            query[kSecReturnData as String] = true
            var value: CFTypeRef?
            let result = SecItemCopyMatching(query as CFDictionary,&value)
            return result == errSecSuccess && value as? Data == Self.marker(tag)
        }.value
        return current === context && valid && !Task.isCancelled
    }

    @MainActor func cancel() {
        current?.invalidate()
        current = nil
    }

    func remove(_ tag: UUID) {
        let context = LAContext()
        context.interactionNotAllowed = true
        defer { context.invalidate() }
        var query = Self.request(tag)
        query[kSecUseAuthenticationContext as String] = context
        _ = SecItemDelete(query as CFDictionary)
    }
}
