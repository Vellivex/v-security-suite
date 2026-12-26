// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import SwiftUI

@MainActor final class PrivateConferenceCoordinator: ObservableObject {
    enum Step { case idle, checking, review, preparing, calling, failed }
    @Published private(set) var step = Step.idle
    @Published private(set) var groupID: String?
    @Published private(set) var video = false
    @Published private(set) var joining = false
    @Published private(set) var status = ""
    @Published private(set) var browser: ConferenceBrowser?
    @Published private(set) var participants = [String]()
    @Published private(set) var delayed = false
    @Published private(set) var audio = CallAudioState()
    private let phoneAudio = CallPhoneAudio()
    @Published var voice = CallVoice.original
    @Published var blur = false
    @Published var saveData = false
    private var session: ConferenceSession?
    private var invitation: PrivateCallInvite?
    private var baseline: SavedCallMedia?
    private var generation = UUID()
    private var work, monitor: Task<Void,Never>?
    private var idleTimer: Bool?
    var busy: Bool { step != .idle }
    private var foreground: Bool {
        UIApplication.shared.applicationState == .active && UIApplication.shared.isProtectedDataAvailable &&
            !UIScreen.main.isCaptured
    }

    func review(_ group: VxRoster, messenger model: VxMessenger, invite: PrivateCallInvite?, video: Bool) {
        guard !busy, foreground, let owner = model.userID, model.conferenceAllowed(owner),
              let latest = model.group(group.id), same(group,latest),
              invite?.fits(latest,owner:owner) ?? latest.canPost(owner) else { return }
        groupID = group.id
        joining = invite != nil
        invitation = invite
        self.video = video
        step = .checking
        guard let choice = try? model.voicePreferences().call(video:video) else {
            fail(VoicePreferenceIssue.unavailable.message)
            return
        }
        baseline = choice
        voice = choice.voice
        blur = choice.blur
        let id = generation
        work = Task { [weak self,weak model] in
            guard let self, let model else { return }
            do {
                try await model.checkConferenceService(owner)
                guard self.generation == id, self.foreground, let current = model.group(group.id),
                      self.same(group,current) else { throw VxFailure.changed }
                self.step = .review
            } catch {
                if self.generation == id { self.fail("Private group calling is unavailable. Check your connection and group.") }
            }
        }
    }

    private func same(_ group: VxRoster, _ other: VxRoster) -> Bool {
        other.id == group.id && other.creator == group.creator && other.revision == group.revision &&
        other.members == group.members && other.readOnly == group.readOnly && other.admins == group.admins &&
        other.status == .joined && !other.keyConflict && !other.paused
    }

    func mediaIssue(_ model: VxMessenger, verify: Bool = false) -> VoicePreferenceIssue? {
        guard let baseline else { return .unavailable }
        return baseline.problem(current:try? model.voicePreferences(verify:verify).call(video:video),
                                voice:voice,blur:blur,camera:video,entitled:model.entitlementCurrent)
    }

