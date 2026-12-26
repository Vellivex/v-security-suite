// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

@MainActor
struct StudioReactionPicker: View {
    let scope: UUID
    @ObservedObject var protection: DeviceProtection
    let onUse: (StudioOutput) -> Void
    @EnvironmentObject private var model: VxMessenger
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var book: StudioStickerBook?
    @State private var gifs = true
    @State private var animated = false
    @State private var pack = "All"
    @State private var query = ""
    @State private var editing = false
    @State private var original: StudioReaction?
    @State private var label = ""
    @State private var design = 0
    @State private var preview: StudioOutput?
    @State private var playback: ReactionFrames?
    @State private var issue: String?

    private var active: Bool {
        phase == .active && UIApplication.shared.applicationState == .active && !UIScreen.main.isCaptured &&
        model.stickerScope == scope && model.stickerProtection === protection
    }

    var body: some View {
        ScrollView {
            VStack(alignment:.leading,spacing:16) {
                if active, let book {
                    if editing { editor(book) }
                    else if let preview { review(preview,book) }
                    else { shelf(book) }
                } else {
                    Label("Sticker book unavailable",systemImage:"lock")
                }
                if let issue { Text(issue).font(.callout) }
            }.frame(maxWidth:560).padding()
        }
        .id(editing ? 1 : preview != nil ? 2 : 0)
        .navigationTitle("GIFs and stickers").privacySensitive()
        .onAppear { if active { book = try? model.stickerBook(scope) } }
        .onChange(of:active) { _,ok in if !ok { reset(); dismiss() } }
        .onReceive(NotificationCenter.default.publisher(for:UIScreen.capturedDidChangeNotification)) { _ in
            if UIScreen.main.isCaptured { reset(); dismiss() }
        }
        .onDisappear { reset() }
    }

    private func reset() {
        query = ""; label = ""; original = nil; editing = false; book = nil
        preview = nil; playback = nil; issue = nil
    }

    private func field(_ prompt: String, _ value: Binding<String>, _ limit: Int) -> some View {
        let bounded = Binding(get:{ value.wrappedValue },set:{ text in
            if text.utf16.count <= limit { value.wrappedValue = text }
        })
        return ProtectedTextComposer(text:bounded,protection:protection,hardened:model.entitlementCurrent,prompt:prompt)
            .textFieldStyle(.roundedBorder)
    }

    @ViewBuilder private func shelf(_ book: StudioStickerBook) -> some View {
        Picker("Library",selection:$gifs) {
            Text("GIFs").tag(true)
            Text("Stickers").tag(false)
        }.pickerStyle(.segmented).onChange(of:gifs) { _,_ in pack = "All"; query = ""; issue = nil }
        field("Search on this iPhone",$query,80)
        HStack {
            Picker("Pack",selection:$pack) {
                ForEach(["All","Favourites",gifs ? "Greetings" : "My stickers","Replies","Feelings","Cheers"],id:\.self) {
                    Text(verbatim:$0).tag($0)
                }
            }
            Spacer()
            if !gifs {
                Button("Create sticker") { edit(nil) }.disabled(book.mine.count >= 128)
            }
        }
        if !gifs { Toggle("Animated sticker",isOn:$animated) }
        let matches = book.results(gifs:gifs,pack:pack,query:query)
        if matches.isEmpty { Text("No matches. Try another pack or search term.") }
        LazyVGrid(columns:[GridItem(.adaptive(minimum:124),spacing:12)],spacing:16) {
            ForEach(matches,id:\.self) { item in
                VStack {
                    Button { choose(item,book) } label: {
                        StudioReactionTile(item:item)
                    }.accessibilityLabel(item.label)
                    HStack {
                        let saved = book.stars.contains(item)
                        Button {
                            var next = book
                            if saved { next.stars.remove(item) } else { next.stars.insert(item) }
                            save(next,book)
                        } label: { Image(systemName:saved ? "star.fill" : "star").frame(width:44,height:44) }
                        .accessibilityLabel((saved ? "Unfavourite " : "Favourite ") + item.label)
                        if item.custom { Button("Edit") { edit(item) } }
                    }
                }.buttonStyle(.plain)
            }
        }
        Text("Search stays on this iPhone. Your stickers and favourites are encrypted here for this account.")
            .font(.footnote).foregroundStyle(.secondary)
    }

