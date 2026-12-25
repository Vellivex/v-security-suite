// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import CoreImage.CIFilterBuiltins

@MainActor struct Inbox: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var matrix: VxMatrixTransport
    @ObservedObject var protection: DeviceProtection
    @State private var adding = false
    @State private var search = ""
    @State private var invite: VxMatrixRoom?
    @State private var contact = ""
    @State private var problem: String?

    private var visible: [VxMatrixRoom] {
        matrix.rooms.filter { item in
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
                        Text(matrix.synced ? "Encrypted direct chats" : "Waiting for connection")
                        Spacer()
                        if matrix.synced { Text("iPhone test").foregroundStyle(.secondary) }
                    }.font(.footnote.weight(.medium)).listRowBackground(Color.clear).listRowInsets(EdgeInsets())
                }
                if visible.isEmpty {
                    Section {
                        VStack(spacing:14) {
                            Image(systemName:"bubble.left.and.text.bubble.right").font(.system(size:42)).foregroundStyle(Brand.ice)
                            Text(search.isEmpty ? "Start a private chat" : "No matching chats").font(.title3.bold())
                            if search.isEmpty {
                                Text("Use a friend’s Vellivex ID. To finish setup, both of you need to open the conversation.")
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
                            }.listRowBackground(Brand.panel)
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
                ToolbarItem(placement:.topBarTrailing) {
                    Button("New chat",systemImage:"square.and.pencil") { adding = true }.accessibilityIdentifier("new-chat")
                }
            }
            .confirmationDialog("Join this encrypted chat?",isPresented:Binding(get:{invite != nil},set:{ if !$0 { invite = nil } }),
                                titleVisibility:.visible,presenting:invite) { room in
                Button("Join chat") { Task { await model.perform { try await matrix.join(roomID:room.id); try await matrix.refresh() } } }
                Button("Block on this phone",role:.destructive) { Task { await model.perform { try model.setBlock(room.peer,true) } } }
            } message: { room in Text(room.peer) }
            .navigationDestination(isPresented:Binding(get:{model.selected != nil},set:{ show in if !show { model.leave() } })) {
                if let room = model.selected {
                    ConversationScreen(model:model,protection:protection,room:room).id(room.id)
                        .toolbar(.hidden,for:.tabBar)
                }
            }
            .sheet(isPresented:$adding) {
                NavigationStack {
                    Form {
                        Section("Their Vellivex ID") {
                            TextField("@vx_…",text:$contact).textInputAutocapitalization(.never).autocorrectionDisabled()
                            Text("Invite one contact using their exact ID or Vellivex ID link. Each of you needs a separate test account.")
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                        if let problem { Text(problem).foregroundStyle(.orange) }
                        Button("Create encrypted chat") {
                            let entered = contact.trimmingCharacters(in:.whitespacesAndNewlines)
                            let prefix = "https://www.vellivex.com/invite#/"
                            let peer = entered.hasPrefix(prefix) ? String(entered.dropFirst(prefix.count)) : entered
                            Task {
                                do {
                                    guard VxMatrixRules.local(peer), !model.blocked.contains(peer) else { throw VxFailure.invalid }
                                    _ = try await matrix.createDirect(peer:peer)
                                    contact = ""
                                    adding = false
                                    try await matrix.refresh()
                                } catch { problem = model.explain(error) }
                            }
                        }.disabled(contact.isEmpty || !matrix.synced)
                        Section("Your contact ID") {
                            Text(model.userID ?? "").font(.footnote.monospaced())
                            Button("Copy for 30 seconds") { _ = ProtectionClipboard.copy(model.userID ?? "") }
                        }
                    }.navigationTitle("New chat")
                    .toolbar { Button("Done") { adding = false } }
                }.onDisappear { contact = ""; problem = nil }
            }
        }
    }
}

