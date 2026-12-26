// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UniformTypeIdentifiers
import UIKit

enum HistorySelection {
    // Only completed, permanent text from an already compared direct channel.
    // Never export credentials, drafts, timers, couriers, hidden attachment
    // references, protocol controls, temporary local states or trust choices.
    static func exportable(_ line: VxLine) -> String? {
        guard line.onceClosed != true, line.expires == .max,
              let fields = try? vxObject(line.body),
              Set(fields.keys) == ["msgtype", "body"], let text = line.text,
              text.utf8.count <= 4096, (try? VCipherTransfer(text)) == nil,
              !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        return text
    }

    static func snapshot(_ room: VxMatrixRoom, conversation: VxConversation, owner: String) throws -> HistoryArchive.Snapshot {
        guard room.trusted, !room.invited, conversation.verified, conversation.pair.room == room.id,
              conversation.pair.owner == owner, conversation.pair.peer == room.peer,
              VxMatrixRules.local(owner), VxMatrixRules.local(room.peer) else { throw VxFailure.changed }
        var rows = [HistoryArchive.Row]()
        for item in VxDirectItem.timeline(conversation.receipts,now:vxNow()) {
            let line = item.row
            guard let original = exportable(line) else { continue }
            let text = item.edited ?? original
            guard text.utf8.count <= 4096, (try? VCipherTransfer(text)) == nil else { continue }
            let row = HistoryArchive.Row(room:room.id,title:String(room.title.prefix(64)),event:line.id,
                                        sender:line.own ? owner : room.peer,at:line.at,text:text)
            try row.check()
            rows.append(row)
        }
        guard !rows.isEmpty else { throw HistoryArchive.Failure.empty }
        return .init(rows:Array(rows.suffix(512)),media:0,unavailable:0)
    }
}

private struct HistoryDocument: FileDocument {
    static let readableContentTypes: [UTType] = [.data]
    let data: Data
    init(_ value: Data) { data = value }
    init(configuration: ReadConfiguration) throws {
        guard let file = configuration.file.regularFileContents, file.count <= HistoryArchive.maximumBytes
        else { throw HistoryArchive.Failure.limit }
        data = file
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents:data)
    }
}

