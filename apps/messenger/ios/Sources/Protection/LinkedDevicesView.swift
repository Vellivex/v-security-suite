// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UIKit

@MainActor
struct LinkedDevicesView: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    @Environment(\.scenePhase) private var phase
    @State private var shown: LinkedDeviceOwner?
    @State private var devices = [LinkedDeviceItem]()
    @State private var selected: LinkedDeviceItem?
    @State private var email = ""
    @State private var code = ""
    @State private var awaitingCode = false
    @State private var confirming = false
    @State private var operation: UUID?
    @State private var notice: String?

    private enum Action { case refresh, send, confirm }

    private var owner: LinkedDeviceOwner? {
        guard phase == .active, UIApplication.shared.applicationState == .active, !UIScreen.main.isCaptured,
              protection.isUnlocked, !protection.busy, !protection.captured,
              let accounts = protection.accountActions, !accounts.busy, !accounts.failed, !accounts.closing,
              accounts.ticket == nil || (accounts.armed && accounts.ticket?.action == nil),
              model.ready, !model.lockedOut, !model.busy, !model.conference.busy, model.calls.stage == .idle,
              let account = model.accountForProtection, account.userID == model.userID,
              account.deviceID == model.deviceID else { return nil }
        if model.maximumRequested {
            // An extra device blocks chat. Allow the owner to remove it only
            // after the usual signed access, unlock and direct route checks.
            guard model.maximumScope(protection) != nil, VGuardPhone.directNow() else { return nil }
            switch model.maximumStatus {
            case .text, .otherDevice, .deviceUnavailable, .checkingDevice: break
            default: return nil
            }
        }
        return LinkedDeviceOwner(session: model.inboxSession, user: account.userID, device: account.deviceID,
                                 maximum: model.maximumRequested)
    }

    var body: some View {
        List {
            if let owner {
                if owner == shown, let selected {
                    removal(selected)
                } else {
                    Section {
                        Button(devices.isEmpty ? "Show linked devices" : "Refresh devices", systemImage: "arrow.clockwise") {
                            run(.refresh)
                        }
                        .accessibilityIdentifier("linked-devices-refresh")
                    } footer: {
                        Text("Check the device ID before signing out another phone. Device names and activity times come from the server. A name alone cannot identify a device.")
                    }
                    if owner == shown {
                        ForEach(devices) { item in
                            Section {
                                details(item)
                                if !item.current {
                                    Button("Sign out this device", role: .destructive) {
                                        selected = item
                                        notice = nil
                                    }
                                }
                            }
                        }
                    }
                }
                if operation != nil { ProgressView("Checking with Messenger…") }
                if let notice { Text(notice).font(.callout) }
            } else {
                Section {
                    Text("Device review is paused. Finish sign-in and any account changes, then check your connection.")
                    if model.maximumRequested { Text(model.maximumStatus.explanation) }
                }
            }
        }
        .disabled(operation != nil)
        .privacySensitive()
        .navigationTitle("Linked devices")
        .navigationBarTitleDisplayMode(.inline)
        .scrollContentBackground(.hidden).background(VxBackdrop())
        .confirmationDialog("Sign out the selected device?", isPresented: $confirming, titleVisibility: .visible) {
            Button("Sign out device", role: .destructive) { run(.confirm) }
            Button("Cancel", role: .cancel) { code = "" }
        } message: {
            if let selected { Text("Device \(selected.id) will stop syncing. Copies saved there may remain.") }
        }
        .onChange(of: owner) { _, _ in reset() }
        .onChange(of: model.clock) { _, _ in
            if let owner, operation == nil, awaitingCode,
               protection.linkedDevices.pendingTarget(for: owner) != selected?.id {
                reset()
                notice = "The code expired. Refresh devices and request a new one."
            }
        }
        .onDisappear { reset() }
    }

    @ViewBuilder
    private func details(_ item: LinkedDeviceItem) -> some View {
        Label(item.current ? "This iPhone" : "Linked device", systemImage: item.current ? "iphone" : "rectangle.connected.to.line.below")
            .font(.headline)
        Text(verbatim: item.id).font(.body.monospaced()).textSelection(.disabled)
        if !item.name.isEmpty { Text(verbatim: item.name).font(.callout).foregroundStyle(.secondary) }
        if let seen = item.seen {
            Text("Last seen \(seen.formatted(date: .abbreviated, time: .shortened))").font(.footnote)
        }
    }

    @ViewBuilder
    private func removal(_ item: LinkedDeviceItem) -> some View {
        Section("Review this device") {
            details(item)
            Text("Signing out stops future syncing. It cannot erase copies already saved on that phone.")
        }
        if awaitingCode {
            Section("Verify the sign-out") {
                Text("Enter the eight-digit code from your email within ten minutes. If you leave to check Mail, unlock Messenger and choose Show linked devices again.")
                if protection.shuffledPINEnabled {
                    ProtectionPINEntry(title: "Email code", action: "Review sign-out", shuffled: true,
                                       blockedUntil: 0, busy: operation != nil, note: nil, requiredCount: ProtectionEmailCode.length) { value in
                        code = value
                        confirming = true
                    }
                } else {
                    SecureField("Eight-digit email code", text: $code)
                        .keyboardType(.numberPad).textContentType(.oneTimeCode)
                        .onChange(of: code) { _, value in
                            if value.utf8.count > 8 || !value.utf8.allSatisfy({ (48...57).contains($0) }) { code = "" }
                        }
                    Button("Review sign-out") { confirming = true }
                        .disabled(!LinkedDeviceSignOut.validCode(code))
                }
            }
        } else {
            Section {
                TextField("Account email", text: $email)
                    .textInputAutocapitalization(.never).autocorrectionDisabled().keyboardType(.emailAddress)
                Button("Email me a sign-out code") { run(.send) }
                    .disabled(LinkedDeviceSignOut.email(email) == nil)
            } footer: {
                Text("Messenger will send the selected device ID and email to the account service. This step sends a verification code only.")
            }
        }
        Section {
            Button("Cancel") {
                protection.linkedDevices.discard()
                clearSelection()
                notice = nil
            }
        }
    }

    private func clearSelection() {
        email = ""
        code = ""
        confirming = false
        awaitingCode = false
        selected = nil
    }

    private func reset() {
        if operation != nil { protection.linkedDevices.cancelRequest() }
        operation = nil
        clearSelection()
        shown = nil
        devices.removeAll()
        notice = nil
    }

    private func run(_ action: Action) {
        guard let owner, operation == nil, action == .refresh || (shown == owner && selected?.current == false) else { return }
        let id = UUID()
        let target = selected?.id
        let address = email
        let digits = code
        email = ""
        code = ""
        notice = nil
        operation = id
        Task { @MainActor in
            defer { if operation == id { operation = nil } }
            let flow = protection.linkedDevices
            let current: LinkedDeviceSignOut.Current = { self.operation == id ? self.owner : nil }
            let request: ProtectionRequest = { method, path, body, authenticated in
                guard current() == owner, authenticated else { throw LinkedDeviceSignOut.Failure.stale }
                return try await model.request(method, path, body, true)
            }
            do {
                switch action {
                case .refresh:
                    let items = try await flow.inventory(owner: owner, current: current, request: request)
                    guard current() == owner else { return }
                    devices = items
                    shown = owner
                    if let resumed = flow.pendingTarget(for: owner) {
                        selected = items.first(where: { $0.id == resumed && !$0.current })
                        awaitingCode = selected != nil
                    }
                    model.checkMaximumDevice(retry: true)
                case .send:
                    guard let target else { return }
                    try await flow.sendCode(target: target, email: address, owner: owner, current: current, request: request)
                    guard current() == owner else { return }
                    awaitingCode = true
                case .confirm:
                    guard let target else { return }
                    let items = try await flow.confirm(target: target, code: digits, confirmed: true,
                                                       owner: owner, current: current, request: request)
                    guard current() == owner else { return }
                    clearSelection()
                    devices = items
                    notice = "Device signed out. Saved copies may remain."
                    model.checkMaximumDevice(retry: true)
                }
            } catch {
                guard current() == owner else { return }
                clearSelection()
                shown = nil
                devices = []
                switch error {
                case CallFailure.http(429): notice = "Too many attempts. Wait before trying again."
                case LinkedDeviceSignOut.Failure.unavailable: notice = "Remote sign-out is unavailable on this server."
                case LinkedDeviceSignOut.Failure.input: notice = "Check your email or code. Refresh devices before trying again."
                case LinkedDeviceSignOut.Failure.uncertain: notice = "Sign-out could not be confirmed. Refresh the device list before trying again."
                case LinkedDeviceSignOut.Failure.target: notice = "The selected device changed. Refresh the device list."
                default: notice = "Couldn’t verify the request. Check your connection and refresh devices."
                }
            }
        }
    }
}
