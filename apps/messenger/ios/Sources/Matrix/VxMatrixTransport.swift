// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import Combine
import MatrixRustSDK

/// The identity and envelope layer owns comparison receipts and the protected
/// ratchet. This adapter never sends an unwrapped message to the Matrix SDK.
@MainActor
final class VxMatrixTransport: ObservableObject {
    @Published private(set) var rooms: [VxMatrixRoom] = []
    @Published private(set) var recovery: VxMatrixRecovery = .checking
    @Published private(set) var synced = false
    @Published private(set) var authRejected = false
    var onMessage: ((VxMatrixEvent) -> Void)?
    var onForegroundEvent: ((VxMatrixEvent) -> Void)?
    var onInvitation: ((VxMatrixRoom) -> Void)?
    private var pendingReview: UUID?
    private var foreground = false
    private var knownInvites: Set<String>?
    private var watchers = [String: (token: UUID, handle: TaskHandle, task: Task<Void, Never>)]()
    var onSetup: ((String, String) -> Void)?

    // Only the simulator XCTest fixture can construct the isolated client.
    // There is no user-supplied host, preference, URL scheme or launch option.
    #if DEBUG && targetEnvironment(simulator)
    private var disposable = false
    static func loopbackForTests() -> VxMatrixTransport {
        let client = VxMatrixTransport()
        client.disposable = true
        return client
    }
    #endif

    private var endpoint: String {
        #if DEBUG && targetEnvironment(simulator)
        if disposable { return "http://127.0.0.1:39743" }
        #endif
        return VxMatrixRules.home
    }

    private func matchesHome(_ user: String) -> Bool {
        #if DEBUG && targetEnvironment(simulator)
        if disposable {
            let suffix = ":ios-fixture.invalid"
            guard user.hasSuffix(suffix) else { return false }
            return VxMatrixRules.local(String(user.dropLast(suffix.count)) + ":messenger.vellivex.com")
        }
        #endif
        return VxMatrixRules.local(user)
    }

    private var generation = UUID()
    private var connecting = false
    private var client: Client?
    private var sync: SyncService?
    private var observers: [TaskHandle] = []
    private var sessionWatch: Task<Void, Never>?
    private var refreshWatch: Task<Void, Never>?
    private var owner = ""
    private var cutoff: Int64 = 0
    private var recoveryConfirmed = false
    private var recoveryBusy = false
    private var pendingKey: SecretStorageKey?
    private var selection = UUID()
    private var current: VxMatrixPair?
    private var timeline: Timeline?
    private var subscription: [TaskHandle] = []
    private var messages: Task<Void, Never>?
    private var seen = Set<String>()
    private var recent: [String] = []
    private var refreshing = false

