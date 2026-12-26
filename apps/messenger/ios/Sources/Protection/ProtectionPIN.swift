// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UIKit

enum ProtectionStyle {
    static let ink = Color(red: 0.047, green: 0.082, blue: 0.106)
    static let panel = Color(red: 0.075, green: 0.129, blue: 0.176)
    static let aqua = Color(red: 0.647, green: 0.898, blue: 0.929)
}

struct ProtectionMark: View {
    var body: some View {
        HStack(spacing: 16) {
            Rectangle().fill(LinearGradient(colors: [.clear, ProtectionStyle.aqua.opacity(0.3)], startPoint: .leading, endPoint: .trailing)).frame(height: 1)
            Canvas { context, size in
                let scale = min(size.width, size.height) / 64
                var path = Path()
                for shape in [[(6, 10), (18, 10), (32, 42), (46, 10), (58, 10), (38, 56), (26, 56)],
                              [(25, 10), (39, 10), (32, 26)]] {
                    path.addLines(shape.map { CGPoint(x: CGFloat($0.0) * scale, y: CGFloat($0.1) * scale) })
                    path.closeSubpath()
                }
                context.fill(path, with: .color(ProtectionStyle.aqua))
            }
            .frame(width: 40, height: 40).padding(10)
            .overlay(Circle().stroke(ProtectionStyle.aqua.opacity(0.24)))
            Rectangle().fill(LinearGradient(colors: [ProtectionStyle.aqua.opacity(0.3), .clear], startPoint: .leading, endPoint: .trailing)).frame(height: 1)
        }
        .accessibilityElement(children: .ignore).accessibilityLabel("Vellivex")
    }
}

struct ProtectionPINEntry: View {
    let title: String
    let action: String
    let shuffled: Bool
    let blockedUntil: TimeInterval
    let busy: Bool
    let note: String?
    var requiredCount: Int? = nil
    let submit: (String) -> Void
    @State private var pin = ""
    @State private var keys = ProtectionKeyLayout.digits

    var body: some View {
        TimelineView(.periodic(from: .now, by: 1)) { tick in
            let wait = ceil(max(0, blockedUntil - tick.date.timeIntervalSince1970))
            VStack(spacing: 15) {
                Text(title).font(.title2.bold())
                Text(pin.isEmpty ? (requiredCount.map { "\($0) digits" } ?? "6–12 digits") : String(repeating: "●", count: pin.count))
                    .font(.headline.monospacedDigit()).tracking(pin.isEmpty ? 0 : 4)
                    .foregroundStyle(pin.isEmpty ? Color.secondary : ProtectionStyle.aqua)
                    .frame(maxWidth: .infinity, minHeight: 48)
                    .background(ProtectionStyle.panel, in: RoundedRectangle(cornerRadius: 15))
                    .accessibilityLabel("\(pin.count) digits entered").privacySensitive()
                ProtectionMark()
                if wait > 0 {
                    Text("Try again in \(Int(min(wait, 86_400))) seconds.").font(.callout)
                } else if let note { Text(note).font(.callout).foregroundStyle(.orange) }
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 12), count: 3), spacing: 9) {
                    ForEach(0..<12, id: \.self) { index in
                        Button {
                            if index == 9 { pin = "" }
                            else if index == 11 { if !pin.isEmpty { pin.removeLast() } }
                            else if pin.count < (requiredCount ?? 12) { pin.append(keys[index == 10 ? 9 : index]) }
                            if shuffled { shuffle() }
                        } label: {
                            Group {
                                if index == 9 { Text("Clear").font(.callout) }
                                else if index == 11 { Image(systemName: "delete.left").accessibilityLabel("Delete digit") }
                                else { Text(String(keys[index == 10 ? 9 : index])).font(.title2.monospacedDigit()) }
                            }
                            .frame(maxWidth: .infinity, minHeight: 52)
                            .background(ProtectionStyle.panel, in: RoundedRectangle(cornerRadius: 17))
                        }
                        .buttonStyle(.plain)
                    }
                }
                Button {
                    let value = pin
                    pin = ""
                    if shuffled { shuffle() }
                    submit(value)
                } label: {
                    Text(action).fontWeight(.semibold).frame(maxWidth: .infinity, minHeight: 36)
                }
                .buttonStyle(.borderedProminent).foregroundStyle(ProtectionStyle.ink)
                .disabled(!ProtectionRecord.valid(pin) || (requiredCount != nil && pin.count != requiredCount))
            }
            .disabled(wait > 0 || busy)
        }
        .onChange(of: shuffled, initial: true) { _, value in
            if value { shuffle() } else { keys = ProtectionKeyLayout.digits }
        }
        .onDisappear { pin = "" }
    }

    private func shuffle() {
        keys = ProtectionKeyLayout.shuffle(ProtectionKeyLayout.digits, after: keys)
    }
}

