// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

private struct DaySource: Equatable, Identifiable {
    let id: String
    let revision: String?
    let account: UUID
    let text: String
    let fromMe: Bool
    let unanswered: Bool

    @MainActor static func messages(_ model: VxMessenger, pair: VxPair) -> [Self] {
        guard let chat = model.chat, chat.pair == pair, chat.verified, model.channelReady,
              !model.maximumRequested, !UIScreen.main.isCaptured,
              !UserDefaults.standard.bool(forKey:ProtectionReadPreference.key),
              let account = model.voiceAccount else { return [] }
        let timeline = VxDirectItem.timeline(chat.receipts,now:model.clock)
        let answered = Set(timeline.filter { $0.row.own }.compactMap(\.replyTo))
        return timeline.reversed().compactMap { item in
            guard let text = item.text, !StudioCourier.recognizes(text),
                  DaySuggestion.eligible(text,allowed:item.row.canRespond,concealed:false) else { return nil }
            return DaySource(id:item.id,revision:item.lastEdit,account:account,text:text,fromMe:item.row.own,
                             unanswered:!item.row.own && text.contains("?") && !answered.contains(item.id))
        }
    }
}

@MainActor struct DayFollowUpView: View {
    @ObservedObject var model: VxMessenger
    let pair: VxPair
    @State private var selected: DaySource?
    @State private var filter = "Plans"
    @AppStorage(ProtectionReadPreference.key) private var hold = false
    @Environment(\.scenePhase) private var scene

    private var rows: [DaySource] {
        guard scene == .active, !hold else { return [] }
        let options = DaySource.messages(model,pair:pair)
        if filter == "Questions" { return options.filter(\.unanswered) }
        if filter == "Plans" { return options.filter { DaySuggestion.infer($0.text,now:Date()) != nil } }
        return options
    }

    var body: some View {
        List {
            Section {
                Picker("Filter",selection:$filter) {
                    ForEach(["Plans","Questions","All"],id:\.self) { Text($0) }
                }.pickerStyle(.segmented)
            } footer: {
                Text("This checks eligible permanent text loaded in this chat. It looks for English plans and incoming questions without a direct reply. Some matches may be missed.")
            }
            let matches = rows
            if matches.isEmpty { Text("No matching messages").foregroundStyle(.secondary) }
            ForEach(matches) { source in
                Button { selected = source } label: {
                    VStack(alignment:.leading,spacing:6) {
                        Text(source.fromMe ? "You" : "Contact").font(.caption).foregroundStyle(.secondary)
                        Text(verbatim:source.text).lineLimit(3)
                        Label("Add to My day",systemImage:"calendar.badge.plus").font(.footnote).foregroundStyle(.tint)
                    }
                }.buttonStyle(.plain)
            }
        }
        .navigationTitle("Find & follow up").privacySensitive()
        .sheet(item:$selected) { item in DayMessageEditor(model:model,pair:pair,id:item.id) }
    }
}

@MainActor struct DayMessageEditor: View {
    @ObservedObject var model: VxMessenger
    let pair: VxPair
    let id: String
    @StateObject private var library = DayLibrary()
    @State private var initial: DaySource?
    @State private var seed: DayEntry?
    @AppStorage(ProtectionReadPreference.key) private var hold = false
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scene
    private let kinds: [DayCategory] = [.todo,.shopping,.reminder,.meeting,.diary,.notebook,.recipe]

    private var current: DaySource? {
        guard scene == .active, !hold else { return nil }
        return DaySource.messages(model,pair:pair).first { $0.id == id }
    }

    var body: some View {
        Group {
            if let initial, initial == current, library.ready {
                if let seed {
                    DayEditor(item:nil,seed:seed,categories:[seed.category]) { entry in
                        guard current == initial else { return false }
                        return library.change(model) { try $0.update(entry,replacing:nil) }
                    }
                } else { chooser(initial.text) }
            } else {
                VStack(spacing:16) {
                    Text("This message is unavailable. Reopen the latest version.")
                    Button("Close") { dismiss() }
                }.padding()
            }
        }.privacySensitive()
            .onAppear {
                guard initial == nil else { return }
                initial = current
                library.load(model)
            }
            .onChange(of:current) { _, latest in
                if latest == nil || latest != initial { seed = nil; initial = nil; dismiss() }
            }
    }

    private func chooser(_ text: String) -> some View {
        NavigationStack {
            List {
                Section {
                    Text(verbatim:text).lineLimit(6)
                } footer: {
                    Text("Review a private copy. It stays in Life if the original is deleted. Long text may be shortened. Check suggested dates and times before saving.")
                }
                if let suggestion = DaySuggestion.infer(text,now:Date()) {
                    Section("On this iPhone") {
                        Button {
                            seed = DaySuggestion.draft(suggestion.kind,text:text,proposed:suggestion.date)
                        } label: {
                            VStack(alignment:.leading) {
                                Text(suggestion.kind.rawValue)
                                Text(suggestion.date?.formatted(date:.abbreviated,time:.shortened) ?? "Check the details")
                                    .font(.footnote).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
                Section("Choose an entry") {
                    ForEach(kinds,id:\.self) { kind in
                        Button(kind.rawValue,systemImage:kind.icon) { seed = DaySuggestion.draft(kind,text:text) }
                    }
                }
            }.navigationTitle("Add to My day")
                .toolbar { Button("Cancel") { dismiss() } }
        }
    }
}
