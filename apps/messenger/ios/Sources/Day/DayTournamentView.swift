// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

struct DayTournamentView: View {
    @State private var kind = DayActivity.cup
    @State private var players = 2
    @State private var current: DayTournament?
    @State private var playing = false
    @Environment(\.dismiss) private var dismiss
    var body: some View {
        NavigationStack {
            List {
                if let match = current {
                    Section(match.kind.rawValue) {
                        if match.over {
                            Button("Rematch") { start() }
                            Button("Choose another game") { current = nil }
                        } else {
                            Text("Pass the phone to player \(match.entries.count + 1).")
                            Button("Take turn",systemImage:"play.fill") { playing = true }
                        }
                    }
                    if !match.entries.isEmpty {
                        let table = match.table
                        Section("Standings") {
                            ForEach(table) { row in
                                HStack {
                                    if match.over && row.points == table.first?.points {
                                        Image(systemName:"trophy.fill").foregroundStyle(.yellow).accessibilityLabel("Winner")
                                    }
                                    Text("Player \(row.id)")
                                    Spacer()
                                    Text(row.label).monospacedDigit().foregroundStyle(Brand.ice)
                                }
                            }
                        }
                    }
                } else {
                    Section {
                        Picker("Game",selection:$kind) {
                            ForEach(DayActivity.allCases.filter(\.scored)) { game in
                                Text(game.rawValue).tag(game)
                            }
                        }
                        Stepper("\(players) players",value:$players,in:2...8)
                        Button("Start tournament",systemImage:"trophy") { start() }
                    } footer: {
                        Text("Each player uses the same course on this iPhone. Look away during other players’ turns. Closing the tournament clears all scores.")
                    }
                }
            }
            .navigationTitle("Pass and play")
            .toolbar { Button("Close") { dismiss() } }
            .sheet(isPresented:$playing) {
                if let match = current {
                    DayGameView(kind:match.kind,key:match.key,moves:"",solo:true) { result in
                        if current?.id == match.id { current?.add(result,player:match.entries.count + 1) }
                        playing = false
                    }
                }
            }
        }
    }
    private func start() {
        current = DayTournament(kind:kind,players:players)
    }
}
