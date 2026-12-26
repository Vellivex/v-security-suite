// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UIKit
import UniformTypeIdentifiers

private struct VVaultDocument: FileDocument {
    static let readableContentTypes: [UTType] = [.json]
    let export: VVaultExport
    init(_ export: VVaultExport) { self.export = export }
    init(configuration: ReadConfiguration) throws { throw VVaultPackage.Failure.unavailable }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        let bytes = try export.contents(now: ProcessInfo.processInfo.systemUptime)
        return FileWrapper(regularFileWithContents: bytes)
    }
}

/// Local passphrase tools. Neither this view nor its worker has a network
/// client, identity store, relay connection or access to the offline Vault.
@MainActor
struct VVaultView: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    let onUse: ((StudioOutput) -> Void)?
    @Environment(\.scenePhase) private var phase
    @State private var workspace: VVaultWorkspace
    @State private var initial: VVaultPackage?
    @State private var writingSecret = false
    @State private var worker: Task<Void, Never>?
    @State private var picking = false
    @State private var fileRequest: UUID?
    @State private var saving = false
    @State private var document: VVaultDocument?
    @State private var status: String?

    init(model: VxMessenger, protection: DeviceProtection, relay: Bool,
         initialPackage: VVaultPackage? = nil, onUse: ((StudioOutput) -> Void)? = nil) {
        self.model = model
        self.protection = protection
        self.onUse = onUse
        _workspace = State(initialValue: VVaultWorkspace(relay: relay))
        _initial = State(initialValue: initialPackage)
    }

    private var now: TimeInterval { ProcessInfo.processInfo.systemUptime }
    private var owner: UUID? {
        guard phase == .active, UIApplication.shared.applicationState == .active, !UIScreen.main.isCaptured,
              model.entitlementCurrent, !model.maximumRequested, !protection.busy else { return nil }
        return model.notesSession(protection)
    }
    private var input: Binding<String> {
        Binding(get: { workspace.input }, set: { text in
            guard !workspace.busy, workspace.check(owner, now: now) else { return }
            workspace.setInput(text, now: now)
        })
    }
    private var secret: Binding<String> {
        Binding(get: { workspace.passphrase }, set: { text in
            guard !workspace.busy, workspace.check(owner, now: now) else { return }
            workspace.setPassphrase(text, now: now)
        })
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if let owner, workspace.owner == owner {
                    if workspace.relay {
                        Label("Check encrypted packages", systemImage: "checkmark.shield").font(.headline)
                        Text("VRelay checks the VVault file format only. It cannot verify the sender, check the encrypted contents or deliver a message. Never enter a passphrase here.")
                    } else {
                        Picker("VVault action", selection: Binding(get: { workspace.mode }, set: { choice in
                            clear()
                            workspace.select(choice)
                        })) {
                            Text("Encrypt").tag(VVaultWorkspace.Mode.encrypt)
                            Text("Decrypt").tag(VVaultWorkspace.Mode.decrypt)
                        }
                        .pickerStyle(.segmented)
                        Text("Use a shared passphrase. Agree on it through a separate channel. There is no recovery, sender verification or forward secrecy.")
                    }
                    if workspace.busy {
                        ProgressView("Working on this iPhone…").padding(.vertical, 16)
                    } else if let result = workspace.result, workspace.current(owner, now: now) {
                        completed(result)
                    } else {
                        entry
                    }
                    if let notice = workspace.notice { Text(notice).foregroundStyle(.orange) }
                    if let status { Text(status).font(.callout) }
                    Button("Clear", role: .destructive) { clear() }.buttonStyle(.bordered)
                    Text("Clears when you leave, when iOS reports capture or after two minutes of inactivity. Exported files and sent messages remain.")
                        .font(.footnote).foregroundStyle(.secondary)
                } else {
                    Text("Unlock Messenger and check Hardened access. End active calls and turn off Maximum Protection to use these tools.")
                }
            }
            .padding().frame(maxWidth: 560).frame(maxWidth: .infinity)
        }
        .navigationTitle(workspace.relay ? "VRelay" : "VVault")
        .navigationBarTitleDisplayMode(.inline)
        .privacySensitive()
        .autocorrectionDisabled().textInputAutocapitalization(.never)
        .onAppear {
            workspace.start(owner, initial: initial, now: now)
            initial = nil
        }
        .onChange(of: owner) { _, session in
            clear()
            workspace.start(session, now: now)
        }
        .onDisappear { close() }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.userDidTakeScreenshotNotification)) { _ in
            clear()
            status = "iOS took a screenshot before clearing. Review it in Photos."
        }
        .onReceive(NotificationCenter.default.publisher(for: UIScreen.capturedDidChangeNotification)) { _ in
            if UIScreen.main.isCaptured { close() }
        }
        .task(id: workspace.generation) {
            let token = workspace.generation
            do { try await Task.sleep(for: .seconds(120)) } catch { return }
            guard !Task.isCancelled, token == workspace.generation else { return }
            if !workspace.check(owner, now: now) { cancelOperations() }
        }
        .fileImporter(isPresented: $picking, allowedContentTypes: [.json, .plainText, .data]) { result in
            guard case .success(let url) = result else { fileRequest = nil; return }
            open(url)
        }
        .fileExporter(isPresented: $saving, document: document, contentType: .json,
                      defaultFilename: "message.vvault.json") { result in
            guard document != nil else { return }
            document?.export.invalidate()
            document = nil
            guard workspace.current(owner, now: now) else { return }
            switch result {
            case .success: status = "Encrypted file saved."
            case .failure: status = "Couldn’t confirm the save. Check Files."
            }
        }
    }

    @ViewBuilder
    private var entry: some View {
        if workspace.mode != .encrypt {
            let generation = workspace.generation
            HStack {
                Button("Open encrypted file", systemImage: "doc") {
                    guard workspace.check(owner, now: now) else { return }
                    clear()
                    fileRequest = workspace.generation
                    picking = true
                }
                PasteButton(payloadType: String.self) { values in
                    guard generation == workspace.generation, workspace.check(owner, now: now),
                          !workspace.busy else { return }
                    clear()
                    guard values.count == 1, let value = values.first else { status = "Paste one encrypted package."; return }
                    workspace.setInput(value, now: now)
                }
            }
            .buttonStyle(.bordered)
            if !workspace.input.isEmpty {
                Text("Package selected · \(workspace.input.utf8.count) bytes")
                    .font(.callout.monospacedDigit())
            }
        }
        if !workspace.relay {
            if workspace.mode == .encrypt {
                if protection.shuffledTextEnabled {
                    Picker("Type into", selection: $writingSecret) {
                        Text("Message").tag(false)
                        Text("Passphrase").tag(true)
                    }.pickerStyle(.segmented)
                }
                if !protection.shuffledTextEnabled || !writingSecret {
                    ProtectedTextComposer(text: input, protection: protection,
                                          hardened: model.entitlementCurrent, prompt: "Message")
                        .textFieldStyle(.roundedBorder)
                }
                Text("\(workspace.input.utf8.count) / 131,072 bytes").font(.footnote.monospacedDigit())
                Text("Use 14–1,024 characters for a new passphrase. Spaces and capital letters matter.")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            if protection.shuffledTextEnabled {
                if workspace.mode == .decrypt || writingSecret {
                    Text("Passphrase · \(workspace.passphrase.utf16.count) characters")
                        .font(.callout.monospacedDigit())
                    ShuffledKeyboard(text: secret, canPersonalize: true, secret: true)
                }
            } else {
                SecureField("Passphrase", text: secret)
                    .textFieldStyle(.roundedBorder)
            }
        }
        Button {
            process()
        } label: {
            Text(workspace.relay ? "Check package" : workspace.mode == .decrypt ? "Decrypt message" : "Encrypt message")
                .frame(maxWidth: .infinity)
        }.buttonStyle(.borderedProminent).disabled(!workspace.ready)
    }

    @ViewBuilder
    private func completed(_ result: VVaultWorkspace.Result) -> some View {
        switch result {
        case .plaintext(let text):
            Text("Decrypted message").font(.headline)
            ProtectedMessageText(text: text, maximum: true)
                .frame(maxWidth: .infinity, alignment: .leading)
        case .encrypted(let package):
            Label(workspace.relay ? "VVault format checked" : "Message encrypted", systemImage: "lock")
                .font(.headline)
            if let onUse, package.fitsChat {
                Button("Use in chat", systemImage: "message") {
                    guard let checked = workspace.package(session: owner, now: now),
                          let output = try? StudioOutput(vault: checked) else { clear(); return }
                    clear()
                    onUse(output)
                }.buttonStyle(.borderedProminent)
                Text("Review the recipient and tap Send in the chat.").font(.footnote)
            } else if !package.fitsChat {
                Text("Too large for a chat message. Save the encrypted file and share it as a document.")
            }
            Button("Save encrypted file", systemImage: "square.and.arrow.down") {
                guard let expiry = model.expiry,
                      let export = VVaultExport(workspace: workspace, session: owner, now: now,
                          accessRemaining: Double(expiry) - Date().timeIntervalSince1970) else { clear(); return }
                document?.export.invalidate()
                document = VVaultDocument(export)
                saving = true
            }.buttonStyle(.bordered)
            Text("Only encrypted data is exported. Your chosen file provider may sync it elsewhere.")
                .font(.footnote).foregroundStyle(.secondary)
        }
    }

    private func cancelOperations() {
        worker?.cancel()
        worker = nil
        picking = false
        fileRequest = nil
        document?.export.invalidate()
        document = nil
        saving = false
        writingSecret = false
        status = nil
    }

    private func clear() {
        cancelOperations()
        workspace.clear()
    }

    private func close() {
        cancelOperations()
        initial = nil
        workspace.start(nil, now: now)
    }

    private func process() {
        guard let job = workspace.begin(session: owner, now: now) else { return }
        status = nil
        worker = Task { @MainActor in
            let work = Task.detached(priority: .userInitiated) { try job.run() }
            let result = try? await withTaskCancellationHandler {
                try await work.value
            } onCancel: { work.cancel() }
            guard !Task.isCancelled else { return }
            workspace.finish(job, result: result, session: owner, now: now)
        }
    }

    private func open(_ url: URL) {
        guard fileRequest == workspace.generation, workspace.check(owner, now: now),
              let token = workspace.beginFile(now: now) else { return }
        fileRequest = nil
        worker = Task { @MainActor in
            let work = Task.detached(priority: .userInitiated) {
                try Task.checkCancellation()
                let scope = url.startAccessingSecurityScopedResource()
                defer { if scope { url.stopAccessingSecurityScopedResource() } }
                return try VVaultPackage.readFile(url)
            }
            let result = try? await withTaskCancellationHandler {
                try await work.value
            } onCancel: { work.cancel() }
            guard !Task.isCancelled else { return }
            workspace.finishFile(token, package: result, session: owner, now: now)
        }
    }
}
