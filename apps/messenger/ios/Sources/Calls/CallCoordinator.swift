// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import SwiftUI
#if canImport(Network)
import Network
#endif

struct CallChoices: Equatable {
    var route: CallRoute?
    var voice: CallVoice = .original
    var blur = false
    var withoutCamera = false
    var saveData = false

    func valid(video: Bool, incoming: Bool, hardened: Bool, requireRelay: Bool = false) -> Bool {
        (!requireRelay || route == .relay) &&
        (!withoutCamera || (incoming && video)) && (!blur || (video && !withoutCamera)) &&
            (hardened || (voice == .original && !blur))
    }
}

struct CallAccess: Equatable {
    let microphone: Bool
    let camera: Bool

    static var current: Self {
        Self(microphone: AVCaptureDevice.authorizationStatus(for: .audio) == .authorized,
             camera: AVCaptureDevice.authorizationStatus(for: .video) == .authorized)
    }

    func permits(mic: Bool, video: Bool) -> Bool {
        (!mic || microphone) && (!video || camera)
    }
}

@MainActor final class CallCoordinator: ObservableObject {
    enum Stage { case idle, review, authorizing, preview, ringing, connecting, connected, failed }
    @Published private(set) var stage = Stage.idle
    @Published private(set) var peerID = ""
    @Published private(set) var incoming = false
    @Published private(set) var video = false
    @Published private(set) var status = ""
    @Published private(set) var browser: CallBrowser?
    @Published private(set) var muted = false
    @Published private(set) var camera = false
    @Published private(set) var paused = false
    @Published private var pendingVoice: CallVoice?
    var switchingVoice: Bool { pendingVoice != nil }
    @Published private(set) var audio = CallAudioState()
    @Published private(set) var elapsedSeconds: Int?
    private let phoneAudio = CallPhoneAudio()
    @Published private(set) var expandedVideo = false
    @Published private(set) var previewCamera = false
    @Published var choices = CallChoices() {
        didSet { if oldValue.route != choices.route { invalidateReadiness() } }
    }
    @Published private(set) var readiness = CallRelayReadiness.idle
    @Published private var routeHint: CallRouteHint?
    @Published private var retrying = false
    private var checking: Task<Void, Never>?
    private var relayMemory = CallRelayMemory()
    private var pairedPath: UUID?
    private var forgetRoute: Task<Void, Never>?
    private weak var relayTest: CallRelayProbe?
    @Published private(set) var shortcuts = CallShortcuts()
    func rememberCalls(_ enabled: Bool) {
        shortcuts.enable(userID,enabled && open && !maximum)
    }

    private var connection: CallConnection?
    private var preferences: (@MainActor (Bool) throws -> VoicePreferences)?
    private var baseline: SavedCallMedia?
    private var resumeBlur = false
    private var userID = ""
    private var roomID = ""
    private var relay: CallRelay?
    private var idleTimer: Bool?
    private var generation = UUID()
    private var page = UUID()
    private var setup: Task<Void, Never>?
    private var monitor: Task<Void, Never>?
    private var deadline: Task<Void, Never>?
    private var accessWatch: Task<Void, Never>?
    private var delivery: Task<Void, Never>?
    private var sending: AsyncStream<String>.Continuation?
    private var recent = [String: Int64]()
    private var answered = false
    private var continuity: CallContinuity?
    #if canImport(Network)
    private var network: NWPathMonitor?
    private var hasInitialPath = false
    private var networkID = UUID()
    #endif
    private var reviewed = CallChoices()

    var hardened: Bool { connection?.hardened() == true }
    var visible: Bool { stage != .idle }
    var maximum: Bool { connection?.requiresRelay() == true }
    var relayOnly: Bool { maximum || baseline?.relayOnly != false }
    var incomingSignal: ForegroundCallSignal {
        guard incoming, stage == .review, let baseline, active(generation), saved(false) == baseline else { return .quiet }
        return baseline.hours.signal(baseline.alert,maximum:maximum)
    }
    var invitationExpiry: Int64 { relay?.invite.expires ?? 0 }
    var mediaIssue: VoicePreferenceIssue? { issue(choices) }
    var canPreview: Bool { stage == .review && mediaIssue == nil && acceptable(choices) }
    var canStart: Bool { canPreview && readiness.permits(choices.route) }
    var detail: String? {
        guard answered else { return nil }
        if retrying {
            return stage == .connected ? "Reconnecting to the call service. Audio can continue." :
                "Retrying call setup. Check that both phones are online."
        }
        switch stage {
        case .ringing: return "Your microphone stays off until they answer."
        case .connecting:
            if continuity?.established == true { return "Give audio up to 25 seconds to return." }
            return routeHint?.progress ?? "Waiting for the other phone."
        case .connected where paused: return "Incoming audio is paused on this iPhone."
        default: return nil
        }
    }
    private var open: Bool { UIApplication.shared.applicationState == .active && !UIScreen.main.isCaptured }

