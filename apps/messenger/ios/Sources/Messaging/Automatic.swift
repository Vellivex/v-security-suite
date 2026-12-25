// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CoreFoundation
import LibSignalClient

struct VxOffer: Codable {
    let addressID: String
    let sender, device, tag: String
    let registration: UInt32
    let identity, once, signed, signature, kyber, kemSignature: Data
    enum CodingKeys: String, CodingKey {
        case addressID = "address", sender, device, tag, registration, identity, once, signed, signature, kyber, kemSignature
    }
    func address() throws -> ProtocolAddress {
        guard let uuid = UUID(uuidString:addressID), uuid.uuidString.lowercased() == addressID else { throw VxFailure.invalid }
        return try ProtocolAddress(name:addressID,deviceId:1)
    }
    func key() throws -> IdentityKey { try IdentityKey(bytes:identity) }
    func bundle() throws -> PreKeyBundle {
        let id = try key()
        guard (1...16380).contains(registration), try id.publicKey.verifySignature(message:signed,signature:signature),
              try id.publicKey.verifySignature(message:kyber,signature:kemSignature) else { throw VxFailure.invalid }
        return try PreKeyBundle(registrationId:registration,deviceId:1,prekeyId:1,prekey:PublicKey(once),
            signedPrekeyId:2,signedPrekey:PublicKey(signed),signedPrekeySignature:signature,identity:id,
            kyberPrekeyId:3,kyberPrekey:KEMPublicKey(kyber),kyberPrekeySignature:kemSignature)
    }
}

struct VxPacket: Codable, Equatable {
    static let field = "com.vellivex.automatic.v1"
    static let notice = "Encrypted message · open in the latest Vellivex Messenger"
    let kind, sender, recipient, tag, data: String
    func wire() throws -> String {
        let bytes = try vxData(["msgtype":"m.text","body":Self.notice,Self.field:[
            "kind":kind,"sender":sender,"recipient":recipient,"tag":tag,"data":data
        ]] as VXJSON)
        guard bytes.count < 45_000 else { throw VxFailure.size }
        return String(decoding:bytes,as:UTF8.self)
    }
    static func parse(_ wire: String) throws -> VxPacket {
        let body = try vxObject(Data(wire.utf8),limit:45_000)
        guard body.count == 3, body["msgtype"] as? String == "m.text", body["body"] as? String == notice,
              let fields = body[field] as? VXJSON, fields.count == 5 else { throw VxFailure.invalid }
        let packet = try JSONDecoder().decode(Self.self,from:vxData(fields))
        guard ["offer","start","ack","data","mailbox"].contains(packet.kind),
              packet.data.utf8.count <= (packet.kind == "offer" ? 8192 : 42000) else { throw VxFailure.invalid }
        _ = try vxDecode(packet.data)
        return packet
    }
}

// Operate on a value copy. The account store writes the new session and its
// exact outbox bytes together before transport, and before displaying a receipt.
struct VxRatchet: Codable {
    private static let mode = "Vellivex automatic 1"
    let pair: VxPair
    let local: VxOffer
    let localWire: String
    private let secret: Data
    private var oneTime: Data?
    private var signedKey: Data?
    private var kemKey: Data?
    private var session: Data?
    private(set) var remote: VxOffer?
    private(set) var remoteWire: String?
    private(set) var ready = false
    private(set) var pending: VxPacket?
    private var lastSetup: Int64 = 0
    private var offered = false
    private var start: VxPacket?
    private var ack: VxPacket?
    private var repeatAck = false
    init(pair: VxPair, conference: Bool = false) throws {
        guard pair.owner != pair.peer, conference ? (try? vxDecode(pair.room,size:32)) != nil : pair.room.hasPrefix("!")
        else { throw VxFailure.invalid }
        self.pair = pair
        let id = IdentityKeyPair.generate(), once = PrivateKey.generate(), signed = PrivateKey.generate()
        let kem = KEMKeyPair.generate(), stamp = UInt64(vxNow())
        let sig = id.privateKey.generateSignature(message:signed.publicKey.serialize())
        let kemSig = id.privateKey.generateSignature(message:kem.publicKey.serialize())
        secret = id.serialize()
        oneTime = try PreKeyRecord(id:1,privateKey:once).serialize()
        signedKey = try SignedPreKeyRecord(id:2,timestamp:stamp,privateKey:signed,signature:sig).serialize()
        kemKey = try KyberPreKeyRecord(id:3,timestamp:stamp,keyPair:kem,signature:kemSig).serialize()
        local = try VxOffer(addressID:UUID().uuidString.lowercased(),sender:pair.owner,device:pair.mine,
                            tag:pair.boundTag(),registration:UInt32.random(in:1...16380),identity:id.publicKey.serialize(),
                            once:once.publicKey.serialize(),signed:signed.publicKey.serialize(),signature:sig,
                            kyber:kem.publicKey.serialize(),kemSignature:kemSig)
        localWire = try JSONEncoder().encode(local).base64EncodedString()
    }