    func approve(_ group: VxRoster, messenger model: VxMessenger) {
        if let issue = mediaIssue(model,verify:true) { fail(issue.message); return }
        guard step == .review, group.id == groupID, let owner = model.userID, model.conferenceAllowed(owner),
              foreground, let latest = model.group(group.id), same(group,latest),
              CallAccess.current.permits(mic:true,video:video), !blur || video,
              model.entitlementCurrent || (voice == .original && !blur) else { stop(); return }
        let id = generation, requestedVideo = video, effects = voice != .original || blur
        let reviewedVoice = voice, reviewedBlur = blur, reviewedSaveData = saveData
        step = .preparing
        status = joining ? "Checking the invitation…" : "Sending encrypted invitations…"
        work = Task { [weak self,weak model] in
            guard let self, let model else { return }
            do {
                let approved: PrivateCallInvite
                if let existing = self.invitation {
                    guard existing.fits(latest,owner:owner) else { throw VxFailure.expired }
                    approved = existing
                } else {
                    guard latest.canPost(owner), latest.messages.allSatisfy({ item in
                        guard item.expires > vxNow(), let other = PrivateCallInvite.parse(item.content) else { return true }
                        return !other.fits(latest,owner:owner) && (item.sender != owner || item.confirmed)
                    }) else { throw VxFailure.changed }
                    let scope = try PrivateCallInvite.scope(group:group.id,creator:group.creator,
                                                           members:group.members,revision:group.revision)
                    approved = try PrivateCallInvite.make(scope:scope,video:requestedVideo)
                    try await model.postGroup(group.id,content:approved.content(),expires:approved.expires,revision:group.revision)
                    // A durable queue entry is not a confirmed invitation.
                    for _ in 0..<40 {
                        guard let current = model.group(group.id), self.same(group,current),
                              self.generation == id, self.foreground else { throw VxFailure.changed }
                        if approved.fits(current,owner:owner) { break }
                        try await Task.sleep(for:.milliseconds(200))
                    }
                }
                guard let actual = model.group(group.id), self.same(group,actual), self.generation == id
                else { throw VxFailure.changed }
                let review = try PrivateCallReview(group:actual,invite:approved,owner:owner)
                let allowed: @MainActor () -> Bool = { [weak self,weak model] in
                    guard let self, let model, self.generation == id, self.foreground,
                          model.conferenceAllowed(owner), !effects || model.entitlementCurrent,
                          self.voice == reviewedVoice, self.blur == reviewedBlur, self.saveData == reviewedSaveData,
                          self.mediaIssue(model) == nil,
                          CallAccess.current.permits(mic:true,video:requestedVideo) else { return false }
                    return review.valid(model.group(group.id))
                }
                guard allowed() else { throw VxFailure.changed }
                self.status = "Checking participants and preparing the lobby…"
                let session = try await ConferenceSession.open(model,review,video:requestedVideo,current:allowed)
                guard allowed() else { session.stop(); throw VxFailure.changed }
                if let issue = self.mediaIssue(model,verify:true) { session.stop(); throw issue }
                let page = try ConferencePage(fragment:session.fragment,voice:reviewedVoice.rawValue,
                                              blur:reviewedBlur,saveData:reviewedSaveData)
                self.session = session
                let browser = ConferenceBrowser(page:page,video:requestedVideo,effects:effects,capture:true,
                    authorized:allowed, receive:{ [weak session] in session?.submit($0) },failure:{ [weak self] in
                        if self?.generation == id { self?.fail("The protected call page became unavailable.") }
                    })
                self.browser = browser
                session.output = { [weak browser] in browser?.send($0) }
                session.attendance = { [weak self] in if self?.generation == id { self?.participants = $0 } }
                session.missed = { [weak self] in if self?.generation == id { self?.delayed = $0 } }
                session.ended = { [weak self] failed in
                    guard let self, self.generation == id else { return }
                    if failed { self.fail("The group call ended. Check the connection and verified group members.") }
                    else { self.stop() }
                }
                self.idleTimer = UIApplication.shared.isIdleTimerDisabled
                UIApplication.shared.isIdleTimerDisabled = true
                self.step = .calling
                self.watch(session,browser,id:id,allowed:allowed)
                session.start()
            } catch {
                if case VxLog.Issue.conflict = error { model.recordLogConflict() }
                if self.generation == id {
                    self.fail("Could not join. Review the current group and any pending invitation before trying again.")
                }
            }
        }
    }

    private func watch(_ session: ConferenceSession, _ browser: ConferenceBrowser, id: UUID,
                       allowed: @escaping @MainActor () -> Bool) {
        monitor = Task { [weak self,weak session,weak browser] in
            let deadline = ContinuousClock.now.advanced(by:.seconds(75))
            while !Task.isCancelled {
                guard let self, self.generation == id, let session, let browser else { return }
                do {
                    guard allowed() else { throw VxFailure.access }
                    try session.tick()
                    browser.mount()
                    self.refreshAudio()
                    if !browser.started && ContinuousClock.now >= deadline { throw VxFailure.offline }
                    try await Task.sleep(for:.milliseconds(250))
                } catch {
                    if self.generation == id { self.fail("The invitation, access or connection changed. The call ended.") }
                    return
                }
            }
        }
    }

    func refreshAudio() {
        let route: CallOutput = session?.canRouteAudio == true ? phoneAudio.output : .unknown
        if audio.output != route { audio.refresh(route) }
    }

    func toggleSpeaker() {
        guard step == .calling, foreground, session?.canRouteAudio == true else { return }
        audio.toggle(active:true,on:phoneAudio)
    }

