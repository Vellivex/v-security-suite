// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

@MainActor struct PrivateGroupsHome: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    @State private var creating = false
    @State private var selected: String?
    @State private var search = ""

    private var rows: [VxRoster] {
        model.groups.filter { search.isEmpty || $0.title.localizedCaseInsensitiveContains(search) }
            .sorted { ($0.messages.last?.at ?? 0) > ($1.messages.last?.at ?? 0) }
    }

    var body: some View {
        List {
            Section {
                if let warning = model.groupWarning { Text(warning).foregroundStyle(.orange) }
                if rows.isEmpty {
                    ContentUnavailableView(search.isEmpty ? "Start a private group" : "No matches",
                        systemImage:"person.3",description:Text("Compare contact codes in each direct chat first."))
                }
                ForEach(rows) { item in
                    Button { selected = item.id } label: {
                        HStack(spacing:14) {
                            Image(systemName:item.status == .invited ? "person.badge.plus" : "person.3.fill")
                                .frame(width:44,height:44).background(Brand.ice.opacity(0.12),in:Circle())
                            VStack(alignment:.leading,spacing:4) {
                                Text(item.title).font(.headline).foregroundStyle(.primary)
                                Text(summary(item)).font(.footnote).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Image(systemName:"chevron.right").foregroundStyle(.secondary)
                        }
                    }.buttonStyle(.plain)
                }
            } footer: {
                Text("Copies travel through your encrypted direct chats. The service can still see timing and traffic between contacts.")
            }
            if let count = model.groupBook?.pendingCount(), count > 0 {
                Section { Label("\(count) queued copies",systemImage:"clock") }
            }
        }
        .navigationTitle("Private groups")
        .searchable(text:$search,prompt:"Find a group")
        .scrollContentBackground(.hidden).background(VxBackdrop())
        .toolbar {
            ToolbarItem(placement:.topBarTrailing) {
                Button("New group",systemImage:"person.3.sequence.fill") { creating = true }
                    .disabled(model.groupBook == nil || model.busy)
            }
        }
        .navigationDestination(item:$selected) { id in
            PrivateGroupChat(model:model,protection:protection,id:id).id(id)
        }
        .sheet(isPresented:$creating) {
            NavigationStack {
                NewPrivateGroup(model:model) { id in
                    creating = false
                    selected = id
                }
            }
        }
        .refreshable { await model.refreshGroups() }
        .task { await model.watchGroups() }
    }

    private func summary(_ group: VxRoster) -> String {
        if group.keyConflict { return "Key disagreement" }
        if group.paused { return "Delivery paused" }
        if group.status == .invited { return "Invitation from " + group.creator }
        if group.status == .joining { return "Waiting for the organiser" }
        let members = "\(group.members.count) members"
        if !group.pending.isEmpty { return members + " · \(group.pending.count) invited" }
        if !group.unsent.isEmpty { return members + " · Delivery pending" }
        return members
    }
}

extension VxMessenger {
    func watchGroups(_ id: String? = nil) async {
        while !Task.isCancelled && !maximumRequested {
            if !busy { await refreshGroups(focus:id) }
            do { try await Task.sleep(for:.seconds((groupBook?.pendingCount() ?? 0) > 0 ? 3 : 9)) }
            catch { return }
        }
    }
}

@MainActor private struct NewPrivateGroup: View {
    @ObservedObject var model: VxMessenger
    let opened: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var title = ""
    @State private var checked = Set<String>()
    @State private var error: String?

    var body: some View {
        Form {
            Section("Group name") {
                TextField("Name",text:$title).autocorrectionDisabled()
                if let error { Text(error).foregroundStyle(.orange) }
            }
            Section {
                ForEach(model.groupContacts) { room in
                    Button {
                        if !checked.insert(room.peer).inserted { checked.remove(room.peer) }
                    } label: {
                        HStack {
                            Text(room.title.isEmpty ? room.peer : room.title).foregroundStyle(.primary)
                            Spacer()
                            Image(systemName:checked.contains(room.peer) ? "checkmark.circle.fill" : "circle")
                        }
                    }.disabled(!checked.contains(room.peer) && checked.count >= 99)
                }
            } header: { Text("Choose contacts · \(checked.count) of 99") }
            footer: { Text("Choose at least two contacts. Each person needs a verified direct chat with every other member.") }
        }
        .navigationTitle("New private group")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement:.cancellationAction) { Button("Cancel") { dismiss() } }
            ToolbarItem(placement:.confirmationAction) {
                Button("Invite") {
                    do {
                        guard checked.isSubset(of:Set(model.groupContacts.map(\.peer))) else { throw VxFailure.changed }
                        var result: String?
                        try model.changeGroups { result = try $0.create(title:title,peers:checked.sorted()) }
                        if let result { opened(result) }
                    } catch { self.error = model.explain(error) }
                }.disabled(checked.count < 2 || (try? VxRosterBook.title(title)) == nil)
            }
        }
    }
}

