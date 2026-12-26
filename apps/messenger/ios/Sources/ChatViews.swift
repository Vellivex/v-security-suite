// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import AVFoundation

@MainActor struct Inbox: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var matrix: VxMatrixTransport
    @ObservedObject var protection: DeviceProtection
    @State private var adding = false
    @State private var schedules = false
    @State private var search = ""
    @State private var invite: VxMatrixRoom?
    @State private var marks: VxInboxMarks?
    @State private var monitoring: UUID?
    @State private var checkResult: String?
    private func stopChecks() { monitoring = nil; checkResult = nil }
    private func checkMessages(_ session: UUID) async {
        let result = await model.checkInbox(session:session)
        guard !Task.isCancelled, model.inboxSession == session, !model.maximumRequested,
              model.selected == nil, let result else { return }
        checkResult = result
    }
    private var checks: some View {
        Section {
            Toggle("Check while Chats is open", isOn:Binding(
                get:{ monitoring != nil && monitoring == model.inboxSession },
                set:{ if $0 { monitoring = model.inboxSession } else { stopChecks() } }))
                .font(.subheadline)
                .accessibilityIdentifier("check-verified-inbox")
        } footer: {
            Text(checkResult ?? "Pull down to check up to four verified chats, or check every 30 seconds here. This contacts the key directory and mailbox.")
        }.listRowBackground(Brand.panel)
    }
    @State private var filter = VxInboxMarks.Filter.chats
    @State private var unreadable = false

    private var visible: [VxMatrixRoom] {
        guard let marks, marks.session == model.inboxSession else { return [] }
        return marks.visible(matrix.rooms,filter:filter,blocked:model.blocked,maximum:model.maximumRequested,query:search)
    }
    private func loadMarks() {
        marks = nil
        unreadable = false
        guard model.inboxSession != nil else { return }
        do { marks = try model.inboxMarks() }
        catch { unreadable = true }
    }
    private func mark(_ action: VxInboxMarks.Action, _ room: VxMatrixRoom) {
        guard let prior = marks else { return }
        do { marks = try model.changeInboxMark(action,room:room,replacing:prior) }
        catch { loadMarks(); model.notice = model.explain(error) }
    }
    @ViewBuilder private func row(_ room: VxMatrixRoom) -> some View {
        let pinned = marks?.pinned.contains(room.id) == true
        let archived = marks?.archived.contains(room.id) == true
        let unread = marks?.unread.contains(room.id) == true
        Button {
            if room.invited { invite = room }
            else {
                Task { await model.perform {
                    try await model.choose(room)
                    if unread, !model.maximumRequested, model.chat?.verified == true, model.selected?.id == room.id,
                       model.paused == nil { mark(.unread,room) }
                } }
            }
        } label: {
            HStack(spacing:13) {
                Image(systemName:room.invited ? "person.badge.plus" : "person.fill")
                    .foregroundStyle(Brand.ice).frame(width:44,height:44).background(Brand.ice.opacity(0.12),in:Circle())
                VStack(alignment:.leading,spacing:4) {
                    Text(room.title.isEmpty ? room.peer : room.title).font(.headline).lineLimit(1).foregroundStyle(.primary)
                    Text(room.invited ? "Check invitation" : room.peer).font(.footnote).lineLimit(1)
                        .truncationMode(.middle).foregroundStyle(.secondary)
                }
                Spacer()
                if model.hasDraft(room) { Text("Draft").font(.caption.bold()).foregroundStyle(Brand.ice) }
                if unread { Image(systemName:"circle.fill").font(.caption2).accessibilityLabel("Marked unread") }
                if pinned { Image(systemName:"pin.fill").font(.caption).accessibilityLabel("Pinned") }
                Image(systemName:room.trusted ? "lock" : "chevron.right").foregroundStyle(.secondary)
            }.padding(.vertical,5)
        }
        .disabled(model.maximumRequested && !model.maximumReady)
        .listRowBackground(Brand.panel)
        .contextMenu {
            if !room.invited && !model.maximumRequested {
                Button(pinned ? "Unpin chat" : "Pin chat",systemImage:pinned ? "pin.slash" : "pin") { mark(.pin,room) }
                Button(unread ? "Mark as read" : "Mark as unread",systemImage:"envelope") { mark(.unread,room) }
                Button(archived ? "Move to chats" : "Archive on this iPhone",systemImage:"archivebox") { mark(.archive,room) }
            }
        }
    }
    var body: some View {
        NavigationStack {
            List {
                Section {
                    HStack {
                        Image(systemName:matrix.synced ? "lock.shield" : "antenna.radiowaves.left.and.right.slash")
                            .foregroundStyle(matrix.synced ? Brand.mint : .orange)
                        Text(matrix.synced ? "Encrypted chats" : "Waiting for connection")
                        Spacer()
                        if matrix.synced { Text("iPhone test").foregroundStyle(.secondary) }
                    }.font(.footnote.weight(.medium)).listRowBackground(Color.clear).listRowInsets(EdgeInsets())
                }
                if model.maximumRequested {
                    Section("Maximum Protection") {
                        Label(model.maximumStatus.explanation, systemImage: "shield.lefthalf.filled")
                        Text("Only chats with an existing contact code comparison can open.").font(.footnote)
                    }
                } else if model.forwarding != nil {
                    Section {
                        Text("Open a different verified chat to review and confirm your forward.").font(.footnote)
                        Button("Cancel forward") { model.cancelForward() }
                    }
                }
                if unreadable {
                    Button("Retry loading chat settings",action:loadMarks)
                } else {
                    Picker("Show chats",selection:$filter) {
                        ForEach(VxInboxMarks.Filter.allCases,id:\.self) { choice in
                            if choice != .requests || !model.maximumRequested { Text(choice.rawValue).tag(choice) }
                        }
                    }.pickerStyle(.segmented).listRowBackground(Color.clear).listRowInsets(EdgeInsets())
                }
                if filter == .chats && search.isEmpty && !model.maximumRequested {
                    Section {
                        NavigationLink {
                            PrivateGroupsHome(model:model,protection:protection)
                                .toolbar(.hidden,for:.tabBar)
                        } label: {
                            Label("Private groups",systemImage:"person.3.fill").font(.headline)
                                .foregroundStyle(Brand.ice).padding(.vertical,6)
                        }.disabled(!model.groupsAvailable || model.busy)
                            .accessibilityIdentifier("private-groups")
                    }.listRowBackground(Brand.panel)
                }
                if !model.maximumRequested && !unreadable && filter == .chats &&
                    search.isEmpty && matrix.rooms.contains(where:{ $0.trusted && !$0.invited && !model.blocked.contains($0.peer) }) {
                    checks
                }
                if visible.isEmpty && !unreadable {
                    Section {
                        VStack(spacing:14) {
                            Image(systemName:"bubble.left.and.text.bubble.right").font(.system(size:42)).foregroundStyle(Brand.ice)
                            Text(filter == .chats && search.isEmpty && !model.maximumRequested ? "Start a private chat" : "No matching chats").font(.title3.bold())
                            if filter == .chats && search.isEmpty && !model.maximumRequested {
                                Text("Use a friend’s username, link or Vellivex ID. To finish setup, both of you need to open the conversation.")
                                    .foregroundStyle(.secondary).multilineTextAlignment(.center)
                                Button("New chat") { adding = true }.buttonStyle(VxPrimary())
                            }
                        }.padding(.vertical,26).frame(maxWidth:.infinity).listRowBackground(Color.clear)
                    }
                } else {
                    Section {
                        ForEach(visible) { room in row(room) }
                    }
                }
            }
            .navigationTitle("Chats")
            .onDisappear { stopChecks() }
            .onChange(of:model.inboxRevision) { _,_ in loadMarks() }
            .task(id:monitoring) {
                guard let session = monitoring else { return }
                while !Task.isCancelled, session == monitoring, model.inboxSession == session,
                      !model.maximumRequested, model.selected == nil {
                    if !adding && !schedules && invite == nil && filter == .chats && search.isEmpty {
                        await checkMessages(session)
                    }
                    do { try await Task.sleep(for:.seconds(30)) } catch { return }
                }
            }
            .onChange(of:model.inboxSession,initial:true) { _,_ in
                stopChecks()
                filter = .chats; search = ""; invite = nil; schedules = false; adding = false
                loadMarks()
            }
            .onChange(of:model.maximumRequested) { _,_ in stopChecks(); filter = .chats; search = ""; invite = nil; adding = false; schedules = false }
            .searchable(text:$search,prompt:"Contact name or ID")
            .scrollContentBackground(.hidden).background(VxBackdrop())
            .refreshable {
                let id = model.inboxSession
                do { try await matrix.refresh() } catch { return }
                if let id, !model.maximumRequested, !Task.isCancelled { await checkMessages(id) }
            }
            .toolbar {
                ToolbarItem(placement:.topBarLeading) {
                    if protection.isEnabled { Button("Lock",systemImage:"lock.fill") { protection.lock() } }
                }
                ToolbarItemGroup(placement:.topBarTrailing) {
                    Button("Scheduled texts",systemImage:"clock") { schedules = true }
                        .accessibilityIdentifier("scheduled-list")
                        .disabled(model.maximumRequested || model.busy || model.lockedOut)
                    Button("New chat",systemImage:"square.and.pencil") { adding = true }.disabled(model.maximumRequested).accessibilityIdentifier("new-chat")
                }
            }
            .confirmationDialog("Join this encrypted chat?",isPresented:Binding(get:{invite != nil},set:{ if !$0 { invite = nil } }),
                                titleVisibility:.visible,presenting:invite) { room in
                Button("Join chat") { Task { await model.perform { guard !model.maximumRequested, !model.blocked.contains(room.peer) else { throw VxFailure.access }; try await matrix.join(roomID:room.id,expectedPeer:room.peer) } } }
                Button("Block on this phone",role:.destructive) { Task { await model.perform { try model.setBlock(room.peer,true) } } }
            } message: { room in Text(room.peer) }
            .navigationDestination(isPresented:Binding(get:{model.selected != nil},set:{ show in if !show { model.leave() } })) {
                if let room = model.selected {
                    ConversationScreen(model:model,protection:protection,room:room).id(room.id)
                        .toolbar(.hidden,for:.tabBar)
                }
            }
            .sheet(isPresented:$adding) { NewContactView(model:model,matrix:matrix) }
            .sheet(isPresented:$schedules) {
                NavigationStack {
                    ScheduledTextsView(model:model,protection:protection,room:nil,initial:"",saved:{ _ in })
                        .toolbar { ToolbarItem(placement:.cancellationAction) { Button("Done") { schedules = false } } }
                }
            }
        }
    }
}

