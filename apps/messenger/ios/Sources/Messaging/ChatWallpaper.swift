// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UIKit
import PhotosUI

struct ChatWallpaper: Equatable, Codable, CustomStringConvertible {
    let session: UUID
    let pair: VxPair
    let picture: Data?
    var description: String { "Local chat background" }
    var key: String { "chat-wallpaper/" + pair.room }

    func validate(_ account: UUID, _ identity: VxPair) throws {
        guard session == account, identity == pair, picture.map(DayMemory.valid) ?? true else { throw VxFailure.changed }
    }
}

@MainActor struct ChatBackground: View {
    @ObservedObject var model: VxMessenger
    let room: String
    let hidden: Bool
    let revision: UUID
    @Environment(\.scenePhase) private var scene
    @State private var image: UIImage?
    @State private var source: VxPair?
    private var current: VxPair? {
        guard !hidden, scene == .active, !UIScreen.main.isCaptured, model.channelReady, !model.maximumRequested,
              model.selected?.id == room, model.chat?.verified == true else { return nil }
        return model.chat?.pair
    }
    private func reload() {
        image = nil
        source = nil
        if let pair = current, let saved = try? model.wallpaper(pair), let bytes = saved.picture {
            image = UIImage(data:bytes)
            source = pair
        }
    }
    var body: some View {
        VxBackdrop()
            .overlay {
                if let image, let source, source == current {
                    GeometryReader { bounds in
                        Image(uiImage:image).resizable().scaledToFill()
                            .frame(width:bounds.size.width,height:bounds.size.height)
                            .clipped().opacity(0.28).accessibilityHidden(true)
                    }.allowsHitTesting(false).privacySensitive()
                }
            }
            .onAppear { reload() }
            .onChange(of:current) { _,_ in reload() }
            .onChange(of:revision) { _,_ in reload() }
            .onDisappear { image = nil; source = nil }
    }
}

@MainActor struct ChatWallpaperEditor: View {
    @ObservedObject var model: VxMessenger
    @Binding var revision: UUID
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scene
    @State private var original: ChatWallpaper?
    @State private var selection: PhotosPickerItem?
    @State private var preview: Data?
    @State private var loading = false
    @State private var failed = false
    @AppStorage(ProtectionReadPreference.key) private var covered = false

    private var eligible: Bool {
        guard let original, !covered, scene == .active, !UIScreen.main.isCaptured,
              !model.maximumRequested, model.channelReady, !model.calls.visible,
              !model.conference.busy, model.voiceAccount == original.session, model.chat?.pair == original.pair,
              model.chat?.verified == true else { return false }
        return true
    }
    private func commit(_ data: Data?) {
        guard eligible, !loading, let original else { return }
        do {
            try model.saveWallpaper(original,picture:data)
            revision = UUID()
            dismiss()
        } catch { failed = true }
    }
    var body: some View {
        NavigationStack {
            Form {
                if eligible {
                    if let data = preview ?? original?.picture, let image = UIImage(data:data) {
                        Section {
                            ZStack {
                                Color.black
                                Image(uiImage:image).resizable().scaledToFit().opacity(0.28).accessibilityHidden(true)
                                Text("Chat preview").font(.headline).padding(12)
                                    .background(Brand.panel,in:RoundedRectangle(cornerRadius:18))
                            }.frame(height:260).privacySensitive()
                        }
                    }
                    Section {
                        PhotosPicker(selection:$selection,matching:.images,preferredItemEncoding:.current) {
                            Label("Choose photo",systemImage:"photo")
                        }.disabled(loading)
                        if loading { ProgressView("Preparing background…") }
                        if let preview {
                            Button("Use for this chat") { commit(preview) }.disabled(loading)
                        }
                        if original?.picture != nil {
                            Button("Remove background",role:.destructive) { commit(nil) }.disabled(loading)
                        }
                        if failed { Text("Couldn’t apply this photo. Check the chat or choose another photo.") }
                    } footer: {
                        Text("Only a small copy is saved on this phone. It stays private to this conversation and is hidden while Hold to read is on.")
                    }
                } else { Text("A verified, open conversation is required.") }
            }
            .navigationTitle("Chat background").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement:.cancellationAction) { Button("Cancel") { dismiss() } } }
        }
        .onAppear { if let pair = model.chat?.pair { original = try? model.wallpaper(pair) } }
        .onChange(of:eligible) { _,ok in if !ok { preview = nil; selection = nil; original = nil; dismiss() } }
        .task(id:selection) {
            guard let chosen = selection, eligible else { return }
            preview = nil; failed = false; loading = true
            defer { if chosen == selection { selection = nil; loading = false } }
            do {
                guard let item = try await chosen.loadTransferable(type:StudioInput.self) else { throw StudioError.input }
                let data = try await DayMemory.make(item)
                guard eligible, chosen == selection, !Task.isCancelled else { return }
                preview = data
            } catch { if !Task.isCancelled { failed = true } }
        }
        .onDisappear { original = nil; selection = nil; preview = nil }
    }
}