    private func release() {
        generation = UUID()
        work?.cancel()
        work = nil
        monitor?.cancel()
        monitor = nil
        browser?.close()
        browser = nil
        session?.stop()
        session = nil
        phoneAudio.releaseRoute()
        audio = CallAudioState()
        if let prior = idleTimer { UIApplication.shared.isIdleTimerDisabled = prior }
        idleTimer = nil
        participants.removeAll()
        invitation = nil
        baseline = nil
        delayed = false
        voice = .original
        blur = false
        saveData = false
    }

    private func fail(_ message: String) {
        release()
        status = message
        step = .failed
    }
    func stop() {
        if !busy { return }
        release()
        status = ""
        groupID = nil
        step = .idle
    }
}

@MainActor struct PrivateConferenceControls: View {
    let group: VxRoster
    @ObservedObject private var messenger: VxMessenger
    @ObservedObject private var panel: PrivateConferenceCoordinator
    @State private var access = CallAccess.current
    @State private var incoming: PrivateCallInvite?

    init(group: VxRoster, messenger: VxMessenger) {
        self.group = group
        self.messenger = messenger
        self.panel = messenger.conference
    }

    private var owner: String { messenger.userID ?? "" }
    private var existing: PrivateCallInvite? {
        group.messages.reversed().lazy.compactMap { PrivateCallInvite.parse($0.content) }
            .first { $0.fits(group,owner:owner,now:messenger.clock) }
    }
    private var pending: Bool {
        group.messages.contains { !$0.confirmed && $0.sender == owner && $0.expires > messenger.clock &&
            PrivateCallInvite.parse($0.content) != nil }
    }
    private var presented: Binding<Bool> {
        Binding(get:{ panel.busy && panel.groupID == group.id },set:{ if !$0 { panel.stop() } })
    }