private enum ComposerTool: String, Identifiable {
    case studio, cipher, compare
    var id: String { rawValue }
}
@MainActor private struct ConversationScreen: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    let room: VxMatrixRoom
    @State private var draft = ""
    @State private var timer: Int64 = 0
    @State private var showTimer = false
    @State private var tool: ComposerTool?
    @State private var attachment: StudioOutput?
    @State private var initialCipher: String?
    @State private var viewing: VxLine?
    @State private var confirmBlock = false
    @State private var discard = false
    @State private var search = ""
    @State private var searching = false

    private var rows: [VxLine] {
        (model.chat?.receipts ?? []).filter {
            $0.expires > model.clock && (search.isEmpty || ($0.text?.localizedCaseInsensitiveContains(search) ?? false))
        }
    }
    private var status: String {
        if let paused = model.paused { return paused }
        guard let state = model.chat else { return "Checking identity and device keys…" }
        if !state.ratchet.ready { return "Open this chat on both phones to exchange keys." }
        if !state.box.ready() { return "Waiting for the other phone’s sealed mailbox." }
        return state.verified ? "Sealed delivery · Contact code compared" : "Sealed delivery · Compare contact codes before calling"
    }
    private func use(_ output: StudioOutput) {
        tool = nil
        attachment = output
    }
    @ViewBuilder private var timeline: some View {
        ScrollViewReader { reader in
            ScrollView {
                LazyVStack(spacing:9) {
                    if rows.isEmpty {
                        VStack(spacing:10) {
                            Image(systemName:"lock.shield.fill").font(.largeTitle).foregroundStyle(Brand.ice)
                            Text(searching ? "No matches" : "Your conversation").font(.headline)
                            if !searching {
                                Text("Keep this chat open to receive calls in this test build. A call starts only after you review its settings.")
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
                if StudioAttachment.recognizes(row.body) {
                    Button("Open encrypted media",systemImage:"photo.on.rectangle") { viewing = row }
                } else if let text = row.text {
                    if text.contains("VCMESSAGE2") || text.contains("PLCONTACT1") {
                        Button("View V Cipher package",systemImage:"qrcode") {
                            initialCipher = text
                            tool = .cipher
                        }.disabled(!model.hardened)
                    } else { Text(verbatim:text).font(.body) }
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
            if model.chat?.pendingLine != nil {
                Text("Delivery unconfirmed. Retrying reuses the original encrypted packet.").font(.footnote)
                HStack {
                    if model.chat?.hasPending == true {
                        Button("Retry delivery") { Task { await model.perform { try await model.retryDelivery() } } }
                    }
                    Button("Discard pending copy",role:.destructive) { discard = true }
                }
            } else if let attachment {
                HStack {
                    Label(attachment.filename,systemImage:"paperclip").lineLimit(1)
                    Spacer()
                    Button("Cancel") { self.attachment = nil }
                    Button("Send") { Task { await model.perform { try await model.sendAttachment(attachment); self.attachment = nil } } }
                        .disabled(!model.channelReady || !model.hardened)
                }
            } else {
                if timer > 0 { Label(duration(timer),systemImage:"timer").font(.footnote) }
                HStack(alignment:.bottom,spacing:9) {
                    Menu {
                        Button("Disappearing messages",systemImage:"timer") { showTimer = true }
                        if model.hardened {
                            Button("Voice and media studio",systemImage:"waveform") { tool = .studio }
                            Button("V Cipher",systemImage:"qrcode") { initialCipher = nil; tool = .cipher }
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
        default: return "4 weeks"
        }
    }
    @ToolbarContentBuilder private var tools: some ToolbarContent {
        ToolbarItemGroup(placement:.topBarTrailing) {
            ForEach([false,true],id:\.self) { video in
                Button {
                    if model.chat?.verified == true { model.calls.dial(roomID:room.id,peerID:room.peer,video:video) }
                    else { tool = .compare }
                } label: { Image(systemName:video ? "video" : "phone") }
                .accessibilityLabel(video ? "Video call" : "Voice call").disabled(!model.channelReady)
            }
            Menu {
                Button("Compare contact codes",systemImage:"checkmark.shield") { tool = .compare }
                NavigationLink { DayChatView(model:model) } label: { Label("Tasks and games",systemImage:"gamecontroller") }
                Button("Search chat",systemImage:"magnifyingglass") { searching.toggle(); search = "" }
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
            }
            if searching { TextField("Find messages",text:$search).vxInput().padding(.horizontal) }
            timeline
            composer
        }
        .background(VxBackdrop())
        .navigationTitle(room.title.isEmpty ? "Private chat" : room.title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { tools }
        .sheet(item:$tool) { item in
            NavigationStack {
                Group {
                    switch item {
                    case .studio:
                        if model.hardened && model.calls.stage == .idle { HardenedStudioView(onUse:use) }
                    case .cipher:
                        if model.hardened { VCipherView(initialPackage:initialCipher,onUse:use) }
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
                    if row.expires > model.clock, let transport = try? model.mediaTransport() {
                        StudioAttachmentViewer(content:row.body,server:VxHTTP.host,transport:transport)
                    } else { Text("Media unavailable") }
                }.toolbar { Button("Done") { viewing = nil } }
            }
        }
        .confirmationDialog("New messages disappear after",isPresented:$showTimer,titleVisibility:.visible) {
            ForEach([0]+VxConversation.intervals,id:\.self) { value in Button(duration(value)) { timer = value } }
        } message: { Text("A shorter shared timer takes priority. The other person may save a copy.") }
        .confirmationDialog("Block this person on this phone?",isPresented:$confirmBlock,titleVisibility:.visible) {
            Button("Block",role:.destructive) { Task { await model.perform { try model.setBlock(room.peer,true) } } }
        }
        .confirmationDialog("The message may already have arrived. Stop trying to deliver it?",isPresented:$discard,titleVisibility:.visible) {
            Button("Discard local copy",role:.destructive) { Task { await model.perform { try model.discardPending() } } }
        }
        .onChange(of:model.calls.visible) { _,live in if live { tool = nil; viewing = nil } }
        .onChange(of:model.hardened) { _,enabled in if !enabled { tool = nil; attachment = nil; initialCipher = nil } }
    }
}

@MainActor private struct CompareContact: View {
    @ObservedObject var model: VxMessenger
    let pair: VxMatrixPair
    let close: () -> Void
    @State private var compared = false
    private var code: String? { try? VxDirectory.digits(pair.owner,pair.ownerKey,pair.peer,pair.peerKey) }
    private func qr(_ code: String) -> CGImage? {
        let filter = CIFilter.qrCodeGenerator()
        let side = pair.owner < pair.peer ? 0 : 1
        filter.message = Data("VELLIVEX:CONTACT:1/\(side)/\(code)".utf8)
        guard let image = filter.outputImage else { return nil }
        return CIContext().createCGImage(image,from:image.extent)
    }
    var body: some View {
        ScrollView {
            VStack(alignment:.leading,spacing:18) {
                Text("Compare these codes").font(.title.bold())
                Text("Check all four lines with your contact in person or through another trusted channel. Their Android phone can also scan this QR code.")
                Text(pair.peer).font(.footnote.monospaced()).foregroundStyle(.secondary)
                if let code, model.link == pair {
                    if let picture = qr(code) {
                        Image(decorative:picture,scale:1).interpolation(.none).resizable().scaledToFit()
                            .padding(18).background(.white,in:RoundedRectangle(cornerRadius:20)).frame(maxWidth:230)
                            .frame(maxWidth:.infinity)
                    }
                    Text(stride(from:0,to:64,by:16).map { String(code.dropFirst($0).prefix(16)) }.joined(separator:"\n"))
                        .font(.title3.monospaced()).tracking(2).frame(maxWidth:.infinity)
                    Toggle("Every character matches",isOn:$compared)
                    Button("Save comparison") {
                        Task { await model.perform { try await model.confirm(pair); close() } }
                    }.buttonStyle(VxPrimary()).disabled(!compared || model.busy)
                }
            }.padding(22)
        }
    }
}