    func connect(homeserver: String, userID: String, deviceID: String, accessToken: String,
                 directory: URL, storeKey: Data, recoveryConfirmed: Bool, conversationStart: Int64? = nil) async throws {
        guard !connecting, client == nil else { throw VxFailure.busy }
        guard homeserver == endpoint || homeserver == endpoint + "/",
              matchesHome(userID), VxMatrixRules.device(deviceID),
              (1...8192).contains(accessToken.utf8.count), accessToken.utf8.allSatisfy({ (33...126).contains($0) }),
              storeKey.count == 32, storeKey.contains(where: { $0 != 0 }) else { throw VxFailure.invalid }
        connecting = true
        defer { connecting = false }
        generation = UUID()
        let sessionID = generation
        recovery = .checking
        authRejected = false
        let (start, existing) = try VxMatrixRules.prepareStore(directory, cutoff: conversationStart)
        do {
            let store = SqliteStoreBuilder(dataPath: directory.path, cachePath: directory.path).key(key: storeKey)
            let active = try await ClientBuilder()
                .homeserverUrl(url: endpoint)
                .httpSettings(settings: HttpSettings(userAgent: "Vellivex Messenger iOS"))
                .disableWellKnownLookup(disableWellKnownLookup: true)
                .sqliteStore(config: store)
                .slidingSyncVersionBuilder(versionBuilder: .discover)
                .autoEnableCrossSigning(autoEnableCrossSigning: true)
                .autoEnableBackups(autoEnableBackups: false)
                .backupDownloadStrategy(backupDownloadStrategy: .afterDecryptionFailure)
                .enableShareHistoryOnInvite(enableShareHistoryOnInvite: false)
                .roomKeyRecipientStrategy(strategy: .identityBasedStrategy)
                .decryptionSettings(decryptionSettings: DecryptionSettings(senderDeviceTrustRequirement: .crossSigned))
                .build()
            try check(sessionID)
            let version = active.slidingSyncVersion()
            guard version == .stable || version == .unstable else { throw VxFailure.offline }
            let session = Session(accessToken: accessToken, refreshToken: nil, userId: userID, deviceId: deviceID,
                                  homeserverUrl: endpoint, oauthData: nil, slidingSyncVersion: version)
            try await active.restoreSession(session: session)
            try check(sessionID)
            guard try active.userId() == userID, try active.deviceId() == deviceID else { throw VxFailure.access }
            let encryption = active.encryption()
            await encryption.waitForE2eeInitializationTasks()
            try check(sessionID)
            guard let identity = try await encryption.userIdentity(userId: userID, fallbackToServer: false),
                  VxMatrixRules.key(identity.masterKey()) else { throw VxFailure.access }
            let service = try await active.syncService().withOfflineMode().withRoomListTimelineLimit(limit: 40).finish()
            try check(sessionID)
            self.owner = userID
            self.cutoff = start
            self.recoveryConfirmed = recoveryConfirmed && existing
            client = active
            sync = service
            try observe(active, service: service, id: sessionID)
            await service.start()
            try check(sessionID)
            try await refresh()
            try check(sessionID)
            refreshWatch = Task { [weak self] in
                while !Task.isCancelled {
                    do { try await Task.sleep(nanoseconds: 2_000_000_000) } catch { break }
                    guard self?.generation == sessionID else { break }
                    try? await self?.refresh()
                }
            }
        } catch {
            if generation == sessionID { await disconnect() }
            throw (error as? VxFailure) ?? VxFailure.offline
        }
    }

    private func observe(_ active: Client, service: SyncService, id: UUID) throws {
        let (stream, output) = AsyncStream<VxMatrixUpdate>.makeStream()
        let observer = VxMatrixObserver(output)
        if let handle = try active.setDelegate(delegate: observer) { observers.append(handle) }
        observers.append(service.state(listener: observer))
        observers.append(active.subscribeToCustomToDeviceMessages(eventTypes: [VxMatrixRules.setup], listener: observer))
        sessionWatch = Task { [weak self] in
            for await event in stream {
                guard let self, self.generation == id, !Task.isCancelled else { return }
                switch event {
                case .rejected:
                    self.authRejected = true
                    self.synced = false
                    self.rooms = []
                    self.recovery = .unavailable
                    self.closeRoom()
                    self.stopWatching()
                case .sync(let phase):
                    self.synced = phase == .running && !self.authRejected
                    if !self.synced { self.stopWatching() }
                case .device(let event):
                    await self.receiveSetup(event)
                }
            }
        }
    }

    private func check(_ id: UUID) throws {
        guard generation == id, !authRejected, !Task.isCancelled else { throw VxFailure.access }
    }

    private func requireReady() throws -> Client {
        guard let client, !authRejected, recovery == .ready, recoveryConfirmed,
              usable(client.encryption()) else { throw VxFailure.access }
        guard synced, !Task.isCancelled else { throw VxFailure.offline }
        return client
    }

    private func usable(_ encryption: Encryption) -> Bool {
        let backup = encryption.backupState()
        return encryption.verificationState() == .verified && encryption.recoveryState() == .enabled &&
            (backup == .enabled || backup == .downloading)
    }

    func disconnect() async {
        generation = UUID()
        stopWatching()
        pendingReview = nil
        closeRoom()
        sessionWatch?.cancel()
        refreshWatch?.cancel()
        observers.forEach { $0.cancel() }
        observers.removeAll()
        sessionWatch = nil
        refreshWatch = nil
        let previous = sync
        sync = nil
        client = nil
        owner = ""
        rooms = []
        synced = false
        recoveryConfirmed = false
        pendingKey = nil
        recovery = .checking
        await previous?.stop()
    }

    func signOut() async throws {
        let old = client
        await disconnect()
        do { try await old?.logout() }
        catch { throw VxFailure.offline }
    }

    private func requireSetup() throws -> Encryption {
        guard let client, !authRejected, synced, !recoveryBusy, recovery == .newKey else { throw VxFailure.access }
        let encryption = client.encryption()
        guard encryption.recoveryState() == .disabled,
              encryption.verificationState() == .verified else { throw VxFailure.access }
        return encryption
    }

