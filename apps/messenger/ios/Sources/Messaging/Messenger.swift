// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import Combine

@MainActor final class VxMessenger: ObservableObject {
    let matrix = VxMatrixTransport()
    let calls = CallCoordinator()
    private let store = VxStore()
    @Published private(set) var userID: String?
    @Published private(set) var challenge: String?
    @Published private(set) var started = false
    @Published private(set) var connected = false
    @Published private(set) var busy = false
    @Published private(set) var hardened = false
    @Published private(set) var expiry: Int64?
    @Published private(set) var link: VxMatrixPair?
    @Published private(set) var chat: VxConversation?
    @Published private(set) var selected: VxMatrixRoom?
    @Published private(set) var blocked = Set<String>()
    @Published private(set) var logSize: Int?
    @Published private(set) var lockedOut = false
    @Published private(set) var delivering = false
    @Published private(set) var clock = vxNow()
    @Published var pendingCall: VxForegroundInvite?
    var previews = VxForegroundCalls()
    @Published var notice: String?
    @Published var paused: String?
    var ready: Bool { connected && matrix.recovery == .ready && matrix.synced && !matrix.authRejected }
    var channelReady: Bool {
        guard (!maximumRequested || maximumReady), ready, let link, matrix.isOpen(pair:link) else { return false }
        return chat?.canSend == true && paused == nil && !lockedOut && active
    }
    var entitlementCurrent: Bool { hardened && live?.expiry() != nil }
    // Explicit opt-in belongs only to this signed-in session and grant.
    @Published var vguardUpdatesFor: VGuardScope?
    private var live: VxSession?
    @Published private var active = false
    @Published private(set) var maximumRequested = false
    @Published private var maximumNetwork: VGuardMaximum?
    private weak var maximumDevice: DeviceProtection?
    private var scope = UUID()
    private var selectedScope = UUID()
    private var pumping = false
    private var capturedEvents = [VxMatrixEvent]()
    private var cachedLog: (time: Int64, value: VxLog)?
    private var lastSync: Int64 = 0
    private var lastAccess: Int64 = 0
    private var lastPoll: Int64 = 0
    private var dismissed = false

    init() {
        matrix.onMessage = { [weak self] event in
            guard let self, self.active, self.selected?.id == event.pair.roomID,
                  event.sender == event.pair.peer, self.capturedEvents.count < 512 else { return }
            self.capturedEvents.append(event)
        }
    }
    var accountForProtection: (userID: String,deviceID: String,entitled: Bool)? {
        guard let live else { return nil }
        return (live.userID,live.deviceID,entitlementCurrent)
    }
    var deviceID: String { live?.deviceID ?? "" }
    func start() {
        guard !started else { return }
        do {
            try store.finishRemoval()
            live = try store.read()
            userID = live?.userID
            if let live {
                blocked = try store.load(Set<String>.self,key:"blocked",session:live) ?? []
                lockedOut = live.conflict
            }
            accessChanged()
            started = true
        } catch { notice = VxFailure.storage.localizedDescription }
    }
    private func clearInvites() {
        pendingCall = nil
        previews = VxForegroundCalls()
    }
    func savedRoom(_ id: String) throws -> VxConversation? {
        try store.load(VxConversation.self,key:"room/"+id,session:current())
    }
    func takingIncoming(_ event: VxMatrixEvent) async throws {
        guard permits(.call) else { throw VxFailure.access }
        guard !busy, !pumping, !delivering, !calls.visible, ready, !lockedOut,
              !blocked.contains(event.sender), event.sender == event.pair.peer, event.pair.owner == userID,
              let room = matrix.rooms.first(where: {
                  $0.id == event.pair.roomID && $0.peer == event.sender && $0.trusted && !$0.invited
              }) else { throw VxFailure.access }
        _ = try current()
        leave()
        selected = room
        capturedEvents = [event]
        await sync()
    }
    func visibility(_ visible: Bool) {
        if active == visible { return }
        active = visible
        matrix.watchForeground(visible)
        if !visible { clearInvites(); maximumNetwork = nil }
        if visible {
            if let live { configureCalls(live) }
        } else {
            calls.reset()
            leave()
            notice = nil
        }
    }
    func explain(_ problem: Error) -> String {
        switch problem {
        case VxLog.Issue.conflict: return "The signing log disagrees with a saved checkpoint. Delivery is blocked."
        case VxLog.Issue.stale: return "Waiting for a newer signed key log."
        case CallFailure.http(429): return "Too many attempts. Please try again later."
        case CallFailure.http(401), CallFailure.http(403): return "Access was refused. Check your code or session."
        case is VxFailure: return problem.localizedDescription
        default: return "This step didn’t finish. Check the connection and try again."
        }
    }
    func perform(_ action: @MainActor () async throws -> Void) async {
        guard !busy, active else { return }
        busy = true
        notice = nil
        defer { busy = false }
        do { try await action() }
        catch is CancellationError { }
        catch { notice = explain(error) }
    }
    private func current(_ id: UUID? = nil) throws -> VxSession {
        guard let state = live, id == nil || state.id == id, active, !matrix.authRejected else { throw VxFailure.access }
        return state
    }
    private func update(_ session: VxSession) throws {
        guard live?.id == session.id else { throw VxFailure.access }
        try store.save(session)
        live = session
        accessChanged()
    }
    private func accessChanged() {
        let end = live?.expiry()
        let wanted = live?.maximumProtection == true
        if wanted != maximumRequested || (wanted && (end != expiry || (lockedOut && (selected != nil || maximumNetwork != nil)))) {
            if wanted { vguardUpdatesFor = nil }
            maximumRequested = wanted
            maximumNetwork = nil
            clearInvites()
            calls.reset()
            leave()
            if !wanted, active, let live { configureCalls(live) }
        }
        if expiry != end { vguardUpdatesFor = nil; expiry = end }
        if hardened != (end != nil) { hardened = end != nil }
    }
    func bindMaximum(_ protection: DeviceProtection) {
        maximumDevice = protection
        protection.maximumRequested = { [weak self] in self?.maximumRequested == true }
    }