    private func edit(_ item: StudioReaction?) {
        original = item; label = item?.label ?? ""; design = item?.design ?? 0
        editing = true; issue = nil
    }

    @ViewBuilder private func editor(_ book: StudioStickerBook) -> some View {
        field("Sticker text",$label,24)
        Text("\(label.utf16.count) / 24 · No line breaks or spaces at either end.").font(.footnote)
        let item = StudioReaction.custom(label,design)
        if let item {
            StudioReactionTile(item:item).id(item).frame(maxWidth:200)
        }
        Stepper("Design \(design+1) of 24",value:$design,in:0...23)
        Button("Save sticker") {
            if let item { change(item,book) }
        }.buttonStyle(.borderedProminent).disabled(item == nil)
        if original != nil {
            Button("Delete sticker",role:.destructive) { change(nil,book) }
        }
        Button("Cancel") { original = nil; label = ""; editing = false; issue = nil }
    }

    private func change(_ item: StudioReaction?, _ book: StudioStickerBook) {
        var next = book
        next.replace(original,with:item)
        guard next.valid(for:book.owner) else { issue = "This sticker already exists."; return }
        guard save(next,book) else { return }
        query = ""; pack = "My stickers"; original = nil; label = ""; editing = false
    }

    @discardableResult private func save(_ next: StudioStickerBook, _ old: StudioStickerBook) -> Bool {
        guard active else { return false }
        do {
            try model.saveStickers(next,replacing:old,scope:scope)
            book = next; issue = nil
            return true
        } catch { issue = "Couldn’t save. Reopen your sticker book."; return false }
    }

    private func choose(_ item: StudioReaction, _ book: StudioStickerBook) {
        do {
            guard active, try model.stickerBook(scope) == book else { throw VxFailure.changed }
            let output = try StudioOutput(reaction:item,animated:animated)
            if output.mimeType == "image/gif" {
                playback = try ReactionFrames(output.data,lifetime:StudioAttachmentLifetime(expires:.max))
            } else if UIImage(data:output.data) == nil { throw StudioError.input }
            preview = output; issue = nil
        } catch { issue = "Couldn’t prepare this preview. Reopen your sticker book." }
    }

    @ViewBuilder private func review(_ output: StudioOutput, _ book: StudioStickerBook) -> some View {
        if let playback {
            ReactionAnimation(frames:playback)
        } else if let image = UIImage(data:output.data) {
            Image(uiImage:image).resizable().scaledToFit().accessibilityLabel("Sticker preview")
        }
        Text("Check the image and review the recipient in chat before sending.").font(.callout)
        Button("Add to chat",systemImage:"message") {
            guard active, (try? model.stickerBook(scope)) == book else {
                issue = "The chat changed. Reopen your sticker book."; return
            }
            reset()
            onUse(output)
        }.buttonStyle(.borderedProminent)
        Button("Choose another") { playback = nil; preview = nil; issue = nil }
    }
}

@MainActor
private struct StudioReactionTile: View {
    let item: StudioReaction
    @State private var image: UIImage?

    var body: some View {
        VStack {
            if let image { Image(uiImage:image).resizable().scaledToFit().accessibilityHidden(true) }
            Text(verbatim:item.label).font(.callout).lineLimit(2)
        }
        .task(id:item) {
            if item.clip != nil, let data = try? item.shippedGIF() { image = UIImage(data:data) }
            else { image = try? item.sticker(edge:128) }
        }
    }
}
