// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import MatrixRustSDK

struct ConferenceAnchor {
    let client: Client
    let room: Room
    let pair: VxMatrixPair
    let device: String
    let current: @MainActor () -> Bool
}

private final class ConferencePermissions: WidgetCapabilitiesProvider {
    let maximum: WidgetCapabilities
    init(_ user: String, _ device: String) {
        maximum = getElementCallRequiredPermissions(ownUserId:user,ownDeviceId:device)
    }

    func acquireCapabilities(capabilities: WidgetCapabilities) async -> WidgetCapabilities {
        var allowed = capabilities
        allowed.read = capabilities.read.filter { filter in
            guard maximum.read.contains(filter) else { return false }
            switch filter {
            case .stateWithType(let type), .stateWithTypeAndStateKey(let type,_):
                return ConferenceProjection.reads.contains(type)
            default: return false
            }
        }
        allowed.send = []
        allowed.requiresClient = capabilities.requiresClient && maximum.requiresClient
        allowed.rtcTransports = capabilities.rtcTransports && maximum.rtcTransports
        // Native code exclusively supplies the private-invitation ticket.
        allowed.rtcLivekitGetToken = capabilities.rtcLivekitGetToken && maximum.rtcLivekitGetToken
        allowed.rtcLivekitDelegateDelayedLeave = false
        allowed.downloadFiles = false
        allowed.sendDelayedEvent = false
        allowed.updateDelayedEvent = false
        allowed.sendStickyEvent = false
        allowed.receiveStickyEvent = false
        return allowed
    }
}

private final class ConferenceObserver: ToDeviceMessageListener, @unchecked Sendable {
    let stream: AsyncStream<ToDeviceMessage>.Continuation
    init(_ stream: AsyncStream<ToDeviceMessage>.Continuation) { self.stream = stream }
    func onMessage(message: ToDeviceMessage) {
        guard message.encryptionInfo != nil, message.content.utf8.count <= 48 * 1024,
              ConferenceWire.events.contains(message.eventType) else { return }
        stream.yield(message)
    }
}

@MainActor final class ConferenceSession {
    static let origin = "https://call.invalid"
    static let entry = origin + "/element-call/index.html"
    let fragment: String
    private let review: PrivateCallReview
    private let anchor: ConferenceAnchor
    private var bridge: WidgetDriverAndHandle?
    private var driverTask, readerTask: Task<Void,Never>?
    private let local: ConferenceDevice
    private let protection: ConferenceProtection
    private let permitted: @MainActor () -> Bool
    private let grant: @MainActor () async throws -> VXJSON
    private var projection: ConferenceProjection
    private var subscription: TaskHandle?
    private var queue = [UUID:Task<Void,Never>]()
    private var events = [ConferenceDevice:Int]()
    private var busy = false
    private var closed = false
    private var seen = false
    private var requested, issued: ContinuousClock.Instant?
    var output: ((VXJSON) -> Void)?
    var ended: ((Bool) -> Void)?
    var attendance: (([String]) -> Void)?
    var missed: ((Bool) -> Void)?
    private var live: Bool { !closed && !Task.isCancelled && permitted() && anchor.current() }
    private var admitted: Bool { live && projection.issued && !projection.left }
    var canRouteAudio: Bool { admitted && projection.joined && seen }