    func maximumScope(_ protection: DeviceProtection) -> VGuardScope? {
        guard maximumRequested, active, protection === maximumDevice,
              protection.isEnabled, !lockedOut else { return nil }
        return VGuardPhone.scope(self, protection)
    }

    var maximumStatus: VGuardMaximum.Status {
        guard maximumRequested else { return .standard }
        guard let device = maximumDevice, let grant = maximumScope(device) else { return .unavailable }
        return maximumNetwork?.status(scope: grant, time: ProcessInfo.processInfo.systemUptime) ?? .checking
    }

    var maximumReady: Bool { maximumStatus == .text }

    private var maximumIdle: Bool {
        active && !busy && !delivering && !pumping && selected == nil && calls.stage == .idle
    }

    func mayEnableMaximum(_ protection: DeviceProtection) -> Bool {
        let grant = VGuardPhone.scope(self, protection)
        return !maximumRequested && protection === maximumDevice &&
            VGuardMaximum.mayEnable(scope: grant, expected: grant, pin: protection.isEnabled,
                conflict: lockedOut, idle: maximumIdle, replacement: protection.accountActions?.blocksMaximumActivation == true)
    }

    func changeMaximum(_ enable: Bool, expected: VGuardScope?,
                       protection: DeviceProtection, pin: String) async throws {
        func permitted() -> Bool {
            guard maximumIdle, protection === maximumDevice, enable != maximumRequested else { return false }
            if !enable { return true } // PIN release must remain possible even after expiry.
            return mayEnableMaximum(protection) && VGuardPhone.scope(self, protection) == expected
        }
        guard let id = live?.id, permitted() else { throw VxFailure.access }
        try await protection.recheckMaximumPIN(pin)
        guard !Task.isCancelled, var session = live, session.id == id,
              permitted() else { throw VxFailure.changed }
        session.maximumProtection = enable
        try update(session)
        if enable { ProtectionClipboard.clearOwned() }
    }

    func watchMaximum(_ expected: VGuardScope?, protection: DeviceProtection) async {
        guard !Task.isCancelled, expected == maximumScope(protection) else { return }
        guard let expected else {
            maximumNetwork = nil
            if maximumRequested && selected != nil { leave() }
            return
        }
        let fresh = VGuardMaximum(grant: expected)
        maximumNetwork = fresh
        defer {
            if maximumNetwork?.run == fresh.run {
                maximumNetwork = nil
                if maximumRequested && selected != nil { leave() }
            }
        }
        await VGuardPhone.observe(scope: expected, model: self, protection: protection, routeOnly: true) { event in
            guard var check = self.maximumNetwork, check.run == fresh.run,
                  self.maximumScope(protection) == expected else { return false }
            if case .route(let path, let proxy) = event {
                let changed = check.update(path: path, proxy: proxy, time: ProcessInfo.processInfo.systemUptime,
                                           run: fresh.run, scope: expected)
                self.maximumNetwork = check
                if self.selected != nil && (changed || !self.maximumReady) {
                    self.leave()
                    self.notice = "Connection changed. Maximum Protection closed this chat. Check the connection before reopening."
                }
            }
            return true
        }
    }

    func permits(_ action: VGuardMaximum.Action) -> Bool {
        VGuardMaximum.allows(action, mode: maximumStatus, previouslyCompared: chat?.verified == true,
                             trustedRoom: selected?.trusted == true, conflict: lockedOut)
    }