private enum ComposerTool: String, Identifiable {
    case studio, cipher, vault, relay, compare, standardMedia, scheduled, location
    var id: String { rawValue }
}
@MainActor private struct ConversationScreen: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    let room: VxMatrixRoom
    @State private var draft = ""
    @State private var draftRevision: UUID?
    @State private var privateVisit = false
    private var privateTyping: Bool { privateVisit || protection.protectedTyping(in:.direct(room.id)) }
    @State private var separate: VxCopyRequest?
    private var timer: Int64 { model.chat?.personalTimer ?? 0 }
    @State private var showCustomTimer = false
    @State private var customSeconds = ""
    @State private var showTimer = false
    @State private var tool: ComposerTool?
    @State private var attachment: StudioOutput?
    @State private var initialCipher: String?
    @State private var initialVault: VVaultPackage?
    @State private var viewing: VxLine?
    @State private var responding: VxInteractionDraft?
    @State private var sharedMedia = false
    @State private var wallpaperEditor = false
    @State private var wallpaperRevision = UUID()
    @State private var sendOnce = false
    @State private var confirmBlock = false
    @State private var discard = false
    @State private var search = ""
    @State private var searching = false
    @State private var searchFilter = VxMessageSearch.Filter.all
    @AppStorage(ProtectionReadPreference.key) private var holdToRead = false
    private var concealed: Bool { model.maximumRequested || holdToRead }
    private var draftBinding: Binding<String> {
        Binding(get:{ draft },set:{ value in
            draft = value
            if privateTyping {
                model.acceptedDraft(room.id,revision:draftRevision)
                draftRevision = nil
            } else {
                draftRevision = model.editDraft(value,room:room.id)
            }
        })
    }
    private func accepted(_ value: String, revision: UUID?) {
        model.acceptedDraft(room.id,revision:revision)
        if draftRevision == revision && draft == value {
            draftRevision = nil
            draft = ""
        }
    }

    private var rows: [VxDirectItem] {
        guard !model.maximumRequested || model.maximumReady, let chat = model.chat, chat.verified, chat.pair.room == room.id else { return [] }
        let timeline = VxDirectItem.timeline(chat.receipts,now:model.clock)
        guard searching && !concealed else { return timeline }
        return timeline.filter {
            VxMessageSearch.match($0,now:model.clock,query:search,filter:searchFilter,
                                  sender:$0.row.own ? chat.pair.owner : chat.pair.peer,concealed:concealed)
        }
    }
    private var status: String {
        if let paused = model.paused { return paused }
        guard let state = model.chat else { return "Checking identity and device keys…" }
        if !state.verified { return "Compare contact codes to unlock messages and calls" }
        if !state.ratchet.ready { return "Open this chat on both phones to exchange keys." }
        if !state.box.ready() { return "Waiting for the other phone’s sealed mailbox." }
        if model.maximumRequested { return "Maximum Protection · " + model.maximumStatus.explanation }
        return "Sealed delivery · Contact code compared"
    }
    private func use(_ output: StudioOutput) {
        tool = nil
        sendOnce = false
        attachment = output
    }
    @ViewBuilder private var timeline: some View {
        let projected = rows
        let pinned = projected.filter(\.pinned)
        let visible = Set(projected.map(\.id))
        ScrollViewReader { reader in
            if !concealed && !pinned.isEmpty {
                Menu {
                    ForEach(pinned) { item in
                        Button {
                            reader.scrollTo(item.id,anchor:.center)
                        } label: {
                            Text(Date(timeIntervalSince1970:Double(item.row.at)/1000),format:.dateTime.month().day().hour().minute().second())
                        }
                    }
                } label: {
                    Label("Pinned messages (\(pinned.count))",systemImage:"pin.fill").font(.footnote)
                }.padding(.bottom,8)
            }
            ScrollView {
                LazyVStack(spacing:9) {
                    if projected.isEmpty {
                        VStack(spacing:10) {
                            Image(systemName:"lock.shield.fill").font(.largeTitle).foregroundStyle(Brand.ice)
                            Text(searching && !model.maximumRequested ? "No matches" : "Your conversation").font(.headline)
                            if model.chat?.verified == false {
                                Text("Confirm all four lines with the other person before reading, sending or calling. An encrypted connection alone cannot identify them.")
                                    .multilineTextAlignment(.center).font(.footnote).foregroundStyle(.secondary)
                            } else if model.maximumRequested {
                                Text("Hold a message to read it. Release to hide it.")
                                    .multilineTextAlignment(.center).font(.footnote).foregroundStyle(.secondary)
                            } else if !searching {
                                Text("Keep Messenger open and unlocked for calls. A call starts only after you review its settings.")
                                    .multilineTextAlignment(.center).font(.footnote).foregroundStyle(.secondary)
                            }
                        }.padding(.horizontal,32).padding(.vertical,55)
                    }
                    ForEach(projected) { item in
                        bubble(item,reader:reader,visible:visible).id(item.id)
                    }
                }.padding(.horizontal,14).padding(.bottom,8)
            }
            .scrollDismissesKeyboard(.interactively)
            .defaultScrollAnchor(.bottom)
            .onChange(of:projected.last?.id) { _,id in if let id { reader.scrollTo(id,anchor:.bottom) } }
        }
    }
    @ViewBuilder private func bubble(_ item: VxDirectItem,reader: ScrollViewProxy,visible: Set<String>) -> some View {
        let row = item.row
        HStack {
            if row.own { Spacer(minLength:36) }
            VStack(alignment:.leading,spacing:5) {
                if !concealed, let target = item.replyTo {
                    Button("Reply",systemImage:"arrowshape.turn.up.left") {
                        reader.scrollTo(target,anchor:.center)
                    }.font(.caption).disabled(!visible.contains(target)).accessibilityLabel("Go to original message")
                }
                if model.maximumRequested {
                    if let text = item.text, VGuardMaximum.canDisplay(text) {
                        ProtectedMessageText(text: text, maximum: model.maximumRequested).font(.body)
                    } else { Label("Content held by Maximum Protection",systemImage:"lock.shield") }
                } else if row.onceClosed == true {
                    Label(row.own ? "View-once media sent" : "Opened",systemImage:"1.circle")
                } else if StudioOnce.recognizes(row.body) {
                    if !row.own, let item = try? StudioOnce.info(row.body,server:VxHTTP.host) {
                        Button(item.kind == .photo ? "View-once photo" : "View-once video",systemImage:"1.circle") {
                            viewing = row
                        }
                    } else { Label("View-once media",systemImage:"1.circle") }
                } else if StudioAttachment.recognizes(row.body) {
                    if (try? StudioTimed.isForwarded(row.body)) == true {
                        Label("Forwarded",systemImage:"arrowshape.turn.up.right").font(.caption)
                    }
                    Button(row.expires == .max ? "Open encrypted media" : "Open disappearing media",
                           systemImage:"photo.on.rectangle") { viewing = row }
                } else if let point = row.location {
                    Label("Shared location",systemImage:"mappin").font(.caption)
                    ProtectedMessageText(text:point.label).font(.body.monospaced()).privacySensitive()
                } else if let text = item.text {
                    if !concealed && row.forwarded {
                        Label("Forwarded",systemImage:"arrowshape.turn.up.right").font(.caption)
                    }
                    if row.expires == .max, let package = VVaultPackage.chatPackage(text) {
                        Menu {
                            Button("Decrypt in VVault",systemImage:"lock.open") {
                                initialVault = package
                                tool = .vault
                            }
                            Button("Check in VRelay",systemImage:"arrow.left.arrow.right") {
                                initialVault = package
                                tool = .relay
                            }
                        } label: { Label("VVault package",systemImage:"lock.doc") }
                        .disabled(!model.entitlementCurrent || model.calls.stage != .idle)
                    } else if row.expires == .max && (try? VCipherTransfer(text)) != nil {
                        Button("View V Cipher package",systemImage:"qrcode") {
                            initialCipher = text
                            tool = .cipher
                        }.disabled(!model.hardened)
                    } else { ProtectedMessageText(text: text, maximum: model.maximumRequested).font(.body) }
                } else { Label("Unsupported message",systemImage:"lock") }
                if !concealed && (!item.mine.isEmpty || !item.theirs.isEmpty) {
                    Text(verbatim:item.reactions).font(.callout).privacySensitive()
                }
                HStack(spacing:6) {
                    Text(Date(timeIntervalSince1970:Double(row.at)/1000),style:.time)
                    if !concealed && item.pinned { Image(systemName:"pin.fill").accessibilityLabel("Pinned") }
                    if !concealed && item.edited != nil { Text("Edited") }
                    if row.expires < Int64.max {
                        Image(systemName:"timer")
                        Text(Date(timeIntervalSince1970:Double(row.expires)/1000),style:.timer)
                    }
                    if !concealed && row.canRespond {
                        VxDirectActions(model:model,room:room.id,item:item,editor:$responding)
                    }
                }.font(.caption2.monospacedDigit()).foregroundStyle(.white.opacity(0.75))
            }.padding(.horizontal,14).padding(.vertical,10)
             .background(row.own ? Brand.indigo.opacity(0.80) : Brand.panel,in:RoundedRectangle(cornerRadius:18))
             .tint(.white)
            if !row.own { Spacer(minLength:36) }
        }
    }
    private var composer: some View {
        VStack(spacing:8) {
            if let intent = model.forwarding, !concealed {
                HStack {
                    Button("Review forward",systemImage:"arrowshape.turn.up.right") {
                        do {
                            guard let pair = model.chat?.pair, pair.room == room.id else { throw VxFailure.changed }
                            let value = try model.reviewForward(intent,to:pair)
                            responding = VxInteractionDraft(mode:.forward(intent,pair,value))
                        } catch { model.notice = model.explain(error) }
                    }
                    .disabled(!model.channelReady || model.delivering || room.id == intent.source.room)
                    Spacer()
                    Button("Cancel forward") { model.cancelForward() }
                }
            }
            if model.chat?.verified == true, model.chat?.groupFlight != nil {
                Text(model.maximumRequested ? "Another delivery is pending. Maximum Protection holds group delivery." :
                     "A private group delivery is pending. Open Private groups to resume.").font(.footnote)
            }
            if !model.maximumRequested, model.chat?.verified == true, model.chat?.groupInbox?.isEmpty == false {
                Label("Open Private groups to check new activity.",systemImage:"person.3").font(.footnote)
            }
            if model.chat?.verified != true {
                Button("Compare contact codes",systemImage:"checkmark.shield") { tool = .compare }
                    .buttonStyle(VxPrimary()).disabled(model.maximumRequested || model.link == nil || model.paused != nil)
            } else if model.chat?.pendingLine != nil {
                if !model.maximumRequested, model.chat?.pendingLine?.location != nil {
                    Text("Location delivery unconfirmed. Discard this copy before reviewing a fresh location.").font(.footnote)
                } else {
                    Text(model.maximumRequested ? "Delivery unconfirmed. Maximum Protection holds retries." :
                         "Delivery unconfirmed. Retrying reuses the original encrypted packet.").font(.footnote)
                }
                HStack {
                    if !model.maximumRequested && model.chat?.hasPending == true && model.chat?.pendingLine?.location == nil {
                        Button("Retry delivery") { Task { await model.perform { try await model.retryDelivery() } } }
                    }
                    Button("Discard pending copy",role:.destructive) { discard = true }
                }
            } else if !model.maximumRequested, let attachment {
                if timer > 0 { Label(duration(timer),systemImage:"timer").font(.footnote) }
                if !sendOnce && !attachment.isCourier && !concealed, let pair = model.chat?.pair {
                    Button("Send separate copies",systemImage:"person.2") {
                        separate = VxCopyRequest(source:pair,room:room,payload:.media(attachment))
                    }.disabled(!model.channelReady || model.delivering || !model.interactionsAvailable)
                }
                if attachment.allowsOnce {
                    Toggle("View once",isOn:$sendOnce).disabled(timer != 0 || model.busy)
                    if timer != 0 {
                        Text("View once requires the message timer to be off.").font(.footnote)
                    } else if sendOnce {
                        Text("One opening per recipient. A screenshot or another camera can still make a copy.").font(.footnote)
                    }
                }
                HStack {
                    Label(attachment.filename,systemImage:"paperclip").lineLimit(1)
                    Spacer()
                    Button("Cancel") { self.attachment = nil }
                    Button(sendOnce ? "Send once" : "Send") {
                        let once = sendOnce, limit = timer
                        guard let selected = model.chat?.pair, selected.room == room.id else { return }
                        Task {
                            await model.perform {
                                guard model.chat?.pair == selected else { throw VxFailure.changed }
                                try await model.sendAttachment(attachment,timer:limit,once:once)
                                self.attachment = nil
                            }
                            if model.chat?.pendingLine != nil { self.attachment = nil }
                        }
                    }
                        .disabled(!model.channelReady || model.busy || (sendOnce && (!attachment.allowsOnce || timer != 0)) || (timer != 0 && attachment.isCourier) || (attachment.requiresHardened && !model.entitlementCurrent))
                }
            } else {
                if timer > 0 { Label(duration(timer),systemImage:"timer").font(.footnote) }
                HStack(alignment:.bottom,spacing:9) {
                    Menu {
                        Button("Scheduled texts",systemImage:"clock") { tool = .scheduled }
                            .accessibilityIdentifier("schedule-text")
                            .disabled(model.maximumRequested || model.delivering || model.lockedOut)
                        if !concealed, let pair = model.chat?.pair {
                            Button("Send separate copies",systemImage:"person.2") {
                                separate = VxCopyRequest(source:pair,room:room,payload:.text(draft,draftRevision))
                            }.disabled(!model.channelReady || model.delivering || !model.interactionsAvailable ||
                                       !VxScheduledText.valid(draft))
                        }
                        Button("Disappearing messages",systemImage:"timer") { showTimer = true }
                            .disabled(model.chat == nil)
                        Button("Share a location",systemImage:"mappin") { tool = .location }
                            .disabled(concealed || !model.channelReady || !model.interactionsAvailable)
                        Button("Photo, video, voice or document",systemImage:"paperclip") { tool = .standardMedia }
                            .disabled(model.maximumRequested || !model.channelReady)
                        if !model.maximumRequested && model.hardened {
                            Button("Voice and media studio",systemImage:"waveform") { tool = .studio }
                            if timer == 0 {
                                Button("V Cipher",systemImage:"qrcode") { initialCipher = nil; tool = .cipher }
                                Button("VVault",systemImage:"lock.doc") { initialVault = nil; tool = .vault }
                                Button("VRelay",systemImage:"arrow.left.arrow.right") { initialVault = nil; tool = .relay }
                            } else { Text("Turn off the timer to share V Cipher or VVault packages.") }
                        }
                    } label: { Image(systemName:"plus.circle.fill").font(.title).frame(minHeight:42) }
                    ProtectedTextComposer(text:draftBinding,protection:protection,hardened:model.hardened,prompt:"Message",
                                          scope:.direct(room.id),visit:$privateVisit)
                    Button {
                        let value = draft, revision = draftRevision, limit = timer
                        guard let selected = model.chat?.pair, selected.room == room.id else { return }
                        Task {
                            await model.perform {
                                guard model.chat?.pair == selected else { throw VxFailure.changed }
                                try await model.sendText(value,timer:limit,draftRevision:revision)
                                accepted(value,revision:revision)
                            }
                            if model.chat?.pair.room == room.id && model.chat?.pendingLine?.text == value {
                                accepted(value,revision:revision)
                            }
                        }
                    } label: {
                        Image(systemName:"arrow.up.circle.fill").font(.system(size:36)).frame(minHeight:42)
                    }
                    .accessibilityLabel("Send encrypted message")
                    .disabled(!model.channelReady || model.delivering || draft.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty)
                }
                if privateTyping && !draft.isEmpty {
                    Text("Private draft clears when you leave.").font(.caption2).foregroundStyle(.secondary)
                } else if draftRevision != nil {
                    Text("Draft stays in memory for 30 minutes or until Messenger locks.")
                        .font(.caption2).foregroundStyle(.secondary)
                }
                if !concealed && !draft.isEmpty {
                    VxShareReview(model:model,protection:protection,text:draftBinding,room:room.id)
                }
            }
        }
        .disabled(model.busy).padding(.horizontal,12).padding(.vertical,10).background(.ultraThinMaterial)
    }
    private func duration(_ ms: Int64) -> String {
        switch ms {
        case 0: return "Off"
        case 30_000: return "30 seconds"
        case 300_000: return "5 minutes"
        case 3_600_000: return "1 hour"
        case 28_800_000: return "8 hours"
        case 86_400_000: return "24 hours"
        case 604_800_000: return "7 days"
        case 2_419_200_000: return "4 weeks"
        default: return ms == 1000 ? "1 second" : "\(ms/1000) seconds"
        }
    }
    private func chooseTimer(_ value: Int64) {
        let target = room.id
        Task { await model.perform {
            // A timed message can still be composed on this screen. Detach
            // its editor before the untimed, reusable draft is discarded.
            if value != timer { draftRevision = nil }
            try await model.setPersonalTimer(value,roomID:target)
        } }
    }
    @ToolbarContentBuilder private var tools: some ToolbarContent {
        ToolbarItemGroup(placement:.topBarTrailing) {
            ForEach([false,true],id:\.self) { video in
                Button {
                    if model.permits(.call), model.chat?.verified == true { model.calls.dial(roomID:room.id,peerID:room.peer,video:video) }
                    else { tool = .compare }
                } label: { Image(systemName:video ? "video" : "phone") }
                .accessibilityLabel(video ? "Video call" : "Voice call").disabled(!model.permits(.call) || !model.channelReady)
            }
            Menu {
                Button("Compare contact codes",systemImage:"checkmark.shield") { tool = .compare }
                    .disabled(model.maximumRequested)
                NavigationLink { DayChatView(model:model) } label: { Label("Tasks and games",systemImage:"gamecontroller") }.disabled(model.maximumRequested || !model.channelReady)
                if !model.maximumRequested && model.chat?.verified == true {
                    if !concealed {
                        Button("Chat background",systemImage:"photo") { wallpaperEditor = true }
                            .disabled(!model.channelReady)
                    }
                    Button("Shared media and files",systemImage:"paperclip") { sharedMedia = true }
                        .disabled(model.delivering || model.calls.visible)
                }
                Button(searching ? "Close search" : "Search chat",systemImage:"magnifyingglass") {
                    searching.toggle(); search = ""; searchFilter = .all
                }
                    .disabled(concealed || model.chat?.verified != true)
                if concealed { Text("Message search is off while Hold to read is on.") }
                Button("Sync now",systemImage:"arrow.clockwise") { Task { await model.sync() } }
                Button("Block on this phone",systemImage:"hand.raised",role:.destructive) { confirmBlock = true }
            } label: { Image(systemName:"ellipsis.circle") }
        }
    }
    private var chatContent: some View {
        VStack(spacing:0) {
            Button { if model.paused != nil { Task { await model.sync() } } else { tool = .compare } } label: {
                Label(status,systemImage:model.channelReady ? "lock.fill" : "clock")
                    .font(.caption).foregroundStyle(model.channelReady ? Brand.mint : Brand.ice)
                    .padding(.vertical,10).padding(.horizontal,14)
            }.disabled(model.maximumRequested && model.paused == nil)
            if searching && !concealed {
                HStack {
                    Picker("Search in",selection:$searchFilter) {
                        ForEach(VxMessageSearch.Filter.allCases,id:\.self) { item in
                            Text(item.rawValue).tag(item)
                        }
                    }.pickerStyle(.menu)
                    Spacer()
                    Button("Done") { search = ""; searching = false; searchFilter = .all }
                }.padding(.horizontal)
                ProtectedTextComposer(text:$search,protection:protection,hardened:model.hardened,prompt:"Find messages",
                                      scope:.direct(room.id))
                    .environment(\.privateChatTyping,privateTyping)
                    .padding(.horizontal)
                Text("Disappearing and view-once messages are excluded.").font(.caption).foregroundStyle(.secondary)
            }
            timeline
            if !searching { composer }
        }
        .background(ChatBackground(model:model,room:room.id,hidden:concealed,revision:wallpaperRevision))
        .navigationTitle(room.title.isEmpty ? "Private chat" : room.title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { tools }
        .onChange(of:privateTyping,initial:true) { wasSecure,secure in
            if secure {
                model.acceptedDraft(room.id,revision:draftRevision)
                draftRevision = nil
            } else if wasSecure {
                draft = ""
                search = ""
            }
        }
        .onChange(of:model.textDraft(room.id)?.id,initial:true) { previous,next in
            if privateTyping {
                model.acceptedDraft(room.id,revision:next)
                draftRevision = nil
                return
            }
            if let entry = model.textDraft(room.id), entry.id == next, draft.isEmpty {
                draftRevision = entry.id
                draft = entry.text
            } else if next == nil, previous != nil, previous == draftRevision {
                draftRevision = nil
                draft = ""
            }
        }
        .onChange(of: concealed) { _, _ in
            search = ""
            searching = false
            searchFilter = .all
            responding = nil
            model.cancelForward()
        }
        .onDisappear {
            search = ""
            searching = false
            if privateTyping {
                model.acceptedDraft(room.id,revision:draftRevision)
                draftRevision = nil
                draft = ""
                privateVisit = false
            }
        }
    }

    private var courierHandler: ((StudioOutput) -> Void)? {
        guard timer == 0 else { return nil }
        return { output in self.use(output) }
    }

    @ToolbarContentBuilder private var toolDone: some ToolbarContent {
        ToolbarItem(placement:.cancellationAction) {
            Button("Done") { tool = nil }
        }
    }

    @ViewBuilder private func toolContent(_ item: ComposerTool) -> some View {
        switch item {
        case .location:
            VxLocationComposer(model:model,protection:protection,room:room.id,close:{ tool = nil })
        case .scheduled:
            ScheduledTextsView(model:model,protection:protection,room:room,initial:draft) { old in
                if let old { accepted(old,revision:draftRevision) }
                tool = nil
            }
        case .standardMedia:
            if !model.maximumRequested && model.calls.stage == .idle { StandardMediaView(onUse:use) }
        case .studio:
            if !model.maximumRequested && model.hardened && model.calls.stage == .idle { HardenedStudioView(onUse:use) }
        case .cipher:
            if !model.maximumRequested && model.hardened { VCipherView(initialPackage:initialCipher,onUse:use) }
        case .vault, .relay:
            if !model.maximumRequested && model.entitlementCurrent && model.calls.stage == .idle,
               model.chat?.verified == true, model.chat?.pair.room == room.id {
                VVaultView(model:model,protection:protection,relay:item == .relay,
                           initialPackage:initialVault,onUse:courierHandler)
            }
        case .compare:
            if let pair = model.link { CompareContact(model:model,pair:pair,close:{ tool = nil }) }
            else { Text("Waiting for the encrypted room.") }
        }
    }

    private var chatPanels: some View {
        chatContent
        .sheet(isPresented:$wallpaperEditor) {
            ChatWallpaperEditor(model:model,revision:$wallpaperRevision)
        }
        .sheet(item:$separate) { input in
            VxSeparateCopiesView(model:model,protection:protection,request:input) {
                switch input.payload {
                case .text(let value,let revision): accepted(value,revision:revision)
                case .media: attachment = nil; sendOnce = false
                }
            }
        }
        .sheet(isPresented:$sharedMedia) {
            if !model.maximumRequested, model.chat?.verified == true, model.chat?.pair.room == room.id {
                StudioSharedMedia(model:model)
            }
        }
        .sheet(item:$responding) { draft in
            VxInteractionEditor(model:model,protection:protection,room:room.id,draft:draft,close:{ responding = nil })
                .environment(\.privateChatTyping,privateTyping)
        }
        .sheet(item:$tool) { item in
            NavigationStack {
                toolContent(item)
                    .environment(\.privateChatTyping,privateTyping)
                    .toolbar { toolDone }
            }
        }
        .sheet(item:$viewing) { row in
            NavigationStack {
                Group {
                    if !model.maximumRequested, !row.own, row.expires == .max, let info = try? StudioOnce.info(row.body,server:VxHTTP.host) {
                        StudioViewOnceViewer(kind:info.kind,expires:row.expires,consume:{
                            try await model.openOnce(row,roomID:room.id)
                        }).id(row.id)
                    } else if row.expires > model.clock, let transport = try? model.mediaTransport(),
                       let media = try? StudioTimed.view(row.body,sentAt:row.at,expires:row.expires,server:VxHTTP.host) {
                        StudioAttachmentViewer(content:media,server:VxHTTP.host,expires:row.expires,transport:transport)
                    } else { Text("Media unavailable or expired") }
                }.toolbar { Button("Done") { viewing = nil } }
            }
        }
    }

    var body: some View {
        chatPanels
        .confirmationDialog("New messages disappear after",isPresented:$showTimer,titleVisibility:.visible) {
            ForEach([0]+VxConversation.intervals,id:\.self) { value in Button(duration(value)) { chooseTimer(value) } }
            Button("Custom…") {
                customSeconds = timer == 0 ? "" : String(timer/1000)
                showCustomTimer = true
            }
        } message: {
            Text("Saved for outgoing messages in this chat on this iPhone. A shorter shared timer takes priority. Recipients can save a copy.")
        }
        .alert("Custom timer",isPresented:$showCustomTimer) {
            TextField("Seconds",text:$customSeconds).keyboardType(.numberPad)
            Button("Cancel",role:.cancel) {}
            Button("Use timer") {
                if let value = VxConversation.customTimer(customSeconds) { chooseTimer(value) }
            }.disabled(VxConversation.customTimer(customSeconds) == nil)
        } message: { Text("Enter 1 to 2,419,200 whole seconds (28 days).") }
        .confirmationDialog("Block this person on this phone?",isPresented:$confirmBlock,titleVisibility:.visible) {
            Button("Block",role:.destructive) { Task { await model.perform { try model.setBlock(room.peer,true) } } }
        }
        .confirmationDialog("The message may already have arrived. Stop trying to deliver it?",isPresented:$discard,titleVisibility:.visible) {
            Button("Discard local copy",role:.destructive) { Task { await model.perform { try model.discardPending() } } }
        }
        .onChange(of:model.clock) { _,now in
            if let row = viewing, row.expires <= now || now < row.at { viewing = nil }
        }
        .onChange(of:model.calls.visible) { _,live in
            if live { tool = nil; viewing = nil; responding = nil; sharedMedia = false; separate = nil; wallpaperEditor = false }
        }
        .onChange(of:tool) { _,next in
            if next != .vault && next != .relay { initialVault = nil }
        }
        .onChange(of:model.hardened) { _,enabled in
            if !enabled {
                if tool == .studio || tool == .cipher || tool == .vault || tool == .relay { tool = nil }
                initialVault = nil
                if attachment?.requiresHardened == true { attachment = nil }
                initialCipher = nil
            }
        }
    }
}