    static func open(_ model: VxMessenger, _ review: PrivateCallReview, video: Bool,
                     current: @escaping @MainActor () -> Bool) async throws -> ConferenceSession {
        guard current() else { throw VxFailure.changed }
        let keys = try await model.checkConferenceGroup(review)
        let anchor = try await model.matrix.conferenceAnchor(review,device:model.deviceID)
        _ = try await model.signedDirectory(anchor.pair)
        try await model.checkConferenceService(review.owner)
        let id = UUID().uuidString
        let props = VirtualElementCallWidgetProperties(elementCallUrl:entry,widgetId:id,parentUrl:origin,
                                                       encryption:.perParticipantKeys)
        let config = VirtualElementCallWidgetConfig(intent:.startCall,skipLobby:false,appPrompt:false,
            confineToRoom:true,hideScreensharing:true,controlledAudioDevices:false)
        let settings = try newVirtualElementCallWidget(props:props,config:config)
        let url = try await generateWebviewUrl(widgetSettings:settings,room:anchor.room,
            props:ClientProperties(clientId:"com.vellivex.messenger.iphone",languageTag:"en",theme:"dark"))
        guard current(), anchor.current(), url.hasPrefix(entry+"#?"), settings.widgetId == id else { throw VxFailure.changed }
        let fragment = String(url.dropFirst(entry.count+2))
        var parts = URLComponents()
        parts.percentEncodedQuery = fragment
        let items = parts.queryItems ?? []
        func values(_ name: String) -> [String] { items.filter { $0.name == name }.map { $0.value ?? "" } }
        guard values("widgetId") == [id], values("perParticipantE2EE") == ["true"], values("password").isEmpty,
              values("roomId") == [anchor.pair.roomID], values("userId") == [review.owner],
              values("deviceId") == [anchor.device], values("intent") == ["start_call"],
              values("parentUrl").allSatisfy({ $0 == origin || $0 == origin + "/" }),
              values("allowIceFallback").allSatisfy({ $0 == "false" }) else { throw VxFailure.invalid }
        let rendered = fragment.components(separatedBy:"&").map {
            !video && $0 == "intent=start_call" ? "intent=start_call_voice" : $0
        }.joined(separator:"&")
        return try ConferenceSession(review:review,anchor:anchor,model:model,keys:keys,settings:settings,
            fragment:"#?" + rendered + (values("allowIceFallback").isEmpty ? "&allowIceFallback=false" : ""),
            current:current)
    }

    private init(review: PrivateCallReview, anchor: ConferenceAnchor, model: VxMessenger,
                 keys: [String:String], settings: WidgetSettings, fragment: String,
                 current: @escaping @MainActor () -> Bool) throws {
        self.fragment = fragment
        self.anchor = anchor
        self.review = review
        permitted = current
        bridge = try makeWidgetDriver(settings:settings)
        let me = ConferenceDevice(user:review.owner,id:anchor.device)
        local = me
        let invite = review.invitation
        projection = try ConferenceProjection(widget:settings.widgetId,room:anchor.pair.roomID,local:me)
        grant = {
            guard current(), anchor.current() else { throw VxFailure.access }
            let body = try ConferenceWire.issue(invite,local:me)
            let data = try await model.request("POST",ConferenceWire.ticket,body,true)
            return try ConferenceWire.grant(data)
        }
        protection = try ConferenceProtection(local:me,invite:invite,members:review.group.members,lease:{
            guard current(), anchor.current() else { throw VxFailure.access }
            let body = try vxData(["room":invite.slot])
            return try await model.request("POST",ConferenceWire.devices,body,true)
        }, directory:{ peer in
            guard current(), anchor.current() else { throw VxFailure.access }
            return try await model.conferenceDirectory(peer,review:review,anchor:anchor,keys:keys)
        }, post:{ type,peer,data in
            guard current(), anchor.current(), peer.valid, peer != me, review.group.members.contains(peer.user),
                  ConferenceWire.events.contains(type), data.count <= 48*1024 else { throw VxFailure.access }
            let result = try await anchor.client.sendEncryptedToDeviceMessage(eventType:type,
                recipients:[peer.user:[peer.id]], content:String(decoding:data,as:UTF8.self))
            guard result.failures.isEmpty else { throw VxFailure.offline }
        }, current:{ current() && anchor.current() })
    }

    private func run(_ action: @escaping @MainActor (ConferenceSession) async throws -> Void) {
        guard live, queue.count < 128 else { stop(true); return }
        let id = UUID()
        queue[id] = Task { [weak self] in
            guard let self, self.live else { return }
            defer { self.queue.removeValue(forKey:id) }
            do { try await action(self) }
            catch { if !self.closed { self.stop(true) } }
        }
    }