    func prepareRecoveryKey() async throws -> String {
        _ = try requireSetup()
        let key = pendingKey ?? SecretStorageKey()
        pendingKey = key
        return key.toBase58()
    }

    func confirmRecoveryKey(lastFour: String) async throws {
        let encryption = try requireSetup()
        guard let key = pendingKey, lastFour.count == 4,
              key.toBase58().filter({ !$0.isWhitespace }).suffix(4) == lastFour else { throw VxFailure.invalid }
        let id = generation
        recoveryBusy = true
        defer { recoveryBusy = false }
        do {
            _ = try await encryption.enableRecovery(waitForBackupsToUpload: true, key: key, progressListener: VxRecoveryObserver())
            try await completeRecovery(encryption, id: id)
        } catch { throw VxFailure.access }
    }

    func recover(key: String) async throws {
        let value = key.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let client, !authRejected, synced, !recoveryBusy, recovery == .needKey,
              (16...192).contains(value.utf8.count) else { throw VxFailure.access }
        let id = generation
        let encryption = client.encryption()
        recoveryBusy = true
        defer { recoveryBusy = false }
        do {
            try await encryption.recover(recoveryKey: value)
            try await completeRecovery(encryption, id: id)
        } catch { throw VxFailure.access }
    }

    private func completeRecovery(_ encryption: Encryption, id: UUID) async throws {
        for _ in 0..<180 {
            try check(id)
            if usable(encryption), let account = try await encryption.userIdentity(userId: owner, fallbackToServer: false),
               account.isVerified(), !account.hasVerificationViolation(), VxMatrixRules.key(account.masterKey()) {
                try check(id)
                recoveryConfirmed = true
                pendingKey = nil
                recovery = .ready
                try await refresh()
                return
            }
            try await Task.sleep(nanoseconds: 250_000_000)
        }
        throw VxFailure.offline
    }

    private func status(_ active: Client) async throws -> VxMatrixRecovery {
        let encryption = active.encryption()
        let verified = encryption.verificationState()
        let own = try await encryption.userIdentity(userId: owner, fallbackToServer: false)
        let valid = own?.isVerified() == true && own?.hasVerificationViolation() == false &&
            VxMatrixRules.key(own?.masterKey())
        switch encryption.recoveryState() {
        case .unknown: return .checking
        case .disabled:
            if verified == .unknown { return .checking }
            return verified == .verified && valid ? .newKey : .unavailable
        case .enabled, .incomplete:
            return valid && recoveryConfirmed && usable(encryption) ? .ready : .needKey
        }
    }

    func refresh() async throws {
        guard let active = client, !authRejected else { throw VxFailure.access }
        if refreshing || recoveryBusy { return }
        refreshing = true
        defer { refreshing = false }
        let id = generation
        do {
            let next = try await status(active)
            try check(id)
            if recoveryBusy { return }
            if recovery != next { recovery = next }
            guard next == .ready else {
                stopWatching()
                if current != nil { closeRoom() }
                if !rooms.isEmpty { rooms = [] }
                return
            }
            guard synced else { return }
            let ignored = Set(try await active.ignoredUsers())
            var fresh: [VxMatrixRoom] = []
            for room in active.rooms() {
                try check(id)
                if let candidate = try? await describe(room, client: active, ignored: ignored) { fresh.append(candidate) }
            }
            try check(id)
            guard synced, !recoveryBusy, recovery == .ready else { return }
            if let current, !fresh.contains(where: { $0.id == current.roomID && $0.peer == current.peer && $0.trusted }) {
                closeRoom()
            }
            if rooms != fresh { rooms = fresh }
            watchRooms(fresh, active: active)
        } catch {
            if generation == id && !recoveryBusy && !authRejected { rooms = []; stopWatching() }
            throw (error as? VxFailure) ?? VxFailure.offline
        }
    }

    private func allowedRoom(_ info: RoomInfo) -> Bool {
        VxMatrixRules.validRoom(info.id) && !info.isSpace && info.isPublic != true &&
            (info.isDirect || info.isDm) && info.encryptionState == .encrypted &&
            info.activeMembersCount <= 2 && info.activeServiceMembersCount == 0 && info.serviceMembers.isEmpty
    }

