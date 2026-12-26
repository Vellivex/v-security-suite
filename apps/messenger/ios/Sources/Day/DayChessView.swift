// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

struct DayChessView: View {
    let history: String
    let solo: Bool
    let finish: (String) -> Void
    @State private var position = DayChess()
    @State private var line = ""
    @State private var selected: Int?
    @State private var promotion: Int?
    @State private var invalid = false

    private var outcome: String? {
        position.outcome ?? (line.split(separator:".").count >= 240 ? "Draw · 240 moves" : nil)
    }
    var body: some View {
        VStack(alignment:.leading,spacing:14) {
            if invalid { Text("The current position is unavailable. Reopen this challenge.") }
            else {
                Text(outcome ?? position.side + (position.check ? " in check" : " to play"))
                    .font(.title3.bold())
                DayChessBoard(board:position,selected:selected,move:tap).disabled(outcome != nil)
                if let selected {
                    Text(position.name(selected) + " · " + DayChess.tile(selected))
                }
                if !line.isEmpty {
                    Text(line.split(separator:".").suffix(8).joined(separator:"  ")).font(.caption.monospaced())
                }
                if solo { Button("Reset board") { reset() }.buttonStyle(.bordered) }
                else { Text("Choose a move to review it before sending.").foregroundStyle(.secondary) }
            }
        }
        .onAppear {
            guard !history.isEmpty, line.isEmpty else { return }
            var next = DayChess()
            for word in history.split(separator:".") {
                guard let board = next.play(String(word)) else { invalid = true; return }
                next = board
            }
            line = history
            position = next
        }
        .confirmationDialog("Promote pawn",isPresented:Binding(get:{ promotion != nil },
                            set:{ if !$0 { promotion = nil } }),titleVisibility:.visible,presenting:promotion) { square in
            Button("Queen") { commit(square,"q") }
            Button("Rook") { commit(square,"r") }
            Button("Bishop") { commit(square,"b") }
            Button("Knight") { commit(square,"n") }
            Button("Cancel",role:.cancel) {}
        }
    }

    private func reset() {
        position = DayChess()
        line = ""
        selected = nil
        promotion = nil
    }

    private func tap(_ index: Int) {
        guard outcome == nil, solo || line == history else { return }
        if position.mine(index) {
            selected = selected == index ? nil : index
        } else if let selected, position.destinations(selected).contains(index) {
            if position.promotes(selected,index) { promotion = index }
            else { commit(index,"") }
        }
    }

    private func commit(_ to: Int,_ suffix: String) {
        guard let selected else { return }
        let move = DayChess.tile(selected) + DayChess.tile(to) + suffix
        guard let next = position.play(move) else { return }
        line = line.isEmpty ? move : line + "." + move
        self.selected = nil
        position = next
        if !solo { finish(line) }
    }
}

struct DayChessBoard: View {
    let board: DayChess
    var selected: Int?
    var move: ((Int) -> Void)?
    var body: some View {
        let targets = selected.map { board.destinations($0) } ?? []
        LazyVGrid(columns:Array(repeating:GridItem(.flexible(),spacing:0),count:8),spacing:0) {
            ForEach(0..<64,id:\.self) { index in
                let light = (index/8 + index%8) % 2 == 0
                let white = board.board[index] < 97
                let potential = targets.contains(index)
                Button { move?(index) } label: {
                    ZStack {
                        Rectangle().fill(light ? Color(red:0.75,green:0.84,blue:0.9) :
                                            Color(red:0.26,green:0.4,blue:0.54))
                        if selected == index { Rectangle().fill(Brand.mint) }
                        Text(board.glyph(index)).font(.system(size:30)).minimumScaleFactor(0.48).lineLimit(1)
                            .foregroundStyle(white ? Color.white : Brand.ink)
                            .shadow(color:.black.opacity(0.9),radius:white ? 1.8 : 0)
                        if potential { Circle().stroke(Color.orange,lineWidth:3).padding(3) }
                    }.aspectRatio(1,contentMode:.fit)
                }.buttonStyle(.plain)
                    .accessibilityLabel(DayChess.tile(index) + " · " + board.name(index) + (potential ? " · legal move" : ""))
            }
        }.allowsHitTesting(move != nil).clipShape(RoundedRectangle(cornerRadius:10))
    }
}