@MainActor private struct CompareContact: View {
    @ObservedObject var model: VxMessenger
    let pair: VxMatrixPair
    let close: () -> Void
    @State private var compared: VxMatrixPair?
    @Environment(\.scenePhase) private var phase
    @State private var scanning: UUID?
    @State private var requesting: UUID?
    @State private var result: String?
    @State private var mismatch = false

    private var available: Bool {
        phase == .active && !UIScreen.main.isCaptured && !model.maximumRequested &&
            model.ready && !model.lockedOut && model.link == pair && model.paused == nil &&
            !model.blocked.contains(pair.peer) && !model.calls.visible && !model.conference.busy
    }
    private func reset() {
        scanning = nil
        requesting = nil
        compared = nil
        result = nil
    }
    private func scan() {
        guard available, !model.busy, requesting == nil else { return }
        if scanning != nil { reset(); return }
        reset()
        let attempt = UUID()
        requesting = attempt
        Task { @MainActor in
            let allowed = await AVCaptureDevice.requestAccess(for:.video)
            guard requesting == attempt else { return }
            requesting = nil
            guard available else { return }
            if allowed { scanning = attempt }
            else { result = "Check camera access in Settings or compare the four lines directly." }
        }
    }
    private func read(_ frame: String, card: VxContactScan, attempt: UUID) {
        guard available, scanning == attempt else { return }
        reset()
        switch card.result(frame,current:model.link) {
        case .match:
            mismatch = false
            compared = card.pair
            result = "The codes match. Check the contact ID before saving."
        case .own:
            result = "This is your own code. Scan the other phone’s screen."
        case .different:
            mismatch = true
            result = "The codes differ. Stop and check the contact and devices before trying again."
        case .malformed, .stale:
            result = "Couldn’t confirm this code. Reopen the comparison on both phones."
        }
    }