@MainActor
struct ProtectionUnlock: View {
    @ObservedObject var protection: DeviceProtection
    let eraseLocal: ProtectionOperation

    var body: some View {
        ScrollView {
            if protection.biometricEnabled {
                Button {
                    Task {
                        await protection.unlockWithBiometry {
                            UIApplication.shared.applicationState == .active &&
                                UIApplication.shared.isProtectedDataAvailable && !UIScreen.main.isCaptured
                        }
                    }
                } label: { Label("Use Face ID or Touch ID", systemImage:"lock.open") }
                .buttonStyle(.bordered).disabled(protection.busy).padding(.top)
            }
            ProtectionPINEntry(title: "Unlock Messenger", action: "Unlock", shuffled: protection.shuffledPINEnabled,
                blockedUntil: protection.retryAt, busy: protection.busy, note: protection.error?.message) { value in
                    Task { await protection.unlock(value, eraseLocal: eraseLocal) }
                }
                .frame(maxWidth: 360).padding(24).frame(maxWidth: .infinity)
        }
        .defaultScrollAnchor(.center)
    }
}

@MainActor
struct ProtectionSettings: View {
    @ObservedObject var protection: DeviceProtection
    let hardened: Bool
    var startFresh: ProtectionOperation? = nil
    var replaceSameEmail: ProtectionOperation? = nil
    @State private var edit: ProtectionChange?
    @AppStorage(ProtectionReadPreference.key) private var holdToRead = false
    @State private var readError: String?

    init(protection: DeviceProtection, hardened: Bool, startFresh: ProtectionOperation? = nil,
         replaceSameEmail: ProtectionOperation? = nil) {
        self.protection = protection
        self.hardened = hardened
        self.startFresh = startFresh
        self.replaceSameEmail = replaceSameEmail
    }

