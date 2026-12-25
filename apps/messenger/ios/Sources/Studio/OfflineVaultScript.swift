// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

enum OfflineVaultFailure: Error {
    case unavailable, invalid, failed, closed
}

/// Use the same signed app resources as V Cipher on the web. Only module declarations
/// change for an isolated WebKit content world. User input is never part of the script.
enum OfflineVaultScript {
    // Updating either resource also requires repeating the interoperability
    // checks. A missing, swapped or modified script must not receive vault input.
    private static func verified(_ url: URL, _ expected: String) throws -> String {
        let bytes = try Data(contentsOf: url)
        let digest = SHA256.hash(data: bytes).map { String(format: "%02x", $0) }.joined()
        guard digest == expected, let text = String(data: bytes, encoding: .utf8) else {
            throw OfflineVaultFailure.unavailable
        }
        return text
    }

    static func source(in bundle: Bundle = .main) throws -> String {
        guard let vaultURL = bundle.url(forResource: "crypto", withExtension: "js"),
              let protocolURL = bundle.url(forResource: "protocol", withExtension: "js")
        else { throw OfflineVaultFailure.unavailable }
        let cipher = try verified(protocolURL, "5ef1b7451ab9c15ebb539e4741cf4a58a1ea5777e82bda4905b4ec1f0a9bf87e")
        let vault = try verified(vaultURL, "778aab4be73e9b5ea49fb900127fe88d043e80225c1ff17177c5951d73c63e6d")
        return try assemble(vault: vault, cipher: cipher)
    }

    static func assemble(vault: String, cipher: String) throws -> String {
        let declaration = "import {encryptMessage,decryptMessage} from '../vault/crypto.js';"
        guard cipher.components(separatedBy: declaration).count == 2 else {
            throw OfflineVaultFailure.unavailable
        }
        func local(_ script: String) -> String {
            script.components(separatedBy: "\n").map { line in
                line.hasPrefix("export ") ? String(line.dropFirst(7)) : line
            }.joined(separator: "\n")
        }
        return """
        'use strict';
        if (!globalThis.crypto?.subtle) throw Error('Local crypto unavailable.');
        const {encryptMessage, decryptMessage} = (() => {
        \(local(vault))
        return {encryptMessage, decryptMessage};
        })();
        \(local(cipher.replacingOccurrences(of: declaration, with: "")))
        let mine = null;
        const seen = new Set();
        const identity = () => ({card: JSON.stringify(mine.card), fingerprint: mine.fingerprint});
        globalThis.offlineVault = Object.freeze({
            async create(password) {
                if (mine) throw Error();
                const keys = await generateIdentity();
                const backup = await exportIdentity(keys, password);
                mine = await hardenIdentity(keys);
                return {...identity(), backup};
            },
            async unlock(password, backup) {
                if (mine) throw Error();
                mine = await importIdentity(backup, password);
                return identity();
            },
            async fingerprint(card) {
                return (await importCard(card)).fingerprint;
            },
            async seal(card, text, secret) {
                return await seal(mine, card, text, secret);
            },
            async read(card, envelope, secret) {
                return await open(mine, card, envelope, secret, seen);
            }
        });
        return 'ready';
        """
    }
}
