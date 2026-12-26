// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import Network
import SwiftUI

@MainActor
private final class OfflineVaultSession: ObservableObject {
    enum Page: String, CaseIterable { case card = "My card", contact = "Contact", write = "Write", read = "Read" }

    @Published var password = ""
    @Published var confirmation = ""
    @Published var secret = ""
    @Published var message = ""
    @Published var verified = false
    @Published var isolated = false
    @Published var page = Page.card
    @Published var transfer: VCipherTransfer?
    @Published var opened: String?
    @Published var notice: String?
    @Published private(set) var busy = false
    @Published private(set) var offline = false
    @Published private(set) var existing = false
    @Published private(set) var identity: VCipherTransfer?
    @Published private(set) var fingerprint = ""
    @Published private(set) var contact: VCipherTransfer?
    @Published private(set) var otherPrint = ""

    private let store = OfflineVaultStore()
    private var runtime: OfflineVaultRuntime?
    private var monitor: NWPathMonitor?
    private var expiry: Task<Void, Never>?
    private var job: Task<Void, Never>?

    func watch() {
        guard monitor == nil else { return }
        existing = store.exists
        let observer = NWPathMonitor()
        monitor = observer
        observer.pathUpdateHandler = { [weak self, weak observer] path in
            Task { @MainActor in
                guard let self, let observer, observer === self.monitor else { return }
                self.offline = path.status == .unsatisfied
                if !self.offline { self.lock() }
            }
        }
        observer.start(queue: .main)
    }

    func stop() {
        monitor?.cancel()
        monitor = nil
        offline = false
        lock()
    }

    func lock() {
        job?.cancel()
        expiry?.cancel()
        runtime?.close()
        runtime = nil
        password = ""
        confirmation = ""
        isolated = false
        identity = nil
        fingerprint = ""
        forgetContact()
        busy = false
        page = .card
        existing = store.exists
    }

    func forgetContact() {
        clearMessage()
        verified = false
        contact = nil
        otherPrint = ""
    }

    func clearMessage() {
        secret = ""
        message = ""
        transfer = nil
        opened = nil
        notice = nil
    }

    private func authorized(_ context: OfflineVaultRuntime) -> Bool {
        context === runtime && offline && isolated && monitor?.currentPath.status == .unsatisfied &&
            UIApplication.shared.applicationState == .active && !UIScreen.main.isCaptured && !Task.isCancelled
    }

    func unlock() {
        guard offline, isolated, !busy, runtime == nil, (14...1024).contains(password.utf16.count),
              existing || password.utf8.elementsEqual(confirmation.utf8) else { return }
        let engine = OfflineVaultRuntime()
        runtime = engine
        busy = true
        notice = nil
        let pass = password
        password = ""
        confirmation = ""
        expiry = Task { [weak self] in
            try? await Task.sleep(for: .seconds(300))
            if !Task.isCancelled { self?.lock() }
        }
        job = Task {
            do {
                guard authorized(engine) else { throw OfflineVaultFailure.closed }
                try await engine.start()
                guard authorized(engine) else { throw OfflineVaultFailure.closed }
                let encrypted = existing ? try store.load() : nil
                let result = try await engine.identity(password: pass, encrypted: encrypted)
                guard authorized(engine) else { throw OfflineVaultFailure.closed }
                if let backup = result.backup { try store.saveNew(backup) }
                identity = result.card
                existing = true
                fingerprint = result.fingerprint
                busy = false
            } catch {
                if runtime === engine {
                    lock()
                    notice = "Couldn’t open the Vault. Check the passphrase, isolation and local storage."
                }
            }
        }
    }

    func scan(_ item: VCipherTransfer) {
        guard let runtime, authorized(runtime), !busy else { return }
        if page == .read, verified, contact != nil, item.kind == .message {
            clearMessage()
            transfer = item
            return
        }
        guard page == .contact, item.kind == .card else {
            notice = page == .contact ? "Scan the other person’s public card." : "Scan an encrypted message."
            return
        }
        forgetContact()
        busy = true
        job = Task {
            do {
                let result = try await runtime.fingerprint(item)
                guard authorized(runtime) else { return }
                guard result != fingerprint else { throw OfflineVaultFailure.invalid }
                contact = item
                otherPrint = result
            } catch {
                if authorized(runtime) { notice = "Check that this is a different person’s public card." }
            }
            if self.runtime === runtime { busy = false }
        }
    }