    var body: some View {
        List {
            Section {
                if protection.isEnabled {
                    Button("Lock now") { ProtectionClipboard.clearOwned(); protection.lock() }
                    Button("Change PIN") { edit = .change }
                    if protection.canOfferBiometry {
                        Button(protection.biometricEnabled ? "Turn off biometric unlock" : "Set up Face ID or Touch ID") {
                            edit = .biometry(!protection.biometricEnabled)
                        }
                    }
                    Button("Turn off App Lock", role: .destructive) { edit = .disable }
                        .disabled(protection.accountActions?.ticket != nil || protection.maximumRequested())
                    if protection.maximumRequested() { Text("Return to standard settings in VGuard before disabling App Lock.") }
                } else {
                    Button("Set a Messenger PIN") { edit = .create }
                }
            } header: { Text("App Lock") } footer: {
                Text("A Messenger PIN locks this app when you leave it. Keep it safe. Your account recovery key cannot unlock this PIN.")
            }
            Section {
                Toggle("Hold to read", isOn: Binding(get: {
                    ProtectionReadPreference.required(standard: holdToRead, maximum: protection.maximumRequested())
                }, set: { enabled in
                    do {
                        try protection.setHoldToRead(enabled)
                        readError = nil
                    } catch { readError = "Couldn’t change this setting. Check Hardened access and try again." }
                }))
                .disabled(protection.maximumRequested() || protection.busy || (!holdToRead && !protection.canEnableHoldToRead))
                if !protection.maximumRequested(), let readError { Text(readError).foregroundStyle(.orange) }
            } header: { Text("Message privacy") } footer: {
                if protection.maximumRequested() {
                    Text("Maximum Protection requires Hold to read. Your saved choice returns when you switch back to standard settings. Names, times and drafts stay visible.")
                } else {
                    Text("Hold a message to reveal its text. Slide up to read more. Release to hide it. Names, drafts and items you open remain visible. Hardened is required to turn this on. It stays on for this iPhone until you switch it off.")
                }
            }
            Section {
                Button(protection.decoyConfigured ? "Change decoy PIN" : "Set a decoy PIN") { edit = .decoy }
                    .disabled(!protection.isEnabled || !protection.canEnableCover)
                if protection.decoyConfigured {
                    Button("Remove decoy PIN", role: .destructive) { edit = .removeDecoy }
                }
            } header: { Text("Decoy PIN") } footer: {
                Text("Use App Lock and Hardened to set a separate PIN. It opens read-only sample notes and keeps Messenger locked. Leave the notes to relock. The decoy still works after Hardened expires. It cannot hide that a decoy exists.")
            }
            Section {
                Toggle("Shuffle PIN digits", isOn: Binding(get: { protection.shuffledPINEnabled },
                    set: { edit = .shufflePIN($0) }))
                    .disabled(!protection.shuffledPINEnabled && !protection.canEnableCover)
                Toggle("Use shuffled typing", isOn: Binding(get: { protection.shuffledTextEnabled },
                    set: { edit = .shuffleTyping($0) }))
                    .disabled(!protection.shuffledTextEnabled && !protection.canEnableCover)
            } header: { Text("Hardened keyboard") } footer: {
                Text("Enable with App Lock and Hardened. Your choices stay on until you turn them off or remove App Lock. Use the shield in a chat to type privately there. Turning on shuffled typing for all chats keeps it on even in chats without their own setting. Private drafts clear when you leave. A camera can still film your screen.")
            }.disabled(!protection.isEnabled)
            Section("Use Vellivex Keyboard in other apps") {
                Text("Open iPhone Settings → General → Keyboard → Keyboards → Add New Keyboard. Choose Vellivex Keyboard, then hold the globe key to switch.")
                Text("Full Access is off. Some apps, secure password fields and phone pads require the system keyboard. The app where you type receives your text.")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            if let actions = protection.accountActions, actions.hasAccount || actions.ticket != nil {
                ProtectionRemoteControls(protection: protection, actions: actions, hardened: hardened,
                                         editPIN: { edit = .emergency })
            } else {
                Section {
                    Button(protection.emergencyConfigured ? "Change emergency PIN" : "Set emergency PIN") { edit = .emergency }
                        .disabled(!hardened || !protection.isEnabled)
                    if protection.emergencyConfigured {
                        Button("Remove emergency PIN", role: .destructive) { edit = .removeEmergency }
                    }
                } header: { Text("Emergency PIN") } footer: {
                    Text("When Hardened is active, entering this separate code on the lock screen immediately removes Messenger data from this iPhone. It cannot erase another person’s copies or guarantee removal from backups. It stops working when access expires.")
                }
                Section {
                    if startFresh != nil {
                        Button("Use a different email", role: .destructive) { edit = .differentAccount }
                    }
                    if replaceSameEmail != nil {
                        Button("Keep this email", role: .destructive) { edit = .sameEmail }
                    }
                    if startFresh == nil && replaceSameEmail == nil {
                        Text("Account replacement is unavailable here.").foregroundStyle(.secondary)
                    }
                } header: { Text("Start fresh") } footer: {
                    Text("Requires Hardened, your normal PIN and confirmation. Using the same email lets the service link both accounts.")
                }.disabled(!hardened || !protection.isEnabled)
            }
            Section("Screen privacy") {
                Text("Messenger hides the app switcher preview and covers the app when iOS reports recording or mirroring. iOS can still take screenshots. With App Lock, Messenger locks after iOS reports one. This cannot remove the screenshot.")
                Text("Copy buttons and selections copied or cut from the standard Messenger message editor use a local clipboard with a 30-second expiry. Maximum Protection blocks copying from that editor. Other apps can keep content you paste.")
            }
        }
        .navigationTitle("Device privacy")
        .tint(ProtectionStyle.aqua)
        .preferredColorScheme(.dark)
        .sheet(item: $edit) { change in
            ProtectionEditor(protection: protection, change: change,
                replace: change == .sameEmail ? replaceSameEmail : startFresh)
        }
    }
}

@MainActor
struct ProtectionEditor: View {
    enum Step { case current, new, again, review }
    @ObservedObject var protection: DeviceProtection
    let change: ProtectionChange
    let replace: ProtectionOperation?
    @Environment(\.dismiss) private var dismiss
    @State private var step = Step.current
    @State private var pending = ""
    @State private var confirmation = ""
    @State private var error: String?

