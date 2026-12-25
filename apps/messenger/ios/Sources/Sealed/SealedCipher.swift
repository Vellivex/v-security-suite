// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import LibSignalClient

// The pinned pair identity is the certificate root for this session alone.
// These are peer certificates. No service-wide identity or phone number is used.
enum VxSealedCipher {
    private static func context(_ ratchet: VxRatchet) throws -> (InMemorySignalProtocolStore, VxOffer) {
        guard ratchet.ready, let remote = ratchet.remote else { throw VxFailure.waiting }
        let store = try ratchet.keys()
        let ctx = NullContext()
        let address = try remote.address()
        guard try store.identityKeyPair(context: ctx).publicKey.serialize() == ratchet.local.identity,
              try store.identity(for: address, context: ctx)?.serialize() == remote.identity,
              try store.loadSession(for: address, context: ctx)?.remoteRegistrationId() == remote.registration
        else { throw VxFailure.changed }
        return (store, remote)
    }

    static func seal(_ payload: Data, now: Int64, ratchet: inout VxRatchet) throws -> String {
        guard payload.count <= 49_152, now > 0, now <= Int64.max - VxSealedRoute.lifetime - VxSealedRoute.skew
        else { throw VxFailure.size }
        let (store, remote) = try context(ratchet)
        let ctx = NullContext()
        let me = try ratchet.local.address(), to = try remote.address()
        let root = try store.identityKeyPair(context: ctx)
        let leaf = PrivateKey.generate()
        let issuer = try ServerCertificate(keyId: 1, publicKey: leaf.publicKey, trustRoot: root.privateKey)
        let address = try SealedSenderAddress(e164: nil, uuidString: me.name, deviceId: me.deviceId)
        let cert = try SenderCertificate(sender: address, publicKey: root.publicKey,
            expiration: UInt64(now + VxSealedRoute.lifetime + VxSealedRoute.skew), signerCertificate: issuer, signerKey: leaf)
        var clear = ratchet.padded(payload)
        defer { clear.resetBytes(in: 0..<clear.count) }
        let encrypted = try signalEncrypt(message: clear, for: to, localAddress: me, sessionStore: store,
                                          identityStore: store, context: ctx)
        guard encrypted.messageType == .whisper else { throw VxFailure.invalid }
        let content = try UnidentifiedSenderMessageContent(encrypted, from: cert, contentHint: .default, groupId: Data())
        let data = try sealedSenderEncrypt(content, for: to, identityStore: store, context: ctx)
        guard (32...65_536).contains(data.count) else { throw VxFailure.size }
        try ratchet.commit(store)
        return data.sealedBase64URL
    }

    static func open(_ encoded: String, now: Int64, ratchet: inout VxRatchet) throws -> VXJSON {
        guard now > 0 else { throw VxFailure.invalid }
        let data = try Data(sealed: encoded, size: 32...65_536)
        let (store, remote) = try context(ratchet)
        let ctx = NullContext()
        let content = try UnidentifiedSenderMessageContent(message: data, identityStore: store, context: ctx)
        let cert = content.senderCertificate
        let address = try remote.address()
        guard cert.validate(trustRoot: try remote.key().publicKey, time: UInt64(now)),
              cert.publicKey.serialize() == remote.identity, cert.senderUuid == address.name,
              cert.deviceId == address.deviceId, cert.senderE164 == nil, content.groupId == nil,
              content.messageType == .whisper else { throw VxFailure.changed }
        var plain = try signalDecrypt(message: SignalMessage(bytes: content.contents), from: address,
                                      to: ratchet.local.address(), sessionStore: store, identityStore: store, context: ctx)
        defer { plain.resetBytes(in: 0..<plain.count) }
        let parsed = try vxObject(plain, limit: 49_152)
        try ratchet.commit(store)
        return parsed
    }
}
