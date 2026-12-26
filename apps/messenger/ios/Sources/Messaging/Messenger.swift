// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import Combine

@MainActor final class VxMessenger: ObservableObject {
    let matrix = VxMatrixTransport()
    let calls = CallCoordinator()
    let conference = PrivateConferenceCoordinator()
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
    @Published private(set) var forwarding: VxForwardIntent?
    @Published private var drafts = VxTextDrafts()
    @Published private var draftTarget: VxScheduleTarget?
    private var draftTimersChecked: Int?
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
    private var maximumDeviceCheck: Task<Void, Never>?
    private weak var maximumDevice: DeviceProtection?
    private var scope = UUID()
    private var selectedScope = UUID()
    private var scheduleCheck: Int64 = 0
    private var lastDeferredRoom: String?
    private var scheduleCleanup: Int64 = 0
    private var schedulePanel: UUID?
    private var pumping = false
    private var capturedEvents = [VxMatrixEvent]()
    private var cachedLog: (time: Int64, value: VxLog)?
    private var lastSync: Int64 = 0
    private var lastAccess: Int64 = 0
    private var lastPoll: Int64 = 0
    private var dismissed = false
    @Published private(set) var groupBook: VxRosterBook?
    @Published private(set) var groupContacts = [VxMatrixRoom]()
    @Published private(set) var groupSyncing = false
    @Published private(set) var groupWarning: String?
    private var groupPosition = 0
    private var groupSession = UUID()
    private var inboxSweep = VxInboxSweep()
    @Published private(set) var inboxRevision = UUID()
    private var groupMutation = false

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
    var inboxSession: UUID? { (try? current())?.id }
    func inboxMarks() throws -> VxInboxMarks {
        let account = try current()
        let value = try store.load(VxInboxMarks.self,key:VxInboxMarks.key,session:account)
            ?? VxInboxMarks(session:account.id)
        try value.validate(account.id)
        return value
    }
    func changeInboxMark(_ action: VxInboxMarks.Action, room: VxMatrixRoom,
                         replacing previous: VxInboxMarks) throws -> VxInboxMarks {
        let account = try current(previous.session)
        guard !maximumRequested, !lockedOut, ready, matrix.rooms.contains(room),
              !blocked.contains(room.peer), try inboxMarks() == previous else { throw VxFailure.changed }
        var revised = previous
        try revised.toggle(action,room:room)
        try store.write(revised,key:VxInboxMarks.key,session:account)
        return revised
    }
    func takingIncoming(_ event: VxMatrixEvent) async throws {
        guard !maximumRequested, permits(.call) else { throw VxFailure.access }
        guard !busy, !pumping, !delivering, !calls.visible, !conference.busy, ready, !lockedOut,
              !blocked.contains(event.sender), event.sender == event.pair.peer, event.pair.owner == userID,
              let room = matrix.rooms.first(where: {
                  $0.id == event.pair.roomID && $0.peer == event.sender && $0.trusted && !$0.invited
              }) else { throw VxFailure.access }
        _ = try current()
        forwarding = nil
        leave()
        selected = room
        capturedEvents = [event]
        await sync()
    }
    func visibility(_ visible: Bool) {
        if active == visible { return }
        active = visible
        matrix.watchForeground(visible)
        if !visible { forwarding = nil; clearInvites(); forgetGroups(); clearMaximumChecks() }
        if !visible { clearDrafts() }
        if visible {
            if let live { configureCalls(live) }
        } else {
            conference.stop()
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
            if wanted {
                vguardUpdatesFor = nil
                forwarding = nil
                clearDrafts()
                ProtectionNotices.clearAll()
            }
            maximumRequested = wanted
            forgetGroups()
            clearMaximumChecks()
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
        active && !busy && !delivering && !pumping && selected == nil && calls.stage == .idle &&
            !groupSyncing && !groupMutation && !conference.busy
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

    private func clearMaximumChecks() {
        maximumDeviceCheck?.cancel()
        maximumDeviceCheck = nil
        maximumNetwork = nil
    }

    // Only check this account, only while visible. No device lists, names or
    // addresses go to storage or the UI. Recheck the run after every await.
    func checkMaximumDevice(retry: Bool = false) {
        let now = ProcessInfo.processInfo.systemUptime
        guard let protection = maximumDevice, let expected = maximumScope(protection),
              var check = maximumNetwork, check.routeStatus(scope: expected, time: now) == .text,
              VGuardPhone.directNow(), let pending = check.linked.begin(at: now, retry: retry) else { return }
        let run = check.run
        maximumNetwork = check
        maximumDeviceCheck?.cancel()
        maximumDeviceCheck = Task { @MainActor [weak self, weak protection] in
            guard let self, let protection, !Task.isCancelled, self.maximumScope(protection) == expected,
                  self.maximumNetwork?.run == run, self.maximumNetwork?.linked.pending == pending else { return }
            let response = try? await self.request("GET", "/_matrix/client/v3/devices", nil, true)
            guard !Task.isCancelled, self.maximumScope(protection) == expected,
                  var active = self.maximumNetwork, active.run == run else { return }
            let received = ProcessInfo.processInfo.systemUptime
            let validRoute = active.routeStatus(scope: expected, time: received) == .text && VGuardPhone.directNow()
            let result = VGuardLinkedDevice.Outcome.inspect(validRoute ? response : nil, current: self.deviceID)
            guard active.linked.finish(pending, outcome: result, at: received) else { return }
            self.maximumNetwork = active
            if !self.maximumReady {
                self.clearInvites()
                self.calls.reset()
                if self.selected != nil { self.leave() }
            }
        }
    }

    func watchMaximum(_ expected: VGuardScope?, protection: DeviceProtection) async {
        guard !Task.isCancelled, expected == maximumScope(protection) else { return }
        guard let expected else {
            clearMaximumChecks()
            if maximumRequested && selected != nil { leave() }
            return
        }
        clearMaximumChecks()
        let fresh = VGuardMaximum(grant: expected)
        maximumNetwork = fresh
        defer {
            if maximumNetwork?.run == fresh.run {
                clearMaximumChecks()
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
                if changed {
                    self.maximumDeviceCheck?.cancel()
                    self.clearInvites()
                    self.calls.reset()
                }
                self.checkMaximumDevice()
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
        forgetGroups()
        calls.reset()
        leave()
        connected = false
        await matrix.disconnect()
        try await connect()
    }
    private func clearMedia() throws {
        clearLegacyVoicePreferences()
        let media = FileManager.default.temporaryDirectory.appendingPathComponent("Studio")
        if FileManager.default.fileExists(atPath:media.path) { try FileManager.default.removeItem(at:media) }
    }
    func purgeAccountData() async throws {
        try await purge()
        try OfflineVaultStore().erase()
    }
    private func purge() async throws {
        forwarding = nil
        clearDrafts()
        clearInvites()
        forgetGroups()
        guard let account = live ?? (try? store.read()) else {
            guard try store.read() == nil else { throw VxFailure.storage }
            try store.finishRemoval()
            try clearMedia()
            started = true
            return
        }
        scope = UUID()
        conference.stop()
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
        forgetGroups()
        guard let account = live else { return }
        conference.stop()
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
        if let forwarding, !unlocked || !interactionsAvailable || !forwarding.current(clock) {
            self.forwarding = nil
        }
        if !drafts.isEmpty || draftTarget != nil {
            if unlocked && draftsAllowed, let live {
                if !drafts.isEmpty {
                    drafts.prune(session:live.id,rooms:matrix.rooms,blocked:blocked,now:ProcessInfo.processInfo.systemUptime)
                }
            } else { clearDrafts() }
        }
        if maximumRequested && selected != nil && !maximumReady { leave() }
        if var c = chat, !pumping, !delivering, c.pendingExpired(clock) || c.receipts.contains(where:{ $0.expires <= clock }) {
            c.expire(clock)
            if let live {
                do { try save(c,account:live) } catch { leave() }
            }
        }
        guard unlocked, active, !busy, let account = live else { return }
        if !maximumRequested, !lockedOut, !delivering, clock >= scheduleCleanup { cleanSchedule(account,now:clock) }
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
            } catch { if matrix.authRejected { forgetGroups(); calls.reset(); leave() } }
        }
        if ready, selected != nil, !pumping, !delivering,
           (!capturedEvents.isEmpty || clock-lastPoll >= (chat?.canSend == true ? 4000 : 3000)) {
            await sync()
        }
        if unlocked && !maximumRequested { await sendDueText() }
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
        clearDrafts()
        lockedOut = true
        forgetGroups()
        clearInvites()
        if var account = live { account.conflict = true; try? update(account) }
        conference.stop()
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
        // A restricted call belongs to one verified, open direct chat. Tear
        // down media even when the overlay is still waiting for an answer.
        if maximumRequested { calls.reset() }
        draftTarget = nil
        draftTimersChecked = nil
        groupSession = UUID()
        selectedScope = UUID()
        schedulePanel = nil
        lastDeferredRoom = nil
        scheduleCheck = 0
        scheduleCleanup = 0
        matrix.closeRoom()
        selected = nil
        chat = nil
        link = nil
        paused = nil
        capturedEvents.removeAll()
        lastPoll = 0
    }
    func choose(_ room: VxMatrixRoom) async throws {
        guard ready, !pumping, !conference.busy, !blocked.contains(room.peer), !room.invited else { throw VxFailure.access }
        if maximumRequested { try requireMaximum(room, try savedRoom(room.id)) }
        leave()
        selected = room
        if maximumRequested, let live { configureCalls(live) }
        await sync()
    }
    func setBlock(_ peer: String, _ block: Bool) throws {
        let account = try current()
        var list = blocked
        if !block && blocked.contains(peer) {
            // An old draft must never silently reactivate upon unblock.
            try holdSchedules(account,where:{ $0.target.pair.peer == peer })
        }
        if block { list.insert(peer) } else { list.remove(peer) }
        try store.write(list,key:"blocked",session:account)
        blocked = list
        forgetGroups()
        if block {
            forwarding = nil
            for room in matrix.rooms where room.peer == peer { drafts.discard(room.id) }
            clearInvites()
            try? holdSchedules(account,where:{ $0.target.pair.peer == peer })
        }
        if block && selected?.peer == peer { conference.stop(); calls.reset(); leave(); configureCalls(account) }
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

    // Recheck on every signal and media permission decision. Merely having
    // enabled Maximum earlier is never sufficient to keep a call alive.
    private var callRouteAllowed: Bool {
        guard permits(.call) else { return false }
        if !maximumRequested { return true }
        guard let room = selected, let pair = chat?.pair, let link,
              active, ready, !lockedOut, paused == nil, matrix.isOpen(pair:link),
              room.id == pair.room, room.peer == pair.peer, pair.owner == userID,
              room.id == link.roomID, link.peer == room.peer, !blocked.contains(room.peer),
              matrix.rooms.contains(where: {
                  $0.id == room.id && $0.peer == room.peer && $0.trusted && !$0.invited
              }) else { return false }
        return VGuardPhone.directNow()
    }

    private func configureCalls(_ account: VxSession) {
        let accountID = account.id
        calls.configure(userID:account.userID,preferences:{ [weak self] verify in
            guard let self, self.live?.id == accountID else { throw VxFailure.access }
            return try self.voicePreferences(verify:verify)
        },connection:CallConnection(
            request:{ [weak self] method,path,body in
                guard let self, self.live?.id == accountID, self.callRouteAllowed else { throw VxFailure.access }
                let epoch = self.selectedScope
                let reply = try await self.request(method,path,body,true)
                guard self.selectedScope == epoch, self.callRouteAllowed else { throw VxFailure.access }
                return reply
            },verified:{ [weak self] room,peer in
                guard let self, self.callRouteAllowed, self.active, self.ready, !self.lockedOut, self.paused == nil, let link = self.link, link.roomID == room, link.peer == peer,
                      self.live?.id == accountID, self.chat?.verified == true else { return false }
                do {
                    let epoch = self.selectedScope
                    let result = try await self.signedDirectory(link)
                    let log = try await self.logFor(link)
                    if let note = self.chat?.box.peerCheckpoint { try log.compare(note) }
                    return self.live?.id == accountID && self.active && self.ready && !self.lockedOut && self.callRouteAllowed
                        && self.selectedScope == epoch && log.current(at:vxNow()/1000)
                        && self.paused == nil && !self.blocked.contains(peer) && self.chat?.verified == true
                        && self.chat?.pair == result && self.link == link
                } catch {
                    if case VxLog.Issue.conflict = error, self.live?.id == accountID { self.recordLogConflict() }
                    return false
                }
            },send:{ [weak self] room,content in
                guard let self, self.live?.id == accountID else { throw VxFailure.access }
                try await self.sendCall(room,content)
            },hardened:{ [weak self] in self?.entitlementCurrent == true },
            localCheck:{ [weak self] room,peer in
                guard let self, self.live?.id == accountID, self.callRouteAllowed, self.active, self.ready, !self.lockedOut,
                      self.paused == nil, let link = self.link, link.roomID == room, link.peer == peer, self.chat?.verified == true,
                      self.chat?.pair.room == room, !self.blocked.contains(peer) else { return false }
                return true
            },notifyEnd:{ [weak self] notice in
                // Visibility may already be false. Only retire this account’s
                // existing invitation. No new media, signalling or retries.
                guard let self, let account = self.live, account.id == accountID,
                      !self.matrix.authRejected, self.callRouteAllowed else { return }
                _ = try? await VxHTTP.fetch("POST",VxHTTP.service+"call/end",notice.body,token:account.token)
            },requiresRelay:{ [weak self] in self?.maximumRequested != false }))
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
            if let invite, state.verified, callRouteAllowed {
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
            await refreshDraftTarget(epoch:epoch,account:account,room:room)
        } catch {
            if epoch == selectedScope {
                drafts.discard(room.id)
                draftTarget = nil
                draftTimersChecked = nil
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
        draftTimersChecked = nil
        draftTarget = nil
        if value > 0 { drafts.discard(roomID) }
        try holdSchedules(account,where:{ $0.target.pair.room == roomID && $0.target.personal != value })
        try save(state,account:account)
    }
    func sendText(_ text: String, timer: Int64 = 0, draftRevision: UUID? = nil) async throws {
        guard text.utf8.count <= 4096 else { throw VxFailure.size }
        // Pasting an encrypted package must not bypass the same restrictions
        // as attaching it from a tool, even when it fits ordinary text limits.
        if StudioCourier.recognizes(text) {
            guard timer == 0, !maximumRequested, permits(.attachment), calls.stage == .idle else { throw VxFailure.access }
            guard entitlementCurrent else { throw VxFailure.receipt }
            try await deliver(text:text, courier:true)
        } else { try await deliver(text:text,timer:timer,draftRevision:draftRevision) }
    }
    var interactionsAvailable: Bool {
        !maximumRequested && !lockedOut && active && ready && !conference.busy && calls.stage == .idle &&
            !UserDefaults.standard.bool(forKey:ProtectionReadPreference.key)
    }
    func sendInteraction(_ action: VxDirectAction, room: String) async throws {
        guard interactionsAvailable, channelReady, selected?.id == room, link?.roomID == room,
              chat?.pair.room == room else { throw VxFailure.changed }
        try await deliver(related:action)
    }
    func sendLocation(_ location: VxOutgoingPoint) async throws {
        guard interactionsAvailable, permits(.attachment), channelReady, chat?.pair == location.recipient,
              selected?.id == location.recipient.room, location.current() else { throw VxFailure.changed }
        try await deliver(location:location)
    }
    func cancelForward() { forwarding = nil }
    func beginForward(_ item: VxDirectItem, room: String) throws {
        let account = try current()
        guard interactionsAvailable, channelReady, !delivering, !busy, forwarding == nil,
              selected?.id == room, let chat, chat.pair.room == room, !blocked.contains(chat.pair.peer),
              item.row.canRespond else { throw VxFailure.changed }
        let intent = VxForwardIntent(session:account.id,source:chat.pair,id:item.id,revision:item.lastEdit,created:vxNow())
        _ = try intent.value(in:chat,now:vxNow())
        leave()
        forwarding = intent
    }
    func reviewForward(_ intent: VxForwardIntent, to recipient: VxPair) throws -> String {
        let account = try current(intent.session)
        guard interactionsAvailable, channelReady, intent == forwarding, recipient == chat?.pair,
              recipient.room == selected?.id, recipient.owner == account.userID, intent.source.owner == account.userID,
              recipient.room != intent.source.room, !blocked.contains(recipient.peer), !blocked.contains(intent.source.peer),
              matrix.rooms.contains(where:{ $0.id == intent.source.room && $0.peer == intent.source.peer &&
                  $0.trusted && !$0.invited }), let source = try savedRoom(intent.source.room)
        else { throw VxFailure.changed }
        return try intent.value(in:source,now:vxNow())
    }
    func sendForward(_ intent: VxForwardIntent, to recipient: VxPair, reviewed: String) async throws {
        guard try reviewForward(intent,to:recipient) == reviewed else { throw VxFailure.changed }
        try await deliver(text:reviewed,forward:intent)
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
        if output.isCourier {
            guard !once, timer == 0, output.requiresHardened, entitlementCurrent, let text = String(data:output.data,encoding:.utf8) else { throw VxFailure.invalid }
            try await deliver(text:text, courier:true)
        } else { try await deliver(timer:timer,media:output,once:once) }
    }
    func discardPending() throws {
        guard !delivering, !pumping, var state = chat, state.groupFlight == nil else { throw VxFailure.busy }
        state.discardPending()
        try save(state,account:current())
    }
    func retryDelivery() async throws {
        guard permits(.retry), chat?.pendingLine?.location == nil else { throw VxFailure.access }
        try await deliver()
    }
    private func deliver(text: String? = nil, timer: Int64 = 0, media: StudioOutput? = nil, courier: Bool = false,
                         once: Bool = false, scheduled: VxScheduledText? = nil, related: VxDirectAction? = nil,
                         forward: VxForwardIntent? = nil, location: VxOutgoingPoint? = nil,
                         draftRevision: UUID? = nil) async throws {
        guard !maximumRequested || (permits(.text) && text != nil && media == nil && !once && !courier &&
                                    scheduled == nil && related == nil && forward == nil && location == nil) else { throw VxFailure.access }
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
            if let scheduled {
                guard scheduled.target.sharedID == reference, scheduled.target.personal == (state.personalTimer ?? 0)
                else { throw VxFailure.changed }
            }
            let duration = try state.effectiveTimer(scheduled?.copyLimit ?? timer,reference:reference)
            if let draftRevision {
                guard duration == 0, let entry = textDraft(target.roomID), entry.id == draftRevision,
                      entry.text == text, entry.target.pair == state.pair, entry.target.sharedID == reference
                else { throw VxFailure.changed }
            }
            if let scheduled {
                try scheduleContext(target,panel:nil,epoch:epoch,account:account)
                let exact = try VxScheduleTarget.capture(state,account:account,link:target,reference:reference)
                guard let text, text == scheduled.body, media == nil, !courier, !once, timer == 0,
                      duration == scheduled.duration, scheduled.action(now:vxNow(),matching:exact) == .send
                else { throw VxFailure.changed }
            }
            state.expire(vxNow())
            if text != nil || media != nil || related != nil || location != nil {
                guard state.canSend else { throw VxFailure.waiting }
                let content: Data
                if let location {
                    guard interactionsAvailable, permits(.attachment), text == nil, media == nil, !once, !courier,
                          related == nil, scheduled == nil, forward == nil, location.recipient == state.pair,
                          location.current() else { throw VxFailure.changed }
                    content = try location.point.packet(timer:duration)
                } else if let related {
                    guard interactionsAvailable, text == nil, media == nil, !once, !courier, scheduled == nil,
                          forward == nil else { throw VxFailure.access }
                    content = try related.packet(in:state.receipts,timer:duration,now:vxNow())
                } else if let forward {
                    guard let text, media == nil, !once, !courier, scheduled == nil,
                          try reviewForward(forward,to:state.pair) == text else { throw VxFailure.changed }
                    content = try VxForwardIntent.packet(text,timer:duration)
                } else if let text {
                    if courier {
                        guard duration == 0, calls.stage == .idle, entitlementCurrent else { throw VxFailure.receipt }
                        content = try StudioCourier.chatContent(text)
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
                if scheduled == nil { try save(state,account:account) }
                // A durable pending packet already owns this exact revision.
                // Do not offer it again as a fresh draft after a disconnect.
                acceptedDraft(target.roomID,revision:draftRevision)
                if forward != nil { forwarding = nil }
            }
            guard let message = state.box.pending(), let line = state.pendingLine, message.eventID == line.id,
                  duration == 0 || line.expires - line.at <= duration else { throw VxFailure.changed }
            try log.compare(message.checkpoint)
            if scheduled != nil {
                guard try await signedDirectory(target) == state.pair else { throw VxFailure.changed }
            }
            guard try await matrix.checkedPair(roomID:target.roomID) == target,
                  try await matrix.timerReference(roomID:target.roomID) == reference else { throw VxFailure.changed }
            try checkEpoch(epoch,account)
            try state.checkPendingAccess(entitlementCurrent)
            if let control = try VxDirectAction.parse(line,vxObject(line.body)) {
                guard interactionsAvailable else { throw VxFailure.access }
                let limit = line.expires == .max ? 0 : line.expires-line.at
                _ = try control.packet(in:state.receipts,timer:limit,now:vxNow())
            }
            if line.forwarded && !interactionsAvailable { throw VxFailure.access }
            if let point = line.location {
                guard let location, location.recipient == state.pair, point == location.point,
                      interactionsAvailable, permits(.attachment), location.current() else { throw VxFailure.expired }
            } else if location != nil { throw VxFailure.changed }
            var reservation: VxScheduledText?
            if let scheduled {
                try scheduleContext(target,panel:nil,epoch:epoch,account:account)
                guard let latest = chat else { throw VxFailure.changed }
                let exact = try VxScheduleTarget.capture(latest,account:account,link:target,reference:reference)
                let advanced = try state.reservedScheduleState(message,expected:scheduled,now:vxNow())
                var list = try readSchedule(account)
                reservation = try list.reserve(scheduled,matching:exact,now:vxNow())
                try writeSchedule(list,account:account)
                try save(advanced,account:account)
                try scheduleContext(target,panel:nil,epoch:epoch,account:account)
                guard scheduled.action(now:vxNow(),matching:exact) == .send else { throw VxFailure.expired }
            }
            guard vxNow() < message.validUntil else { throw VxFailure.expired }
            guard log.current(at:vxNow()/1000) else { throw VxLog.Issue.stale }
            try await VxHTTP.deposit(message.body)
            try checkEpoch(epoch,account)
            try state.submitted(message,at:vxNow())
            try save(state,account:account)
            if let reservation {
                var list = try readSchedule(account)
                try list.cancel(reservation)
                try writeSchedule(list,account:account)
            }
        } catch {
            if maximumRequested && epoch == selectedScope { leave() }
            if case VxLog.Issue.conflict = error { conflict() }
            throw error
        }
    }
    private func sendCall(_ room: String, _ content: Data) async throws {
        guard callRouteAllowed else { throw VxFailure.access }
        let account = try current(), epoch = selectedScope
        try await claim(epoch,account)
        defer { delivering = false }
        guard channelReady, let target = link, room == target.roomID, var state = chat, state.verified,
              try await signedDirectory(target) == state.pair else { throw VxFailure.changed }
        let log = try await logFor(target)
        if let note = state.box.peerCheckpoint { try log.compare(note) }
        try checkEpoch(epoch,account)
        let invite = try CallInvitation.parse(content:content,roomID:room,sender:account.userID,userID:target.peer)
        guard callRouteAllowed, log.current(at:vxNow()/1000) else { throw VxFailure.access }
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
// These two keys were device-wide. Do not infer which account chose them.
// Ask for fresh recording choices and remove the old keys after save or erase.
extension VxMessenger {
    private static let legacyVoices = ["studio.note.voice","studio.video.voice"]

    private func clearLegacyVoicePreferences() {
        for key in Self.legacyVoices { UserDefaults.standard.removeObject(forKey:key) }
    }

    var voiceAccount: UUID? { (try? current())?.id }

    private func checkedVoiceAccount(_ id: UUID? = nil) throws -> VxSession {
        let account = try current(id)
        guard let saved = try store.read(), saved.id == account.id,
              saved.voicePreferences == account.voicePreferences else { throw VoicePreferenceIssue.unavailable }
        return account
    }

    // Re-read the keychain at review and capture. While a call is running the
    // foreground checks use the live session, avoiding repeated Keychain I/O.
    func voicePreferences(verify: Bool = true) throws -> VoicePreferences {
        let account = try verify ? checkedVoiceAccount() : current()
        let legacy = account.voicePreferences == nil &&
            Self.legacyVoices.contains { UserDefaults.standard.object(forKey:$0) != nil }
        return try VoicePreferences.read(account.voicePreferences,account:account.id,legacy:legacy)
    }

    func saveVoicePreferences(_ draft: VoicePreferences, replacing saved: VoicePreferences) throws {
        guard !calls.visible, !conference.busy, !busy else { throw VxFailure.busy }
        var account = try checkedVoiceAccount(draft.account)
        guard try voicePreferences(verify:false) == saved else { throw VoicePreferenceIssue.changed }
        account.voicePreferences = try draft.encoded(replacing:saved,entitled:entitlementCurrent)
        try update(account)
        clearLegacyVoicePreferences()
    }

    func resetUnreadableVoices(account id: UUID) throws {
        guard !calls.visible, !conference.busy, !busy else { throw VxFailure.busy }
        var account = try checkedVoiceAccount(id)
        guard account.voicePreferences != nil, (try? voicePreferences(verify:false)) == nil
        else { throw VoicePreferenceIssue.changed }
        let reset = VoicePreferences(account:id)
        account.voicePreferences = try reset.encoded(replacing:reset,entitled:false)
        try update(account)
        clearLegacyVoicePreferences()
    }
}

extension VxMessenger {
    func readDay() throws -> Data? {
        guard !maximumRequested else { throw VxFailure.access }
        return try store.load(Data.self,key:"my-day",session:current())
    }
    func writeDay(_ data: Data) throws {
        guard !maximumRequested else { throw VxFailure.access }
        guard data.count <= 4*1024*1024 else { throw VxFailure.size }
        try store.write(data,key:"my-day",session:current())
    }
}

// A private group is local to the account. The server receives independent
// deposits into established contact mailboxes, never the member list or title.
extension VxMessenger {
    var groupsAvailable: Bool {
        !maximumRequested && permits(.privateGroup) && active && ready && !lockedOut &&
            selected == nil && !calls.visible && !matrix.authRejected
    }

    var groups: [VxRoster] {
        guard groupsAvailable, groupBook?.owner == userID else { return [] }
        return groupBook?.groups(now:vxNow()) ?? []
    }

    func group(_ id: String) -> VxRoster? { groups.first { $0.id == id } }

    private func forgetGroups() {
        conference.stop()
        groupSession = UUID()
        groupBook = nil
        groupContacts = []
        groupPosition = 0
        groupWarning = nil
    }

    private func groupAccount(_ epoch: UUID, _ expected: UUID? = nil) throws -> VxSession {
        guard groupsAvailable, epoch == groupSession, !Task.isCancelled,
              !pumping, !delivering, !calls.visible else { throw VxFailure.changed }
        return try current(expected)
    }

    private func commitBook(_ draft: VxRosterBook, account: VxSession) throws {
        guard groupsAvailable, live?.id == account.id, draft.owner == account.userID else { throw VxFailure.changed }
        if groupBook != draft {
            try store.write(draft,key:"private-groups-v3",session:account)
            groupBook = draft
        }
    }

    private func groupRooms(_ account: VxSession) throws -> [VxMatrixRoom] {
        let contacts = matrix.rooms.filter { $0.trusted && !$0.invited && !blocked.contains($0.peer) }
        let unique = Dictionary(grouping:contacts,by: { $0.peer })
        return try contacts.filter { room in
            guard unique[room.peer]?.count == 1,
                  let state = try savedRoom(room.id) else { return false }
            return state.verified && state.pair.owner == account.userID && state.pair.room == room.id &&
                state.pair.peer == room.peer && state.ratchet.ready && state.box.ready()
        }
    }

    func loadGroups() throws {
        let account = try groupAccount(groupSession)
        var draft = try groupBook ?? store.load(VxRosterBook.self,key:"private-groups-v3",session:account)
            ?? VxRosterBook(owner:account.userID)
        guard draft.owner == account.userID else { throw VxFailure.changed }
        try draft.applyBlocks(blocked)
        try draft.prune()
        try commitBook(draft,account:account)
        let rooms = try groupRooms(account)
        if groupContacts != rooms { groupContacts = rooms }
    }

    func changeGroups(_ change: (inout VxRosterBook) throws -> Void) throws {
        guard !groupMutation else { throw VxFailure.busy }
        let account = try groupAccount(groupSession)
        guard var draft = groupBook else { throw VxFailure.waiting }
        try change(&draft)
        try commitBook(draft,account:account)
    }

    private func trustedGroupPair(_ room: VxMatrixRoom, account: VxSession, epoch: UUID) async throws -> VxMatrixPair {
        let target = try await matrix.checkedPair(roomID:room.id)
        guard room.peer == target.peer, account.userID == target.owner, !blocked.contains(room.peer),
              let state = try savedRoom(room.id), state.verified, state.box.ready(),
              try await signedDirectory(target) == state.pair else { throw VxFailure.changed }
        let log = try await logFor(target)
        if let note = state.box.peerCheckpoint { try log.compare(note) }
        _ = try groupAccount(epoch,account.id)
        return target
    }

    private func groupKeys(_ group: VxRoster, account: VxSession, epoch: UUID) async throws -> [String:String] {
        var keys = [String:String]()
        let contacts = try groupRooms(account)
        for peer in group.members where peer != account.userID {
            guard let room = contacts.first(where:{ $0.peer == peer }) else { throw VxFailure.waiting }
            let pair = try await trustedGroupPair(room,account:account,epoch:epoch)
            guard keys[account.userID] == nil || keys[account.userID] == pair.ownerKey else { throw VxFailure.changed }
            keys[account.userID] = pair.ownerKey
            keys[peer] = pair.peerKey
        }
        guard Set(keys.keys) == Set(group.members), Set(keys.values).count == keys.count,
              self.group(group.id)?.revision == group.revision else { throw VxFailure.changed }
        return keys
    }

    func postGroup(_ id: String, content: Data, expires: Int64, revision: Int64,
                   requiresHardened: Bool = false) async throws {
        // Allow an in-progress inbox poll to finish, then serialize the post.
        let epoch = groupSession
        for _ in 0..<200 where groupSyncing {
            try await Task.sleep(for:.milliseconds(100))
        }
        let account = try groupAccount(epoch)
        guard !groupSyncing, !groupMutation else { throw VxFailure.busy }
        groupMutation = true
        defer { groupMutation = false }
        guard let item = group(id), item.revision == revision, item.canPost(account.userID) else { throw VxFailure.changed }
        do {
            let keys = try await groupKeys(item,account:account,epoch:epoch)
            guard var draft = groupBook, self.group(id)?.revision == revision else { throw VxFailure.changed }
            let result = try draft.checkKeys(id,revision:revision,keys:keys)
            try commitBook(draft,account:account)
            guard !result.different else { throw VxFailure.changed }
            guard !requiresHardened || entitlementCurrent else { throw VxFailure.receipt }
            try draft.post(id,content:content,expires:expires,keys:keys,requiresHardened:requiresHardened)
            try commitBook(draft,account:account)
        } catch {
            if case VxLog.Issue.conflict = error { conflict() }
            throw error
        }
        // No retry of the logical message if a deposit cannot be confirmed.
        // Only the durable delivery queue may continue from this point.
        groupMutation = false
        await refreshGroups(focus:id)
    }

    func groupMedia(_ id: String, revision: Int64, message: String? = nil) throws -> StudioTransport {
        let epoch = groupSession, account = try groupAccount(epoch)
        return { [weak self] method,path,body,type in
            guard let self else { throw VxFailure.access }
            @MainActor func check() throws {
                _ = try self.groupAccount(epoch,account.id)
                guard let item = self.group(id), item.revision == revision, item.status == .joined,
                      !item.paused, !item.keyConflict else { throw VxFailure.changed }
                if let message {
                    guard method == "GET", path.hasPrefix("/_matrix/client/v1/media/download/"),
                          item.messages.contains(where:{ $0.id == message && $0.expires > vxNow() }) else { throw VxFailure.expired }
                } else {
                    guard method == "POST", path == "/_matrix/media/v3/upload", item.canPost(account.userID)
                    else { throw VxFailure.access }
                }
            }
            try check()
            let result = try await self.request(method,path,body,true,type:type)
            try check()
            return result
        }
    }

    // Commit the updated direct ratchet and retained inbox before consuming it.
    // Book replay protection covers a crash between the two encrypted writes.
    // Use the same directory, key log and authenticated mailbox as the
    // group screen. This refresh never starts an outgoing group delivery.
    func checkInbox(session: UUID) async -> String? {
        guard inboxSession == session, groupsAvailable, !busy, !groupSyncing, !groupMutation,
              !conference.busy, schedulePanel == nil, !Task.isCancelled else { return nil }
        let epoch = groupSession
        groupSyncing = true
        defer { groupSyncing = false }
        do {
            let account = try groupAccount(epoch,session)
            try loadGroups()
            let peers = inboxSweep.next(groupContacts,session:session,blocked:blocked,maximum:maximumRequested)
            guard !peers.isEmpty else { return "Open a chat and compare contact codes first." }
            var failed = false
            for room in peers {
                _ = try groupAccount(epoch,session)
                guard !conference.busy, !busy, schedulePanel == nil else { return nil }
                do { _ = try await pollGroups(room,epoch:epoch,account:account) }
                catch VxLog.Issue.conflict { throw VxLog.Issue.conflict }
                catch { failed = true }
            }
            _ = try groupAccount(epoch,session)
            if failed { return "Some chats could not be checked. Open them to review." }
            return peers.count < groupContacts.count ? "Four verified chats checked. Next check rotates through the rest." : "Verified chats checked."
        } catch {
            if case VxLog.Issue.conflict = error { conflict() }
            guard epoch == groupSession, inboxSession == session, !Task.isCancelled else { return nil }
            return explain(error)
        }
    }

    private func pollGroups(_ room: VxMatrixRoom, epoch: UUID, account: VxSession) async throws -> VxMatrixPair {
        let pair = try await trustedGroupPair(room,account:account,epoch:epoch)
        let log = try await logFor(pair)
        _ = try groupAccount(epoch,account.id)
        guard var state = try savedRoom(room.id), state.verified, state.pair.peer == room.peer,
              state.pair.owner == account.userID, state.pair.room == room.id else { throw VxFailure.changed }
        let key = "room/"+room.id
        func check() throws {
            _ = try groupAccount(epoch,account.id)
            guard !blocked.contains(room.peer), matrix.rooms.contains(where: {
                $0.id == room.id && $0.peer == room.peer && $0.trusted && !$0.invited
            }) else { throw VxFailure.changed }
        }
        func drain() async throws {
            try check()
            if state.groupInbox?.isEmpty == false {
                guard var draft = groupBook else { throw VxFailure.storage }
                try state.consumeGroupInbox(into:&draft,now:vxNow())
                try commitBook(draft,account:account)
                try store.write(state,key:key,session:account)
            }
            if let ack = state.pendingAck {
                _ = try await request("POST",VxHTTP.sealed+"ack",ack,true)
                try check()
                state.pendingAck = nil
                try store.write(state,key:key,session:account)
            }
        }
        state.expire(vxNow())
        try await drain()
        for _ in 0..<4 {
            guard let payload = try state.box.poll() else { throw VxFailure.waiting }
            let response = try await request("POST",VxHTTP.sealed+"poll",payload,true)
            try check()
            let previous = Set(state.receipts.map { $0.id })
            let now = vxNow()
            try state.received(response,request:payload,log:log,now:now)
            // Direct messages have been separated from the private group
            // inbox at this point. No group activity or text goes into marks.
            var next: VxInboxMarks?
            if VxInboxSweep.hasArrival(state.receipts,previous:previous,now:now) {
                var marks = try inboxMarks()
                if try marks.arrived(in:room,account:account.id) { next = marks }
            }
            try store.write(state,key:key,session:account)
            if let next {
                try store.write(next,key:VxInboxMarks.key,session:account)
                inboxRevision = UUID()
            }
            try await drain()
            if state.moreMail != true { break }
        }
        guard state.moreMail != true, let book = groupBook else { throw VxFailure.waiting }
        try state.retireGroupFlight(queued:book.nextOutgoing(),now:vxNow())
        try store.write(state,key:key,session:account)
        return pair
    }

    private func submitGroup(_ delivery: VxRosterDelivery, pair: VxMatrixPair, epoch: UUID,
                             account: VxSession) async throws {
        let log = try await logFor(pair)
        let signed = try await signedDirectory(pair)
        _ = try groupAccount(epoch,account.id)
        guard let book = groupBook, book.current(delivery), let room = groupContacts.first(where:{
            $0.id == pair.roomID && $0.peer == delivery.peer
        }), var state = try savedRoom(room.id), state.verified, state.pair == signed,
              state.pair.room == room.id, state.pair.peer == delivery.peer, state.pair.owner == account.userID,
              !blocked.contains(pair.peer) else { throw VxFailure.changed }
        guard !delivery.requiresHardened || entitlementCurrent else { throw VxFailure.receipt }
        let mail = try state.prepareGroup(delivery,book:book,checkpoint:log.checkpoint,now:vxNow())
        try log.compare(mail.checkpoint)
        try store.write(state,key:"room/"+room.id,session:account)
        guard mail.validUntil > vxNow() else { throw VxFailure.expired }
        guard !delivery.requiresHardened || entitlementCurrent else { throw VxFailure.receipt }
        guard log.current(at:vxNow()/1000) else { throw VxLog.Issue.stale }
        try await VxHTTP.deposit(mail.body)
        _ = try groupAccount(epoch,account.id)
        guard var final = groupBook else { throw VxFailure.changed }
        _ = try final.delivered(delivery)
        try commitBook(final,account:account)
        try state.box.sent(mail.id)
        state.groupFlight = nil
        try store.write(state,key:"room/"+room.id,session:account)
    }

    func refreshGroups(focus: String? = nil) async {
        guard groupsAvailable, !groupSyncing, !groupMutation else { return }
        let epoch = groupSession
        groupSyncing = true
        defer { groupSyncing = false }
        do {
            let account = try groupAccount(epoch)
            try loadGroups()
            guard let initial = groupBook else { throw VxFailure.storage }
            let peers = groupContacts
            var targets = [String]()
            func add(_ id: String) {
                if id != account.userID && !targets.contains(id) { targets.append(id) }
            }
            if let focus, let detail = group(focus) { add(detail.creator) }
            // Rotate even when the first destination is unreachable.
            if !peers.isEmpty {
                for offset in 0..<min(peers.count,4) { add(peers[(groupPosition+offset)%peers.count].peer) }
                groupPosition = (groupPosition+4)%peers.count
            }
            for delivery in try initial.nextOutgoing() {
                if let authority = delivery.authority { add(authority) }
                add(delivery.peer)
                if targets.count >= 12 { break }
            }
            var checked = [String:VxMatrixPair]()
            var failed = false
            for name in targets {
                guard let room = peers.first(where:{ $0.peer == name }) else { failed = true; continue }
                do { checked[name] = try await pollGroups(room,epoch:epoch,account:account) }
                catch VxLog.Issue.conflict { throw VxLog.Issue.conflict }
                catch { failed = true }
                _ = try groupAccount(epoch,account.id)
            }
            guard var draft = groupBook else { throw VxFailure.storage }
            for item in draft.groups() where item.status == .joined && !item.paused && !item.keyConflict {
                var keys = [String:String]()
                for member in item.members where member != account.userID {
                    if let target = checked[member] { keys[member] = target.peerKey; keys[account.userID] = target.ownerKey }
                }
                if keys.count != item.members.count { keys = [:] }
                _ = try draft.checkKeys(item.id,revision:item.revision,keys:keys)
            }
            try commitBook(draft,account:account)
            var pendingAccess = false
            for delivery in try draft.nextOutgoing() {
                if delivery.requiresHardened && !entitlementCurrent { pendingAccess = true; continue }
                guard let pair = checked[delivery.peer], groupBook?.current(delivery) == true,
                      delivery.authority.map({ checked[$0] != nil || $0 == account.userID }) ?? true else { continue }
                do { try await submitGroup(delivery,pair:pair,epoch:epoch,account:account) }
                catch VxLog.Issue.conflict { throw VxLog.Issue.conflict }
                catch { failed = true }
                _ = try groupAccount(epoch,account.id)
            }
            groupWarning = pendingAccess ? "A protected send needs current Hardened access. Its copies stay queued until expiry." :
                (failed ? "Some contacts need another check. Queued copies remain encrypted." : nil)
        } catch {
            guard epoch == groupSession, !Task.isCancelled else { return }
            if case VxLog.Issue.conflict = error { conflict() }
            groupWarning = explain(error)
        }
    }
}

// Only the devices in the authenticated ACTIVE snapshot are looked up.
// Reuse the verified group keys and direct-chat continuity pin. The
// conference ratchet itself stays in memory.
extension VxMessenger {
    func conferenceAllowed(_ owner: String) -> Bool {
        groupsAvailable && permits(.conference) && userID == owner && !Task.isCancelled
    }

    func checkConferenceService(_ owner: String) async throws {
        guard conferenceAllowed(owner) else { throw VxFailure.access }
        let caps = try await request("POST",ConferenceWire.capabilities,Data("{}".utf8),true)
        try ConferenceWire.check(caps)
        try await matrix.conferenceDiscovery(owner:owner)
        guard conferenceAllowed(owner) else { throw VxFailure.access }
    }

    func checkConferenceGroup(_ review: PrivateCallReview) async throws -> [String:String] {
        let epoch = groupSession
        let account = try groupAccount(epoch)
        guard review.valid(group(review.group.id)) else { throw VxFailure.changed }
        let keys = try await groupKeys(review.group,account:account,epoch:epoch)
        guard review.valid(group(review.group.id)), var draft = groupBook else { throw VxFailure.changed }
        let result = try draft.checkKeys(review.group.id,revision:review.group.revision,keys:keys)
        try commitBook(draft,account:account)
        guard result.permitsCall(members:review.group.members,verified:keys) else { throw VxFailure.changed }
        return keys
    }

    func conferenceDirectory(_ peer: ConferenceDevice, review: PrivateCallReview,
                             anchor: ConferenceAnchor, keys: [String:String]) async throws -> VxPair {
        let epoch = groupSession
        let account = try groupAccount(epoch)
        guard conferenceAllowed(review.owner), !account.conflict, peer.valid, !blocked.contains(peer.user),
              review.group.members.contains(peer.user), review.valid(group(review.group.id)) else { throw VxFailure.changed }
        let target = try await matrix.conferenceIdentity(peer.user,anchor:anchor)
        guard target.ownerKey == keys[target.owner], target.peerKey == keys[target.peer] else { throw VxFailure.changed }
        _ = try await logFor(target)
        let data = try vxData(["device_keys":[target.owner:[String](),target.peer:[String]()],"timeout":10000] as VXJSON)
        let directory = try await request("POST","/_matrix/client/v3/keys/query",data,true)
        let result = try VxDirectory.bind(owner:target.owner,device:account.deviceID,ownerKey:target.ownerKey,
            peer:target.peer,peerKey:target.peerKey,room:review.invitation.proofID,reply:directory,conference:true)
        guard result.other == peer.id, try await matrix.conferenceIdentity(peer.user,anchor:anchor) == target,
              conferenceAllowed(review.owner), !blocked.contains(peer.user), review.valid(group(review.group.id))
        else { throw VxFailure.changed }
        _ = try groupAccount(epoch,account.id)
        let old = try store.load(String.self,key:"trust/"+target.peer,session:account)
        guard let room = try groupRooms(account).first(where: { $0.peer == target.peer }),
              let direct = try savedRoom(room.id), direct.pair.room == room.id,
              ConferenceAdmission.matches(direct:direct.pair, compared:direct.verified, pin:old, participant:result)
        else { throw VxFailure.changed }
        return result
    }
}

extension VxMessenger {
    private var draftsAllowed: Bool {
        active && ready && !maximumRequested && !lockedOut &&
            !UserDefaults.standard.bool(forKey:ProtectionReadPreference.key)
    }
    private func clearDrafts() {
        draftTarget = nil
        drafts = VxTextDrafts()
        draftTimersChecked = nil
    }
    private func refreshDraftTarget(epoch: UUID, account: VxSession, room: VxMatrixRoom) async {
        guard draftsAllowed, let chat, chat.verified, chat.pair.room == room.id, let link,
              room.trusted, !room.invited, !blocked.contains(room.peer), (chat.personalTimer ?? 0) == 0 else {
            drafts.discard(room.id)
            draftTarget = nil
            draftTimersChecked = nil
            return
        }
        guard draftTimersChecked != chat.timers.count else { return }
        draftTarget = nil
        guard chat.canSend, chat.pendingAck == nil, chat.moreMail != true else { return }
        do {
            let reference = try await matrix.timerReference(roomID:room.id)
            try checkEpoch(epoch,account)
            guard let current = self.chat, current.pair == chat.pair, draftsAllowed, self.link == link,
                  !blocked.contains(room.peer), capturedEvents.isEmpty else { return }
            let target = try VxScheduleTarget.capture(current,account:account,link:link,reference:reference)
            draftTimersChecked = current.timers.count
            if drafts.draft(target,now:ProcessInfo.processInfo.systemUptime) == nil { drafts.discard(room.id) }
            if target.duration == 0 { draftTarget = target }
        } catch {
            // A failed optional draft check must neither restore text nor turn
            // an otherwise functioning sealed conversation into a failed one.
            if selectedScope == epoch { drafts.discard(room.id) }
        }
    }
    func hasDraft(_ room: VxMatrixRoom) -> Bool {
        guard draftsAllowed, let live, !blocked.contains(room.peer) else { return false }
        return drafts.contains(room,session:live.id,now:ProcessInfo.processInfo.systemUptime)
    }
    private func eligibleDraft(_ room: String) -> VxScheduleTarget? {
        guard draftsAllowed, let draftTarget, draftTarget.session == live?.id,
              let chat, chat.verified, chat.pair == draftTarget.pair, chat.pair.room == room,
              selected?.id == room, !blocked.contains(chat.pair.peer), paused == nil,
              (chat.personalTimer ?? 0) == 0, draftTimersChecked == chat.timers.count else { return nil }
        return draftTarget
    }
    func textDraft(_ room: String) -> VxTextDrafts.Entry? {
        guard let target = eligibleDraft(room) else { return nil }
        return drafts.draft(target,now:ProcessInfo.processInfo.systemUptime)
    }
    func editDraft(_ text: String, room: String) -> UUID? {
        guard let target = eligibleDraft(room) else { return nil }
        return drafts.edit(text,target:target,now:ProcessInfo.processInfo.systemUptime)
    }
    func acceptedDraft(_ room: String, revision: UUID?) {
        if let revision { drafts.discard(room,matching:revision) }
    }
}

// Delivery requires an active, unlocked app. The current chat uses the same
// send gate as manual texts. Other rooms require a separate per-draft opt-in.
extension VxMessenger {
    private func readSchedule(_ account: VxSession) throws -> VxTextSchedule {
        guard active, !lockedOut, !account.conflict, !matrix.authRejected,
              live?.id == account.id else { throw VxFailure.access }
        let list = try store.load(VxTextSchedule.self,key:VxTextSchedule.key,session:account)
            ?? VxTextSchedule(session:account.id,owner:account.userID)
        try list.validate(session:account.id,owner:account.userID)
        return list
    }

    private func writeSchedule(_ list: VxTextSchedule, account: VxSession) throws {
        try list.validate(session:account.id,owner:account.userID)
        guard active, live?.id == account.id, !lockedOut, !matrix.authRejected else { throw VxFailure.access }
        // Write the empty list too. Removing the last row is an authenticated
        // state transition, and only a durable reservation permits transport.
        try store.write(list,key:VxTextSchedule.key,session:account)
        guard try readSchedule(account) == list else { throw VxFailure.storage }
        scheduleCleanup = list.nextCleanup
        scheduleCheck = 0
    }

    // Expiry also runs offline and in the inbox. It never wakes a locked app.
    private func cleanSchedule(_ account: VxSession, now: Int64) {
        do {
            var list = try readSchedule(account)
            if list.expire(now:now) { try writeSchedule(list,account:account) }
            scheduleCleanup = list.nextCleanup
        } catch { scheduleCleanup = now + 60_000 }
    }

    private func holdSchedules(_ account: VxSession, where matches: (VxScheduledText) -> Bool) throws {
        var list = try readSchedule(account)
        if list.hold(where:matches) { try writeSchedule(list,account:account) }
    }

    func reviewSchedules(_ panel: UUID) throws -> [VxScheduledText] {
        guard !maximumRequested, !delivering, schedulePanel == nil || schedulePanel == panel else { throw VxFailure.busy }
        schedulePanel = panel
        let account = try current()
        var list = try readSchedule(account)
        if list.expire(now:vxNow()) { try writeSchedule(list,account:account) }
        return list.items
    }

    func closeSchedules(_ panel: UUID) {
        if schedulePanel == panel { schedulePanel = nil; scheduleCheck = 0 }
    }

    func cancelSchedule(_ expected: VxScheduledText, panel: UUID) throws {
        guard !maximumRequested, panel == schedulePanel, !delivering else { throw VxFailure.busy }
        let account = try current(expected.target.session)
        var list = try readSchedule(account)
        try list.cancel(expected)
        try writeSchedule(list,account:account)
    }

    private func scheduleContext(_ target: VxMatrixPair, panel: UUID?, epoch: UUID, account: VxSession) throws {
        try checkEpoch(epoch,account)
        guard !maximumRequested, schedulePanel == panel, calls.stage == .idle, !conference.busy, !groupSyncing, !groupMutation,
              paused == nil, !pumping, capturedEvents.isEmpty else { throw VxFailure.busy }
        guard account.userID == target.owner, target == link, channelReady, chat?.verified == true,
              selected?.id == target.roomID, selected?.peer == target.peer, !blocked.contains(target.peer),
              matrix.rooms.contains(where: {
                  $0.id == target.roomID && $0.peer == target.peer && $0.trusted && !$0.invited
              }) else { throw VxFailure.changed }
    }

    func reviewScheduleTarget(_ room: VxMatrixRoom, panel: UUID) async throws -> VxScheduleTarget {
        let account = try current(), epoch = selectedScope
        try await claim(epoch,account)
        defer { delivering = false }
        guard let target = link, target.roomID == room.id, target.peer == room.peer,
              let snapshot = chat else { throw VxFailure.waiting }
        try scheduleContext(target,panel:panel,epoch:epoch,account:account)
        do {
            guard try await signedDirectory(target) == snapshot.pair else { throw VxFailure.changed }
            let log = try await logFor(target)
            if let note = snapshot.box.peerCheckpoint { try log.compare(note) }
            let reference = try await matrix.timerReference(roomID:room.id)
            try scheduleContext(target,panel:panel,epoch:epoch,account:account)
            return try VxScheduleTarget.capture(snapshot,account:account,link:target,reference:reference)
        } catch {
            if case VxLog.Issue.conflict = error { conflict() }
            throw error
        }
    }

    func saveSchedule(_ text: String, when: Int64, room: VxMatrixRoom, reviewed: VxScheduleTarget,
                      replacing: VxScheduledText?, otherScreens: Bool = false, panel: UUID) async throws {
        let checked = try await reviewScheduleTarget(room,panel:panel)
        guard checked == reviewed, panel == schedulePanel else { throw VxFailure.changed }
        let account = try current(checked.session)
        var list = try readSchedule(account)
        try list.save(text:text,when:when,matching:checked,replacing:replacing,otherScreens:otherScreens,now:vxNow())
        try writeSchedule(list,account:account)
    }

    private func deliverFromOtherScreen(_ entry: VxScheduledText, epoch: UUID, account: VxSession) async throws {
        guard !delivering, let body = entry.body else { throw VxFailure.busy }
        delivering = true
        defer { delivering = false }
        let pair = entry.target.pair
        let key = "room/" + pair.room
        func check() throws {
            guard epoch == selectedScope, active, ready, !maximumRequested, !lockedOut, !busy,
                  !Task.isCancelled, !pumping, !groupSyncing, !groupMutation, schedulePanel == nil,
                  calls.stage == .idle, !conference.busy, (pendingCall?.expires ?? 0) <= vxNow()
            else { throw VxFailure.busy }
            try entry.requireForegroundRoute(selected:selected?.id,rooms:matrix.rooms,blocked:blocked,
                                              session:current(account.id),now:vxNow())
        }
        try check()
        guard var state = try savedRoom(pair.room), state.verified, state.pair == pair else { throw VxFailure.changed }
        // Earlier unconfirmed attempts retain their own schedule markers.
        state.expire(vxNow())
        guard state.canSend, state.pendingAck == nil, state.moreMail != true,
              state.box.pending() == nil, let note = state.box.peerCheckpoint else { throw VxFailure.waiting }
        let route = try await matrix.checkedPair(roomID:pair.room)
        try check()
        guard route.owner == pair.owner, route.peer == pair.peer, route.roomID == pair.room,
              try await signedDirectory(route) == pair else { throw VxFailure.changed }
        try check()
        let log = try await logFor(route)
        try check()
        try log.compare(note)
        let reference = try await matrix.timerReference(roomID:pair.room)
        try check()
        guard reference == entry.target.sharedID else { throw VxFailure.changed }
        let exact = try VxScheduleTarget.capture(state,account:account,link:route,reference:reference)
        guard entry.action(now:vxNow(),matching:exact) == .send else { throw VxFailure.changed }
        let duration = try state.effectiveTimer(entry.copyLimit ?? 0,reference:reference)
        guard duration == entry.duration else { throw VxFailure.changed }
        let content = try VxConversation.text(body,timer:duration)
        try state.queue(content,checkpoint:log.checkpoint,requiresHardened:false)
        guard let mail = state.box.pending() else { throw VxFailure.expired }
        try log.compare(mail.checkpoint)
        guard try await signedDirectory(route) == pair else { throw VxFailure.changed }
        try check()
        guard try await matrix.timerReference(roomID:pair.room) == reference else { throw VxFailure.changed }
        try check()
        guard log.current(at:vxNow()/1000) else { throw VxLog.Issue.stale }
        try state.checkPendingAccess(entitlementCurrent)
        let advanced = try state.reservedScheduleState(mail,expected:entry,now:vxNow())
        var list = try readSchedule(account)
        let reservation = try list.reserve(entry,matching:exact,now:vxNow())
        try writeSchedule(list,account:account)
        try store.write(advanced,key:key,session:account)
        try check()
        guard mail.validUntil > vxNow() else { throw VxFailure.expired }
        // The recipient and draft stay inside the existing encrypted deposit.
        try await VxHTTP.deposit(mail.body)
        try check()
        try state.submitted(mail,at:vxNow())
        try store.write(state,key:key,session:account)
        list = try readSchedule(account)
        try list.cancel(reservation)
        try writeSchedule(list,account:account)
    }

    private func sendDueText() async {
        let now = vxNow()
        guard active, !maximumRequested, !lockedOut, ready, !busy, !pumping, !delivering, schedulePanel == nil,
              now >= scheduleCheck, let account = try? current(), (pendingCall?.expires ?? 0) <= now,
              calls.stage == .idle, !conference.busy, !groupSyncing, !groupMutation else { return }
        let epoch = selectedScope
        scheduleCheck = now + 15_000
        var candidate: VxScheduledText?
        do {
            var list = try readSchedule(account)
            if list.expire(now:now) { try writeSchedule(list,account:account) }
            guard let entry = list.next(selected:selected?.id,now:now,after:lastDeferredRoom),
                  let body = entry.body else { scheduleCheck = .max; return }
            guard entry.when <= now else { scheduleCheck = entry.when; return }
            candidate = entry
            lastDeferredRoom = entry.target.pair.room
            if entry.target.pair.room != selected?.id {
                try await deliverFromOtherScreen(entry,epoch:epoch,account:account)
                lastDeferredRoom = nil
                return
            }
            guard let target = link, chat?.verified == true, channelReady, chat?.pendingAck == nil,
                  chat?.moreMail != true, chat?.scheduledPacket == nil, capturedEvents.isEmpty
            else { throw VxFailure.waiting }
            guard entry.target.pair == chat?.pair, entry.target.pair.peer == target.peer else { throw VxFailure.changed }
            try scheduleContext(target,panel:nil,epoch:epoch,account:account)
            try await deliver(text:body,scheduled:entry)
            lastDeferredRoom = nil
        } catch {
            if case VxLog.Issue.conflict = error, live?.id == account.id { conflict() }
            if case VxLog.Issue.stale = error { cachedLog = nil }
            guard active, !lockedOut, live?.id == account.id, selectedScope == epoch, !Task.isCancelled else { return }
            do {
                if let candidate {
                    let list = try readSchedule(account)
                    if list.items.contains(where:{ $0.id == candidate.id && $0.status == .unconfirmed }) {
                        notice = "Scheduled delivery is unconfirmed. Check the conversation before sending again."
                    } else if list.items.contains(candidate) {
                        switch error {
                        case VxFailure.changed, VxFailure.invalid, VxFailure.expired, VxFailure.access,
                             VxFailure.unsupported, VxFailure.receipt:
                            try holdSchedules(account,where:{ $0 == candidate })
                            notice = "Scheduled text stopped. Review the contact and message timers before scheduling again."
                        default: break // Still pending. A fresh online verification is required.
                        }
                    }
                } else { notice = explain(error) }
            } catch { notice = VxFailure.storage.localizedDescription }
            scheduleCheck = vxNow() + 15_000
        }
    }
}

// Every copy is an ordinary direct message. The people selected together
// never share an attachment key, an upload, an event ID or a recipient list.
extension VxMessenger {
    private func checkCopies(_ source: VxPair, account: VxSession, epoch: UUID,
                             visible: @MainActor () -> Bool) throws {
        try checkEpoch(epoch,account)
        guard interactionsAvailable, visible(), !pumping, !groupSyncing, !groupMutation,
              paused == nil, capturedEvents.isEmpty, schedulePanel == nil, (pendingCall?.expires ?? 0) <= vxNow(),
              chat?.verified == true, chat?.pair == source, source.room == selected?.id,
              source.owner == account.userID, source.mine == account.deviceID, !blocked.contains(source.peer),
              link?.roomID == source.room, link?.peer == source.peer,
              matrix.rooms.contains(where:{ $0.id == source.room && $0.peer == source.peer && $0.trusted && !$0.invited })
        else { throw VxFailure.changed }
    }
    private func copySnapshot(_ room: VxMatrixRoom, source: VxPair, account: VxSession, epoch: UUID,
                              visible: @MainActor () -> Bool) async throws -> (VxScheduleTarget,VxConversation,VxLog) {
        func check() throws {
            try checkCopies(source,account:account,epoch:epoch,visible:visible)
            let matches = matrix.rooms.filter { $0.id == room.id }
            guard matches.count == 1, let current = matches.first, current.peer == room.peer,
                  current.trusted, !current.invited, !blocked.contains(current.peer)
            else { throw VxFailure.changed }
        }
        try check()
        let route = try await matrix.checkedPair(roomID:room.id)
        try check()
        guard route.owner == account.userID, route.peer == room.peer, route.roomID == room.id,
              let stored = try savedRoom(room.id), stored.verified, stored.pair.room == room.id,
              stored.pair.peer == room.peer, let previous = stored.box.peerCheckpoint,
              try await signedDirectory(route) == stored.pair else { throw VxFailure.changed }
        try check()
        let log = try await logFor(route)
        try check()
        try log.compare(previous)
        let reference = try await matrix.timerReference(roomID:room.id)
        try check()
        var state = stored
        state.expire(vxNow())
        let target = try VxScheduleTarget.capture(state,account:account,link:route,reference:reference)
        if source.room == room.id {
            guard source == target.pair, route == link, channelReady else { throw VxFailure.changed }
        }
        return (target,state,log)
    }
    private func collectCopies(_ rooms: [VxMatrixRoom], source: VxPair, account: VxSession, epoch: UUID,
                               visible: @MainActor () -> Bool) async throws -> VxSeparateCopies {
        guard (2...5).contains(rooms.count), rooms.first?.id == source.room,
              Set(rooms.map(\.peer)).count == rooms.count, Set(rooms.map(\.id)).count == rooms.count
        else { throw VxFailure.invalid }
        var targets = [VxScheduleTarget]()
        for room in rooms {
            let snapshot = try await copySnapshot(room,source:source,account:account,epoch:epoch,visible:visible)
            targets.append(snapshot.0)
        }
        let result = VxSeparateCopies(targets:targets)
        try result.validate(session:account.id,owner:account.userID,source:source,blocked:blocked)
        return result
    }
    func reviewCopies(_ rooms: [VxMatrixRoom], source: VxPair,
                      visible: @MainActor () -> Bool) async throws -> VxSeparateCopies {
        let account = try current(), epoch = selectedScope
        try await claim(epoch,account)
        defer { delivering = false }
        do {
            return try await collectCopies(rooms,source:source,account:account,epoch:epoch,visible:visible)
        } catch {
            if case VxLog.Issue.conflict = error, live?.id == account.id { conflict() }
            throw error
        }
    }
    func enqueueCopies(_ rooms: [VxMatrixRoom], source: VxPair, reviewed: VxSeparateCopies,
                       text: String, visible: @MainActor () -> Bool) async throws {
        let account = try current(), epoch = selectedScope
        try await claim(epoch,account)
        defer { delivering = false }
        do {
            let confirmed = try await collectCopies(rooms,source:source,account:account,epoch:epoch,visible:visible)
            guard reviewed == confirmed else { throw VxFailure.changed }
            try checkCopies(source,account:account,epoch:epoch,visible:visible)
            var list = try readSchedule(account)
            let now = vxNow()
            try list.enqueue(confirmed,source:source,blocked:blocked,text:text,when:now+1_000,now:now)
            try writeSchedule(list,account:account)
        } catch {
            if case VxLog.Issue.conflict = error, live?.id == account.id { conflict() }
            throw error
        }
    }
    func sendMediaCopies(_ rooms: [VxMatrixRoom], source: VxPair, reviewed: VxSeparateCopies,
                         attachment: StudioOutput, visible: @MainActor () -> Bool,
                         accepted: @MainActor (Int) -> Void) async throws {
        let account = try current(), epoch = selectedScope
        try await claim(epoch,account)
        defer { delivering = false }
        func check(_ room: VxMatrixRoom) throws {
            try checkCopies(source,account:account,epoch:epoch,visible:visible)
            guard permits(.attachment), !attachment.isCourier, !blocked.contains(room.peer),
                  !attachment.requiresHardened || entitlementCurrent else { throw VxFailure.access }
        }
        func persist(_ state: VxConversation) throws {
            if state.pair == source { try save(state,account:account) }
            else { try store.write(state,key:"room/"+state.pair.room,session:account) }
        }
        do {
            try reviewed.validate(session:account.id,owner:account.userID,source:source,blocked:blocked)
            guard rooms.count == reviewed.targets.count else { throw VxFailure.changed }
            for (index,room) in rooms.enumerated() {
                try check(room)
                let target = reviewed.targets[index]
                let before = try await copySnapshot(room,source:source,account:account,epoch:epoch,visible:visible)
                guard before.0 == target else { throw VxFailure.changed }
                try check(room)
                let content = try await reviewed.upload(attachment,for:target,server:VxHTTP.host,transport:mediaTransport())
                try check(room)
                let (after,saved,log) = try await copySnapshot(room,source:source,account:account,epoch:epoch,visible:visible)
                guard after == target else { throw VxFailure.changed }
                var state = saved
                let duration = try state.effectiveTimer(reviewed.limit ?? 0,reference:target.sharedID)
                guard duration == reviewed.duration(for:target) else { throw VxFailure.changed }
                try state.queue(content,checkpoint:log.checkpoint,requiresHardened:attachment.requiresHardened)
                guard let mail = state.box.pending(), mail.validUntil > vxNow(),
                      state.pendingLine?.id == mail.eventID else { throw VxFailure.expired }
                try log.compare(mail.checkpoint)
                try check(room)
                try state.checkPendingAccess(entitlementCurrent)
                try persist(state)
                // An interruption leaves only this recipient's single normal
                // pending packet. Never repeat earlier uploads or deliveries.
                try check(room)
                guard log.current(at:vxNow()/1000), mail.validUntil > vxNow() else { throw VxFailure.expired }
                try await VxHTTP.deposit(mail.body)
                try check(room)
                try state.submitted(mail,at:vxNow())
                try persist(state)
                accepted(index+1)
            }
        } catch {
            if case VxLog.Issue.conflict = error, live?.id == account.id { conflict() }
            throw error
        }
    }
}

// Local notes share the current account's encrypted store, never its outbox.
// Recheck the session each time so a stale screen cannot read or change notes.
extension VxMessenger {
    func notesSession(_ protection: DeviceProtection) -> UUID? {
        guard protection === maximumDevice, active, ready, !lockedOut, protection.isUnlocked,
              !protection.captured, calls.stage == .idle, !conference.busy,
              !maximumRequested || (maximumReady && VGuardPhone.directNow()) else { return nil }
        return live?.id
    }

    func readNotes(_ protection: DeviceProtection) throws -> PrivateNotebook {
        guard let id = notesSession(protection) else { throw VxFailure.access }
        let session = try current(id)
        return try PrivateNotebook.read(store: store, session: session)
            .commit(.prune, store: store, session: session, now: vxNow())
    }

    func changeNotes(_ protection: DeviceProtection, snapshot: PrivateNotebook,
                     action: PrivateNotebook.Change) throws -> PrivateNotebook {
        guard notesSession(protection) == snapshot.owner else { throw VxFailure.access }
        return try snapshot.commit(action, store: store, session: current(snapshot.owner), now: vxNow())
    }
}

extension VxMessenger {
    func wallpaper(_ pair: VxPair) throws -> ChatWallpaper {
        let session = try current()
        guard !maximumRequested, channelReady, selected?.id == pair.room, chat?.verified == true,
              chat?.pair == pair, !blocked.contains(pair.peer) else { throw VxFailure.changed }
        let empty = ChatWallpaper(session:session.id,pair:pair,picture:nil)
        guard let value = try store.load(ChatWallpaper.self,key:empty.key,session:session),
              value.pair == pair else { return empty }
        try value.validate(session.id,pair)
        return value
    }
    func saveWallpaper(_ previous: ChatWallpaper, picture: Data?) throws {
        let account = try current(previous.session)
        guard try wallpaper(previous.pair) == previous else { throw VxFailure.changed }
        let next = ChatWallpaper(session:account.id,pair:previous.pair,picture:picture)
        try next.validate(account.id,previous.pair)
        try store.write(next,key:previous.key,session:account)
    }
}

extension VxMessenger {
    var stickerProtection: DeviceProtection? { maximumDevice }
    var stickerScope: UUID? {
        guard !maximumRequested, !conference.busy, calls.stage == .idle, !lockedOut,
              let protection = maximumDevice, protection.isUnlocked, !protection.captured else { return nil }
        if groupsAvailable { return groupSession }
        guard channelReady, permits(.attachment), let chat, chat.verified,
              selected?.id == chat.pair.room, !blocked.contains(chat.pair.peer) else { return nil }
        return selectedScope
    }

    func stickerBook(_ scope: UUID) throws -> StudioStickerBook {
        guard stickerScope == scope else { throw VxFailure.changed }
        let account = try current()
        let value = try store.load(StudioStickerBook.self,key:"sticker-book-v1",session:account)
            ?? StudioStickerBook(owner:account.id)
        guard value.valid(for:account.id) else { throw VxFailure.storage }
        return value
    }

    func saveStickers(_ next: StudioStickerBook, replacing old: StudioStickerBook, scope: UUID) throws {
        let account = try current(old.owner)
        guard try stickerBook(scope) == old, next.valid(for:account.id) else { throw VxFailure.changed }
        try store.write(next,key:"sticker-book-v1",session:account)
    }
}

extension VxMessenger {
    func vguardToolProfile(_ expected: VGuardScope, protection: DeviceProtection) throws -> VGuardToolProfile {
        guard protection === maximumDevice, !lockedOut, !protection.busy,
              VGuardPhone.scope(self, protection) == expected else { throw VxFailure.access }
        let session = try current()
        guard let stored = try store.read(), stored.id == session.id, stored.userID == session.userID,
              stored.deviceID == session.deviceID, stored.expiry() == expiry, !stored.conflict,
              stored.maximumProtection == session.maximumProtection,
              stored.vguardToolRules == session.vguardToolRules else { throw VxFailure.changed }
        return try VGuardToolProfile(account: session.id, saved: session.vguardToolRules)
    }

    func saveVGuardTools(_ rules: VGuardToolRules, replacing previous: VGuardToolProfile,
                         expected: VGuardScope, protection: DeviceProtection) throws -> VGuardToolProfile {
        guard try vguardToolProfile(expected, protection: protection) == previous else { throw VxFailure.changed }
        var session = try current(previous.account)
        let data = try rules.encoded(account: session.id)
        let next = try VGuardToolProfile(account: session.id, saved: data)
        session.vguardToolRules = data
        try update(session)
        NotificationCenter.default.post(name: VGuardToolProfile.changed, object: nil)
        return next
    }

    func permitsTool(_ tool: OnlineTool, pass: VGuardToolPass, protection: DeviceProtection) -> Bool {
        guard protection === maximumDevice, !maximumRequested, !lockedOut, !protection.busy,
              let session = try? current(pass.profile.account), session.maximumProtection != true,
              VGuardPhone.scope(self, protection) != nil else { return false }
        return pass.valid(for: tool, account: session.id, saved: session.vguardToolRules, now: Date())
    }
}
