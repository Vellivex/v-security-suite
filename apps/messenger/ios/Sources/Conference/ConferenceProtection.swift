// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

// Per-call volatile state. These libsignal sessions are never persisted,
// attached to a chat, or shared with a different device or seat incarnation.
@MainActor final class ConferenceProtection {
    typealias Lookup = @MainActor (ConferenceDevice) async throws -> VxPair
    typealias Delivery = @MainActor (String,ConferenceDevice,Data) async throws -> Void
    private final class Channel {
        let pair: ConferencePair
        var ratchet: VxRatchet
        var checked: Int64
        let created: Int64
        var last: VxPacket?
        var sent: Int64 = 0
        var repeatAck = false
        var sending = false
        init(pair: ConferencePair, base: VxPair, now: Int64) throws {
            self.pair = pair
            ratchet = try VxRatchet(pair:base,conference:true)
            checked = now
            created = now
        }
    }
    private final class Challenge {
        let nonce = PrivateCallInvite.random(24)
        var accepted = false
    }

    let local: ConferenceDevice
    let invite: PrivateCallInvite
    private let allowed: Set<String>
    private let lease: @MainActor () async throws -> Data
    private let lookup: Lookup
    private let post: Delivery
    private let permitted: @MainActor () -> Bool
    private var channels = [ConferenceDevice:Channel]()
    private var verified = [ConferencePair:Int64]()
    private var pending = [ConferencePair:Challenge]()
    private var cached: ConferenceRoster?
    private var checkedAt: Int64?
    private var request: Task<ConferenceRoster?,Never>?
    private var closed = false
    private var epoch: String?
    private var room: String { invite.proofID }
    private var live: Bool { !closed && !Task.isCancelled && invite.current() && permitted() }
    private var now: Int64 { Int64(ProcessInfo.processInfo.systemUptime * 1000) }

    init(local: ConferenceDevice, invite: PrivateCallInvite, members: [String],
         lease: @escaping @MainActor () async throws -> Data,
         directory: @escaping Lookup, post: @escaping Delivery,
         current: @escaping @MainActor () -> Bool) throws {
        let users = Set(members)
        guard local.valid, invite.current(), users.contains(local.user), users.count == members.count,
              (2...100).contains(users.count), users.allSatisfy(VxMatrixRules.local) else { throw VxFailure.changed }
        self.local = local
        self.invite = invite
        allowed = users
        self.lease = lease
        self.lookup = directory
        self.post = post
        self.permitted = current
    }

    func close() {
        closed = true
        request?.cancel()
        request = nil
        cached = nil
        channels.removeAll()
        verified.removeAll()
        pending.removeAll()
    }

    private func roster() async -> ConferenceRoster? {
        guard live else { return nil }
        if let checkedAt, (0..<500).contains(now-checkedAt) { return cached }
        if let request {
            let result = await request.value
            return live ? result : nil
        }
        let start = now
        let request = Task { @MainActor [weak self] () -> ConferenceRoster? in
            guard let self, self.live else { return nil }
            defer { self.request = nil }
            var next: ConferenceRoster?
            if let bytes = try? await self.lease(), self.live, (0...2000).contains(self.now-start) {
                next = try? ConferenceRoster(bytes,allowed:self.allowed,local:self.local)
            }
            self.cached = next
            self.checkedAt = start
            return next
        }
        self.request = request
        let result = await request.value
        return live ? result : nil
    }

    func enrolled(_ peer: ConferenceDevice) -> Bool { live && channels[peer] != nil }

    private func current(_ channel: Channel) -> Bool {
        live && channels[channel.pair.remote.device] === channel &&
            (0..<30_000).contains(now-channel.checked)
    }
    private func present(_ channel: Channel) async -> Bool {
        guard current(channel), let fresh = await roster(), current(channel) else { return false }
        return fresh.pair(channel.pair.remote.device) == channel.pair
    }

    // The widget cannot even see a participant until their current device,
    // directory, key continuity and automatic setup all agree.
    func prepare() async throws -> (ConferenceRoster?, Set<ConferenceDevice>) {
        guard live else { throw VxFailure.expired }
        guard let seats = await roster() else { return (nil,[]) }
        guard epoch == nil || epoch == seats.epoch else { throw VxFailure.changed }
        epoch = seats.epoch
        channels = channels.filter { seats.pair($0.key) == $0.value.pair }
        pending = pending.filter { seats.pair($0.key.remote.device) == $0.key }
        verified = verified.filter { seats.pair($0.key.remote.device) == $0.key }
        // Independent lookups avoid serialising a large room behind one phone.
        let peers = seats.seats.keys.filter { $0 != local }
        try await withThrowingTaskGroup(of:Void.self) { group in
            for peer in peers {
                guard let pair = seats.pair(peer) else { throw VxFailure.changed }
                group.addTask { try await self.prepare(pair) }
            }
            try await group.waitForAll()
        }
        guard live, await roster() == seats else { return (nil,[]) }
        let ready = channels.compactMap { peer, channel in
            current(channel) && channel.ratchet.ready ? peer : nil
        }
        return (seats,Set(ready).union([local]))
    }

