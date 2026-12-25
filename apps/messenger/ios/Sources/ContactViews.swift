// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

@MainActor
struct NewContactView: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var matrix: VxMatrixTransport
    @Environment(\.dismiss) private var dismiss
    @State private var contact = ""
    @State private var review: VxContactReview?
    @State private var working = false
    @State private var problem: String?
    @State private var job: Task<Void, Never>?
    @State private var screen = UUID()

    private func allowed(_ peer: String) -> Bool {
        !model.maximumRequested && !Task.isCancelled && model.ready && !model.lockedOut && !model.blocked.contains(peer)
    }

    private var request: VxContactRequest {
        { path, body in try await model.request("POST",path,body,true) }
    }

    private func proceed() {
        guard !model.maximumRequested, !working, model.ready, !model.lockedOut else { return }
        working = true
        problem = nil
        let token = screen
        let typed = contact
        job = Task {
            defer { if screen == token { working = false } }
            do {
                if let check = review {
                    let roomID = try await matrix.confirmContact(check,allowed:allowed,request:request)
                    guard token == screen, allowed(check.peer) else { return }
                    try? await matrix.refresh()
                    guard token == screen, allowed(check.peer) else { return }
                    let room = matrix.rooms.first { $0.id == roomID && $0.peer == check.peer }
                    dismiss()
                    if let room, !room.invited {
                        await model.perform { try await model.choose(room) }
                    } else if check.existingRoom?.invited == true {
                        model.notice = "Review the invitation in Chats to join."
                    } else {
                        model.notice = "Invitation sent. Both of you can open the chat once it has been accepted."
                    }
                } else {
                    let item = try await matrix.reviewContact(typed,allowed:allowed,request:request)
                    guard screen == token, allowed(item.peer), typed == contact else { return }
                    review = item
                }
            } catch {
                guard screen == token, !Task.isCancelled else { return }
                review = nil
                switch error {
                case CallFailure.http(404): problem = "No match. Check the username or ask for a new link."
                case VxFailure.invalid: problem = "Check the exact username, contact link or ID."
                case VxFailure.changed: problem = "The contact changed. Check the ID again."
                default: problem = model.explain(error)
                }
            }
        }
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("Username, link or ID",text:$contact)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                        .disabled(working).accessibilityIdentifier("contact-query")
                        .onChange(of:contact) { _,_ in
                            matrix.cancelContactReview()
                            review = nil
                            problem = nil
                        }
                } header: { Text("Find one person") } footer: {
                    Text("Your contacts stay on your phone. A username or link is looked up only when you tap a button.")
                }
                if let check = review {
                    Section("Confirm the person") {
                        Text(check.peer).font(.body.monospaced()).fixedSize(horizontal:false,vertical:true)
                        Text("Check this ID with your contact before continuing.").foregroundStyle(.secondary)
                    }
                }
                if let problem { Text(problem).foregroundStyle(.orange) }
                Button(action:proceed) {
                    if working { ProgressView() }
                    else if let review {
                        Text(review.existingRoom == nil ? "Send invitation" : (review.existingRoom?.invited == true ? "Show invitations" : "Open existing chat"))
                    } else { Text("Check contact") }
                }.buttonStyle(VxPrimary()).listRowBackground(Color.clear)
                    .disabled(model.maximumRequested || working || contact.isEmpty || !model.ready || model.lockedOut)
                Section("Your contact ID") {
                    Text(model.userID ?? "").font(.footnote.monospaced())
                    Button("Copy for 30 seconds") { _ = ProtectionClipboard.copy(model.userID ?? "") }
                }
            }.navigationTitle("New chat").scrollContentBackground(.hidden).background(VxBackdrop())
                .toolbar { Button("Close") { job?.cancel(); dismiss() } }
        }.onDisappear {
            job?.cancel()
            matrix.cancelContactReview()
            screen = UUID()
            contact = ""
            review = nil
        }
    }
}

@MainActor
struct ContactSettings: View {
    @ObservedObject var model: VxMessenger
    @State private var profile: VxContactProfile?
    @State private var entered = ""
    @State private var shortLivedLink: String?
    @State private var pending: VxContactProfile.Change?
    @State private var working = false
    @State private var note: String?
    @State private var job: Task<Void,Never>?

    private func send(_ change: VxContactProfile.Change?) async {
        guard !model.maximumRequested, !working, model.ready, let owner = model.userID else { return }
        working = true
        defer { working = false }
        note = nil
        shortLivedLink = nil
        ProtectionClipboard.clearOwned()
        do {
            let base = VxContactTarget.service
            let next: VxContactProfile
            if let change {
                guard let prior = profile, prior.owner == owner else { throw VxFailure.changed }
                let data = try await model.request("POST",base+change.route,change.body(prior.revision),true)
                let result = try prior.updated(change,response:data)
                guard !Task.isCancelled, owner == model.userID else { return }
                next = result.0
                shortLivedLink = result.1
                note = "Contact settings updated."
            } else {
                let data = try await model.request("POST",base+"self",Data("{}".utf8),true)
                next = try VxContactProfile.decode(data,owner:owner)
            }
            guard owner == model.userID, !Task.isCancelled else { return }
            profile = next
            entered = next.name ?? ""
        } catch {
            profile = nil
            shortLivedLink = nil
            note = "Couldn’t confirm the change. Refresh your settings before trying again."
            if case CallFailure.http(429) = error { note = model.explain(error) }
        }
    }

    var body: some View {
        List {
            if let profile {
                Section {
                    TextField("Optional username",text:$entered)
                        .autocorrectionDisabled().textInputAutocapitalization(.never)
                    Button("Save username") { pending = .username(entered.lowercased()) }
                        .disabled(entered.isEmpty || entered.lowercased() == profile.name ||
                            (try? VxContactProfile.Change.username(entered.lowercased()).body(profile.revision)) == nil)
                    if profile.name != nil {
                        Button("Remove username",role:.destructive) { pending = .username(nil) }
                    }
                } header: { Text("Username") } footer: {
                    Text("Use 3 to 32 letters, numbers or underscores, starting with a letter. Anyone with your exact username can find your contact ID.")
                }
                Section {
                    LabeledContent("Link",value:profile.active ? "Active" : "Off")
                    if let fresh = shortLivedLink {
                        Button("Copy new link for 30 seconds") {
                            if ProtectionClipboard.copy(fresh) { note = "Copied on this iPhone for 30 seconds." }
                        }
                        Text("Copy it before leaving. After that you can create a replacement here.")
                    }
                    Button(profile.active ? "Replace link" : "Create link") { pending = .reset }
                    if profile.active { Button("Revoke link",role:.destructive) { pending = .revoke } }
                } header: { Text("Contact link") } footer: {
                    Text("Anyone with the link can find your ID. Replacing or revoking it disables the old link. Existing chats remain.")
                }
            } else if !working {
                Button("Refresh settings") { job = Task { await send(nil) } }
            }
            if working { ProgressView() }
            if let note { Text(note).foregroundStyle(.secondary) }
        }
        .disabled(working).navigationTitle("How people find you").navigationBarTitleDisplayMode(.inline)
        .task { await send(nil) }
        .onDisappear { job?.cancel(); shortLivedLink = nil; entered = ""; profile = nil }
        .confirmationDialog("Change how people find you?",isPresented:Binding(get:{pending != nil},set:{if !$0 { pending = nil }}),
                            titleVisibility:.visible,presenting:pending) { action in
            Button("Confirm change") { job = Task { await send(action) } }
            Button("Cancel",role:.cancel) {}
        }
    }
}