    func start() {
        guard subscription == nil, live else { stop(true); return }
        let (messages,stream) = AsyncStream<ToDeviceMessage>.makeStream(bufferingPolicy:.bufferingOldest(128))
        subscription = anchor.client.subscribeToCustomToDeviceMessages(eventTypes:ConferenceWire.events,listener:ConferenceObserver(stream))
        run { session in
            for await event in messages {
                guard session.live else { break }
                session.process(event)
            }
        }
        // UniFFI's driver.run and handle.recv ignore Swift task cancellation.
        // Never retain the session, its account or its key material across either
        // wait. Each task holds only its own half of the driver connection.
        guard let bridge else { stop(true); return }
        let permissions = ConferencePermissions(local.user,local.id)
        driverTask = Task { [weak self,driver = bridge.driver,room = anchor.room] in
            guard !Task.isCancelled else { return }
            self?.startReader()
            await driver.run(room:room,capabilitiesProvider:permissions)
            if !Task.isCancelled { self?.stop(true) }
        }
    }

    private func startReader() {
        guard !closed, let bridge else { return }
        readerTask = ConferenceWidgetRead.start(bridge.handle) { [weak self] raw in
            guard let self, !self.closed else { return }
            do {
                guard self.live, let raw else { throw VxFailure.changed }
                let out = try vxObject(Data(raw.utf8),limit:512_000)
                guard self.projection.accepts(out) else { throw VxFailure.invalid }
                // The generic widget stream lacks authenticated sender-device
                // information. Acknowledge privately. Only the dedicated Olm
                // subscription can deliver a frame key.
                if out["api"] as? String == "toWidget", out["response"] == nil,
                   ["send_to_device","send_event"].contains(out["action"] as? String ?? "") {
                    try self.forward(ConferenceProjection.reply(out))
                } else {
                    try self.emit(self.projection.sanitized(out))
                }
            } catch { self.stop(true) }
        }
    }

    private func process(_ event: ToDeviceMessage) {
        guard admitted, let device = event.encryptionInfo?.senderDeviceId else { return }
        let peer = ConferenceDevice(user:event.senderId,id:device)
        guard protection.enrolled(peer), VxMatrixRules.origin(event.encryptionInfo,sender:peer.user,first:true,room:false),
              events[peer,default:0] < 5 else { return }
        events[peer,default:0] += 1
        run { session in
            defer { session.events[peer,default:1] -= 1 }
            guard session.admitted, var body = try? await session.protection.receive(event.eventType,peer:peer,
                data:Data(event.content.utf8)), session.admitted else { return }
            body["room_id"] = session.projection.room
            try session.emit(session.projection.request("send_to_device",[
                "type":ConferenceWire.media,"sender":peer.user,"encrypted":true,"content":body
            ]))
        }
    }

    private func forward(_ event: VXJSON) throws {
        guard live, let bridge, try bridge.handle.send(msg:String(decoding:vxData(event),as:UTF8.self)) else { throw VxFailure.access }
    }
    private func emit(_ event: VXJSON) throws {
        guard live, let output else { throw VxFailure.changed }
        output(event)
    }

    func tick() throws {
        guard live else { throw VxFailure.changed }
        try projection.check()
        if let requested, issued == nil, ContinuousClock.now >= requested.advanced(by:.seconds(20)) { throw VxFailure.offline }
        if let issued, !seen, ContinuousClock.now >= issued.advanced(by:.seconds(30)) { throw VxFailure.offline }
    }

    private func monitor() async throws {
        var misses = 0
        while admitted {
            let (roster,ready) = try await protection.prepare()
            guard admitted else { return }
            if let frame = try projection.refresh(roster,ready:ready) { try emit(frame) }
            if roster != nil { seen = true; misses = 0 }
            else if seen { misses += 1; if misses >= 4 { throw VxFailure.changed } }
            attendance?(ready.map(\.user).sorted())
            try await Task.sleep(for:.milliseconds(roster == nil ? 900 : 1500))
        }
    }

    func submit(_ raw: String) {
        do { try handle(vxObject(Data(raw.utf8),limit:512_000)) }
        catch { stop(true) }
    }