@MainActor private struct PrivateGroupChat: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    let id: String
    @State private var typed = ""
    @State private var privateVisit = false
    private var privateTyping: Bool { privateVisit || protection.protectedTyping(in:.group(id)) }
    @State private var reply: VxRosterMessage?
    @State private var viewing: VxRosterMessage?
    @State private var people = false
    @State private var timer: Int64 = VxRosterBook.lifetime
    @State private var customTimer = false
    @State private var media: GroupPicker?
    @State private var pending: StudioOutput?
    @State private var searching = false
    @State private var query = ""
    @AppStorage(ProtectionReadPreference.key) private var holdToRead = false
    @Environment(\.dismiss) private var dismiss
    private enum GroupPicker: Int, Identifiable { case standard, studio; var id: Int { rawValue } }
    private var owner: String { model.userID ?? "" }

    var body: some View {
        Group {
            if let item = model.group(id) {
                VStack(spacing:8) {
                    if item.status == .joined && !item.paused && !item.keyConflict {
                        PrivateConferenceControls(group:item,messenger:model)
                        if let note = model.groupWarning { Text(note).font(.caption).foregroundStyle(.orange) }
                        if searching && !holdToRead {
                            ProtectedTextComposer(text:$query,protection:protection,hardened:model.hardened,prompt:"Filter by sender",
                                                  scope:.group(id))
                                .environment(\.privateChatTyping,privateTyping)
                                .padding(.horizontal)
                        }
                        timeline(item)
                        if !searching && item.canPost(owner) { composer(item) }
                        else if !searching {
                            Text(item.readOnly.contains(owner) ? "Only reading is enabled for you." : "Waiting for members to join.")
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                    } else { membership(item) }
                }.padding(.bottom,6)
            } else {
                ContentUnavailableView("Group unavailable",systemImage:"person.3",
                                       description:Text("Return to Private groups to refresh your invitations."))
            }
        }
        .background(VxBackdrop()).navigationTitle(model.group(id)?.title ?? "Private group")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement:.topBarTrailing) {
                Button(searching ? "Close search" : "Filter by sender",systemImage:searching ? "xmark" : "magnifyingglass") {
                    query = ""
                    searching.toggle()
                }.disabled(holdToRead || model.group(id)?.status != .joined)
                Button("Members",systemImage:"person.2.fill") { people = true }.disabled(model.group(id) == nil)
            }
        }
        .task { await model.watchGroups(id) }
        .onChange(of:model.group(id)?.revision) { _,_ in
            query = ""; searching = false
            pending = nil; reply = nil; viewing = nil; typed = ""; media = nil
            model.conference.stop()
        }
        .onChange(of:holdToRead) { _,_ in query = ""; searching = false; reply = nil }
        .onChange(of:model.clock) { _,now in
            if let reply, reply.expires <= now { self.reply = nil }
            if let viewing, viewing.expires <= now { self.viewing = nil }
        }
        .onDisappear {
            query = ""
            searching = false
            if privateTyping { typed = ""; privateVisit = false }
        }
        .sheet(isPresented:$people) {
            NavigationStack { PrivateGroupPeople(model:model,id:id,closed:{ people = false; dismiss() }) }
        }
        .sheet(isPresented:$customTimer) { VxRosterTimerView(timer:$timer) }
        .sheet(item:$media) { choice in
            NavigationStack {
                Group {
                    if choice == .standard { StandardMediaView(onUse:review) }
                    else if model.entitlementCurrent { HardenedStudioView(onUse:review) }
                }.toolbar { Button("Done") { media = nil } }
            }
        }
        .sheet(item:$viewing) { row in
            NavigationStack {
                Group {
                    if let item = model.group(id), item.messages.contains(row), row.expires > model.clock,
                       let transport = try? model.groupMedia(id,revision:item.revision,message:row.id) {
                        StudioAttachmentViewer(content:row.content,server:VxHTTP.host,expires:row.expires,transport:transport)
                    } else { Text("Media unavailable or expired") }
                }.toolbar { Button("Done") { viewing = nil } }
            }
        }
    }

    @ViewBuilder private func membership(_ group: VxRoster) -> some View {
        VStack(spacing:16) {
            Image(systemName:"person.3.fill").font(.largeTitle).foregroundStyle(Brand.ice)
            Text(group.creator).font(.footnote).foregroundStyle(.secondary)
            if group.keyConflict { Text("Contact keys disagree. Sending and calls are blocked.") }
            else if group.paused { Text("Delivery paused. Check blocked contacts and membership.") }
            else if group.status == .invited {
                Text("Joining shares your Vellivex ID with the other members.")
                Button("Join group") {
                    Task { await model.perform {
                        try model.changeGroups { try $0.accept(id) }
                        await model.refreshGroups(focus:id)
                    } }
                }.buttonStyle(VxPrimary())
                Button("Decline",role:.destructive) {
                    Task { await model.perform {
                        try model.changeGroups { try $0.leave(id) }
                        dismiss()
                    } }
                }
            } else { Text("Waiting for the organiser to confirm membership.") }
        }.multilineTextAlignment(.center).padding()
    }

    private func timeline(_ group: VxRoster) -> some View {
        let rows = group.messages.filter {
            // Private-roster messages always expire. Filter by sender only.
            VxMessageSearch.include($0.sender,expires:$0.expires,now:model.clock,query:query,
                                    concealed:holdToRead || model.maximumRequested)
        }
        return ScrollViewReader { reader in
            ScrollView {
                LazyVStack(spacing:10) {
                    if searching && rows.isEmpty { Text("No matches").foregroundStyle(.secondary) }
                    ForEach(rows) { row in
                        HStack {
                            if row.sender == owner { Spacer(minLength:32) }
                            bubble(row,group)
                            if row.sender != owner { Spacer(minLength:32) }
                        }.id(row.id)
                    }
                }.padding(.horizontal,14)
            }
            .defaultScrollAnchor(.bottom).scrollDismissesKeyboard(.interactively)
            .onChange(of:rows.last?.id) { _,new in
                if let new { reader.scrollTo(new,anchor:.bottom) }
            }
        }
    }

    @ViewBuilder private func bubble(_ row: VxRosterMessage, _ group: VxRoster) -> some View {
        VStack(alignment:.leading,spacing:5) {
            Text(row.sender == owner ? "You" : row.sender).font(.caption.bold()).foregroundStyle(Brand.ice)
            if let quote = row.quote {
                if let original = group.messages.first(where:{ $0.id == quote && $0.expires > model.clock }) {
                    Label("Reply to " + original.sender,systemImage:"arrowshape.turn.up.left").font(.caption)
                    if !holdToRead && !model.maximumRequested {
                        ProtectedMessageText(text:original.text ?? "Attachment")
                            .lineLimit(2).font(.caption).foregroundStyle(.secondary)
                    }
                } else { Text("Earlier message unavailable").font(.caption) }
            }
            if let text = row.text { ProtectedMessageText(text: text, maximum: model.maximumRequested) }
            else if let call = PrivateCallInvite.parse(row.content) {
                Label(call.video ? "Group video call" : "Group voice call",systemImage:call.video ? "video" : "phone")
            } else if StudioAttachment.recognizes(row.content) {
                Button("Open encrypted media",systemImage:"play.circle") { viewing = row }
            }
            if !holdToRead && !row.reactions.isEmpty {
                Menu {
                    ForEach(row.reactions.keys.sorted(),id:\.self) { actor in
                        Text(verbatim:(row.reactions[actor] ?? "") + "  " + (actor == owner ? "You" : actor))
                    }
                } label: { Text(row.reactions.values.sorted().joined(separator:" ")) }
                .accessibilityLabel("View reactions")
            }
            HStack(spacing:5) {
                Text(Date(timeIntervalSince1970:Double(row.at)/1000),style:.time)
                if row.uncertain { Text("Delivery unconfirmed") }
                else if !row.confirmed { Text("Queued") }
            }.font(.caption2).foregroundStyle(.secondary)
        }
        .padding(12).background(row.sender == owner ? Brand.ice.opacity(0.14) : Brand.panel,in:RoundedRectangle(cornerRadius:16))
        .contextMenu {
            if !holdToRead && row.canRespond && group.canPost(owner) {
                Button("Reply",systemImage:"arrowshape.turn.up.left") { pending = nil; reply = row }
                ForEach(VxRosterCompose.reactions,id:\.self) { icon in
                    Button(row.reactions[owner] == icon ? "Remove \(icon)" : icon) {
                        let choice = row.reactions[owner] == icon ? "" : icon
                        Task { await model.perform {
                            let body = try VxRosterBook.reaction(row,emoji:choice)
                            try await model.postGroup(id,content:body,expires:row.expires,revision:group.revision)
                        } }
                    }
                }
            }
        }
    }

    private func review(_ output: StudioOutput) {
        media = nil
        if !output.isCourier { pending = output; reply = nil }
        else { model.notice = "Use a direct chat for V Cipher packages." }
    }

    private func composer(_ group: VxRoster) -> some View {
        VStack(alignment:.leading,spacing:7) {
            if let reply {
                Button("Reply to " + reply.sender + "   ×") { self.reply = nil }.font(.caption)
            }
            if let pending {
                Button("Reviewed " + pending.filename + "   ×") { self.pending = nil }.font(.caption)
            }
            let mentions = VxRosterCompose.suggestions(typed,members:group.members,owner:owner)
            if pending == nil && !mentions.isEmpty {
                ScrollView(.horizontal) {
                    HStack {
                        ForEach(mentions,id:\.self) { peer in
                            Button(peer) {
                                guard let current = model.group(id), current.revision == group.revision,
                                      let updated = VxRosterCompose.insert(peer,into:typed,members:current.members,owner:owner)
                                else { return }
                                typed = updated
                            }.buttonStyle(.bordered).font(.footnote)
                        }
                    }
                }
            }
            HStack {
                Menu {
                    Button("Photo, voice, video or document") { media = .standard }
                    if model.entitlementCurrent { Button("Privacy studio") { media = .studio } }
                    Picker("Disappear after",selection:$timer) {
                        Text("5 seconds").tag(Int64(5_000))
                        Text("30 seconds").tag(Int64(30_000))
                        Text("5 minutes").tag(Int64(300_000))
                        Text("1 hour").tag(Int64(3_600_000))
                        Text("1 day").tag(Int64(86_400_000))
                        Text("7 days").tag(Int64(604_800_000))
                        Text("28 days").tag(VxRosterBook.lifetime)
                        if ![5_000,30_000,300_000,3_600_000,86_400_000,604_800_000,VxRosterBook.lifetime].contains(timer) {
                            Text(VxRosterCompose.label(timer)).tag(timer)
                        }
                    }
                    Button("Custom timer",systemImage:"timer") { customTimer = true }
                } label: { Image(systemName:"plus.circle.fill").font(.title2) }
                if pending == nil {
                    ProtectedTextComposer(text:$typed,protection:protection,hardened:model.hardened,prompt:"Message",
                                          scope:.group(id),visit:$privateVisit)
                } else { Spacer() }
                Button { send(group) } label: {
                    Image(systemName:"arrow.up.circle.fill").font(.largeTitle)
                }.accessibilityLabel("Send to group")
                    .disabled(model.busy || (pending == nil && typed.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty))
            }.disabled(model.busy)
            Text("Disappears after " + VxRosterCompose.label(timer))
                .font(.caption).foregroundStyle(.secondary)
        }.padding(.horizontal)
    }

    private func send(_ group: VxRoster) {
        let text = typed, selected = pending, response = reply, duration = timer
        Task { await model.perform {
            let content: Data
            if let selected {
                guard !selected.requiresHardened || model.entitlementCurrent else { throw VxFailure.receipt }
                content = try await StudioAttachment.upload(selected,server:VxHTTP.host,
                    transport:model.groupMedia(id,revision:group.revision))
                guard !selected.requiresHardened || model.entitlementCurrent else { throw VxFailure.receipt }
            } else {
                if let response {
                    guard response.expires > vxNow(), group.messages.contains(response) else { throw VxFailure.expired }
                }
                content = try VxRosterBook.text(text,replyTo:response)
            }
            try await model.postGroup(id,content:content,expires:vxNow()+duration,revision:group.revision,
                                      requiresHardened:selected?.requiresHardened == true)
            if selected == nil { typed = "" }
            reply = nil
            pending = nil
        } }
    }
}

