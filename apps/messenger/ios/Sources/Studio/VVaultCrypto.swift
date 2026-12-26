// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
#if canImport(CryptoKit) && canImport(CommonCrypto)
import CryptoKit
import CommonCrypto
#else
// Portable interoperation tests use Apple's Swift Crypto implementation.
import Crypto
import _CryptoExtras
#endif

/// Fixed VVAULT v1 parameters, mirroring MessengerVVault and the web app.
/// Passphrases are used verbatim, without case, whitespace or Unicode changes.
enum VVaultCrypto {
    private static func key(_ passphrase: String, salt: Data) throws -> SymmetricKey {
        guard passphrase.utf16.count <= 1_024, salt.count == 16 else { throw VVaultPackage.Failure.invalid }
        try Task.checkCancellation()
        #if canImport(CryptoKit) && canImport(CommonCrypto)
        var password = passphrase.utf8.map { CChar(bitPattern: $0) }
        password.append(0) // Non-nil pointer even for an empty legacy passphrase.
        var output = [UInt8](repeating: 0, count: 32)
        defer {
            _ = password.withUnsafeMutableBytes { $0.initializeMemory(as: UInt8.self, repeating: 0) }
            _ = output.withUnsafeMutableBytes { $0.initializeMemory(as: UInt8.self, repeating: 0) }
        }
        let status = password.withUnsafeBufferPointer { secret in
            salt.withUnsafeBytes { (bytes: UnsafeRawBufferPointer) in
                output.withUnsafeMutableBufferPointer { result in
                    CCKeyDerivationPBKDF(CCPBKDFAlgorithm(kCCPBKDF2), secret.baseAddress!, secret.count - 1,
                        bytes.bindMemory(to: UInt8.self).baseAddress!, bytes.count,
                        CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256), UInt32(VVaultPackage.rounds),
                        result.baseAddress!, result.count)
                }
            }
        }
        guard status == kCCSuccess else { throw VVaultPackage.Failure.unavailable }
        return SymmetricKey(data: output)
        #else
        var password = Data(passphrase.utf8)
        defer { password.resetBytes(in: password.indices) }
        return try KDF.Insecure.PBKDF2.deriveKey(from: password, salt: salt, using: .sha256,
                                                outputByteCount: 32, rounds: VVaultPackage.rounds)
        #endif
    }

    static func encrypt(_ message: String, passphrase: String) throws -> VVaultPackage {
        guard (1...VVaultPackage.plaintextLimit).contains(message.utf8.count),
              (14...1_024).contains(passphrase.utf16.count) else { throw VVaultPackage.Failure.invalid }
        let salt = SymmetricKey(size: .bits128).withUnsafeBytes { Data($0) }
        let secret = try key(passphrase, salt: salt)
        try Task.checkCancellation()
        var plaintext = Data(message.utf8)
        defer { plaintext.resetBytes(in: plaintext.indices) }
        let sealed = try AES.GCM.seal(plaintext, using: secret, authenticating: VVaultPackage.aad)
        return try VVaultPackage(salt: salt, iv: sealed.nonce.withUnsafeBytes { Data($0) },
                                 ciphertext: sealed.ciphertext + sealed.tag)
    }

    static func decrypt(_ package: VVaultPackage, passphrase: String) throws -> String {
        let secret = try key(passphrase, salt: package.salt)
        try Task.checkCancellation()
        let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: package.iv),
            ciphertext: package.ciphertext.dropLast(16), tag: package.ciphertext.suffix(16))
        var plaintext = try AES.GCM.open(box, using: secret, authenticating: VVaultPackage.aad)
        defer { plaintext.resetBytes(in: plaintext.indices) }
        try Task.checkCancellation()
        // Foundation's encoding initializer can consume a leading BOM. It is
        // part of the message here. Reject any replacement of invalid UTF-8.
        let value = String(decoding: plaintext, as: UTF8.self)
        guard plaintext.count <= VVaultPackage.plaintextLimit,
              value.utf8.elementsEqual(plaintext) else { throw VVaultPackage.Failure.invalid }
        return value
    }
}