    var body: some View {
        let invite = existing
        // Keep the presentation anchor alive as the outbox changes from
        // unsent to pending to confirmed while its cover is on screen.
        VStack(spacing:0) {
            if pending {
                Text("Sending the call invitation…").font(.footnote)
            } else if group.members.count >= 2 && (invite != nil || group.canPost(owner)) {
                HStack(spacing:12) {
                    Button(invite == nil ? "Voice call" : "Join voice",systemImage:"phone.fill") {
                        panel.review(group,messenger:messenger,invite:invite,video:false)
                    }
                    Button(invite == nil ? "Video call" : "Join video",systemImage:"video.fill") {
                        panel.review(group,messenger:messenger,invite:invite,video:true)
                    }
                }.buttonStyle(.bordered).controlSize(.regular)
                    .disabled(!messenger.ready || messenger.calls.visible || panel.busy)
            }
        }
        // Opening an older thread must never start a ring. Join remains
        // available after the short foreground alert window closes.
        .onChange(of:invite) { _,next in incoming = next }
        .task(id:incoming?.proofID) { @MainActor in
            guard let call = incoming else { return }
            defer { if incoming == call { incoming = nil } }
            let until = call.expires - PrivateCallInvite.lifetime + CallInvitation.lifetime
            await ForegroundCallAlert.play(review:false,expires:until) {
                guard !messenger.maximumRequested, !panel.busy, !messenger.calls.visible,
                      messenger.pendingCall == nil, messenger.conferenceAllowed(owner),
                      let latest = messenger.group(group.id),
                      let message = call.confirmed(latest,owner:owner),
                      message.sender != owner, !messenger.blocked.contains(message.sender),
                      message.at > vxNow() - CallInvitation.lifetime else { return .quiet }
                return (try? messenger.voicePreferences().currentAlert(maximum:messenger.maximumRequested,group:true)) ?? .quiet
            }
        }
        .fullScreenCover(isPresented:presented,onDismiss:{ panel.stop() }) {
            NavigationStack {
                content
                    .navigationTitle(panel.video ? "Group video call" : "Group voice call")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement:.topBarTrailing) {
                            Button(panel.step == .calling ? "Leave" : "Close") { panel.stop() }
                                .tint(panel.step == .calling ? .red : .accentColor)
                        }
                    }
            }
            // The presenting chat may be offscreen during the lobby or call.
            // Keep its encrypted outbox and membership checks running here.
            .task { await messenger.watchGroups(group.id) }
            .privacySensitive()
            .interactiveDismissDisabled()
            .onDisappear { panel.stop() }
            .onReceive(NotificationCenter.default.publisher(for:UIScreen.capturedDidChangeNotification)) { _ in
                if UIScreen.main.isCaptured { panel.stop() }
            }
            .onReceive(NotificationCenter.default.publisher(for:UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in panel.stop() }
            .onReceive(NotificationCenter.default.publisher(for:AVAudioSession.interruptionNotification)) { event in
                if let raw = event.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt,
                   AVAudioSession.InterruptionType(rawValue:raw) == .began { panel.stop() }
            }
            .onReceive(NotificationCenter.default.publisher(for:AVAudioSession.mediaServicesWereResetNotification)) { _ in panel.stop() }
            .onReceive(NotificationCenter.default.publisher(for:AVAudioSession.mediaServicesWereLostNotification)) { _ in panel.stop() }
            .onReceive(NotificationCenter.default.publisher(for:AVAudioSession.routeChangeNotification)
                .receive(on: DispatchQueue.main)) { note in
                guard panel.step == .calling else { return }
                if let reason = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt,
                   AVAudioSession.RouteChangeReason(rawValue:reason) == .oldDeviceUnavailable {
                    panel.stop()
                } else { panel.refreshAudio() }
            }
        }
        .onChange(of:group.revision) { _,_ in if panel.groupID == group.id { panel.stop() } }
    }

    @ViewBuilder private var content: some View {
        switch panel.step {
        case .idle: EmptyView()
        case .checking: ProgressView("Checking the private call service…")
        case .preparing: ProgressView(panel.status).padding()
        case .failed:
            ContentUnavailableView("Call unavailable",systemImage:"phone.down.circle",description:Text(panel.status))
        case .calling:
            if let browser = panel.browser {
                VStack(spacing:4) {
                    if !panel.participants.isEmpty {
                        Menu {
                            ForEach(panel.participants,id:\.self) { user in Text(verbatim:user == owner ? "You" : user) }
                        } label: {
                            Label("\(panel.participants.count) verified participants",systemImage:"person.2.fill")
                        }.font(.callout)
                    }
                    if panel.delayed {
                        Text("Some participants have not received protected media.").font(.footnote).foregroundStyle(.orange)
                    }
                    if panel.audio.output != .unknown {
                        HStack {
                            Text(panel.audio.output.rawValue)
                            if panel.audio.output.builtIn {
                                Button(panel.audio.output == .speaker ? "Use earpiece" : "Use speaker",
                                       action:panel.toggleSpeaker).buttonStyle(.bordered)
                            }
                        }.font(.callout)
                        if panel.audio.unchanged {
                            Text("iPhone could not confirm the change. Check your audio output.").font(.footnote)
                        }
                    }
                    ConferenceSurface(browser:browser)
                }
            }
        case .review:
            Form {
                Section {
                    Text(verbatim:group.title).font(.headline)
                    DisclosureGroup("Review \(group.members.count) members") {
                        ForEach(group.members,id:\.self) { user in Text(verbatim:user == owner ? "You" : user) }
                    }
                    Text("Up to 20 people can join. Invitations and calls expire one hour after creation.")
                    Text("The call service receives a random ID. It can see who requests a place and their IP address. The group name and member list stay on the phones.")
                    Text("Keep Messenger open and unlocked. Changing the group or disconnecting a headset ends the call on this phone.")
                }
                Section("Before joining") {
                    CallPermissionSettings(camera:panel.video,embedded:true) { access = .current }
                    if let issue = panel.mediaIssue(messenger) {
                        Label(issue.message,systemImage:"exclamationmark.triangle").foregroundStyle(.orange)
                    } else if messenger.entitlementCurrent {
                        Picker("Voice",selection:$panel.voice) {
                            ForEach(CallVoice.allCases,id:\.self) { value in Text(value.rawValue).tag(value) }
                        }
                        if panel.video { Toggle("Blur the full picture",isOn:$panel.blur) }
                        Text("Changes here apply to this call only.").font(.footnote)
                    } else { Text("Original voice") }
                    if panel.video { Toggle("Use less video data",isOn:$panel.saveData) }
                    Text(panel.video && !panel.blur ? "The camera is unmasked. Check the preview in the lobby." :
                         "Check your microphone in the lobby before joining.").font(.footnote)
                }
                Button(panel.joining ? "Continue to lobby" : "Invite group and open lobby") {
                    panel.approve(group,messenger:messenger)
                }.disabled(!access.permits(mic:true,video:panel.video) || panel.mediaIssue(messenger) != nil)
            }
        }
    }
}