    private func handle(_ event: VXJSON) throws {
        try tick()
        guard projection.accepts(event), let action = event["action"] as? String else { throw VxFailure.invalid }
        if event["api"] as? String == "toWidget", event["response"] != nil {
            if !(event["requestId"] as? String ?? "").hasPrefix("vx-") { try forward(event) }
            return
        }
        guard event["api"] as? String == "fromWidget", event["response"] == nil else { return }
        let data = event["data"] as? VXJSON ?? [:]
        switch action {
        case "im.vector.hangup","io.element.close":
            stop(false)
        case "io.element.join",ConferenceProjection.mute:
            try emit(ConferenceProjection.reply(event))
        case ConferenceWire.admission:
            guard projection.permitsTicket(data), !busy else { throw VxFailure.access }
            busy = true
            if requested == nil { requested = .now }
            run { session in
                let token = try await session.grant()
                try session.tick()
                session.busy = false
                try session.projection.admitted()
                if session.issued == nil {
                    session.issued = .now
                    session.run { try await $0.monitor() }
                }
                try session.emit(ConferenceProjection.reply(event,token))
            }
        case "send_to_device":
            guard admitted else { throw VxFailure.access }
            run { try await $0.distribute(event,data:data) }
        default:
            if projection.forward(action,data) { try forward(event) }
            else {
                for frame in try projection.handle(event) { try emit(frame) }
                if projection.left { stop(false) }
            }
        }
    }

    private func distribute(_ event: VXJSON, data: VXJSON) async throws {
        guard data["type"] as? String == ConferenceWire.media, let sends = data["messages"] as? VXJSON,
              (1...ConferenceWire.limit).contains(sends.count) else { throw VxFailure.invalid }
        var targets = [ConferenceDevice:VXJSON]()
        for (user,mapping) in sends {
            guard let list = mapping as? VXJSON, (1...ConferenceWire.limit).contains(list.count) else { throw VxFailure.invalid }
            for (device,contents) in list {
                let id = ConferenceDevice(user:user,id:device)
                guard targets.count < ConferenceWire.limit, id.valid,
                      var payload = contents as? VXJSON, payload["room_id"] as? String == projection.room
                else { throw VxFailure.invalid }
                payload["room_id"] = review.invitation.proofID
                targets[id] = payload
            }
        }
        var failures = [String:[String]]()
        await withTaskGroup(of:(ConferenceDevice,Bool).self) { group in
            for (peer,payload) in targets {
                group.addTask { [protection] in (peer,await protection.send(payload,to:peer)) }
            }
            for await (peer,sent) in group where !sent { failures[peer.user,default:[]].append(peer.id) }
        }
        guard admitted else { return }
        missed?(!failures.isEmpty)
        try emit(ConferenceProjection.reply(event,failures.isEmpty ? [:] : ["failures":failures]))
    }

    func stop(_ failed: Bool = false) {
        guard !closed else { return }
        closed = true
        driverTask?.cancel()
        driverTask = nil
        if let readerTask, let bridge {
            ConferenceWidgetRead.stop(readerTask,handle:bridge.handle,widget:projection.widget)
        }
        readerTask = nil
        bridge = nil
        subscription?.cancel()
        subscription = nil
        protection.close()
        for task in queue.values { task.cancel() }
        queue.removeAll()
        output = nil
        attendance = nil
        missed = nil
        ended?(failed)
        ended = nil
    }
}

// The pinned SDK has no handle.close(). A local API version request wakes a
// blocked recv without consulting the server, the room, or the WebKit page.
// Dropping the final handle then closes the channel to the driver.
@MainActor enum ConferenceWidgetRead {
    static func start(_ handle: any WidgetDriverHandleProtocol,
                      receive: @escaping @MainActor (String?) -> Void) -> Task<Void,Never> {
        Task {
            while !Task.isCancelled {
                let raw = await handle.recv()
                guard !Task.isCancelled else { return }
                receive(raw)
                if raw == nil { return }
            }
        }
    }

    static func stop(_ reader: Task<Void,Never>, handle: any WidgetDriverHandleProtocol, widget: String) {
        reader.cancel()
        let request: VXJSON = ["api":"fromWidget","widgetId":widget,"requestId":"vx-" + UUID().uuidString,
                               "action":"supported_api_versions","data":VXJSON()]
        if let value = try? vxData(request) { _ = handle.send(msg:String(decoding:value,as:UTF8.self)) }
    }
}