    private func prepare(_ pair: ConferencePair) async throws {
        let peer = pair.remote.device
        guard live, allowed.contains(peer.user) else { throw VxFailure.access }
        if channels[peer].map(current) != true {
            let bound = try pair.bound(await lookup(peer),room:room)
            guard live, await roster()?.pair(peer) == pair else { return }
            if let prior = channels[peer] {
                guard prior.pair == pair, prior.ratchet.pair == bound else { throw VxFailure.changed }
                prior.checked = now
            } else {
                channels[peer] = try Channel(pair:pair,base:bound,now:now)
            }
        }
        guard let channel = channels[peer], current(channel), !channel.sending else { return }
        guard channel.ratchet.ready || (0...30_000).contains(now-channel.created) else { throw VxFailure.expired }
        let retry = (channel.repeatAck || !channel.ratchet.ready) && now-channel.sent >= 2000
        guard let packet = try channel.ratchet.next() ?? (retry ? channel.last : nil),
              ["offer","start","ack"].contains(packet.kind) else { return }
        channel.sending = true
        defer { channel.sending = false }
        guard await present(channel) else { return }
        let wire = try envelope(packet)
        do { try await post(ConferenceWire.setup,peer,wire) }
        catch is CancellationError { throw CancellationError() }
        catch { return }
        if current(channel) {
            channel.ratchet.delivered(packet)
            channel.last = packet
            channel.sent = now
            channel.repeatAck = false
        }
    }

    private func envelope(_ packet: VxPacket) throws -> Data {
        let wire = try vxObject(Data(packet.wire().utf8))
        let data = try vxData(["room_id":room,"packet":wire] as VXJSON)
        guard data.count <= 48 * 1024 else { throw VxFailure.size }
        return data
    }

    // The Olm-authenticated sender is supplied by the SDK, never by the body.
    // A challenge response can only wake a matching, already pending proof.
    func receive(_ type: String, peer: ConferenceDevice, data: Data) async throws -> VXJSON? {
        guard let channel = channels[peer], current(channel), ConferenceWire.events.contains(type)
        else { return nil }
        let packetEvent = type == ConferenceWire.setup || type == ConferenceWire.protectedKey
        let wrapper = try vxObject(data,limit:packetEvent ? 48*1024 : 16*1024)
        guard wrapper["room_id"] as? String == room else { return nil }
        let pair = channel.pair
        if packetEvent {
            guard wrapper.count == 2, let raw = wrapper["packet"] as? VXJSON else { return nil }
            let packet = try VxPacket.parse(String(decoding:vxData(raw),as:UTF8.self))
            if type == ConferenceWire.setup {
                guard ["offer","start","ack"].contains(packet.kind), await present(channel) else { return nil }
                let already = channel.ratchet.ready
                _ = try channel.ratchet.receive(packet,from:peer.user)
                if already && packet.kind == "start" && channel.last?.kind == "ack" { channel.repeatAck = true }
                return nil
            }
            guard channel.ratchet.ready, await present(channel),
                  let bytes = try channel.ratchet.receiveDevice(packet,from:peer.user) else { return nil }
            let key = try pair.unwrap(bytes,room:room)
            guard await verify(channel), await present(channel) else { return nil }
            return key
        }
        guard wrapper["epoch"] as? String == pair.epoch, let nonce = wrapper["nonce"] as? String,
              nonce.utf8.count == 32, nonce.utf8.allSatisfy({
                  (65...90).contains($0) || (97...122).contains($0) || (48...57).contains($0) || [45,95].contains($0)
              }), channel.ratchet.ready else { return nil }
        if type == ConferenceWire.response {
            if let open = pending[pair], open.nonce == nonce,
               wrapper["from"] as? [String] == pair.local.row, wrapper["to"] as? [String] == pair.remote.row {
                open.accepted = true
            }
        } else if wrapper["from"] as? [String] == pair.remote.row, wrapper["to"] as? [String] == pair.local.row,
                  await present(channel) {
            let reply = ConferencePair(epoch:pair.epoch,local:pair.remote,remote:pair.local)
            try await post(ConferenceWire.response,peer,vxData(reply.challenge(room:room,nonce:nonce)))
        }
        return nil
    }

    private func verify(_ channel: Channel) async -> Bool {
        let pair = channel.pair
        guard current(channel), channel.ratchet.ready else { return false }
        if let stamp = verified[pair], (0..<30_000).contains(now-stamp) { return true }
        let existing = pending[pair]
        let proof = existing ?? Challenge()
        if existing == nil { pending[pair] = proof }
        defer { if existing == nil && pending[pair] === proof { pending.removeValue(forKey:pair) } }
        let start = now
        for _ in 0..<3 {
            guard await present(channel), pending[pair] === proof else { return false }
            let end = min(start+6000,now+2000)
            if existing == nil {
                do {
                    try await post(ConferenceWire.challenge,pair.remote.device,
                                   vxData(pair.challenge(room:room,nonce:proof.nonce)))
                } catch is CancellationError { return false }
                catch { /* Retry this device only. */ }
            }
            while now < end && current(channel) {
                if proof.accepted {
                    verified[pair] = now
                    return true
                }
                do { try await Task.sleep(for:.milliseconds(50)) } catch { return false }
            }
        }
        return false
    }

    func send(_ key: VXJSON, to peer: ConferenceDevice) async -> Bool {
        guard let channel = channels[peer], current(channel), channel.ratchet.ready,
              await verify(channel), await present(channel), !channel.sending else { return false }
        channel.sending = true
        defer { channel.sending = false }
        do {
            let content = try channel.pair.wrap(key,room:room)
            let packet = try channel.ratchet.sealDevice(content,expires:min(invite.expires,vxNow()+60_000))
            var sent = false
            defer {
                if sent { channel.ratchet.delivered(packet) } else { channel.ratchet.abandonCall() }
            }
            let wire = try envelope(packet)
            guard await present(channel) else { return false }
            try await post(ConferenceWire.protectedKey,peer,wire)
            sent = current(channel)
            return sent
        } catch { return false }
    }
}
