// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import SwiftUI
import UIKit

/// A local index of visible attachments. Do not retain names, captions,
/// data, keys, access grants or thumbnails in the index.
struct StudioSharedItem: Identifiable, Hashable, CustomStringConvertible {
    enum Category: String, CaseIterable, Identifiable {
        case all = "All", photos = "Photos", videos = "Video", audio = "Audio", files = "Files"
        var id: String { rawValue }
        var icon: String {
            switch self {
            case .all: return "paperclip"
            case .photos: return "photo"
            case .videos: return "video"
            case .audio: return "waveform"
            case .files: return "doc.text"
            }
        }
    }
    let id: String
    let category: Category
    let own: Bool
    let bytes: Int
    let sent, expires: Int64
    var description: String { "Protected file" }

    static func index(_ rows: [VxLine], now: Int64, server: String) -> [Self] {
        var ids = Set<String>()
        return rows.reversed().compactMap { row in
            guard row.onceClosed != true, row.expires > now, ids.insert(row.id).inserted,
                  StudioAttachment.recognizes(row.body), !StudioOnce.recognizes(row.body),
                  let payload = try? StudioTimed.view(row.body,sentAt:row.at,expires:row.expires,server:server,now:now),
                  let file = try? StudioAttachment.descriptor(payload,server:server) else { return nil }
            let category: Category
            switch file.kind {
            case .photo: category = .photos
            case .video: category = .videos
            case .note: category = .audio
            case .document: category = .files
            }
            return Self(id:row.id,category:category,own:row.own,bytes:file.byteCount,sent:row.at,expires:row.expires)
        }
    }

    func open(_ rows: [VxLine], now: Int64, server: String) throws -> Data {
        let matches = rows.filter { $0.id == id }
        guard matches.count == 1, let row = matches.first,
              Self.index(matches,now:now,server:server) == [self] else { throw VxFailure.changed }
        return try StudioTimed.view(row.body,sentAt:sent,expires:expires,server:server,now:now)
    }
}

@MainActor
struct StudioSharedMedia: View {
    @ObservedObject var model: VxMessenger
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var items = [StudioSharedItem]()
    @State private var choice = StudioSharedItem.Category.all
    @State private var session: UUID?
    @State private var reviewed: VxPair?
    @State private var selected: StudioSharedItem?

    private var allowed: Bool {
        guard phase == .active, !UIScreen.main.isCaptured, !model.lockedOut, !model.maximumRequested,
              model.ready, !model.calls.visible, !model.conference.busy, session != nil, session == model.voiceAccount,
              let chat = model.chat, chat.verified, reviewed == chat.pair, model.selected?.id == chat.pair.room,
              !model.blocked.contains(chat.pair.peer), (try? model.mediaTransport()) != nil else { return false }
        return true
    }
    private func refresh() {
        guard allowed, let chat = model.chat else { clear(); dismiss(); return }
        items = StudioSharedItem.index(chat.receipts,now:vxNow(),server:VxHTTP.host)
        if let selected, !items.contains(selected) { self.selected = nil }
    }
    private func clear() {
        items.removeAll()
        selected = nil
        session = nil
        reviewed = nil
    }

    @ViewBuilder private func open(_ item: StudioSharedItem) -> some View {
        if allowed, let chat = model.chat, item.expires > model.clock,
           let data = try? item.open(chat.receipts,now:vxNow(),server:VxHTTP.host),
           let transport = try? model.mediaTransport() {
            StudioAttachmentViewer(content:data,server:VxHTTP.host,expires:item.expires,transport:transport)
                .id(item.id)
        } else { Text("This file has expired or is unavailable.") }
    }
    private var visible: [StudioSharedItem] {
        items.filter { $0.expires > model.clock && (choice == .all || choice == $0.category) }
    }
    var body: some View {
        NavigationStack {
            List {
                if allowed {
                    Picker("File type",selection:$choice) {
                        ForEach(StudioSharedItem.Category.allCases) { kind in Text(kind.rawValue).tag(kind) }
                    }.pickerStyle(.segmented)
                    Section {
                        if visible.isEmpty { Text("No matching files in this conversation.").foregroundStyle(.secondary) }
                        ForEach(visible) { item in
                            Button { selected = item } label: {
                                HStack(spacing:12) {
                                    Image(systemName:item.category.icon).frame(width:26)
                                    VStack(alignment:.leading,spacing:4) {
                                        Text(item.own ? "Sent" : "Received").font(.headline)
                                        Text(Date(timeIntervalSince1970:Double(item.sent)/1000),format:.dateTime.day().month().year().hour().minute())
                                            .font(.caption).foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    Text(ByteCountFormatter.string(fromByteCount:Int64(item.bytes),countStyle:.file)).font(.caption)
                                    if item.expires != .max { Image(systemName:"timer").accessibilityLabel("Disappearing") }
                                }
                            }
                        }
                    } footer: {
                        Text("Only this chat on this iPhone. View-once items stay in the chat. No files download until you request a preview.")
                    }
                }
            }
            .navigationTitle("Shared media and files").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement:.confirmationAction) { Button("Done") { dismiss() } } }
            .navigationDestination(item:$selected) { item in open(item) }
        }
        .privacySensitive()
        .onAppear { session = model.voiceAccount; reviewed = model.chat?.pair; refresh() }
        .onChange(of:model.chat?.receipts) { _,_ in refresh() }
        .onChange(of:allowed) { _,ok in if !ok { clear(); dismiss() } }
        .onDisappear { clear() }
    }
}