    func configure(userID: String, preferences: @escaping @MainActor (Bool) throws -> VoicePreferences,
                   connection: CallConnection) {
        if self.userID != userID { reset() }
        self.userID = userID
        self.connection = connection
        self.preferences = preferences
    }

    func reset() {
        stopNetwork()
        finish(notify: answered || !incoming)
        connection = nil
        preferences = nil
        userID = ""
        recent.removeAll()
        shortcuts = CallShortcuts()
    }

    func dial(roomID: String, peerID: String, video: Bool) {
        guard stage == .idle, connection != nil, !userID.isEmpty, open else { return }
        guard (try? CallInvitation.make(roomID: roomID, caller: userID, callee: peerID, video: video)) != nil else {
            finish(notify: false, error: CallFailure.identity)
            return
        }
        relayTest?.stop()
        if relay != nil { finish(notify: false) }
        self.roomID = roomID
        self.peerID = peerID
        self.video = video
        reviewMedia()
    }

    // Call only with authenticated, decrypted content. Consume even a stale call
    // event so no invitation, signal key or media key ever becomes a chat row.
    @discardableResult func offer(content: Data, roomID: String, sender: String) -> Bool {
        guard let message = try? JSONSerialization.jsonObject(with: content) as? [String: Any],
              message[CallInvitation.field] != nil else { return false }
        guard open, let connection, stage == .idle, relay == nil,
              let invite = try? CallInvitation.parse(content: content, roomID: roomID, sender: sender, userID: userID)
        else { return true }
        recent = recent.filter { $0.value > CallInvitation.now }
        guard recent[invite.id] == nil, recent.count < 64,
              let channel = try? CallRelay(invite, userID: userID, connection: connection,
                                           alwaysRelay: (try? preferences?(false).relayOnly) != false) else { return true }
        relayTest?.stop()
        recent[invite.id] = invite.expires
        relay = channel
        incoming = true
        self.roomID = roomID
        peerID = sender
        video = invite.video
        setDeadline(invite)
        watch(channel)
        return true
    }

    private func saved(_ verify: Bool) -> SavedCallMedia? {
        guard let preferences else { return nil }
        return try? preferences(verify).call(video:video)
    }

    private func reviewMedia() {
        baseline = saved(true)
        if let baseline {
            choices.voice = baseline.voice
            choices.blur = baseline.blur
            choices.saveData = baseline.saveData
            if relayOnly { choices.route = .relay }
        }
        stage = .review
        observeNetwork()
    }

    func keepCameraOff(_ off: Bool) {
        guard stage == .review, incoming, video, choices.withoutCamera != off else { return }
        if off { resumeBlur = choices.blur }
        choices.withoutCamera = off
        choices.blur = off ? false : resumeBlur
    }

    private func issue(_ settings: CallChoices, verify: Bool = false) -> VoicePreferenceIssue? {
        guard let baseline else { return .unavailable }
        return baseline.problem(current:saved(verify),voice:settings.voice,blur:settings.blur,
                                camera:video && !settings.withoutCamera,entitled:hardened)
    }

    private func acceptable(_ settings: CallChoices) -> Bool {
        settings.valid(video: video, incoming: incoming, hardened: hardened, requireRelay: relayOnly)
    }

    private func active(_ id: UUID) -> Bool {
        id == generation && open && (!switchingVoice || hardened) &&
            (stage == .idle || stage == .review || (acceptable(reviewed) && issue(reviewed) == nil)) &&
            connection?.localCheck?(roomID, peerID) != false && continuity?.timeout() == nil
    }

    private func check(_ id: UUID) throws {
        try Task.checkCancellation()
        if let failure = continuity?.timeout() { throw failure }
        guard active(id) else { throw CallFailure.denied }
    }