    private func createdForThisStore(_ room: Room) async throws -> Bool {
        let events = try await room.stateEvents(eventType: .roomCreate).filter { $0.stateKey.isEmpty }
        guard events.count == 1, let stamp = events[0].timestamp, stamp > UInt64(cutoff) else { return false }
        return true
    }

    private func describe(_ room: Room, client active: Client, ignored: Set<String>) async throws -> VxMatrixRoom {
        let info = try await room.roomInfo()
        guard allowedRoom(info), room.id() == info.id else { throw VxFailure.invalid }
        let peer: String
        let invited = info.membership == .invited
        if invited {
            guard let inviter = info.inviter, !inviter.isIgnored, !inviter.isServiceMember else { throw VxFailure.invalid }
            peer = inviter.userId
        } else {
            guard info.membership == .joined, try await createdForThisStore(room) else { throw VxFailure.invalid }
            let members = try await room.activeHumanMemberIdsNoSync()
            guard members.count == 2, members.contains(owner), let contact = members.first(where: { $0 != owner })
                else { throw VxFailure.invalid }
            peer = contact
        }
        guard matchesHome(peer), peer != owner, !ignored.contains(peer) else { throw VxFailure.invalid }
        let title = info.heroes.first(where: { $0.userId == peer })?.displayName ?? info.inviter?.displayName ?? ""
        let label = title.unicodeScalars.filter {
            !CharacterSet.controlCharacters.contains($0) && $0.properties.generalCategory != .format &&
            !CharacterSet.newlines.contains($0)
        }
        let cleaned = String(String.UnicodeScalarView(label)).trimmingCharacters(in: .whitespacesAndNewlines)
        var trusted = false
        if !invited, info.joinedMembersCount == 2, info.invitedMembersCount == 0,
           let identity = try await active.encryption().userIdentity(userId: peer, fallbackToServer: false) {
            trusted = VxMatrixRules.acceptsIdentity(verified: identity.isVerified(), previous: identity.wasPreviouslyVerified(),
                violation: identity.hasVerificationViolation(), master: identity.masterKey())
        }
        return VxMatrixRoom(id: info.id, title: cleaned.isEmpty ? peer : String(cleaned.prefix(80)),
                            peer: peer, invited: invited, trusted: trusted)
    }

    private struct Binding {
        let room: Room
        let identity: UserIdentity
        let pair: VxMatrixPair
        let first: Bool
    }

    private func binding(_ roomID: String, comparison: Bool = false) async throws -> Binding {
        let id = generation
        let active = try requireReady()
        guard VxMatrixRules.validRoom(roomID), let room = try active.getRoom(roomId: roomID),
              room.id() == roomID, try await createdForThisStore(room) else { throw VxFailure.invalid }
        let members = try await room.activeHumanMemberIds()
        guard members.count == 2, members.contains(owner), let peer = members.first(where: { $0 != owner }),
              matchesHome(peer), !(try await active.ignoredUsers()).contains(peer) else { throw VxFailure.changed }
        let encryption = active.encryption()
        guard let me = try await encryption.userIdentity(userId: owner, fallbackToServer: false),
              me.isVerified(), !me.hasVerificationViolation(), let mine = me.masterKey(), VxMatrixRules.key(mine),
              let identity = try await encryption.userIdentity(userId: peer, fallbackToServer: true),
              let key = identity.masterKey(), VxMatrixRules.key(key), mine != key else { throw VxFailure.access }
        if !comparison && !VxMatrixRules.acceptsIdentity(verified: identity.isVerified(),
            previous: identity.wasPreviouslyVerified(), violation: identity.hasVerificationViolation(), master: key) {
            throw VxFailure.changed
        }
        let info = try await room.roomInfo()
        guard allowedRoom(info), info.id == roomID, info.membership == .joined,
              info.joinedMembersCount == 2, info.invitedMembersCount == 0, info.activeMembersCount == 2,
              await room.isEncrypted(), Set(try await room.activeHumanMemberIdsNoSync()) == Set([owner, peer])
        else { throw VxFailure.changed }
        try check(id)
        _ = try requireReady()
        let pair = VxMatrixPair(roomID: roomID, owner: owner, peer: peer, ownerKey: mine, peerKey: key)
        return Binding(room: room, identity: identity, pair: pair, first: !identity.isVerified())
    }

    func comparisonPair(roomID: String) async throws -> VxMatrixPair {
        try await binding(roomID, comparison: true).pair
    }