    // Check the live grant, latest path, proxy and exact saved comparison before
    // opening, resuming or delivering, independently of the visible controls.
    private func requireMaximum(_ room: VxMatrixRoom, _ state: VxConversation?) throws {
        guard maximumRequested else { return }
        let compared = state?.verified == true && state?.pair.owner == userID &&
            state?.pair.peer == room.peer && state?.pair.room == room.id
        let trusted = room.trusted && !room.invited && !blocked.contains(room.peer) &&
            matrix.rooms.contains { $0.id == room.id && $0.peer == room.peer && $0.trusted && !$0.invited }
        guard VGuardMaximum.allows(.text, mode: maximumStatus, previouslyCompared: compared,
                                   trustedRoom: trusted, conflict: lockedOut),
              VGuardPhone.directNow() else {
            if selected != nil { leave() }
            throw VxFailure.access
        }
    }

    func begin(_ email: String) async throws {
        guard live == nil, try store.read() == nil else { throw VxFailure.access }
        let token = scope
        let challenge = try await VxHTTP.requestCode(email)
        guard active, token == scope else { throw VxFailure.access }
        self.challenge = challenge
    }
    func cancelCode() { challenge = nil }
    func finish(_ code: String) async throws {
        guard let challenge, live == nil, try store.read() == nil else { throw VxFailure.access }
        let epoch = scope
        let account = try await VxHTTP.login(challenge,code)
        do {
            guard epoch == scope, live == nil else { throw VxFailure.access }
            try store.save(account,fresh:true)
        } catch {
            _ = try? await VxHTTP.fetch("POST","/_matrix/client/v3/logout",token:account.token)
            throw error
        }
        self.challenge = nil
        live = account
        userID = account.userID
        dismissed = false
        if active { try await connect() }
    }
    func connect() async throws {
        guard !connected else { return }
        let account = try current()
        try await matrix.connect(homeserver:VxMatrixRules.home,userID:account.userID,deviceID:account.deviceID,
            accessToken:account.token,directory:store.directory(account).appendingPathComponent("matrix",isDirectory:true),
            storeKey:account.matrixKey,recoveryConfirmed:account.recoveryConfirmed,conversationStart:account.start)
        guard live?.id == account.id else { throw VxFailure.access }
        connected = true
        configureCalls(account)
        if active { try? await refreshPass() }
    }
    func refreshPass() async throws {
        let account = try current()
        lastAccess = vxNow()
        let response = try await VxHTTP.fetch("POST",VxHTTP.service+"hardened/status",token:account.token)
        let json = try vxObject(response,limit:4096)
        var state = try current(account.id)
        switch json["state"] as? String {
        case "active":
            let ticket = try vxText(json,"entitlement",limit:2048)
            guard let key = VxPass.issuer else { throw VxFailure.receipt }
            let time = vxNow()/1000
            _ = try VxPass.expiry(ticket,user:account.userID,issuer:key,now:time)
            state.receipt = ticket
            state.lastCheck = time
        case "pending","available":
            state.receipt = nil
            state.lastCheck = nil
        default: throw VxFailure.offline
        }
        try update(state)
    }
    func request(_ method: String, _ path: String, _ body: Data?, _ authenticated: Bool, type: String = "application/json") async throws -> Data {
        guard authenticated else {
            guard method == "POST", VxHTTP.receiptOnly(path) else { throw VxFailure.access }
            return try await VxHTTP.fetch(method,path,body)
        }
        let session = try current()
        if path.hasPrefix(VxContactTarget.service) {
            guard permits(.contactLookup), permits(.profileChange) else { throw VxFailure.access }
        }
        if path.hasPrefix(VxHTTP.service+"erasure/replace-v1/") {
            guard permits(.accountReplacement) else { throw VxFailure.access }
            guard method == "POST", ready, entitlementCurrent,
                  [VxHTTP.service+"erasure/replace-v1/request",VxHTTP.service+"erasure/replace-v1/confirm"].contains(path)
            else { throw VxFailure.access }
        }
        let reply = try await VxHTTP.fetch(method,path,body,token:session.token,type:type)
        _ = try current(session.id)
        return reply
    }
    func reconnect() async throws {
        clearInvites()
        calls.reset()
        leave()
        connected = false
        await matrix.disconnect()
        try await connect()
    }
    private func clearMedia() throws {
        let media = FileManager.default.temporaryDirectory.appendingPathComponent("Studio")
        if FileManager.default.fileExists(atPath:media.path) { try FileManager.default.removeItem(at:media) }
    }
    func purgeAccountData() async throws {
        try await purge()
        try OfflineVaultStore().erase()
    }
    private func purge() async throws {
        clearInvites()
        guard let account = live ?? (try? store.read()) else {
            guard try store.read() == nil else { throw VxFailure.storage }
            try store.finishRemoval()
            try clearMedia()
            started = true
            return
        }
        scope = UUID()
        calls.reset()
        leave()
        vguardUpdatesFor = nil
        live = nil
        challenge = nil
        userID = nil
        connected = false
        blocked = []
        lockedOut = false
        lastAccess = 0
        lastSync = 0
        cachedLog = nil
        logSize = nil
        accessChanged()
        ProtectionNotices.clearAll()
        await matrix.disconnect()
        do { try store.erase(account) } catch {
            started = false
            throw VxFailure.storage
        }
        try clearMedia()
        started = true
    }
    func logout() async throws {
        clearInvites()
        guard let account = live else { return }
        calls.reset()
        leave()
        var failed = false
        do {
            if connected { try await matrix.signOut() }
            else { _ = try await VxHTTP.fetch("POST","/_matrix/client/v3/logout",token:account.token) }
        } catch { failed = true }
        try await purge()
        if failed { notice = "Local data removed. Server sign-out was unconfirmed. Revoke this device from another signed-in phone." }
    }
    func tick(_ unlocked: Bool) async {
        clock = vxNow()
        accessChanged()
        if maximumRequested && selected != nil && !maximumReady { leave() }
        if var c = chat, !pumping, !delivering, c.pendingExpired(clock) || c.receipts.contains(where:{ $0.expires <= clock }) {
            c.expire(clock)
            if let live {
                do { try save(c,account:live) } catch { leave() }
            }
        }
        guard unlocked, active, !busy, let account = live else { return }
        if !connected {
            if !dismissed {
                dismissed = true
                await perform { try await self.connect() }
            }
            return
        }
        if clock-lastAccess >= 900_000 { try? await refreshPass() }
        if clock-lastSync >= (ready ? 12_000 : 3000) {
            lastSync = clock
            do {
                try await matrix.refresh()
                if ready, var actual = try? current(account.id), !actual.recoveryConfirmed {
                    actual.recoveryConfirmed = true
                    try update(actual)
                }
            } catch { if matrix.authRejected { calls.reset(); leave() } }
        }
        if ready, selected != nil, !pumping, !delivering,
           (!capturedEvents.isEmpty || clock-lastPoll >= (chat?.canSend == true ? 4000 : 3000)) {
            await sync()
        }
    }

