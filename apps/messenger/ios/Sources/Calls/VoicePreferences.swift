// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

enum CallVoice: String, CaseIterable, Codable {
    case original = "Original", lower = "Lower", higher = "Higher", deep = "Deep", bright = "Bright"
}
extension StudioVoice: Codable {}

enum ForegroundCallSignal: String, CaseIterable, Codable {
    case quiet = "Silent", tap = "Tap", ring = "Sound and taps"

    func effective(maximum: Bool) -> Self {
        maximum && self == .ring ? .tap : self
    }
}

private struct DirectCallPreferences: Codable, Equatable {
    var relayOnly = false
    var alert = ForegroundCallSignal.tap
    var saveData: Bool?
    var group: Bool?
}

enum VoicePreferenceIssue: Error, Equatable {
    case unavailable, changed, expired, recordingReview

    var message: String {
        switch self {
        case .unavailable:
            return "Couldn’t read your saved choices. Check Voice and camera in Settings before continuing."
        case .changed:
            return "Your saved choices changed. Close this screen and review them again."
        case .recordingReview:
            return "Review and save recording defaults for this account in Voice and camera."
        case .expired:
            return "A selected effect needs Hardened access. Refresh access or change your saved choices in Settings."
        }
    }
}

// Kept inside the account's device-only keychain record. The inner encoding
// lets an unreadable preference be reset without erasing the account.
struct VoicePreferences: Codable, Equatable {
    private var version: Int
    private var direct: DirectCallPreferences?
    private var schedule: CallQuietHours?
    var quietHours: CallQuietHours {
        get { schedule ?? CallQuietHours(days:0) }
        set { schedule = newValue }
    }
    var groupAlerts: Bool {
        get { direct?.group == true }
        set { direct?.group = newValue ? true : nil }
    }
    func currentAlert(maximum: Bool,group: Bool = false,at now: Date = Date(),
                      calendar: Calendar = .autoupdatingCurrent) -> ForegroundCallSignal {
        if group && (!groupAlerts || maximum) { return .quiet }
        return quietHours.signal(incomingAlert,maximum:maximum,at:now,calendar:calendar)
    }
    var relayOnly: Bool {
        get { direct?.relayOnly ?? true }
        set { direct?.relayOnly = newValue }
    }
    var reduceCallVideo: Bool {
        get { direct?.saveData == true }
        set { direct?.saveData = newValue }
    }
    var incomingAlert: ForegroundCallSignal {
        get { direct?.alert ?? .quiet }
        set { direct?.alert = newValue }
    }
    let account: UUID
    var voiceCall = CallVoice.original
    var videoCall = CallVoice.original
    var blur = false
    var note = StudioVoice.original
    var clip = StudioVoice.original
    private(set) var needsRecordingReview: Bool

    init(account: UUID, legacy: Bool = false) {
        version = 3
        schedule = CallQuietHours()
        direct = DirectCallPreferences()
        self.account = account
        needsRecordingReview = legacy
    }

    static func read(_ data: Data?, account: UUID, legacy: Bool = false) throws -> Self {
        guard let data else { return Self(account:account,legacy:legacy) }
        guard data.count <= 1024, var saved = try? JSONDecoder().decode(Self.self,from:data),
              saved.account == account, saved.note != .muted,
              !saved.needsRecordingReview else { throw VoicePreferenceIssue.unavailable }
        // Retain every old effect. A truncated current record must never
        // quietly turn off an account's requirement to use the relay.
        if saved.version == 1 && saved.direct == nil {
            saved.version = 2
            saved.direct = DirectCallPreferences()
        }
        if saved.version == 2 {
            saved.version = 3
            if saved.schedule == nil { saved.schedule = CallQuietHours() }
        }
        guard saved.version == 3, saved.quietHours.valid, saved.direct != nil else { throw VoicePreferenceIssue.unavailable }
        return saved
    }

    // An expired receipt must not silently clear another protected selection.
    // Permit an explicit removal, retaining each untouched choice.
    func encoded(replacing old: Self, entitled: Bool) throws -> Data {
        guard old.account == account, version == 3, quietHours.valid, direct != nil, note != .muted else { throw VoicePreferenceIssue.changed }
        guard entitled || (
            (voiceCall == .original || voiceCall == old.voiceCall) &&
            (videoCall == .original || videoCall == old.videoCall) && (!blur || old.blur) &&
            (note == .original || note == old.note) && (clip == .original || clip == old.clip)
        ) else { throw VoicePreferenceIssue.expired }
        var saved = self
        saved.needsRecordingReview = false
        return try JSONEncoder().encode(saved)
    }

    func call(video: Bool) -> SavedCallMedia {
        SavedCallMedia(account:account,video:video,voice:video ? videoCall : voiceCall,blur:video && blur,
                       relayOnly:relayOnly,alert:incomingAlert,hours:quietHours,saveData:video && reduceCallVideo)
    }

    // Privacy studio always starts protected. A natural voice requires a
    // deliberate choice for each video and is never preset in that editor.
    func studioVoice(for kind: StudioKind, entitled: Bool) throws -> StudioVoice {
        guard entitled else { throw VoicePreferenceIssue.expired }
        guard !needsRecordingReview else { throw VoicePreferenceIssue.recordingReview }
        switch kind {
        case .note:
            guard note != .muted else { throw VoicePreferenceIssue.unavailable }
            return note == .original ? .lower : note
        case .video: return clip == .original ? .muted : clip
        case .photo: return .muted
        }
    }

    func permitsOriginal(_ kind: StudioKind, hasAudio: Bool = true, confirmed: Bool,
                         current: Self?) -> Bool {
        if kind == .photo || (kind == .video && !hasAudio) { return true }
        guard !needsRecordingReview, current == self else { return false }
        return confirmed || !needsOriginalConsent(for:kind)
    }

    func needsOriginalConsent(for kind: StudioKind) -> Bool {
        switch kind {
        case .note: return needsRecordingReview || note != .original
        case .video: return needsRecordingReview || clip != .original
        case .photo: return false
        }
    }
}

struct SavedCallMedia: Equatable {
    let account: UUID
    let video: Bool
    let voice: CallVoice
    let blur: Bool
    let relayOnly: Bool
    let alert: ForegroundCallSignal
    let hours: CallQuietHours
    let saveData: Bool

    // Both the saved baseline and this call's override must remain permitted.
    // Camera-off answers cannot enable the camera later in the call.
    func problem(current: Self?, voice selected: CallVoice, blur masked: Bool,
                 camera: Bool, entitled: Bool) -> VoicePreferenceIssue? {
        guard let current else { return .unavailable }
        guard current == self, !camera || video, !masked || camera, !blur || video else { return .changed }
        if !entitled && (voice != .original || selected != .original || (camera && (blur || masked))) {
            return .expired
        }
        return nil
    }
}