    func confirmComparison(pair: VxMatrixPair) async throws {
        let checked = try await binding(pair.roomID, comparison: true)
        guard checked.pair == pair, !checked.identity.hasVerificationViolation(),
              checked.identity.isVerified() || !checked.identity.wasPreviouslyVerified() else { throw VxFailure.changed }
        // Pin the exact reviewed identity. This is not a cross-signature or an
        // interactive SAS verification. Never withdraw a previous verification.
        try await checked.identity.pin()
        guard try await binding(pair.roomID).pair == pair else { throw VxFailure.changed }
        try await refresh()
    }

    func createDirect(peer: String, approved: () -> Bool = { true }) async throws -> String {
        let id = generation
        let active = try requireReady()
        guard matchesHome(peer), peer != owner,
              !(try await active.ignoredUsers()).contains(peer) else { throw VxFailure.invalid }
        for room in try active.getDmRooms(userId: peer) {
            if let info = try? await describe(room, client: active, ignored: []), info.peer == peer, !info.invited {
                try check(id)
                return room.id()
            }
        }
        try check(id)
        _ = try requireReady()
        guard !Task.isCancelled, approved() else { throw VxFailure.changed }
        let power = PowerLevels(usersDefault: nil, eventsDefault: nil, stateDefault: 100, ban: nil, kick: nil,
            redact: nil, invite: 100, notifications: nil, users: [:], events: [:])
        let request = CreateRoomParameters(name: nil, isEncrypted: true, isDirect: true, visibility: .private,
            preset: .privateChat, invite: [peer], powerLevelContentOverride: power, joinRuleOverride: .invite,
            historyVisibilityOverride: .joined)
        let result = try await active.createRoom(request: request)
        try check(id)
        guard VxMatrixRules.validRoom(result) else { throw VxFailure.invalid }
        try? await refresh()
        return result
    }

    func join(roomID: String, expectedPeer: String? = nil) async throws {
        let id = generation
        let active = try requireReady()
        guard VxMatrixRules.validRoom(roomID), let room = try active.getRoom(roomId: roomID) else { throw VxFailure.invalid }
        let ignored = Set(try await active.ignoredUsers())
        let invite = try await describe(room, client: active, ignored: ignored)
        guard !Task.isCancelled, invite.invited, invite.id == roomID, expectedPeer == nil || (foreground && invite.peer == expectedPeer) else { throw VxFailure.changed }
        try check(id)
        _ = try requireReady()
        try await room.join()
        try check(id)
        try await refresh()
    }

    func open(roomID: String) async throws -> VxMatrixPair {
        closeRoom()
        let token = selection
        let binding = try await binding(roomID)
        let live = try await binding.room.timeline()
        let (stream, output) = AsyncStream<VxMatrixRoomUpdate>.makeStream()
        let listener = VxMatrixRoomObserver(output)
        let pushed = binding.room.subscribeToMessageLikeEvents(eventType: .roomMessage, listener: listener)
        let history = await live.addListener(listener: listener)
        guard token == selection, !Task.isCancelled, recovery == .ready, synced, !authRejected else {
            pushed.cancel()
            history.cancel()
            throw VxFailure.changed
        }
        subscription = [pushed, history]
        current = binding.pair
        timeline = live
        messages = Task { [weak self] in
            for await update in stream {
                guard let self, token == self.selection, !Task.isCancelled else { break }
                await self.receive(update, token: token)
            }
        }
        return binding.pair
    }

    func closeRoom() {
        selection = UUID()
        messages?.cancel()
        messages = nil
        subscription.forEach { $0.cancel() }
        subscription.removeAll()
        timeline = nil
        current = nil
        recent.removeAll()
        seen.removeAll()
    }

    /// Fetch one additional encrypted history page into the same checked stream.
    @discardableResult func earlier() async throws -> Bool {
        let token = selection
        guard let current, let timeline, try await binding(current.roomID).pair == current, token == selection
            else { throw VxFailure.changed }
        return try await timeline.paginateBackwards(numEvents: 40)
    }

    @discardableResult func send(pair: VxMatrixPair, content: String) async throws -> String {
        let token = selection
        _ = try VxMatrixRules.packet(content, pair: pair, sender: pair.owner)
        let checked = try await binding(pair.roomID)
        guard token == selection, current == pair, checked.pair == pair else { throw VxFailure.changed }
        let config = RequestConfigOverride(retryLimit: 0, timeout: nil)
        let event = try await checked.room.sendRaw(eventType: "m.room.message", content: content, requestConfigOverride: config)
        guard token == selection, current == pair, event.hasPrefix("$") else { throw VxFailure.changed }
        return event
    }