    func signedDirectory(_ target: VxMatrixPair) async throws -> VxPair {
        let account = try current()
        guard ready, !blocked.contains(target.peer), target.owner == account.userID, target.owner != target.peer else { throw VxFailure.access }
        let data = try vxData(["device_keys":[target.owner:[String](),target.peer:[String]()],"timeout":10000] as VXJSON)
        let directory = try await request("POST","/_matrix/client/v3/keys/query",data,true)
        let result = try VxDirectory.bind(owner:target.owner,device:account.deviceID,ownerKey:target.ownerKey,
                                          peer:target.peer,peerKey:target.peerKey,room:target.roomID,reply:directory)
        let old = try store.load(String.self,key:"trust/"+target.peer,session:account)
        guard old == nil || old == result.continuity else { throw VxFailure.changed }
        guard try await matrix.checkedPair(roomID:target.roomID) == target else { throw VxFailure.changed }
        _ = try current(account.id)
        if old == nil { try store.write(result.continuity,key:"trust/"+target.peer,session:account) }
        return result
    }
    func logFor(_ target: VxMatrixPair) async throws -> VxLog {
        let account = try current()
        guard !account.conflict else { throw VxLog.Issue.conflict }
        let log: VxLog
        if let cache = cachedLog, (0..<60_000).contains(vxNow()-cache.time),
           cache.value.current(at:vxNow()/1000) {
            log = cache.value
        } else {
            let response = try await VxHTTP.fetch("POST",VxHTTP.log+"log")
            var state = try current(account.id)
            log = try VxLog(response:response,previous:state.logCheckpoint)
            state.logCheckpoint = log.checkpoint
            try update(state)
            cachedLog = (vxNow(),log)
            logSize = log.count
        }
        try log.requireCurrent(target.owner,master:target.ownerKey)
        try log.requireCurrent(target.peer,master:target.peerKey)
        return log
    }
    func recordLogConflict() { conflict() }
    private func conflict() {
        cachedLog = nil
        lockedOut = true
        clearInvites()
        if var account = live { account.conflict = true; try? update(account) }
        calls.reset()
    }
    func checkEpoch(_ epoch: UUID, _ account: VxSession) throws {
        guard epoch == selectedScope, !lockedOut, ready, selected != nil, !Task.isCancelled else { throw VxFailure.changed }
        if let link, !matrix.isOpen(pair:link) { throw VxFailure.changed }
        if maximumRequested, let room = selected {
            if let chat { try requireMaximum(room, chat) }
            else { try requireMaximum(room, try savedRoom(room.id)) }
        }
        _ = try current(account.id)
    }
    func leave() {
        selectedScope = UUID()
        matrix.closeRoom()
        selected = nil
        chat = nil
        link = nil
        paused = nil
        capturedEvents.removeAll()
        lastPoll = 0
    }
    func choose(_ room: VxMatrixRoom) async throws {
        guard ready, !pumping, !blocked.contains(room.peer), !room.invited else { throw VxFailure.access }
        if maximumRequested { try requireMaximum(room, try savedRoom(room.id)) }
        leave()
        selected = room
        await sync()
    }
    func setBlock(_ peer: String, _ block: Bool) throws {
        let account = try current()
        var list = blocked
        if block { list.insert(peer) } else { list.remove(peer) }
        try store.write(list,key:"blocked",session:account)
        blocked = list
        if block { clearInvites() }
        if block && selected?.peer == peer { calls.reset(); leave(); configureCalls(account) }
    }
    private func save(_ state: VxConversation, account: VxSession) throws {
        guard live?.id == account.id, state.pair.owner == account.userID, selected?.id == state.pair.room else { throw VxFailure.changed }
        try store.write(state,key:"room/"+state.pair.room,session:account)
        chat = state
    }
    func confirm(_ reviewed: VxMatrixPair) async throws {
        guard permits(.confirmContact) else { throw VxFailure.access }
        let account = try current(), epoch = selectedScope
        try await claim(epoch,account)
        defer { delivering = false }
        guard link == reviewed, paused == nil, !blocked.contains(reviewed.peer),
              var state = chat else { throw VxFailure.changed }
        do {
            // Bind the code the user saw to this room and device pair. Never
            // use a previous log snapshot to approve a first comparison.
            cachedLog = nil
            let log = try await logFor(reviewed)
            if let note = state.box.peerCheckpoint { try log.compare(note) }
            try checkEpoch(epoch,account)
            let currentPair = try await signedDirectory(reviewed)
            try checkEpoch(epoch,account)
            guard currentPair == state.pair else { throw VxFailure.changed }
            try await matrix.confirmComparison(pair:reviewed)
            try checkEpoch(epoch,account)
            guard link == reviewed, chat?.pair == currentPair, paused == nil,
                  !blocked.contains(reviewed.peer) else { throw VxFailure.changed }
            guard log.current(at:vxNow()/1000) else { throw VxLog.Issue.stale }
            try state.recordComparison(for:currentPair)
            try save(state,account:account)
            lastPoll = 0
        } catch {
            if case VxLog.Issue.conflict = error { conflict() }
            throw error
        }
    }

