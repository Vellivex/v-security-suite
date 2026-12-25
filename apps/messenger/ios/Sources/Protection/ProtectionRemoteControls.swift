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
            Text("Set App Lock first. Verify your email, then choose a separate PIN. While Hardened is active, that PIN immediately erases Messenger data on this iPhone and queues account closure. Closure can finish after expiry. Revoke access before signing out.")
        }
        .disabled(protection.busy)
        .sheet(item: $active) { action in
            ProtectionRemoteEditor(protection: protection, actions: actions, action: action)
        }
        Section {
            Button("Use a different email", role: .destructive) { active = .close }
                .disabled(!hardened || !protection.isEnabled || protection.busy || actions.ticket != nil)
        } header: { Text("Start fresh") } footer: {
            Text(actions.ticket == nil
                ? "Permanently close this account after email verification, your PIN and confirmation. Then sign in with another email. Keeping this email is unavailable."
                : "Finish the outstanding request or revoke emergency access before starting fresh.")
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
            return "Closing your account is irreversible. This removes your local messages and call history and can prevent access on all devices. Messages saved by other people and backup copies can remain. You will need a different email to start again."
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
                        SecureField("8-digit email code", text: $code)
                            .textContentType(.oneTimeCode).keyboardType(.numberPad)
                            .textFieldStyle(.roundedBorder).privacySensitive()
                        Button("Continue") { step = .pin }.buttonStyle(.borderedProminent)
                            .disabled(code.utf8.count != 8 || !code.utf8.allSatisfy { (48...57).contains($0) })
                        Button("Request a new code") { code = ""; step = .email }
                    case .pin:
                        ProtectionPINEntry(title: "Enter your normal PIN", action: "Review",
                            shuffled: protection.shuffledPINEnabled, blockedUntil: protection.retryAt, busy: protection.busy,
                            note: issue) { value in Task { await authorize(value) } }
                    case .confirm:
                        Button(action.title, role: action == .close ? .destructive : nil) {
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