    func sendSetup(pair: VxMatrixPair, content: String, peerDeviceID: String) async throws {
        let token = selection
        guard VxMatrixRules.device(peerDeviceID) else { throw VxFailure.invalid }
        try VxMatrixRules.control(content, pair: pair, sender: pair.owner)
        guard try await binding(pair.roomID).pair == pair, token == selection, current == pair else { throw VxFailure.changed }
        let active = try requireReady()
        let result = try await active.sendEncryptedToDeviceMessage(eventType: VxMatrixRules.setup,
            recipients: [pair.peer: [peerDeviceID]], content: content)
        guard token == selection, current == pair, result.failures.isEmpty else { throw VxFailure.offline }
    }

    private func receiveSetup(_ event: ToDeviceMessage) async {
        let token = selection
        guard let pair = current, event.eventType == VxMatrixRules.setup, event.senderId == pair.peer,
              let checked = try? await binding(pair.roomID), checked.pair == pair, token == selection,
              VxMatrixRules.origin(event.encryptionInfo, sender: pair.peer, first: checked.first, room: false),
              (try? VxMatrixRules.control(event.content, pair: pair, sender: pair.peer)) != nil else { return }
        onSetup?(pair.peer, event.content)
    }

    private func receive(_ update: VxMatrixRoomUpdate, token: UUID) async {
        guard let pair = current, let checked = try? await binding(pair.roomID),
              token == selection, checked.pair == pair else { return }
        switch update {
        case .live(let event):
            guard VxMatrixRules.origin(event.encryptionInfo, sender: event.sender,
                first: checked.first && event.sender == pair.peer, room: true) else { return }
            deliver(pair: pair, sender: event.sender, id: event.eventId, stamp: event.timestamp, content: event.contentJson)
        case .timeline(let diffs):
            for diff in diffs {
                let events: [TimelineItem]
                switch diff {
                case .append(let items), .reset(let items): events = items
                case .pushBack(let item), .pushFront(let item),
                     .set(_, let item), .insert(_, let item): events = [item]
                default: continue
                }
                for item in events {
                    guard token == selection else { return }
                    guard let event = item.asEvent(), event.isRemote, case .eventId(let id) = event.eventOrTransactionId,
                          !seen.contains(id), VxMatrixRules.shields(normal: event.lazyProvider.getShields(strict: false),
                            strict: event.lazyProvider.getShields(strict: true), first: checked.first && event.sender == pair.peer)
                    else { continue }
                    let details = event.lazyProvider.debugInfo()
                    guard details.latestEditJson == nil, let raw = details.originalJson,
                          let wire = try? vxObject(Data(raw.utf8)), wire["type"] as? String == "m.room.message",
                          wire["sender"] as? String == event.sender, wire["event_id"] as? String == id,
                          wire["room_id"] == nil || wire["room_id"] as? String == pair.roomID,
                          let content = wire["content"] as? VXJSON, let bytes = try? vxData(content) else { continue }
                    deliver(pair: pair, sender: event.sender, id: id, stamp: event.timestamp,
                        content: String(decoding: bytes, as: UTF8.self))
                }
            }
        }
    }

    private func deliver(pair: VxMatrixPair, sender: String, id: String, stamp: UInt64, content: String) {
        guard let onMessage, !seen.contains(id), let event = try? VxMatrixRules.message(pair: pair,
            id: id, sender: sender, timestamp: stamp, content: content) else { return }
        if recent.count >= 4_096 { seen.remove(recent.removeFirst()) }
        seen.insert(id)
        recent.append(id)
        onMessage(event)
    }
}

extension VxMatrixTransport {
    func checkedPair(roomID: String) async throws -> VxMatrixPair {
        try await binding(roomID).pair
    }

    func timerReference(roomID: String) async throws -> String? {
        guard endpoint == VxMatrixRules.home else { throw VxFailure.invalid }
        let id = generation
        let checked = try await binding(roomID)
        let state = try await checked.room.stateEvents(eventType: .roomCreate).filter { $0.stateKey.isEmpty }
        guard state.count == 1, [checked.pair.owner, checked.pair.peer].contains(state[0].sender) else {
            throw VxFailure.changed
        }
        try check(id)
        let active = try requireReady()
        let token = try active.session().accessToken
        let reference = try await VxMatrixTimer.lookup(roomID: roomID, creator: state[0].sender, token: token)
        try check(id)
        guard try await binding(roomID).pair == checked.pair else { throw VxFailure.changed }
        return reference
    }
}