    private mutating func accept(_ raw: String) throws {
        if let remoteWire {
            guard raw == remoteWire else { throw VxFailure.changed }
            return
        }
        guard raw.utf8.count <= 8192 else { throw VxFailure.size }
        let data = try vxDecode(raw), offer = try JSONDecoder().decode(VxOffer.self,from:data)
        guard try vxObject(data).count == 11, offer.sender == pair.peer, offer.device == pair.other,
              offer.tag == local.tag, offer.identity != local.identity, offer.addressID != local.addressID else { throw VxFailure.changed }
        _ = try offer.address()
        _ = try offer.bundle()
        remote = offer
        remoteWire = raw
    }

    func keys() throws -> InMemorySignalProtocolStore {
        guard let remote else { throw VxFailure.waiting }
        let id = try IdentityKeyPair(bytes:secret), ctx = NullContext()
        guard id.publicKey.serialize() == local.identity, local.identity != remote.identity else { throw VxFailure.changed }
        let store = InMemorySignalProtocolStore(identity:id,registrationId:local.registration)
        _ = try store.saveIdentity(remote.key(),for:remote.address(),context:ctx)
        if let session {
            try store.storeSession(SessionRecord(bytes:session),for:remote.address(),context:ctx)
        } else {
            guard let oneTime, let signedKey, let kemKey else { throw VxFailure.storage }
            try store.storePreKey(PreKeyRecord(bytes:oneTime),id:1,context:ctx)
            try store.storeSignedPreKey(SignedPreKeyRecord(bytes:signedKey),id:2,context:ctx)
            try store.storeKyberPreKey(KyberPreKeyRecord(bytes:kemKey),id:3,context:ctx)
        }
        return store
    }
    mutating func commit(_ store: InMemorySignalProtocolStore) throws {
        guard let remote, try store.identity(for:remote.address(),context:NullContext())?.serialize() == remote.identity,
              let next = try store.loadSession(for:remote.address(),context:NullContext())?.serialize(), next.count <= 240_000
        else { throw VxFailure.changed }
        session = next
        oneTime = nil
        signedKey = nil
        kemKey = nil
    }
    func padded(_ data: Data) -> Data {
        if data.count >= 25_600 { return data }
        let step = data.count > 1024 && data.count <= 4096 ? 512 : 1024
        return data + Data(repeating:0x20,count:(step-data.count%step)%step)
    }
    private func packet(_ kind: String, _ data: String) -> VxPacket {
        VxPacket(kind:kind,sender:pair.owner,recipient:pair.peer,tag:pair.tag,data:data)
    }

    private mutating func encrypted(_ kind: String, _ data: Data? = nil, expires: Int64 = .max) throws -> VxPacket {
        guard pending == nil, let remote, let remoteWire else { throw VxFailure.busy }
        let store = try keys(), from = try local.address(), to = try remote.address()
        if kind == "start" {
            guard pair.initiator, session == nil else { throw VxFailure.invalid }
            try processPreKeyBundle(remote.bundle(),for:to,ourAddress:from,sessionStore:store,identityStore:store,context:NullContext())
        } else if session == nil { throw VxFailure.waiting }
        // Only the in-memory, proof-bound conference session sends data to a
        // device. A Matrix room identifier can never be a canonical digest.
        let toDevice = kind == "data" && !pair.room.hasPrefix("!")
        var body: VXJSON = ["mode":Self.mode,"room":pair.room,"sender":pair.owner,"target":pair.peer,
                            "tag":local.tag,"mine":vxDigest(localWire),"other":vxDigest(remoteWire),
                            "kind":kind,"expires":expires,"device":toDevice]
        if let data { body["content"] = try vxObject(data,limit:24_576) }
        let bytes = try vxData(body)
        let cipher = try signalEncrypt(message:data == nil || toDevice ? bytes : padded(bytes),for:to,localAddress:from,
                                       sessionStore:store,identityStore:store,context:NullContext())
        guard cipher.messageType == (kind == "start" ? .preKey : .whisper) else { throw VxFailure.invalid }
        let message = cipher.serialize().base64EncodedString()
        let wire = kind == "start" ? try vxData(["offer":localWire,"message":message]).base64EncodedString() : message
        let result = packet(kind,wire)
        _ = try result.wire()
        try commit(store)
        return result
    }

