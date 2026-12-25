// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

enum OfflineVaultFailure: Error {
    case unavailable, invalid, failed, closed
}

/// Use the same signed app resources as V Cipher on the web. Only module declarations
/// change for an isolated WebKit content world. User input is never part of the script.
enum OfflineVaultScript {
    static func source(in bundle: Bundle = .main) throws -> String {
        guard let vaultURL = bundle.url(forResource: "crypto", withExtension: "js"),
              let protocolURL = bundle.url(forResource: "protocol", withExtension: "js")
        else { throw OfflineVaultFailure.unavailable }
        let cipher = try String(contentsOf: protocolURL, encoding: .utf8)
        let vault = try String(contentsOf: vaultURL, encoding: .utf8)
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