@MainActor
struct HistoryScreen: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    @Environment(\.scenePhase) private var scene
    @AppStorage(ProtectionReadPreference.key) private var covered = false
    @State private var code = ""
    @State private var draft = ""
    @State private var confirmation = ""
    @State private var issue = ""
    @State private var needle = ""
    @State private var opened: HistoryArchive.Snapshot?
    @State private var document: HistoryDocument?
    @State private var staged: VxMatrixRoom?
    @State private var stagingIdentity: VxPair?
    @State private var reviewed: HistoryArchive.Snapshot?
    @State private var importing = false
    @State private var exporting = false
    @State private var task: Task<Void, Never>?
    @State private var revision = UUID()
    @State private var session: UUID?
    @State private var encryptedFile: Data?

    private var eligible: UUID? {
        guard scene == .active, protection.isUnlocked, !protection.captured, !UIScreen.main.isCaptured,
              !model.maximumRequested, !model.lockedOut, model.ready, !model.calls.visible, !model.conference.busy
        else { return nil }
        return model.voiceAccount
    }
    private func reset() {
        task?.cancel()
        revision = UUID()
        issue = ""
        task = nil
        code = ""; draft = ""; confirmation = ""; needle = ""
        document = nil; staged = nil; opened = nil; encryptedFile = nil
        reviewed = nil; stagingIdentity = nil
        exporting = false; importing = false
    }
    private func prepared(_ room: VxMatrixRoom) {
        reset()
        guard session != nil, eligible == session, !covered, !model.blocked.contains(room.peer),
              let conversation = try? model.savedRoom(room.id), let owner = model.userID,
              let snapshot = try? HistorySelection.snapshot(room,conversation:conversation,owner:owner)
        else { issue = "No eligible text in this chat. Check both contact codes first."; return }
        guard eligible == session else { return }
        stagingIdentity = conversation.pair
        reviewed = snapshot
        staged = room
        code = HistoryArchive.newCode()
    }
    private func save() {
        guard let staged, let session, session == eligible, !covered, let reviewed,
              confirmation.count == 6, code.hasSuffix(confirmation),
              !model.blocked.contains(staged.peer), model.matrix.rooms.contains(staged),
              let owner = model.userID, let current = try? model.savedRoom(staged.id),
              current.pair == stagingIdentity,
              (try? HistorySelection.snapshot(staged,conversation:current,owner:owner)) == reviewed
        else { reset(); issue = "Review the chat and create a new backup."; return }
        do {
            let sealed = try HistoryArchive.export(reviewed,owner:owner,code:code)
            guard eligible == session else { reset(); return }
            document = HistoryDocument(sealed)
            exporting = true
        } catch { reset(); issue = "Couldn’t prepare this chat. No file was created." }
    }
    private func select(_ url: URL) {
        guard let session, eligible == session else { return }
        let id = revision
        task = Task {
            do {
                let data = try await Task.detached(priority:.userInitiated) {
                    let scoped = url.startAccessingSecurityScopedResource()
                    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                    guard url.isFileURL else { throw HistoryArchive.Failure.invalid }
                    let facts = try url.resourceValues(forKeys:[.isRegularFileKey,.isSymbolicLinkKey,.fileSizeKey])
                    guard facts.isRegularFile == true, facts.isSymbolicLink != true,
                          let size = facts.fileSize, (1...HistoryArchive.maximumBytes).contains(size)
                    else { throw HistoryArchive.Failure.limit }
                    let file = try FileHandle(forReadingFrom:url)
                    defer { try? file.close() }
                    guard let value = try file.read(upToCount:size+1), value.count == size,
                          try file.read(upToCount:1)?.isEmpty != false else { throw HistoryArchive.Failure.invalid }
                    return value
                }.value
                guard id == revision, !Task.isCancelled, eligible == session else { return }
                encryptedFile = data
                task = nil
            } catch {
                guard id == revision, eligible == session else { return }
                reset()
                issue = "Choose a readable Messenger backup up to 32 MiB."
            }
        }
    }
    private func unlock() {
        guard let session, eligible == session, let owner = model.userID, let encryptedFile else { return }
        let id = revision
        let supplied = draft
        draft = ""
        issue = ""
        task = Task {
            do {
                let work = Task.detached(priority:.userInitiated) {
                    try HistoryArchive.open(encryptedFile,owner:owner,code:supplied)
                }
                let result = try await withTaskCancellationHandler(operation: { try await work.value },
                                                                    onCancel:{ work.cancel() })
                guard id == revision, !Task.isCancelled, eligible == session else { return }
                opened = result
                self.encryptedFile = nil
                task = nil
            } catch {
                guard id == revision, eligible == session else { return }
                issue = "Couldn’t open the backup. Check the file, original account and code."
                task = nil
            }
        }
    }

    @ViewBuilder private var choose: some View {
        Section("View a backup") {
            if encryptedFile == nil {
                Button("Choose .vxh file",systemImage:"folder") { reset(); importing = true }
                    .accessibilityIdentifier("history-import")
            } else {
                SecureField("64-character backup code",text:$draft)
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                    .onChange(of:draft) { _,next in draft = String(next.prefix(256)) }
                Button("Open private copy") { unlock() }.disabled(draft.isEmpty)
                Button("Discard",role:.cancel) { reset() }
            }
            Text("Use a backup from this same account, up to 32 MiB. You can read the text here until you leave. Attachments stay closed. Nothing enters your live chats.")
        }
        if encryptedFile == nil {
            Section {
                if covered {
                    Text("Hold to read is on. Backup export is paused.")
                } else {
                    let rooms = model.matrix.rooms.filter { $0.trusted && !$0.invited && !model.blocked.contains($0.peer) }
                    if rooms.isEmpty { Text("No verified chats available.") }
                    ForEach(rooms) { room in
                        Button { prepared(room) } label: { Label(room.title.isEmpty ? room.peer : room.title,systemImage:"lock.doc") }
                    }
                }
            } header: { Text("Back up a conversation") } footer: {
                Text("Pick one chat. Only permanent plain text saved on this phone is included, up to 512 messages. Files, temporary messages, private notes and offline packages are excluded. Copies outside Messenger survive account deletion.")
            }
        }
    }
    @ViewBuilder private var saveReview: some View {
        Section("Write down your backup code") {
            if let staged { Text(verbatim:staged.title.isEmpty ? staged.peer : staged.title).font(.headline) }
            if let reviewed { Text("Permanent messages included · \(reviewed.rows.count)") }
            Text(verbatim:code).font(.body.monospaced()).textSelection(.disabled).privacySensitive()
            Text("Keep this code separate from the file. Anyone with both and the account ID can read this copy. We can’t recover it.")
            SecureField("Last six characters",text:$confirmation)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
                .onChange(of:confirmation) { _,next in confirmation = String(next.lowercased().prefix(6)) }
            Button("Save encrypted .vxh file") { save() }.disabled(confirmation.count != 6 || !code.hasSuffix(confirmation))
            Button("Discard",role:.cancel) { reset() }
        }
    }

    @ViewBuilder private func preview(_ snapshot: HistoryArchive.Snapshot) -> some View {
        Section("Read-only history") {
            Text("\(snapshot.rows.count) messages · \(snapshot.media) attachments not opened · \(snapshot.unavailable) unavailable")
            Button("Close and clear",role:.destructive) { reset() }
            if !covered {
                ProtectedTextComposer(text:$needle,protection:protection,hardened:model.entitlementCurrent,prompt:"Search history")
            }
        }
        let matches = snapshot.rows.filter { row in covered || needle.isEmpty ||
            row.text.localizedCaseInsensitiveContains(needle) || row.title.localizedCaseInsensitiveContains(needle) }
        ForEach(matches) { row in
            VStack(alignment:.leading,spacing:6) {
                ProtectedMessageText(text:row.title + " · " + row.sender).font(.caption).foregroundStyle(.secondary)
                ProtectedMessageText(text:row.text)
                if let file = row.attachment { ProtectedMessageText(text:"Attachment · " + file).font(.footnote) }
                if row.at < 253_402_300_800_000 {
                    Text(Date(timeIntervalSince1970:Double(row.at)/1000),format:.dateTime.day().month().year().hour().minute())
                        .font(.caption2).foregroundStyle(.secondary)
                }
            }
        }
    }
    var body: some View {
        List {
            if let session, eligible == session {
                if !issue.isEmpty { Text(issue).foregroundStyle(.secondary) }
                if task != nil { ProgressView("Checking backup…") }
                else if let opened { preview(opened) }
                else if reviewed != nil && !covered { saveReview }
                else { choose }
            } else { Text("Unlock Messenger and check your connection. Backups are paused in Maximum Protection.") }
        }
        .navigationTitle("Chat backups").navigationBarTitleDisplayMode(.inline)
        .privacySensitive()
        .onAppear { session = eligible }
        .onChange(of:eligible) { _,next in if next != session { reset(); session = next } }
        .onChange(of:covered) { _,_ in reset() }
        .onDisappear { reset(); session = nil }
        .fileImporter(isPresented:$importing,allowedContentTypes:[.data]) { result in
            if case .success(let url) = result { select(url) }
        }
        .fileExporter(isPresented:$exporting,document:document,contentType:.data,
                      defaultFilename:"Vellivex-\(vxNow()).vxh") { result in
            reset()
            if case .failure = result { issue = "Couldn’t save this backup." }
        }
    }
}