extension VxMatrixTransport {
    func isOpen(pair: VxMatrixPair) -> Bool {
        current == pair && messages != nil && timeline != nil && subscription.count == 2
    }

    /// The caller enables these subscriptions only while the unlocked scene
    /// is visible. No background mode, notification permission or APNs needed.
    func watchForeground(_ enabled: Bool) {
        guard foreground != enabled else { return }
        foreground = enabled
        if !enabled { pendingReview = nil; stopWatching() }
        else if let client, synced, recovery == .ready { watchRooms(rooms, active: client) }
    }

    private func stopWatching() {
        let prior = watchers
        watchers.removeAll()
        for watch in prior.values {
            watch.handle.cancel()
            watch.task.cancel()
        }
        knownInvites = nil
    }

    private func watchRooms(_ list: [VxMatrixRoom], active: Client) {
        guard foreground, !authRejected, synced, recovery == .ready else { stopWatching(); return }
        let invitations = list.filter(\.invited)
        let prior = knownInvites
        knownInvites = Set(invitations.map(\.id))
        if let prior, let fresh = invitations.first(where: { !prior.contains($0.id) }) {
            onInvitation?(fresh)
        }
        let eligible = list.lazy.filter { !$0.invited && $0.trusted }.prefix(128)
        let ids = Set(eligible.map(\.id))
        for roomID in Array(watchers.keys) where !ids.contains(roomID) {
            guard let watch = watchers.removeValue(forKey: roomID) else { continue }
            watch.handle.cancel()
            watch.task.cancel()
        }
        guard onForegroundEvent != nil else { return }
        for item in eligible where watchers[item.id] == nil {
            guard let room = try? active.getRoom(roomId: item.id) else { continue }
            let (events, stream) = AsyncStream<RoomMessageLikeEvent>.makeStream(bufferingPolicy: .bufferingNewest(4))
            let listener = VxForegroundListener(stream)
            let handle = room.subscribeToMessageLikeEvents(eventType: .roomMessage, listener: listener)
            let token = UUID()
            let worker = Task { [weak self] in
                for await event in events {
                    guard let self, !Task.isCancelled else { break }
                    await self.foregroundCandidate(event, roomID: item.id, token: token)
                }
            }
            watchers[item.id] = (token, handle, worker)
        }
    }

    private func foregroundCandidate(_ raw: RoomMessageLikeEvent, roomID: String, token: UUID) async {
        guard foreground, current?.roomID != roomID, watchers[roomID]?.token == token,
              raw.sender != owner, let stamp = Int64(exactly: raw.timestamp),
              VxForegroundCalls.fresh(stamp: stamp, now: vxNow()),
              let packet = try? VxPacket.parse(raw.contentJson), packet.kind == "data",
              packet.recipient == owner, packet.sender == raw.sender,
              let checked = try? await binding(roomID), checked.pair.peer == raw.sender,
              foreground, watchers[roomID]?.token == token, current?.roomID != roomID,
              VxMatrixRules.origin(raw.encryptionInfo, sender: raw.sender, first: checked.first, room: true),
              let event = try? VxMatrixRules.message(pair: checked.pair, id: raw.eventId, sender: raw.sender,
                                                     timestamp: raw.timestamp, content: raw.contentJson)
        else { return }
        onForegroundEvent?(event)
    }

    func cancelContactReview() { pendingReview = nil }

    /// The review is bound to the active device and a single explicit choice.
    /// The app resolves the name or opaque link only on the two button presses.
    func reviewContact(_ input: String, allowed: (String) -> Bool, request: VxContactRequest) async throws -> VxContactReview {
        let id = generation
        let active = try requireReady()
        guard endpoint == VxMatrixRules.home else { throw VxFailure.invalid }
        pendingReview = nil
        let target = try VxContactTarget.parse(input)
        let peer = try await target.resolve(owner: owner, initial: true, request: request)
        try check(id)
        _ = try requireReady()
        guard allowed(peer), !(try await active.ignoredUsers()).contains(peer) else { throw VxFailure.access }
        try check(id)
        _ = try requireReady()
        guard !Task.isCancelled, foreground, allowed(peer), let device = try? active.deviceId() else { throw VxFailure.access }
        let item = VxContactReview(peer: peer, existingRoom: rooms.first(where: { $0.peer == peer }),
                                   owner: owner, device: device, generation: id, query: target)
        pendingReview = item.id
        return item
    }