@MainActor private struct PrivateGroupPeople: View {
    @ObservedObject var model: VxMessenger
    let id: String
    let closed: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var leaving = false
    @State private var removing: String?
    @State private var warning: String?
    private var owner: String { model.userID ?? "" }

    var body: some View {
        List {
            if let group = model.group(id) {
                if let warning { Text(warning).foregroundStyle(.orange) }
                Section("Members · \(group.members.count)") {
                    ForEach(group.members,id:\.self) { peer in
                        HStack {
                            VStack(alignment:.leading,spacing:4) {
                                Text(peer).lineLimit(2).font(.callout)
                                Text(role(peer,group)).font(.caption).foregroundStyle(.secondary)
                                if group.awaiting.contains(peer) { Text("Waiting for confirmation").font(.caption) }
                            }
                            Spacer()
                            if group.admins.contains(owner), peer != owner, peer != group.creator {
                                actions(peer,group)
                            }
                        }
                    }
                }
                if !group.pending.isEmpty {
                    Section("Invited") {
                        ForEach(group.pending,id:\.self) { peer in
                            HStack {
                                Text(peer)
                                Spacer()
                                if group.creator == owner {
                                    Button("Revoke",role:.destructive) { removing = peer }
                                }
                            }
                        }
                    }
                }
                if group.creator == owner {
                    if !group.awaiting.isEmpty {
                        Button("Resend membership update") { change { try $0.retryRoster(id) } }
                    }
                    if group.members.count + group.pending.count < 100 {
                        Section("Invite a verified contact") {
                            ForEach(model.groupContacts.filter { !group.members.contains($0.peer) && !group.pending.contains($0.peer) }) { person in
                                Button(person.peer) { change { try $0.invite(id,peer:person.peer) } }
                            }
                        }
                    }
                }
                Section {
                    Button(group.creator == owner ? "Close group" : "Leave group",role:.destructive) { leaving = true }
                } footer: {
                    Text("Leaving removes this group from this phone. Other members can keep earlier copies.")
                }
            }
        }.navigationTitle("Group members").navigationBarTitleDisplayMode(.inline)
        .toolbar { Button("Done") { dismiss() } }
        .confirmationDialog("Remove this person?",isPresented:Binding(get:{ removing != nil },
            set:{ if !$0 { removing = nil } }),titleVisibility:.visible,presenting:removing) { peer in
            Button("Remove",role:.destructive) { change { try $0.remove(id,peer:peer) } }
        } message: { Text($0) }
        .confirmationDialog("Leave this private group?",isPresented:$leaving,titleVisibility:.visible) {
            Button("Confirm",role:.destructive) {
                do {
                    try model.changeGroups { try $0.leave(id) }
                    model.conference.stop()
                    closed()
                } catch { warning = model.explain(error) }
            }
        } message: {
            Text(model.group(id)?.creator == owner ? "This closes the group for all members when their phones receive the update." :
                "You will need a new invitation to return.")
        }
    }

    private func role(_ peer: String, _ group: VxRoster) -> String {
        if peer == group.creator { return "Organiser" }
        if group.admins.contains(peer) { return "Admin" }
        if group.readOnly.contains(peer) { return "Read only" }
        return "Member"
    }

    private func actions(_ peer: String, _ group: VxRoster) -> some View {
        Menu {
            if group.creator == owner, !group.readOnly.contains(peer) {
                Button(group.admins.contains(peer) ? "Remove admin rights" : "Make admin") {
                    change { try $0.admin(id,peer:peer,value:!group.admins.contains(peer)) }
                }
            }
            if !group.admins.contains(peer) {
                Button(group.readOnly.contains(peer) ? "Allow messages" : "Make read only") {
                    change { try $0.readOnly(id,peer:peer,value:!group.readOnly.contains(peer)) }
                }
            }
            if group.creator == owner || !group.admins.contains(peer) {
                Button("Remove",role:.destructive) { removing = peer }
            }
        } label: { Image(systemName:"ellipsis.circle").padding(6) }.accessibilityLabel("Manage " + peer)
    }

    private func change(_ action: (inout VxRosterBook) throws -> Void) {
        do { try model.changeGroups(action); warning = nil }
        catch { warning = model.explain(error) }
    }
}