    private func setDeadline(_ invite: CallInvitation) {
        let id = generation
        continuity = CallContinuity(invitation: invite)
        deadline?.cancel()
        deadline = Task { [weak self] in
            while !Task.isCancelled {
                do { try await Task.sleep(for: .milliseconds(300)) } catch { return }
                guard let self, self.generation == id else { return }
                if let failure = self.continuity?.timeout() {
                    self.finish(notify: self.answered || !self.incoming, error: self.stage == .idle ? nil : failure)
                    return
                }
                if (self.answered || self.stage == .review) && !self.active(id) {
                    self.finish(notify: self.answered, error: CallFailure.denied)
                    return
                }
                if let elapsed = self.continuity?.elapsed(), elapsed != self.elapsedSeconds {
                    self.elapsedSeconds = elapsed
                    self.refreshAudio()
                }
                if self.continuity?.shouldSample() == true { self.command(.checkAudio) }
            }
        }
    }

    func invalidateReadiness() {
        checking?.cancel()
        checking = nil
        if readiness != .idle { readiness = .idle }
    }

    func checkRelay() {
        invalidateReadiness()
        guard stage == .review, choices.route == .relay, let connection else { return }
        guard active(generation) else { readiness = .unavailable; return }
        let id = generation, request = UUID()
        readiness = .checking(request)
        checking = Task { [weak self] in
            guard self?.readiness == .checking(request) else { return }
            guard self?.active(id) == true else { self?.readiness.complete(request,ok:false); return }
            let ok = (try? await CallTurn.check(connection)) != nil
            guard let self, !Task.isCancelled, id == self.generation, self.stage == .review,
                  self.choices.route == .relay, self.readiness == .checking(request) else { return }
            let valid = ok && self.active(id)
            self.readiness.complete(request, ok:valid)
            self.checking = nil
        }
    }

    func runRelayTest(_ test: CallRelayProbe, owner: String, permitted: @escaping @MainActor () -> Bool) {
        guard let connection, relayTest == nil, userID == owner, stage == .idle, relay == nil,
              !maximum, open, permitted() else { test.stop(); return }
        let id = generation
        relayTest = test
        observeNetwork()
        var start: UUID?
        test.begin(connection, starting: { [weak self] in start = self?.relayMemory.path }, permitted: { [weak self] in
            guard let self else { return false }
            return self.generation == id && self.stage == .idle && self.relay == nil &&
                self.userID == owner && !self.maximum && self.open && permitted()
        }, complete: { [weak self, weak test] tcp in
            guard let self, let test, test === self.relayTest else { return }
            self.relayTest = nil
            if let tcp, self.generation == id, self.open, permitted() {
                self.relayMemory.heard(tcp:tcp, started:start)
            }
            self.releaseNetwork()
        })
    }