    private var title: String {
        switch step {
        case .current: return "Enter your normal PIN"
        case .new:
            if change == .decoy { return "Choose a decoy PIN" }
            return change == .emergency ? "Choose an emergency PIN" : "Choose a new PIN"
        case .again: return "Repeat the new PIN"
        case .review: return "Confirm change"
        }
    }

    private var warning: String {
        switch change {
        case .emergency:
            return protection.accountActions?.armed == true
                ? "This PIN immediately erases Messenger data and any offline Vault on this iPhone, then queues permanent account closure without another prompt. Billing or complimentary access ends. Backups and other people’s copies may remain."
                : "This PIN immediately erases Messenger data and any offline Vault on this iPhone without another prompt. You may lose messages permanently."
        case .decoy: return "This separate PIN will open only sample notes. Your regular PIN will still unlock Messenger. The decoy PIN cannot erase data."
        case .removeDecoy: return "The decoy PIN will stop working. Your normal PIN will stay the same."
        case .biometry(true): return "Anyone enrolled in Face ID or Touch ID on this iPhone can open your real inbox. Your Messenger PIN will still be required for App Lock changes. Changing the PIN turns off biometric unlock."
        case .biometry(false): return "You will need your Messenger PIN to unlock the app."
        case .disable: return "This removes your normal, decoy and emergency PINs and turns off the shuffled keypad."
        case .differentAccount: return "This starts over with another account. You may lose local messages and keys. Keep any recovery key you still need."
        case .sameEmail: return "This replaces your current account. You may lose access to it permanently. The same email can link the accounts."
        case .removeEmergency: return "The emergency code will stop working."
        case .shufflePIN(let on): return on ? "Move the PIN digits after every tap?" : "Restore the usual PIN layout?"
        case .shuffleTyping(let on): return on ? "Use the shuffled keyboard for messages?" : "Restore the iPhone keyboard except in chats you protected separately?"
        case .chatTyping(_,_,true): return "Always use shuffled typing in this chat on this iPhone? Unsent private text clears when you leave."
        case .chatTyping(_,_,false): return "Restore the iPhone keyboard in this chat? Your private draft will be cleared."
        case .create, .change: return "You will need your new PIN whenever you return to Messenger."
        }
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                if step == .review {
                    VStack(spacing: 24) {
                        ProtectionMark()
                        Text(warning).font(.headline)
                        let destructive = change.replacesAccount || change == .emergency || change == .disable
                        Button(change.replacesAccount ? "Start fresh" : change == .emergency ? "Enable emergency PIN" : "Confirm",
                               role: destructive ? .destructive : nil) {
                            Task { await confirm() }
                        }.buttonStyle(.borderedProminent).disabled(protection.busy)
                    }.padding(24)
                } else {
                    ProtectionPINEntry(title: title, action: "Continue", shuffled: protection.shuffledPINEnabled,
                        blockedUntil: protection.retryAt, busy: protection.busy, note: error) { value in
                            Task { await next(value) }
                        }.id(String(describing: step)).frame(maxWidth: 360).padding(24).frame(maxWidth: .infinity)
                }
            }
            .defaultScrollAnchor(.center)
            .background(ProtectionStyle.ink)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() }.disabled(protection.busy) }
            }
        }
        .tint(ProtectionStyle.aqua).preferredColorScheme(.dark)
        .interactiveDismissDisabled(protection.busy)
        .task { if change == .create { await next("") } }
        .onDisappear { reset(); protection.cancelChange() }
    }

    private func reset() {
        pending = ""
        confirmation = ""
        step = .current
    }

    private func failed(_ issue: Error) async {
        reset()
        error = (issue as? ProtectionFailure ?? .operation).message
        if change == .create {
            do { try await protection.authorize(change, pin: ""); step = .new }
            catch { dismiss() }
        }
    }

    private func next(_ value: String) async {
        error = nil
        switch step {
        case .current:
            do {
                try await protection.authorize(change, pin: value)
                step = change.needsNewPIN ? .new : .review
            } catch { await failed(error) }
        case .new: pending = value; step = .again
        case .again:
            guard value == pending else { await failed(ProtectionFailure.mismatch); return }
            confirmation = value
            step = .review
        case .review: break
        }
    }

    private func confirm() async {
        do {
            try await protection.apply(change, pin: pending, confirmation: confirmation, confirmed: true, replacement: replace)
            dismiss()
        } catch { await failed(error) }
    }
}