    mutating func next(now: Int64 = vxNow()) throws -> VxPacket? {
        if let pending { return pending }
        let retry = now >= lastSetup && now - lastSetup >= 60_000
        if ready {
            if !pair.initiator && repeatAck && retry { pending = ack; repeatAck = false }
        } else if !offered { pending = packet("offer",localWire) }
        else if remote != nil && pair.initiator && session == nil {
            let first = try encrypted("start")
            start = first
            pending = first
        } else if !pair.initiator && session != nil {
            let reply = try encrypted("ack")
            ack = reply
            pending = reply
        } else if retry {
            pending = start ?? packet("offer",localWire)
        }
        return pending
    }
    mutating func delivered(_ item: VxPacket, now: Int64 = vxNow()) {
        guard item == pending else { return }
        if item.kind == "offer" { offered = true }
        if item.kind == "ack" { ready = true }
        if ["offer","start","ack"].contains(item.kind) { lastSetup = now }
        pending = nil
    }
    mutating func seal(_ content: Data, mailbox: Bool = false, expires: Int64 = .max) throws -> VxPacket {
        guard pair.room.hasPrefix("!"), ready, expires > vxNow(), pending == nil else { throw VxFailure.waiting }
        let result = try encrypted(mailbox ? "mailbox" : "data",content,expires:expires)
        pending = result
        return result
    }
    mutating func sealDevice(_ content: Data, expires: Int64) throws -> VxPacket {
        let now = vxNow()
        guard (try? vxDecode(pair.room,size:32)) != nil, ready, expires > now, expires - now <= 60_000,
              pending == nil else { throw VxFailure.waiting }
        let result = try encrypted("data",content,expires:expires)
        pending = result
        return result
    }
    mutating func abandonCall() {
        if pending?.kind == "data" { pending = nil }
    }
    mutating func receive(_ item: VxPacket, from: String, now: Int64 = vxNow()) throws -> Data? {
        var copy = self
        let value = try copy.consume(item,from:from,now:now)
        self = copy
        return value
    }
    mutating func receiveDevice(_ item: VxPacket, from: String, now: Int64 = vxNow()) throws -> Data? {
        guard item.kind == "data", (try? vxDecode(pair.room,size:32)) != nil else { throw VxFailure.invalid }
        var copy = self
        let value = try copy.consume(item,from:from,now:now,toDevice:true)
        self = copy
        return value
    }
    private mutating func consume(_ item: VxPacket, from: String, now: Int64, toDevice: Bool = false) throws -> Data? {
        guard item.sender == from, from == pair.peer, item.recipient == pair.owner, item.tag == pair.tag,
              now > 0 else { throw VxFailure.changed }
        var bytes = try vxDecode(item.data)
        switch item.kind {
        case "offer": try accept(item.data); return nil
        case "start":
            guard !pair.initiator else { throw VxFailure.invalid }
            if session != nil {
                guard start == item else { throw VxFailure.changed }
                repeatAck = true
                return nil
            }
            let first = try vxObject(bytes)
            guard first.count == 2 else { throw VxFailure.invalid }
            try accept(vxText(first,"offer"))
            bytes = try vxDecode(vxText(first,"message"))
        case "ack":
            guard pair.initiator, session != nil else { throw VxFailure.invalid }
            if ready { return nil }
        case "mailbox","data": guard ready, toDevice || pair.room.hasPrefix("!") else { throw VxFailure.waiting }
        default: throw VxFailure.invalid
        }
        guard let remote, let remoteWire else { throw VxFailure.waiting }
        let store = try keys(), peer = try remote.address(), me = try local.address(), ctx = NullContext()
        let decrypted: Data
        if item.kind == "start" {
            decrypted = try signalDecryptPreKey(message:PreKeySignalMessage(bytes:bytes),from:peer,localAddress:me,
                sessionStore:store,identityStore:store,preKeyStore:store,signedPreKeyStore:store,kyberPreKeyStore:store,context:ctx)
        } else {
            decrypted = try signalDecrypt(message:SignalMessage(bytes:bytes),from:peer,to:me,
                sessionStore:store,identityStore:store,context:ctx)
        }
        let clear = try vxObject(decrypted,limit:32_768)
        guard clear["mode"] as? String == Self.mode, clear["room"] as? String == pair.room,
              clear["sender"] as? String == pair.peer, clear["target"] as? String == pair.owner,
              clear["tag"] as? String == local.tag, clear["kind"] as? String == item.kind,
              let device = clear["device"] as? NSNumber, CFGetTypeID(device) == CFBooleanGetTypeID(), device.boolValue == toDevice,
              clear["mine"] as? String == vxDigest(remoteWire), clear["other"] as? String == vxDigest(localWire)
        else { throw VxFailure.changed }
        let expiry = try vxInt(clear["expires"])
        guard item.kind == "data" || expiry == Int64.max else { throw VxFailure.invalid }
        try commit(store)
        switch item.kind {
        case "start":
            offered = true
            if pending?.kind == "offer" { pending = nil }
            start = item
        case "ack":
            if pending?.kind == "start" { pending = nil }
            ready = true
        default:
            guard let body = clear["content"] as? VXJSON else { throw VxFailure.invalid }
            let value = try vxData(body)
            guard value.count <= 24_576 else { throw VxFailure.size }
            if item.kind == "mailbox" && body["com.vellivex.sealed_mailbox.v1"] == nil { throw VxFailure.invalid }
            return expiry > now ? value : nil
        }
        return nil
    }
}