    private func configureCalls(_ account: VxSession) {
        guard !maximumRequested else { calls.reset(); return }
        let accountID = account.id
        calls.configure(userID:account.userID,connection:CallConnection(
            request:{ [weak self] method,path,body in
                guard let self, self.live?.id == accountID else { throw VxFailure.access }
                return try await self.request(method,path,body,true)
            },verified:{ [weak self] room,peer in
                guard let self, self.active, self.ready, !self.lockedOut, self.paused == nil, let link = self.link, link.roomID == room, link.peer == peer,
                      self.live?.id == accountID, self.chat?.verified == true else { return false }
                do {
                    let result = try await self.signedDirectory(link)
                    return self.live?.id == accountID && self.active && self.ready && !self.lockedOut
                        && self.paused == nil && !self.blocked.contains(peer) && self.chat?.verified == true
                        && self.chat?.pair == result && self.link == link
                } catch { return false }
            },send:{ [weak self] room,content in
                guard let self, self.live?.id == accountID else { throw VxFailure.access }
                try await self.sendCall(room,content)
            },hardened:{ [weak self] in self?.entitlementCurrent == true },
            localCheck:{ [weak self] room,peer in
                guard let self, self.live?.id == accountID, self.active, self.ready, !self.lockedOut,
                      self.paused == nil, let link = self.link, link.roomID == room, link.peer == peer, self.chat?.verified == true,
                      self.chat?.pair.room == room, !self.blocked.contains(peer) else { return false }
                return true
            }))
    }
    func mediaTransport() throws -> (String,String,Data?,String) async throws -> Data {
        guard permits(.attachment) else { throw VxFailure.access }
        let epoch = selectedScope, account = try current()
        guard let selectedPair = chat?.pair, chat?.verified == true, paused == nil,
              link?.roomID == selectedPair.room else { throw VxFailure.changed }
        return { [weak self] method,path,body,type in
            guard let self else { throw VxFailure.access }
            try self.checkEpoch(epoch,account)
            guard self.chat?.verified == true, self.chat?.pair == selectedPair,
                  self.paused == nil, !self.blocked.contains(selectedPair.peer) else { throw VxFailure.changed }
            guard path.hasPrefix("/_matrix/client/v1/media/download/") || path == "/_matrix/media/v3/upload" else { throw VxFailure.invalid }
            let result = try await self.request(method,path,body,true,type:type)
            try self.checkEpoch(epoch,account)
            guard self.chat?.verified == true, self.chat?.pair == selectedPair,
                  self.paused == nil, !self.blocked.contains(selectedPair.peer) else { throw VxFailure.changed }
            return result
        }
    }
}
extension VxMessenger {
    private func synchronize(_ account: VxSession, _ room: VxMatrixRoom, _ epoch: UUID) async throws {
        if maximumRequested { try checkEpoch(epoch, account) }
        let target: VxMatrixPair
        // A recovery or connectivity change can close the SDK timeline while
        // the user is still viewing the room. Reattach before resuming mail.
        let prior = link
        let reopening = prior.map { !matrix.isOpen(pair:$0) } ?? true
        if reopening { target = try await matrix.open(roomID:room.id) }
        else { target = try await matrix.checkedPair(roomID:room.id) }
        if let prior, prior != target { throw VxFailure.changed }
        try checkEpoch(epoch,account)
        guard target.peer == room.peer, !blocked.contains(target.peer) else { throw VxFailure.changed }
        var state: VxConversation
        let log = try await logFor(target)
        if let loaded = chat {
            if reopening || paused != nil {
                guard try await signedDirectory(target) == loaded.pair else { throw VxFailure.changed }
                try checkEpoch(epoch,account)
            }
            state = loaded
            if let note = state.box.peerCheckpoint { try log.compare(note) }
        } else {
            let checked = try await signedDirectory(target)
            try checkEpoch(epoch,account)
            if let saved = try store.load(VxConversation.self,key:"room/"+room.id,session:account) {
                guard saved.pair == checked else { throw VxFailure.changed }
                if let note = saved.box.peerCheckpoint { try log.compare(note) }
                state = saved
            } else {
                guard permits(.newChat) else { throw VxFailure.access }
                state = try VxConversation(checked)
            }
            try requireMaximum(room, state)
            state.expire(vxNow())
            try save(state,account:account)
            link = target
        }
        try checkEpoch(epoch,account)
        // Setup may precede an older timeline snapshot during cold start.
        let incoming = capturedEvents.filter { $0.pair == target && !state.events.contains($0.id) }
            .sorted { $0.timestamp < $1.timestamp }
        var deferred = [VxMatrixEvent]()
        for event in incoming {
            guard let packet = try? VxPacket.parse(event.content), packet.tag == state.pair.tag else { continue }
            if !state.ratchet.ready && ["mailbox","data"].contains(packet.kind) {
                deferred.append(event)
                continue
            }
            var candidate = state
            let invite: Data?
            do { invite = try candidate.consume(event,log:log) }
            catch VxLog.Issue.stale { throw VxLog.Issue.stale }
            catch VxLog.Issue.conflict { throw VxLog.Issue.conflict }
            catch VxFailure.changed { throw VxFailure.changed }
            catch VxFailure.waiting { deferred.append(event); continue }
            catch {
                if packet.kind == "mailbox", candidate.events.contains(event.id) {
                    try save(candidate,account:account)
                    throw VxFailure.changed
                }
                continue
            }
            try save(candidate,account:account)
            state = candidate
            if !maximumRequested, let invite, state.verified {
                _ = calls.offer(content:invite,roomID:room.id,sender:event.sender)
            }
        }
        capturedEvents = deferred
        for _ in 0..<3 {
            try checkEpoch(epoch,account)
            if state.ratchet.ready, !state.box.localReady(), state.ratchet.pending == nil {
                let payload = try state.box.provision()
                try save(state,account:account)
                _ = try await request("POST",VxHTTP.sealed+"provision",payload,true)
                try checkEpoch(epoch,account)
            }
            guard let next = try state.advance(log:log) else { break }
            try save(state,account:account)
            _ = try await matrix.send(pair:target,content:next.wire())
            try checkEpoch(epoch,account)
            try state.delivered(next)
            try save(state,account:account)
        }
        // Allow setup to proceed so the other client can display its code.
        // Hold personal mail and acknowledgements until comparison succeeds.
        guard state.verified, state.box.ready() else { return }
        guard log.current(at:vxNow()/1000) else { throw VxLog.Issue.stale }
        if let ack = state.pendingAck {
            _ = try await request("POST",VxHTTP.sealed+"ack",ack,true)
            try checkEpoch(epoch,account)
            state.pendingAck = nil
            try save(state,account:account)
        }
        if let payload = try state.box.poll() {
            let response = try await request("POST",VxHTTP.sealed+"poll",payload,true)
            try checkEpoch(epoch,account)
            try state.received(response,request:payload,log:log,now:vxNow())
            if let ack = state.pendingAck {
                try save(state,account:account)
                _ = try await request("POST",VxHTTP.sealed+"ack",ack,true)
                try checkEpoch(epoch,account)
                state.pendingAck = nil
                try save(state,account:account)
            }
        }
    }
    func sync() async {
        guard !pumping, !delivering, ready, let room = selected, let account = try? current() else { return }
        let epoch = selectedScope
        pumping = true
        defer { pumping = false; lastPoll = vxNow() }
        do {
            try await synchronize(account,room,epoch)
            try checkEpoch(epoch,account)
            paused = nil
        } catch {
            if epoch == selectedScope {
                if case VxLog.Issue.conflict = error { conflict() }
                if case VxLog.Issue.stale = error { cachedLog = nil }
                if maximumRequested {
                    leave()
                    notice = explain(error)
                } else { paused = explain(error) }
            }
        }
    }
    private func claim(_ epoch: UUID, _ account: VxSession) async throws {
        for _ in 0..<150 {
            try checkEpoch(epoch,account)
            if !pumping && !delivering { delivering = true; return }
            try await Task.sleep(nanoseconds:100_000_000)
        }
        throw VxFailure.busy
    }
    func setPersonalTimer(_ value: Int64, roomID: String) async throws {
        let account = try current(), epoch = selectedScope
        try await claim(epoch,account)
        defer { delivering = false }
        guard selected?.id == roomID, var state = chat, state.pair.room == roomID,
              paused == nil, state.pendingLine == nil else { throw VxFailure.changed }
        try state.chooseTimer(value)
        try save(state,account:account)
    }
    func sendText(_ text: String, timer: Int64 = 0) async throws {
        guard text.utf8.count <= 4096 else { throw VxFailure.size }
        try await deliver(text:text,timer:timer)
    }
    private func onceTransport() throws -> StudioTransport {
        guard permits(.attachment) else { throw VxFailure.access }
        let epoch = selectedScope, account = try current()
        let media = try mediaTransport()
        return { [weak self] method,path,body,type in
            guard let self else { throw VxFailure.access }
            try self.checkEpoch(epoch,account)
            if path != StudioOnce.path {
                guard method == "GET" else { throw VxFailure.invalid }
                return try await media(method,path,body,type)
            }
            guard method == "POST", type == "application/json", let body, body.count <= 512,
                  self.calls.stage == .idle, self.paused == nil else { throw VxFailure.changed }
            let response = try await self.request(method,path,body,true,type:type)
            try self.checkEpoch(epoch,account)
            return response
        }
    }
    func openOnce(_ row: VxLine, roomID: String) async throws -> (bytes: Data, mime: String) {
        guard permits(.attachment) else { throw VxFailure.access }
        let account = try current(), epoch = selectedScope
        try await claim(epoch,account)
        defer { delivering = false }
        guard let target = link, target.roomID == roomID, var state = chat, state.verified,
              state.pair.room == roomID, !row.own, row.expires == .max, row.at <= vxNow(),
              state.receipts.contains(row), !blocked.contains(target.peer), paused == nil,
              calls.stage == .idle else { throw VxFailure.changed }
        let info = try StudioOnce.info(row.body,server:VxHTTP.host)
        guard try await signedDirectory(target) == state.pair else { throw VxFailure.changed }
        try checkEpoch(epoch,account)
        let opened = StudioOnceReceipts(directory:try store.directory(account))
        let transport = try onceTransport()
        do {
            let decoded = try await StudioOnce.open(row,room:roomID,account:account.userID,server:VxHTTP.host,
                receipts:opened,transport:transport,stillCurrent:{ [weak self] in
                    guard let self else { return false }
                    try self.checkEpoch(epoch,account)
                    guard try await self.matrix.checkedPair(roomID:roomID) == target else { return false }
                    try self.checkEpoch(epoch,account)
                    return self.link == target && self.chat?.pair == state.pair && self.paused == nil
                        && !self.blocked.contains(target.peer) && self.calls.stage == .idle
                        && self.chat?.receipts.contains(row) == true && vxNow() >= row.at
                })
            try checkEpoch(epoch,account)
            guard calls.stage == .idle, paused == nil, link == target, !blocked.contains(target.peer),
                  try opened.contains(room:roomID,event:row.id) else { throw VxFailure.changed }
            try state.finishOpening(row)
            try save(state,account:account)
            return (decoded,info.mime)
        } catch {
            // Even if playback fails, a consumed ticket must never be offered again.
            if (try? checkEpoch(epoch,account)) != nil, (try? opened.contains(room:roomID,event:row.id)) == true,
               var stored = chat, (try? stored.finishOpening(row)) != nil {
                try? save(stored,account:account)
            }
            throw error
        }
    }
    func sendAttachment(_ output: StudioOutput, timer: Int64, once: Bool = false) async throws {
        guard permits(.attachment) else { throw VxFailure.access }
        guard calls.stage == .idle, !output.requiresHardened || entitlementCurrent else { throw VxFailure.receipt }
        if output.mimeType == "text/plain" {
            guard !once, timer == 0, output.requiresHardened, entitlementCurrent, let text = String(data:output.data,encoding:.utf8) else { throw VxFailure.invalid }
            try await deliver(text:text, courier:true)
        } else { try await deliver(timer:timer,media:output,once:once) }
    }
    func discardPending() throws {
        guard !delivering, !pumping, var state = chat else { throw VxFailure.busy }
        state.discardPending()
        try save(state,account:current())
    }
    func retryDelivery() async throws {
        guard permits(.retry) else { throw VxFailure.access }
        try await deliver()
    }
    private func deliver(text: String? = nil, timer: Int64 = 0, media: StudioOutput? = nil, courier: Bool = false, once: Bool = false) async throws {
        guard !maximumRequested || (permits(.text) && text != nil && media == nil && !once && !courier) else { throw VxFailure.access }
        let account = try current(), epoch = selectedScope
        try await claim(epoch,account)
        defer { delivering = false }
        guard let target = link, var state = chat, state.verified, paused == nil,
              !blocked.contains(target.peer) else { throw VxFailure.waiting }
        do {
            guard try await signedDirectory(target) == state.pair else { throw VxFailure.changed }
            let log = try await logFor(target)
            if let note = state.box.peerCheckpoint { try log.compare(note) }
            let reference = try await matrix.timerReference(roomID:target.roomID)
            try checkEpoch(epoch,account)
            let duration = try state.effectiveTimer(timer,reference:reference)
            state.expire(vxNow())
            if text != nil || media != nil {
                guard state.canSend else { throw VxFailure.waiting }
                let content: Data
                if let text {
                    if courier {
                        guard duration == 0, calls.stage == .idle, entitlementCurrent else { throw VxFailure.receipt }
                        content = try VCipherTransfer.chatContent(text)
                    } else { content = try VxConversation.text(text,timer:duration) }
                } else if let media {
                    guard calls.stage == .idle, !media.requiresHardened || entitlementCurrent else { throw VxFailure.unsupported }
                    let grant: String?
                    if once {
                        guard media.allowsOnce, duration == 0 else { throw VxFailure.unsupported }
                        grant = try await StudioOnce.epoch(transport:onceTransport())
                        try checkEpoch(epoch,account)
                    } else { grant = nil }
                    let uploaded = try await StudioAttachment.upload(media,server:VxHTTP.host,transport:mediaTransport())
                    if let grant {
                        content = try StudioOnce.wrap(uploaded,epoch:grant,server:VxHTTP.host,timer:duration)
                    } else {
                        content = duration == 0 ? uploaded : try StudioTimed.wrap(uploaded,duration:duration,server:VxHTTP.host)
                    }
                    guard try await matrix.timerReference(roomID:target.roomID) == reference,
                          try await signedDirectory(target) == state.pair, calls.stage == .idle,
                          !media.requiresHardened || entitlementCurrent else { throw VxFailure.changed }
                } else { throw VxFailure.invalid }
                try checkEpoch(epoch,account)
                try state.queue(content,checkpoint:log.checkpoint,requiresHardened:courier || media?.requiresHardened == true)
                try save(state,account:account)
            }
            guard let message = state.box.pending(), let line = state.pendingLine, message.eventID == line.id,
                  duration == 0 || line.expires - line.at <= duration else { throw VxFailure.changed }
            try log.compare(message.checkpoint)
            guard try await matrix.checkedPair(roomID:target.roomID) == target,
                  try await matrix.timerReference(roomID:target.roomID) == reference else { throw VxFailure.changed }
            try checkEpoch(epoch,account)
            try state.checkPendingAccess(entitlementCurrent)
            guard vxNow() < message.validUntil else { throw VxFailure.expired }
            guard log.current(at:vxNow()/1000) else { throw VxLog.Issue.stale }
            try await VxHTTP.deposit(message.body)
            try checkEpoch(epoch,account)
            try state.submitted(message,at:vxNow())
            try save(state,account:account)
        } catch {
            if maximumRequested && epoch == selectedScope { leave() }
            if case VxLog.Issue.conflict = error { conflict() }
            throw error
        }
    }
    private func sendCall(_ room: String, _ content: Data) async throws {
        guard permits(.call) else { throw VxFailure.access }
        let account = try current(), epoch = selectedScope
        try await claim(epoch,account)
        defer { delivering = false }
        guard channelReady, let target = link, room == target.roomID, var state = chat, state.verified,
              try await signedDirectory(target) == state.pair else { throw VxFailure.changed }
        let log = try await logFor(target)
        if let note = state.box.peerCheckpoint { try log.compare(note) }
        try checkEpoch(epoch,account)
        let invite = try CallInvitation.parse(content:content,roomID:room,sender:account.userID,userID:target.peer)
        let packet = try state.ratchet.seal(content,expires:invite.expires)
        try save(state,account:account)
        do {
            _ = try await matrix.send(pair:target,content:packet.wire())
            try checkEpoch(epoch,account)
            try state.delivered(packet)
            try save(state,account:account)
        } catch {
            if epoch == selectedScope {
                state.ratchet.abandonCall()
                try save(state,account:account)
            }
            throw error
        }
    }
}
extension VxMessenger {
    func readDay() throws -> Data? {
        try store.load(Data.self,key:"my-day",session:current())
    }
    func writeDay(_ data: Data) throws {
        guard data.count <= 4*1024*1024 else { throw VxFailure.size }
        try store.write(data,key:"my-day",session:current())
    }
}