    @discardableResult
    func confirmContact(_ review: VxContactReview, allowed: (String) -> Bool,
                        request: VxContactRequest) async throws -> String {
        let id = generation
        let active = try requireReady()
        guard foreground, !Task.isCancelled, endpoint == VxMatrixRules.home, pendingReview == review.id, allowed(review.peer) else { throw VxFailure.changed }
        pendingReview = nil
        let device = try active.deviceId()
        try review.validate(owner: owner, device: device, generation: id, peer: review.peer,
                            existing: rooms.first(where: { $0.peer == review.peer }))
        let peer = try await review.query.resolve(owner: owner, initial: false, request: request)
        try check(id)
        _ = try requireReady()
        try review.validate(owner: owner, device: device, generation: id, peer: peer,
                            existing: rooms.first(where: { $0.peer == peer }))
        guard allowed(peer) else { throw VxFailure.access }
        if let prior = review.existingRoom {
            let ignored = Set(try await active.ignoredUsers())
            guard let room = try active.getRoom(roomId: prior.id) else { throw VxFailure.changed }
            let current = try await describe(room, client: active, ignored: ignored)
            try check(id)
            _ = try requireReady()
            guard allowed(peer), current.peer == peer, current.invited == prior.invited else { throw VxFailure.changed }
            return prior.id
        }
        return try await createDirect(peer: peer, approved: { allowed(peer) })
    }
}

// Private conference access is scoped to the current authenticated SDK
// generation. The local anchor never becomes the SFU room or proof identifier.
extension VxMatrixTransport {
    func conferenceDiscovery(owner user: String) async throws {
        let id = generation, active = try requireReady()
        guard endpoint == ConferenceWire.home, user == owner, let routes = try await active.discoverRtcTransports(),
              routes.count == 1, case .liveKit(let url,let service) = routes[0],
              url == ConferenceWire.sfu, service == nil else { throw VxFailure.unsupported }
        try check(id)
        _ = try requireReady()
    }

    func conferenceAnchor(_ review: PrivateCallReview, device: String) async throws -> ConferenceAnchor {
        let id = generation, active = try requireReady()
        let group = review.group
        guard endpoint == ConferenceWire.home, review.owner == owner, try active.deviceId() == device,
              let anchor = rooms.first(where: { contact in
                  !contact.invited && contact.trusted && contact.peer != owner &&
                  group.members.contains(contact.peer) && (owner == group.creator || contact.peer == group.creator)
              }) else { throw VxFailure.access }
        let checked = try await binding(anchor.id)
        guard checked.pair.peer == anchor.peer else { throw VxFailure.changed }
        try check(id)
        return ConferenceAnchor(client:active,room:checked.room,pair:checked.pair,device:device) { [weak self] in
            guard let self, self.generation == id, (try? self.requireReady()) != nil,
                  self.rooms.contains(where: { $0.id == anchor.id && $0.peer == anchor.peer && !$0.invited && $0.trusted })
            else { return false }
            return true
        }
    }

    func conferenceIdentity(_ peer: String, anchor: ConferenceAnchor) async throws -> VxMatrixPair {
        guard anchor.current(), VxMatrixRules.local(peer), peer != owner else { throw VxFailure.access }
        let active = try requireReady()
        let encryption = active.encryption()
        guard !(try await active.ignoredUsers()).contains(peer),
              let me = try await encryption.userIdentity(userId:owner,fallbackToServer:false),
              me.isVerified(), !me.hasVerificationViolation(), let mine = me.masterKey(), mine == anchor.pair.ownerKey,
              let identity = try await encryption.userIdentity(userId:peer,fallbackToServer:true),
              let other = identity.masterKey(), mine != other,
              VxMatrixRules.acceptsIdentity(verified:identity.isVerified(),previous:identity.wasPreviouslyVerified(),
                                          violation:identity.hasVerificationViolation(),master:other),
              anchor.current() else { throw VxFailure.changed }
        return VxMatrixPair(roomID:anchor.pair.roomID,owner:owner,peer:peer,ownerKey:mine,peerKey:other)
    }
}