    @ViewBuilder private func scanner(_ card: VxContactScan) -> some View {
        if let attempt = scanning, available {
            VCipherScanner(read:{ frame in read(frame,card:card,attempt:attempt) },unavailable:{
                guard scanning == attempt else { return }
                reset()
                result = "Camera unavailable. Compare the four lines directly."
            },prefix:VxContactScan.prefix)
                .id(attempt)
                .aspectRatio(1,contentMode:.fit).clipShape(RoundedRectangle(cornerRadius:18))
                .accessibilityLabel("Point at the other phone’s contact QR code")
        } else if let picture = VCipherQR.image(card.display) {
            Image(decorative:picture,scale:1).interpolation(.none).resizable().scaledToFit()
                .padding(12).background(.white,in:RoundedRectangle(cornerRadius:20)).frame(maxWidth:230)
                .frame(maxWidth:.infinity)
        }
        Button(scanning == nil ? "Scan their code" : "Stop camera",
               systemImage:scanning == nil ? "qrcode.viewfinder" : "camera.fill", action:scan)
            .buttonStyle(.bordered).disabled(!available || requesting != nil || model.busy)
            .accessibilityIdentifier("scan-contact-code")
        if let result { Text(result).font(.callout).foregroundStyle(mismatch ? Color.orange : Brand.ice) }
    }
    var body: some View {
        ScrollView {
            VStack(alignment:.leading,spacing:18) {
                Text("Compare these codes").font(.title.bold())
                Text("Scan the code on the other phone in person, or compare all four lines through another trusted channel.")
                Text(pair.peer).font(.footnote.monospaced()).foregroundStyle(.secondary)
                if let card = try? VxContactScan(pair), available {
                    let code = card.digits
                    scanner(card)
                    Text(stride(from:0,to:64,by:16).map { String(code.dropFirst($0).prefix(16)) }.joined(separator:"\n"))
                        .font(.title3.monospaced()).tracking(2).frame(maxWidth:.infinity)
                    Toggle("Every character matches",isOn:Binding(
                        get:{ compared == pair }, set:{ compared = $0 ? pair : nil }))
                        .disabled(mismatch || scanning != nil || requesting != nil)
                    Button("Save comparison") {
                        guard available, !mismatch, compared == pair else { return }
                        let reviewed = pair
                        Task { await model.perform { try await model.confirm(reviewed); close() } }
                    }.buttonStyle(VxPrimary()).disabled(mismatch || compared != pair || model.busy || !available)
                } else { Text("Contact comparison unavailable. Reopen the verified connection and try again.") }
            }.padding(22)
        }.privacySensitive()
        .onChange(of:available) { _,value in if !value { reset() } }
        .onDisappear { reset() }
    }
}