    func process() {
        guard let runtime, authorized(runtime), !busy, verified, let contact,
              (14...1024).contains(secret.utf16.count) else { return }
        let passphrase = secret
        secret = ""
        busy = true
        notice = nil
        job = Task {
            do {
                if page == .write {
                    let prepared = try await runtime.seal(card: contact, message: message, secret: passphrase)
                    guard authorized(runtime) else { return }
                    message = ""
                    transfer = prepared
                } else if page == .read, let transfer {
                    let text = try await runtime.open(card: contact, transfer: transfer, secret: passphrase)
                    guard authorized(runtime) else { return }
                    opened = text
                }
            } catch {
                if authorized(runtime) {
                    notice = "Couldn’t process this message. Check the card, conversation secret and whether it was opened already."
                }
            }
            if self.runtime === runtime { busy = false }
        }
    }

    func erase() {
        guard identity != nil else { return }
        lock()
        do {
            try store.erase()
            existing = store.exists
        } catch { notice = "Couldn’t remove the local Vault. Try again." }
    }
}

@MainActor
struct OfflineVaultView: View {
    @StateObject private var vault = OfflineVaultSession()
    @Environment(\.scenePhase) private var phase
    @State private var deleting = false
    @State private var captured = UIScreen.main.isCaptured
    @State private var cameraAllowed = AVCaptureDevice.authorizationStatus(for: .video) == .authorized

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if phase != .active || captured {
                    Label("Vault locked", systemImage: "lock.fill")
                } else if !vault.offline {
                    Label("Disconnect this iPhone first", systemImage: "airplane").font(.title3.bold())
                    Text("Use a separate phone. Switch on Airplane Mode, turn off Wi-Fi and Bluetooth and disconnect cables. Keep it offline while it holds your identity.")
                    Text("No available route is only a precaution. This check cannot prove isolation or protect a compromised phone.")
                        .font(.footnote).foregroundStyle(.secondary)
                } else if vault.busy {
                    ProgressView("Working offline…").padding(.vertical, 48)
                } else if vault.identity == nil {
                    unlock
                } else {
                    content
                }
                if let notice = vault.notice { Text(notice).font(.callout) }
            }
            .padding()
            .frame(maxWidth: 540)
            .frame(maxWidth: .infinity)
        }
        .navigationTitle("Offline Vault")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if vault.identity != nil || vault.busy {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Lock", systemImage: "lock.fill") { vault.lock() }
                }
            }
        }
        .privacySensitive()
        .autocorrectionDisabled()
        .textInputAutocapitalization(.never)
        .onAppear { vault.watch() }
        .onDisappear { vault.stop() }
        .onChange(of: phase) { _, new in
            if new != .active {
                deleting = false
                vault.lock()
            } else {
                cameraAllowed = AVCaptureDevice.authorizationStatus(for: .video) == .authorized
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.userDidTakeScreenshotNotification)) { _ in
            deleting = false
            vault.lock()
            vault.notice = "Vault locked after a screenshot. Review the screenshot in Photos."
        }
        .onReceive(NotificationCenter.default.publisher(for: UIScreen.capturedDidChangeNotification)) { _ in
            captured = UIScreen.main.isCaptured
            if captured { deleting = false; vault.lock() }
        }
        .alert("Delete this Vault?", isPresented: $deleting) {
            Button("Delete identity", role: .destructive) { vault.erase() }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("You will lose access to messages for this identity. This cannot remove anyone else’s copies.")
        }
    }

    private var unlock: some View {
        VStack(alignment: .leading, spacing: 14) {
            Label(vault.existing ? "Unlock identity" : "Create offline identity", systemImage: "key.fill").font(.headline)
            Text("Experimental two-phone encryption. The encrypted identity lives on this iPhone only. There is no recovery if you lose the passphrase, erase the Vault or remove the app.")
            if !cameraAllowed {
                Button("Allow QR camera", systemImage: "camera") {
                    Task { @MainActor in cameraAllowed = await AVCaptureDevice.requestAccess(for: .video) }
                }
                Text("If you declined camera access, allow it in Settings before unlocking.").font(.footnote)
            }
            Toggle("I have isolated this phone and will keep it offline.", isOn: $vault.isolated)
                .onChange(of: vault.isolated) { _, isolated in
                    if !isolated { vault.password = ""; vault.confirmation = "" }
                }
            if vault.isolated {
                SecureField("Vault passphrase", text: $vault.password)
                if !vault.existing { SecureField("Repeat passphrase", text: $vault.confirmation) }
                Text("Use 14–1,024 characters. Choose a different secret for each conversation.")
                    .font(.footnote).foregroundStyle(.secondary)
                Button(vault.existing ? "Unlock" : "Create identity") { vault.unlock() }
                    .buttonStyle(.borderedProminent)
                    .disabled(!(14...1024).contains(vault.password.utf16.count) ||
                              (!vault.existing && !vault.password.utf8.elementsEqual(vault.confirmation.utf8)))
            }
            Text("The Vault locks after five minutes, when you leave or after iOS reports a screenshot. It checks repeated messages only until lock. There is no forward secrecy.")
                .font(.footnote).foregroundStyle(.secondary)
        }
        .textFieldStyle(.roundedBorder)
    }

    @ViewBuilder
    private var content: some View {
        Picker("Vault action", selection: $vault.page) {
            ForEach(OfflineVaultSession.Page.allCases, id: \.self) { Text($0.rawValue).tag($0) }
        }
        .pickerStyle(.segmented)
        .onChange(of: vault.page) { _, _ in vault.clearMessage() }
        switch vault.page {
        case .card:
            Text("My fingerprint").font(.headline)
            Text(verbatim: vault.fingerprint).font(.system(.body, design: .monospaced))
            Text("Show this public card to your relay phone. Compare the full fingerprint separately.")
            if let identity = vault.identity { VCipherFrames(transfer: identity).id(identity.frames.first) }
            Button("Delete Vault identity", role: .destructive) { deleting = true }
        case .contact:
            Text("Other person’s card").font(.headline)
            if vault.contact != nil {
                Text(verbatim: vault.otherPrint).font(.system(.body, design: .monospaced))
                Toggle("I compared the full fingerprint with this person through another trusted channel.", isOn: $vault.verified)
                Button("Forget this card", role: .destructive) { vault.forgetContact() }
            } else {
                Text("Scan every frame of the public card on the relay phone.")
                VCipherCapture(relay: false, accept: vault.scan)
            }
        case .read, .write:
            if !vault.verified || vault.contact == nil {
                Button("Scan and verify a contact") { vault.page = .contact }.buttonStyle(.borderedProminent)
            } else {
                Text("Verified for this session").font(.headline)
                Text(verbatim: vault.otherPrint).font(.system(.callout, design: .monospaced))
                message
            }
        }
    }

    @ViewBuilder
    private var message: some View {
        if let text = vault.opened {
            ProtectedMessageText(text: text, maximum: true).font(.title3).privacySensitive()
            Button("Close message") { vault.clearMessage() }
        } else if vault.page == .write, let transfer = vault.transfer {
            Text("Scan these encrypted frames on your relay phone.")
            VCipherFrames(transfer: transfer).id(transfer.frames.first)
            Button("Clear message") { vault.clearMessage() }
        } else if vault.page == .read && vault.transfer == nil {
            Text("Scan the encrypted message on your relay phone.")
            VCipherCapture(relay: false, accept: vault.scan)
        } else {
            if vault.page == .write {
                TextField("Message", text: $vault.message, axis: .vertical)
                    .lineLimit(3...8).textFieldStyle(.roundedBorder)
                Text("\(vault.message.utf8.count) / 2,048 bytes").font(.footnote).monospacedDigit()
            }
            SecureField("Conversation secret", text: $vault.secret).textFieldStyle(.roundedBorder)
            Text("Agree on a separate 14–1,024 character secret in person. Never send it with a message.").font(.footnote)
            Button(vault.page == .write ? "Create encrypted QR" : "Verify and open") { vault.process() }
                .buttonStyle(.borderedProminent)
                .disabled(!(14...1024).contains(vault.secret.utf16.count) ||
                          (vault.page == .write && !(1...2048).contains(vault.message.utf8.count)))
            Button("Clear message", role: .destructive) { vault.clearMessage() }
        }
    }
}
