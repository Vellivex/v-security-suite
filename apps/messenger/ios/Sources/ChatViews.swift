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

    private var visible: [VxMatrixRoom] {
        matrix.rooms.filter { item in
            (!model.maximumRequested || (item.trusted && !item.invited)) &&
            !model.blocked.contains(item.peer) && (search.isEmpty || item.title.localizedCaseInsensitiveContains(search) ||
                                                   item.peer.localizedCaseInsensitiveContains(search))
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
                }
                if search.isEmpty && !model.maximumRequested {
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
                if visible.isEmpty {
                    Section {
                        VStack(spacing:14) {
                            Image(systemName:"bubble.left.and.text.bubble.right").font(.system(size:42)).foregroundStyle(Brand.ice)
                            Text(search.isEmpty && !model.maximumRequested ? "Start a private chat" : "No matching chats").font(.title3.bold())
                            if search.isEmpty && !model.maximumRequested {
                                Text("Use a friend’s username, link or Vellivex ID. To finish setup, both of you need to open the conversation.")
                                    .foregroundStyle(.secondary).multilineTextAlignment(.center)
                                Button("New chat") { adding = true }.buttonStyle(VxPrimary())
                            }
                        }.padding(.vertical,26).frame(maxWidth:.infinity).listRowBackground(Color.clear)
                    }
                } else {
                    Section {
                        ForEach(visible) { room in
                            Button {
                                if room.invited { invite = room }
                                else { Task { await model.perform { try await model.choose(room) } } }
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
                                    Image(systemName:room.trusted ? "lock" : "chevron.right").foregroundStyle(.secondary)
                                }.padding(.vertical,5)
                            }.disabled(model.maximumRequested && !model.maximumReady).listRowBackground(Brand.panel)
                        }
                    }
                }
            }
            .navigationTitle("Chats")
            .searchable(text:$search,prompt:"Contact name or ID")
            .scrollContentBackground(.hidden).background(VxBackdrop())
            .refreshable { try? await matrix.refresh() }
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
    case studio, cipher, compare, standardMedia, scheduled
    var id: String { rawValue }
}
@MainActor private struct ConversationScreen: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    let room: VxMatrixRoom
    @State private var draft = ""
    private var timer: Int64 { model.chat?.personalTimer ?? 0 }
    @State private var showCustomTimer = false
    @State private var customSeconds = ""
    @State private var showTimer = false
    @State private var tool: ComposerTool?
    @State private var attachment: StudioOutput?
    @State private var initialCipher: String?
    @State private var viewing: VxLine?
    @State private var sendOnce = false
    @State private var confirmBlock = false
    @State private var discard = false
    @State private var search = ""
    @State private var searching = false
    @AppStorage(ProtectionReadPreference.key) private var holdToRead = false
    private var concealed: Bool { model.maximumRequested || holdToRead }

    private var rows: [VxLine] {
        guard !model.maximumRequested || model.maximumReady, let chat = model.chat, chat.verified, chat.pair.room == room.id else { return [] }
        return chat.receipts.filter {
            VxMessageSearch.include($0.text,expires:$0.expires,now:model.clock,query:search,concealed:concealed)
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
        ScrollViewReader { reader in
            ScrollView {
                LazyVStack(spacing:9) {
                    if rows.isEmpty {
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
                    ForEach(rows) { row in bubble(row).id(row.id) }
                }.padding(.horizontal,14).padding(.bottom,8)
            }
            .scrollDismissesKeyboard(.interactively)
            .defaultScrollAnchor(.bottom)
            .onChange(of:rows.last?.id) { _,id in if let id { reader.scrollTo(id,anchor:.bottom) } }
        }
    }
    @ViewBuilder private func bubble(_ row: VxLine) -> some View {
        HStack {
            if row.own { Spacer(minLength:36) }
            VStack(alignment:.leading,spacing:5) {
                if model.maximumRequested {
                    if let text = row.text, VGuardMaximum.canDisplay(text) {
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
                } else if let text = row.text {
                    if row.expires == .max && (try? VCipherTransfer(text)) != nil {
                        Button("View V Cipher package",systemImage:"qrcode") {
                            initialCipher = text
                            tool = .cipher
                        }.disabled(!model.hardened)
                    } else { ProtectedMessageText(text: text, maximum: model.maximumRequested).font(.body) }
                } else { Label("Unsupported message",systemImage:"lock") }
                HStack(spacing:6) {
                    Text(Date(timeIntervalSince1970:Double(row.at)/1000),style:.time)
                    if row.expires < Int64.max {
                        Image(systemName:"timer")
                        Text(Date(timeIntervalSince1970:Double(row.expires)/1000),style:.timer)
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
                Text(model.maximumRequested ? "Delivery unconfirmed. Maximum Protection holds retries." :
                     "Delivery unconfirmed. Retrying reuses the original encrypted packet.").font(.footnote)
                HStack {
                    if !model.maximumRequested && model.chat?.hasPending == true {
                        Button("Retry delivery") { Task { await model.perform { try await model.retryDelivery() } } }
                    }
                    Button("Discard pending copy",role:.destructive) { discard = true }
                }
            } else if !model.maximumRequested, let attachment {
                if timer > 0 { Label(duration(timer),systemImage:"timer").font(.footnote) }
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
                        Task {
                            await model.perform { try await model.sendAttachment(attachment,timer:limit,once:once); self.attachment = nil }
                            if model.chat?.pendingLine != nil { self.attachment = nil }
                        }
                    }
                        .disabled(!model.channelReady || model.busy || (sendOnce && (!attachment.allowsOnce || timer != 0)) || (timer != 0 && attachment.mimeType == "text/plain") || (attachment.requiresHardened && !model.entitlementCurrent))
                }
            } else {
                if timer > 0 { Label(duration(timer),systemImage:"timer").font(.footnote) }
                HStack(alignment:.bottom,spacing:9) {
                    Menu {
                        Button("Scheduled texts",systemImage:"clock") { tool = .scheduled }
                            .accessibilityIdentifier("schedule-text")
                            .disabled(model.maximumRequested || model.delivering || model.lockedOut)
                        Button("Disappearing messages",systemImage:"timer") { showTimer = true }
                            .disabled(model.chat == nil)
                        Button("Photo, video or voice note",systemImage:"photo.on.rectangle") { tool = .standardMedia }
                            .disabled(model.maximumRequested || !model.channelReady)
                        if !model.maximumRequested && model.hardened {
                            Button("Voice and media studio",systemImage:"waveform") { tool = .studio }
                            if timer == 0 {
                                Button("V Cipher",systemImage:"qrcode") { initialCipher = nil; tool = .cipher }
                            } else { Text("Turn off the timer to share a V Cipher package.") }
                        }
                    } label: { Image(systemName:"plus.circle.fill").font(.title).frame(minHeight:42) }
                    ProtectedTextComposer(text:$draft,protection:protection,hardened:model.hardened,prompt:"Message")
                    Button {
                        let value = draft
                        Task {
                            await model.perform {
                                try await model.sendText(value,timer:timer)
                                if draft == value { draft = "" }
                            }
                            if model.chat?.pendingLine != nil && draft == value { draft = "" }
                        }
                    } label: {
                        Image(systemName:"arrow.up.circle.fill").font(.system(size:36)).frame(minHeight:42)
                    }
                    .accessibilityLabel("Send encrypted message")
                    .disabled(!model.channelReady || model.delivering || draft.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty)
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
        Task { await model.perform { try await model.setPersonalTimer(value,roomID:target) } }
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
                Button("Search chat",systemImage:"magnifyingglass") { searching.toggle(); search = "" }
                    .disabled(concealed || model.chat?.verified != true)
                if concealed { Text("Message search is off while Hold to read is on.") }
                Button("Sync now",systemImage:"arrow.clockwise") { Task { await model.sync() } }
                Button("Block on this phone",systemImage:"hand.raised",role:.destructive) { confirmBlock = true }
            } label: { Image(systemName:"ellipsis.circle") }
        }
    }
    var body: some View {
        VStack(spacing:0) {
            Button { if model.paused != nil { Task { await model.sync() } } else { tool = .compare } } label: {
                Label(status,systemImage:model.channelReady ? "lock.fill" : "clock")
                    .font(.caption).foregroundStyle(model.channelReady ? Brand.mint : Brand.ice)
                    .padding(.vertical,10).padding(.horizontal,14)
            }.disabled(model.maximumRequested && model.paused == nil)
            if searching && !concealed {
                ProtectedTextComposer(text:$search,protection:protection,hardened:model.hardened,prompt:"Find messages")
                    .padding(.horizontal)
            }
            timeline
            if !searching { composer }
        }
        .background(VxBackdrop())
        .navigationTitle(room.title.isEmpty ? "Private chat" : room.title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { tools }
        .onChange(of: concealed) { _, _ in
            search = ""
            searching = false
        }
        .onDisappear { search = ""; searching = false }
        .sheet(item:$tool) { item in
            NavigationStack {
                Group {
                    switch item {
                    case .scheduled:
                        ScheduledTextsView(model:model,protection:protection,room:room,initial:draft) { old in
                            if let old, draft == old { draft = "" }
                            tool = nil
                        }
                    case .standardMedia:
                        if !model.maximumRequested && model.calls.stage == .idle { StandardMediaView(onUse:use) }
                    case .studio:
                        if !model.maximumRequested && model.hardened && model.calls.stage == .idle { HardenedStudioView(onUse:use) }
                    case .cipher:
                        if !model.maximumRequested && model.hardened { VCipherView(initialPackage:initialCipher,onUse:use) }
                    case .compare:
                        if let pair = model.link { CompareContact(model:model,pair:pair,close:{ tool = nil }) }
                        else { Text("Waiting for the encrypted room.") }
                    }
                }.toolbar { ToolbarItem(placement:.cancellationAction) { Button("Done") { tool = nil } } }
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
        .onChange(of:model.calls.visible) { _,live in if live { tool = nil; viewing = nil } }
        .onChange(of:model.hardened) { _,enabled in
            if !enabled {
                if tool == .studio || tool == .cipher { tool = nil }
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
