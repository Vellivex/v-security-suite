// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

struct DayGameView: View {
    let kind: DayActivity
    let key: String
    let moves: String
    let solo: Bool
    let finish: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var turn = 0
    @State private var score = 0
    @State private var last: Int?
    @State private var start: TimeInterval?
    @State private var first: Int?
    @State private var board = DayBoard()

    private var course: DayCourse { DayCourse(kind: kind, key: key, turn: min(turn, kind.rounds - 1)) }
    private var elapsed: Int { start.map { Int((ProcessInfo.processInfo.systemUptime - $0) * 1000) } ?? 0 }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 18) {
                    Text(kind.instructions).font(.headline)
                    if kind == .stars { lanes }
                    else if kind.table {
                        DayPartyView(kind:kind,key:key,moves:moves,solo:solo) { value in finish(value); dismiss() }
                    } else if kind.arcadeName != nil {
                        DayArcadeView(kind:kind,key:key,solo:solo) { result in finish(result); dismiss() }
                    } else { action }
                }.padding()
            }
            .navigationTitle(kind.rawValue)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("Close") { dismiss() } }
            .onAppear { if let previous = DayBoard(moves: moves) { board = previous } }
        }
    }

    private var lanes: some View {
        VStack(spacing: 14) {
            Text(board.winner.map { $0 == 1 ? "Sky wins" : "Coral wins" } ??
                 (board.over ? "Draw" : board.next == 1 ? "Sky to play" : "Coral to play"))
                .font(.title2.bold())
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 6), count: 6), spacing: 8) {
                ForEach(0..<36, id: \.self) { index in
                    Button {
                        if board.drop(index % 6), !solo { finish(board.moves); dismiss() }
                    } label: {
                        Image(systemName: board.cells[index] == 0 ? "circle" : "star.fill").resizable()
                            .scaledToFit().padding(3)
                            .foregroundStyle(board.cells[index] == 1 ? Color.cyan : board.cells[index] == 2 ? Color.orange : Color.gray)
                    }
                    .accessibilityLabel("Lane \(index % 6 + 1)")
                    .disabled(board.over || board.cells[index % 6] != 0 || (!solo && board.moves != moves))
                }
            }.padding().background(.thinMaterial, in: RoundedRectangle(cornerRadius: 20))
            if solo { Button("Reset board") { board = DayBoard() } }
            else { Text("Choose your lane, then review the move before sending.").font(.footnote) }
        }
    }

    private var action: some View {
        VStack(spacing: 16) {
            HStack {
                Text("Round \(min(kind.rounds, turn + 1)) of \(kind.rounds)")
                Spacer()
                Text("\(score) points").bold()
            }.monospacedDigit()
            TimelineView(.animation(minimumInterval: 1.0 / 30, paused: start == nil)) { _ in
                let ms = elapsed
                GeometryReader { proxy in
                    let size = proxy.size
                    ZStack {
                        Color(red: 0.045, green: 0.12, blue: 0.22)
                        if start != nil {
                            surface(size, ms)
                        } else {
                            Image(systemName: kind.icon).font(.system(size: 56)).foregroundStyle(.cyan)
                        }
                    }
                    .contentShape(Rectangle())
                    .gesture(SpatialTapGesture().onEnded { event in
                        let at = elapsed
                        guard start != nil else { return }
                        if kind == .darts && first == nil && at < course.limit { first = at; return }
                        record(course.score(at, x: Float(event.location.x / size.width),
                                             y: Float(event.location.y / size.height), first: first))
                    })
                }
                .aspectRatio(kind == .darts ? 1 : 1.5, contentMode: .fit)
                .clipShape(RoundedRectangle(cornerRadius: 20))
                ProgressView(value: min(1, Double(ms) / Double(course.limit)))
            }
            if let last { Text("Last turn · \(last) points") }
            if turn == kind.rounds {
                Text("\(score) / \(kind.maxScore)").font(.largeTitle.bold())
                Button(solo ? "Keep score" : "Review score") { finish(String(score)); dismiss() }
                    .buttonStyle(.borderedProminent)
            } else if start == nil {
                Button(turn == 0 ? "Play" : "Next turn") {
                    first = nil
                    last = nil
                    start = ProcessInfo.processInfo.systemUptime
                }.buttonStyle(.borderedProminent)
            } else { Text(first == nil ? "Tap the board" : "Tap again") }
        }
        .task(id: start) {
            guard let started = start else { return }
            try? await Task.sleep(for: .milliseconds(course.limit))
            if !Task.isCancelled, started == start { record(0) }
        }
    }

    private func record(_ points: Int) {
        guard start != nil else { return }
        start = nil
        last = points
        score += points
        turn += 1
    }

    @ViewBuilder
    private func surface(_ size: CGSize, _ ms: Int) -> some View {
        let w = size.width
        let h = size.height
        let x = w * CGFloat(course.horizontal(ms))
        switch kind {
        case .target:
            Image(systemName: "target").resizable().foregroundStyle(.orange)
                .frame(width: 2 * CGFloat(course.radius) * w, height: 2 * CGFloat(course.radius) * w)
                .position(x: x, y: h * CGFloat(course.targetY))
        case .arm:
            Capsule().fill(.cyan.opacity(0.3)).frame(width: w * 0.84, height: h * 0.17)
            Capsule().fill(.green).frame(width: w * 0.16, height: h * 0.17)
            Circle().fill(.white).frame(width: 20, height: 20).position(x: x, y: h * 0.5)
        case .goal:
            Rectangle().stroke(.white, lineWidth: 4).frame(width: w * 0.8, height: h * 0.6)
                .position(x: w * 0.5, y: h * 0.43)
            Capsule().fill(.orange).frame(width: w * 0.21, height: h * 0.6).position(x: x, y: h * 0.43)
        case .reaction:
            if ms >= course.cue { Color.green }
            Text(ms >= course.cue ? "TAP" : "Wait…").font(.largeTitle.bold()).foregroundStyle(.white)
        case .darts:
            ForEach(1...5, id: \.self) { value in
                Circle().stroke(.orange, lineWidth: 2).frame(width: w * 0.114 * CGFloat(value))
            }
            Rectangle().fill(.cyan).frame(width: 3).position(x: w * CGFloat(course.dart(first ?? ms, vertical: false)), y: h / 2)
            if first != nil {
                Rectangle().fill(.white).frame(height: 3).position(x: w / 2, y: h * CGFloat(course.dart(ms, vertical: true)))
            }
        default: EmptyView()
        }
    }
}