    private func observeNetwork() {
        #if canImport(Network)
        guard network == nil else { return }
        let id = networkID
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self] path in
            let available = path.status == .satisfied
            Task { @MainActor [weak self] in
                guard let self, self.networkID == id else { return }
                self.relayMemory.changed(available:available)
                let changed = self.hasInitialPath
                self.hasInitialPath = true
                if changed {
                    // Pass no network or address information to the isolated call.
                    if self.answered { self.command(.networkChanged) }
                    if self.stage == .review, self.open { self.checkRelay() }
                    self.relayTest?.stop()
                    self.releaseNetwork()
                }
            }
        }
        network = monitor
        monitor.start(queue: DispatchQueue(label: "com.vellivex.call.network"))
        #endif
    }

    private func releaseNetwork() {
        guard stage == .idle || stage == .failed, relayTest == nil else { return }
        guard relayMemory.preferTCP() else { stopNetwork(); return }
        forgetRoute?.cancel()
        forgetRoute = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(600)) } catch { return }
            self?.releaseNetwork()
        }
    }

    private func stopNetwork() {
        forgetRoute?.cancel()
        forgetRoute = nil
        relayMemory.changed(available:false)
        #if canImport(Network)
        networkID = UUID()
        network?.cancel()
        network = nil
        hasInitialPath = false
        #endif
    }

    private func watch(_ channel: CallRelay) {
        let id = generation
        channel.retrying = { [weak self] retry in
            guard let self, self.generation == id else { return }
            self.retrying = retry
        }
        monitor = Task { [weak self] in
            do {
                while let self, self.generation == id {
                    let batch = try await channel.read()
                    try self.check(id)
                    if batch.ended { self.finish(notify: false); return }
                    if self.stage == .idle {
                        guard self.incoming, channel.invite.expires > CallInvitation.now else { throw CallFailure.stale }
                        self.reviewMedia()
                    }
                    for signal in batch.signals {
                        guard self.answered, let browser = self.browser,
                              let body = try JSONSerialization.jsonObject(with: Data(signal.utf8)) as? [String: Any],
                              let kind = body["type"] as? String,
                              channel.outgoing ? ["accept","answer"].contains(kind) : kind == "offer"
                        else { throw CallFailure.signal }
                        if kind == "accept" || body["restart"] as? Bool == true {
                            try await channel.validate()
                            try self.check(id)
                        }
                        if kind == "accept" {
                            try self.continuity?.accept()
                            self.stage = .connecting
                            self.status = "Starting microphone…"
                        }
                        guard self.continuity?.accepted == true else { throw CallFailure.sequence }
                        try await browser.apply(.receive, [body])
                        try self.check(id)
                    }
                    try await Task.sleep(for: .milliseconds(self.answered ? 350 : 1800))
                }
            } catch {
                guard let self, self.generation == id else { return }
                self.finish(notify: self.answered, error: self.stage == .idle ? nil : error)
            }
        }
    }

    func preview(camera: Bool) {
        guard stage == .review, !camera || (video && !choices.withoutCamera) else { return }
        previewCamera = camera
        begin(preview: true)
    }

    func start() {
        guard canStart else { return }
        begin(preview: false)
    }

    private func begin(preview: Bool) {
        guard open, let connection else { return }
        let id = generation
        let sample = page
        let settings = choices
        if let issue = issue(settings,verify:true) { status = issue.message; return }
        guard acceptable(settings) else { return }
        let mic = !preview || !previewCamera
        let camera = preview ? previewCamera : video && !settings.withoutCamera
        // Permission dialogs can deactivate and lock the app. Only the labelled
        // setup controls may request access. Never auto-answer after a prompt.
        guard CallAccess.current.permits(mic: mic, video: camera) else {
            status = "Check call permissions before continuing."
            return
        }
        invalidateReadiness()
        reviewed = settings
        stage = .authorizing
        status = "Checking permissions…"
        // A local preview may never have an invitation deadline. Recheck the
        // session and selected effects even when WebKit has no events for us.
        accessWatch?.cancel()
        accessWatch = Task { [weak self] in
            while !Task.isCancelled {
                do { try await Task.sleep(for: .milliseconds(300)) } catch { return }
                guard let self, self.generation == id, self.page == sample, !self.answered else { return }
                guard self.active(id) else {
                    self.finish(notify: !self.incoming, error: CallFailure.denied)
                    return
                }
            }
        }
        setup = Task { [weak self] in
            guard let self else { return }
            do {
                try self.check(id)
                let browser = try CallBrowser(microphone: mic, camera: camera, authorized: { [weak self] in
                    self?.active(id) == true && self?.page == sample
                }, event: { [weak self] kind, value in
                    guard let self, self.generation == id, self.page == sample else { return }
                    self.event(kind, value)
                })
                self.browser = browser
                self.status = preview ? "Preparing local preview…" : "Checking protected media…"
                try await browser.waitUntilReady(preview: preview)
                try self.check(id)
                if preview {
                    if let issue = self.issue(settings,verify:true) { throw issue }
                    self.stage = .preview
                    try await browser.apply(.preview, [camera, settings.voice.rawValue, settings.blur])
                    return
                }
                guard let route = settings.route else { throw CallFailure.denied }
                let channel: CallRelay
                if self.incoming {
                    guard let existing = self.relay else { throw CallFailure.stale }
                    channel = existing
                } else {
                    let invite = try CallInvitation.make(roomID: self.roomID, caller: self.userID, callee: self.peerID, video: self.video)
                    channel = try CallRelay(invite, userID: self.userID, connection: connection,
                                            alwaysRelay:self.relayOnly)
                    self.relay = channel
                    self.setDeadline(invite)
                }
                let turn = try await channel.turn(route)
                let credentials: Any = turn.map { $0.credentials as Any } ?? NSNull()
                try self.check(id)
                guard route != .relay || turn != nil else { throw CallFailure.relay }
                if channel.outgoing { try await channel.create() }
                try await channel.validate()
                try self.check(id)
                guard channel.invite.expires > CallInvitation.now else { throw CallFailure.stale }
                if self.incoming { try self.continuity?.accept() }
                self.accessWatch?.cancel()
                self.accessWatch = nil
                if let issue = self.issue(settings,verify:true) { throw issue }
                self.answered = true
                self.idleTimer = UIApplication.shared.isIdleTimerDisabled
                UIApplication.shared.isIdleTimerDisabled = true
                self.pairedPath = route == .relay && turn?.paired == true ? self.relayMemory.path : nil
                let preferTCP = self.pairedPath != nil && self.relayMemory.preferTCP()
                self.camera = camera
                self.stage = self.incoming ? .connecting : .ringing
                self.status = self.incoming ? "Connecting…" : "Ringing…"
                self.writer(channel)
                let keys = try channel.invite.mediaKeys(for: self.userID)
                try await browser.apply(.start, [channel.outgoing, self.video, route == .discover, credentials,
                    route == .relay, camera, settings.withoutCamera, preferTCP, settings.saveData, keys,
                    settings.voice.rawValue, settings.blur])
                try self.check(id)
                if channel.outgoing { self.watch(channel) }
            } catch {
                guard self.generation == id, self.page == sample else { return }
                if preview { self.endPreview(error: error) }
                else { self.finish(notify: !self.incoming || self.answered, error: error) }
            }
        }
    }

    private func writer(_ channel: CallRelay) {
        let id = generation
        let (stream, writer) = AsyncStream<String>.makeStream(bufferingPolicy: .bufferingOldest(4))
        sending = writer
        delivery = Task { [weak self] in
            do {
                for await signal in stream {
                    guard let self else { return }
                    try self.check(id)
                    try await channel.write(signal)
                }
            } catch {
                guard let self, self.generation == id else { return }
                self.finish(notify: true, error: error)
            }
        }
    }

    private func event(_ kind: String, _ value: Any?) {
        guard active(generation) else { interrupt(); return }
        let text = value as? String
        switch kind {
        case "preview" where stage == .preview:
            switch text {
            case "record": status = "Speak now. Recording 2½ seconds locally…"
            case "play": status = "Playing your preview…"
            case "camera": status = "Only you can see this preview"
            case "done": endPreview()
            default: endPreview(error: CallFailure.media)
            }
        case "failure":
            if stage == .preview { endPreview(error: CallFailure.media) }
            else {
                finish(notify: true, error: Self.mediaFailure(text, route: reviewed.route))
            }
        case "send":
            guard answered, let text, let sending, text.utf8.count <= 70_000,
                  case .enqueued = sending.yield(text) else { finish(notify: true, error: CallFailure.signal); return }
        case "routeHint" where answered:
            guard stage == .connecting, continuity?.accepted == true, continuity?.established == false,
                  let hint = CallRouteHint(text, route:reviewed.route) else { return }
            routeHint = hint
        case "relayAudio" where answered:
            guard stage == .connected, continuity?.established == true, reviewed.route == .relay,
                  let pairedPath, text == "tcp" || text == "udp" else { return }
            relayMemory.heard(tcp:text == "tcp", started:pairedPath)
            self.pairedPath = nil
        case "status" where answered:
            guard text == "connecting" || text == "connected" || text == "reconnecting" else { return }
            routeHint = nil
            do { try continuity?.media(connected: text == "connected") }
            catch { finish(notify: true, error: error); return }
            if text == "connected" {
                if !maximum { shortcuts.connected(userID,room:roomID) }
                stage = .connected
                status = "Connected"
                elapsedSeconds = continuity?.elapsed()
                refreshAudio()
            } else {
                stage = .connecting
                status = text == "reconnecting" ? "Reconnecting…" : "Connecting…"
            }
        case "toggleVideo": toggleVideoSize()
        case "paused": paused = value as? Bool == true
        case "cameraOff": camera = false
        case "voice":
            guard let text, let next = CallVoice(rawValue: text), next == pendingVoice, hardened else {
                finish(notify: answered, error: CallFailure.media)
                return
            }
            choices.voice = next
            reviewed.voice = next
            pendingVoice = nil
        default: break
        }
    }

    func endPreview(error: Error? = nil) {
        guard stage == .preview || stage == .authorizing else { return }
        page = UUID()
        accessWatch?.cancel()
        accessWatch = nil
        setup?.cancel()
        browser?.stop()
        browser = nil
        reviewed = CallChoices()
        stage = .review
        status = error.map { Self.reason($0) } ?? ""
    }

    func refreshAudio() {
        guard answered, stage == .connected || stage == .connecting else { return }
        let route = phoneAudio.output
        if audio.output != route { audio.refresh(route) }
    }

    func toggleSpeaker() {
        guard stage == .connected, answered, active(generation) else { return }
        audio.toggle(active: true, on: phoneAudio)
    }

    func toggleVideoSize() {
        guard video, stage == .connected, !paused else { return }
        expandedVideo.toggle()
    }
    func mute() { muted.toggle(); command(.mute, [muted]) }
    func toggleCamera() {
        guard video && !reviewed.withoutCamera else { return }
        camera.toggle()
        command(.camera, [camera])
    }
    func switchCamera() { if camera { command(.flip) } }
    func resumePlayback() { command(.playback) }
    func editMask() { if camera && reviewed.blur && hardened { command(.mask, [true]) } }
    func changeVoice(_ next: CallVoice) {
        guard stage == .connected, hardened, !switchingVoice else { return }
        pendingVoice = next
        command(.voice, [next.rawValue])
    }
    private func command(_ command: CallBrowser.Command, _ values: [Any] = []) {
        guard answered, let browser else { return }
        let id = generation
        Task { [weak self] in
            do { try await browser.apply(command, values) }
            catch {
                guard let self, self.generation == id else { return }
                self.finish(notify: true, error: error)
            }
        }
    }

    func dismiss() { finish(notify: true) }
    func interrupt() { stopNetwork(); finish(notify: answered || !incoming) }

    private func finish(notify: Bool, error: Error? = nil) {
        let result = error.map { error -> String in
            if let failure = error as? CallFailure, failure == .media || failure == .relay {
                if let routeHint { return routeHint.recovery(reviewed.route) }
                if continuity?.established == true, stage == .connecting {
                    return "Audio didn’t return. Check both phones’ connections and try again."
                }
            }
            return Self.reason(error)
        } ?? ""
        generation = UUID()
        invalidateReadiness()
        relayTest?.stop()
        retrying = false
        pairedPath = nil
        routeHint = nil
        page = UUID()
        accessWatch?.cancel()
        accessWatch = nil
        setup?.cancel()
        monitor?.cancel()
        deadline?.cancel()
        sending?.finish()
        delivery?.cancel()
        setup = nil
        monitor = nil
        deadline = nil
        delivery = nil
        sending = nil
        browser?.stop()
        browser = nil
        relay?.close(notify: notify)
        relay = nil
        answered = false
        if let idleTimer { UIApplication.shared.isIdleTimerDisabled = idleTimer }
        idleTimer = nil
        phoneAudio.releaseRoute()
        audio = CallAudioState()
        elapsedSeconds = nil
        continuity = nil
        camera = false
        muted = false
        paused = false
        pendingVoice = nil
        expandedVideo = false
        choices = CallChoices()
        baseline = nil
        resumeBlur = false
        reviewed = CallChoices()
        peerID = ""
        roomID = ""
        incoming = false
        video = false
        status = result
        stage = error == nil ? .idle : .failed
        releaseNetwork()
    }

    static func mediaFailure(_ reason: String?, route: CallRoute?) -> CallFailure {
        if reason == "protection" { return .unsupported }
        if reason == "route", route == .relay { return .relay }
        return .media
    }

    private static func reason(_ error: Error) -> String {
        switch error {
        case let issue as VoicePreferenceIssue: return issue.message
        case CallFailure.identity: return "Verify this contact again before calling."
        case CallFailure.stale, CallFailure.http(404): return "This invitation expired or the call ended."
        case CallFailure.denied: return "Check camera and microphone access, Hardened and screen recording before trying again."
        case CallFailure.unsupported: return "Protected media is unavailable on this iPhone. A protected call is required."
        case CallFailure.relay: return "The private relay is unavailable or at capacity. No direct connection was attempted."
        case CallFailure.limit: return "This call reached the one-hour limit."
        case CallFailure.media: return "The selected media could not be prepared or played. Check your connection and permissions."
        default: return "The call service could not complete this request. Please try again later."
        }
    }
}
