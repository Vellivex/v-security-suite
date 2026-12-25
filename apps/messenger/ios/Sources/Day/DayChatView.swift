// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

private struct DayChallenge: Identifiable {
    let id = UUID()
    let kind: DayActivity
    let key: String
    let reply: Bool
    let moves: String
}

private struct DayReview: Identifiable {
    let id = UUID()
    let text: String
    let pair: VxPair
    let events: [DayEvent]
}

@MainActor
struct DayChatView: View {
    @ObservedObject var model: VxMessenger
    @StateObject private var library = DayLibrary()
    @State private var review: DayReview?
    @State private var challenge: DayChallenge?
    @State private var subject = ""
    @State private var activity = DayActivity.task
    @State private var notice: String?
    @State private var initial: VxPair?

    private var events: [DayEvent] {
        (model.chat?.receipts ?? []).compactMap { line in
            guard line.expires == .max, let text = line.text, text.utf8.count <= 4096,
                  let fields = try? vxObject(line.body), fields.count == 2 else { return nil }
            return DayEvent(id: line.id, own: line.own, text: text)
        }
    }

    private var usable: Bool {
        guard let state = model.chat, state.pair == initial, model.channelReady else { return false }
        return state.lastTimer.map { state.timers[$0] == 0 } ?? true
    }

    var body: some View {
        List {
            Section {
                Text(initial?.peer ?? "Direct chat").font(.headline)
                Text("Only permanent messages in the current chat appear here. Review every invitation, update and move before sending.")
                    .font(.footnote)
                if !usable { Text("Wait for the encrypted chat to be ready and check its shared timer.") }
                if let notice = notice ?? library.notice { Text(notice).foregroundStyle(.secondary) }
            }
            if initial != nil && initial == model.chat?.pair {
                compose
                ForEach(DaySharedPlan.collect(events)) { item in plan(item.post) }
                ForEach(DayRound.collect(events)) { item in
                    if !item.root.kind.game || !library.book.hideGames { round(item) }
                }
            }
        }
        .navigationTitle("Tasks and games")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear {
            if initial == nil { initial = model.chat?.pair }
            library.load(model)
        }
        .sheet(item: $challenge) { play in
            DayGameView(kind: play.kind, key: play.key, moves: play.moves, solo: false) { result in
                let post = DayPost(kind: play.kind, key: play.key, reply: play.reply, value: result)
                challenge = nil
                prepare(post.text)
            }
        }
        .sheet(item: $review) { item in
            NavigationStack {
                List {
                    Section("Encrypted direct chat") { Text(verbatim: item.pair.peer) }
                    Section("Exactly what will be sent") { Text(verbatim: item.text) }
                    Button("Send to this chat", systemImage: "paperplane.fill") { send(item) }.disabled(!usable || model.busy)
                    Button("Cancel", role: .cancel) { review = nil }
                }
                .navigationTitle("Review")
            }
        }
    }

    private var compose: some View {
        Section {
            Menu("Share a private plan", systemImage: "checklist") {
                ForEach(library.book.entries.filter { $0.category.shareable }) { item in
                    Button(item.title) {
                        guard let post = DayPlanPost.share(item) else {
                            notice = "This item is too long or contains reserved formatting."
                            return
                        }
                        prepare(post.text)
                    }
                }
            }.disabled(!usable || !library.book.entries.contains { $0.category.shareable })
            DisclosureGroup("Invite a reply") {
                Picker("Type", selection: $activity) {
                    ForEach(DayActivity.allCases.filter { !$0.game }) { Text($0.rawValue).tag($0) }
                }
                TextField("Question or task", text: $subject)
                Button("Review invitation") {
                    prepare(DayPost(kind: activity, key: DayRules.key(), reply: false, value: subject).text)
                }.disabled(!usable || !DayRules.title(subject))
            }
            if !library.book.hideGames {
                Menu("Challenge this contact", systemImage: "gamecontroller") {
                    ForEach(DayActivity.allCases.filter(\.game)) { game in
                        Button(game.rawValue) { newGame(game) }
                    }
                }.disabled(!usable)
            }
        } footer: { Text("Supports Android lists, invitations and six games. Scores are reported by each player. Only loaded messages count.") }
    }

    private func plan(_ post: DayPlanPost) -> some View {
        Section(post.category.rawValue + " · " + post.title) {
            ForEach(post.rows.indices, id: \.self) { index in
                Button {
                    var rows = post.rows
                    rows[index].checked.toggle()
                    if let delta = post.delta(rows) { prepare(delta.text) }
                } label: { Text(verbatim: post.rows[index].line) }.disabled(!usable)
            }
            if let copy = post.privateCopy() {
                if !copy.category.list {
                    Text(copy.detail)
                    if !copy.note.isEmpty { Text(verbatim: copy.note) }
                }
                Button("Save a private copy", systemImage: "plus") {
                    if library.change(model, { try $0.update(copy, replacing: nil) }) { notice = "Saved to My day." }
                }
            }
        }
    }

    private func round(_ item: DayRound) -> some View {
        Section(item.root.kind.rawValue) {
            if item.root.kind == .stars {
                Text(item.board.winner.map { $0 == 1 ? "Sky wins" : "Coral wins" } ??
                     (item.board.over ? "Draw" : item.myMove ? "Your move" : "Waiting for their move"))
                if item.myMove { play(item) }
            } else {
                if !item.root.kind.game { Text(verbatim: item.root.value) }
                if let mine = item.mine { Text("You · \(mine)") }
                if let theirs = item.theirs { Text("Contact · \(theirs)") }
                if item.root.kind.game {
                    if item.mine == nil { play(item) }
                } else {
                    ForEach(item.root.kind.answers, id: \.self) { answer in
                        Button(answer) {
                            prepare(DayPost(kind: item.root.kind, key: item.root.key, reply: true, value: answer).text)
                        }.disabled(!usable)
                    }
                }
            }
            if item.root.kind.game { Button("Rematch") { newGame(item.root.kind) }.disabled(!usable) }
        }
    }

    private func newGame(_ kind: DayActivity) {
        challenge = DayChallenge(kind: kind, key: DayRules.key(), reply: false, moves: "")
    }

    private func play(_ item: DayRound) -> some View {
        Button("Play your turn") {
            challenge = DayChallenge(kind: item.root.kind, key: item.root.key, reply: true, moves: item.board.moves)
        }.disabled(!usable)
    }

    private func prepare(_ text: String) {
        guard usable, let initial, DayPlanPost.parse(text) != nil || DayPost.parse(text) != nil else {
            notice = DayProblem.stale.localizedDescription
            return
        }
        review = DayReview(text: text, pair: initial, events: events)
    }

    private func send(_ item: DayReview) {
        review = nil
        Task { @MainActor in
            guard usable, item.pair == model.chat?.pair, item.events == events else {
                notice = DayProblem.stale.localizedDescription
                return
            }
            await model.perform {
                try await model.sendText(item.text)
                subject = ""
                notice = "Sent to this chat."
            }
        }
    }
}
