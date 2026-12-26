// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

@MainActor
struct ProtectionRemoteControls: View {
    @ObservedObject var protection: DeviceProtection
    let actions: ProtectionAccountActions
    let hardened: Bool
    let editPIN: () -> Void
    @State private var active: ProtectionServerAction?
    @State private var failure: String?
    @State private var offered = false

    private var canStart: Bool {
        !protection.maximumRequested() && hardened && protection.isEnabled && !protection.emergencyConfigured && actions.ticket == nil
    }

    var body: some View {
        Section {
            if actions.ticket?.submitted == true {
                Text("Waiting for confirmation. The email code will not be sent again.")
                Button("Check request") { Task { await protection.resumeAccountActions() } }
            } else if let pending = actions.ticket?.action {
                Button("Continue · " + pending.title) { active = pending }
                    .disabled(!hardened && pending != .revoke)
                Button("Cancel request", role: .destructive) {
                    do { try protection.cancelAccountRequest() }
                    catch { failure = "The request could not be cleared on this iPhone." }
                }
            } else if actions.armed {
                Button(protection.emergencyConfigured ? "Change emergency PIN" : "Choose emergency PIN",
                       action: editPIN).disabled(!hardened || !actions.allowsEmergency)
                Button("Revoke emergency access", role: .destructive) { active = .revoke }
            } else {
                Button("Set up emergency PIN") { active = .enroll }
                    .disabled(!protection.isEnabled || !hardened)
            }
            if let failure { Text(failure).foregroundStyle(.orange) }
        } header: { Text("Emergency PIN") } footer: {
            Text("Set App Lock first. Verify your email, then choose a separate PIN. While Hardened is active, that PIN immediately erases Messenger data and any offline Vault on this iPhone, then queues account closure. Closure can finish after expiry. Revoke access before signing out.")
        }
        .disabled(protection.busy)
        .sheet(item: $active) { action in
            ProtectionRemoteEditor(protection: protection, actions: actions, action: action)
        }
        Section {
            Button("Use a different email", role: .destructive) { active = .close }
            Button("Keep email and Hardened", role: .destructive) { active = .replace }
                .disabled(!offered)
        } header: { Text("Start fresh") } footer: {
            if protection.maximumRequested() {
                Text("Return to standard settings in VGuard before replacing your account.")
            } else if actions.ticket != nil || protection.emergencyConfigured {
                Text("Finish the outstanding request or revoke emergency access before starting fresh.")
            } else if !canStart {
                Text("Enable App Lock and Hardened first.")
            } else {
                Text("A different email closes the old account and ends its subscription or complimentary access. Verify a new, unused email afterwards.")
                Text(offered
                     ? "Keep email replaces your profile and keeps billing and access. The service can link both profiles."
                     : "This account has no confirmed access to profile replacement with the same email.")
            }
        }
        .disabled(!canStart || protection.busy)
        .task(id: canStart) {
            offered = false
            if canStart {
                let available = await actions.canReplace()
                if !Task.isCancelled && canStart { offered = available }
            }
        }
    }
}

@MainActor
private struct ProtectionRemoteEditor: View {
    enum Step { case email, code, pin, confirm }
    @ObservedObject var protection: DeviceProtection
    let actions: ProtectionAccountActions
    let action: ProtectionServerAction
    @State private var step = Step.email
    @State private var email = ""
    @State private var code = ""
    @State private var issue: String?
    @Environment(\.dismiss) private var dismiss

    private var explanation: String {
        switch action {
        case .enroll:
            return "Authorize this iPhone to request account closure. You will still need to choose your emergency PIN. Setting it will not erase your data."
        case .revoke:
            return "Remove this phone’s emergency PIN and revoke its permission to close the account."
        case .close:
            return "Closing your account is irreversible. This ends its subscription or complimentary access and clears messages, call history and any offline Vault on this phone. Recipients and backups may keep copies. Verify a different, unused email afterwards."
        case .replace:
            return "You will permanently lose the old profile. This clears messages, call history and any offline Vault on this phone. Recipients and backups may keep copies. Billing or complimentary access continues. The service can link both profiles. Verify the same email again, save a new recovery key and verify contacts."
        }
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    if step != .pin {
                        Text(action.title).font(.title2.bold())
                        Text(explanation).foregroundStyle(.secondary)
                        if let issue { Text(issue).foregroundStyle(.orange) }
                    }
                    switch step {
                    case .email:
                        TextField("Current account email", text: $email)
                            .textInputAutocapitalization(.never).keyboardType(.emailAddress)
                            .autocorrectionDisabled().textFieldStyle(.roundedBorder).privacySensitive()
                        Button("Send verification code") { Task { await request() } }
                            .buttonStyle(.borderedProminent).disabled(email.isEmpty)
                    case .code:
                        if protection.shuffledPINEnabled {
                            ProtectionPINEntry(title: "Email code", action: "Continue", shuffled: true,
                                blockedUntil: 0, busy: protection.busy, note: nil,
                                requiredCount: ProtectionEmailCode.length) { value in
                                    guard ProtectionEmailCode.valid(value) else { return }
                                    code = value
                                    step = .pin
                                }
                                .id("verification-code")
                        } else {
                            SecureField("8-digit email code", text: $code)
                                .textContentType(.oneTimeCode).keyboardType(.numberPad)
                                .textFieldStyle(.roundedBorder).privacySensitive()
                            Button("Continue") { step = .pin }.buttonStyle(.borderedProminent)
                                .disabled(!ProtectionEmailCode.valid(code))
                        }
                        Button("Request a new code") { code = ""; step = .email }
                    case .pin:
                        ProtectionPINEntry(title: "Enter your normal PIN", action: "Review",
                            shuffled: protection.shuffledPINEnabled, blockedUntil: protection.retryAt, busy: protection.busy,
                            note: issue) { value in Task { await authorize(value) } }
                    case .confirm:
                        Button(action.title, role: action.change.replacesAccount ? .destructive : nil) {
                            Task { await confirm() }
                        }.buttonStyle(.borderedProminent)
                    }
                }
                .disabled(protection.busy).padding(24)
            }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() }.disabled(protection.busy) }
            }
            .background(ProtectionStyle.ink)
        }
        .preferredColorScheme(.dark).interactiveDismissDisabled(protection.busy)
        .onAppear {
            if actions.ticket?.action == action && actions.ticket?.challenge != nil { step = .code }
        }
        .onDisappear { email = ""; code = ""; protection.cancelChange() }
    }

    private func request() async {
        do {
            try await protection.requestAccountCode(action, email: email)
            email = ""
            issue = nil
            step = .code
        } catch { issue = "The service could not send a code. Check your email address and connection." }
    }

    private func authorize(_ pin: String) async {
        do {
            try await protection.authorize(action.change, pin: pin)
            issue = nil
            step = .confirm
        } catch { issue = (error as? ProtectionFailure ?? .operation).message }
    }

    private func confirm() async {
        do {
            try await protection.submitAccountCode(action, code: code, confirmed: true)
            dismiss()
        } catch {
            code = ""
            if actions.ticket?.submitted == true { dismiss() }
            else {
                issue = "The service did not confirm this change. Check the code and try again."
                step = .code
            }
        }
    }
}
