// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

struct DayArcadeView: View {
    let kind: DayActivity
    let key: String
    let solo: Bool
    let finish: (String) -> Void
    @State private var results = [Int]()
    @State private var final: String?

    private var event: DayActivity {
        if kind != .cup { return kind }
        return [DayActivity.reaction,.darts,.trivia][min(2,results.count)]
    }

    var body: some View {
        VStack(alignment:.leading,spacing:16) {
            if let final {
                let post = DayPost(kind:kind,key:key,reply:false,value:final)
                Text(post.result).font(.title.bold()).monospacedDigit()
                if kind == .draw { DayCards(key:key,held:.constant(Int(final) ?? 0),revealed:true) }
                Button(solo ? "Finish" : "Review result") { finish(final) }
                    .buttonStyle(.borderedProminent)
            } else {
                if kind == .cup {
                    Text("Event \(results.count + 1) of 3 · \(event.rawValue)").font(.title3.bold())
                    Text(event.instructions)
                }
                Group {
                    switch event {
                    case .fleet: DayFleetView(key:key,submit:submit)
                    case .draw: DayDrawView(key:key) { final = String($0) }
                    case .trivia: DayTriviaView(deck:DayTable.questions(key),submit:submit)
                    default: DayCourtView(kind:event,key:key,submit:submit)
                    }
                }.id(event)
            }
        }
    }

    private func submit(_ score: Int) {
        guard final == nil else { return }
        results.append(score)
        if kind != .cup || results.count == 3 { final = results.map { String($0) }.joined(separator:".") }
    }
}

private struct DayDrawView: View {
    let key: String
    let submit: (Int) -> Void
    @State private var held = 0
    var body: some View {
        DayCards(key:key,held:$held,revealed:false)
        Button(held == 31 ? "Keep all five" : "Draw \(5-held.nonzeroBitCount)") { submit(held) }
            .buttonStyle(.borderedProminent)
    }
}

private struct DayCards: View {
    let key: String
    @Binding var held: Int
    let revealed: Bool

    var body: some View {
        let cards = DayTable.hand(key,mask:revealed ? held : 31).cards
        HStack(spacing:6) {
            ForEach(0..<5,id:\.self) { index in
                let keep = held & (1 << index) != 0
                Button {
                    if !revealed { held ^= 1 << index }
                } label: {
                    VStack(spacing:10) {
                        Text(DayTable.card(cards[index])).font(.headline)
                            .foregroundStyle(cards[index] / 13 % 2 == 1 ? Color(red:0.63,green:0.02,blue:0.17) : Color.black)
                        if !revealed { Text(keep ? "Keep" : "Swap").font(.caption).foregroundStyle(.black) }
                    }
                    .minimumScaleFactor(0.6).frame(maxWidth:.infinity,minHeight:92)
                    .background(keep && !revealed ? Brand.mint : .white,in:RoundedRectangle(cornerRadius:9))
                }.buttonStyle(.plain).allowsHitTesting(!revealed)
            }
        }
    }
}

private struct DayFleetView: View {
    let key: String
    let submit: (Int) -> Void
    @State private var scanned = Set<Int>()

    var body: some View {
        let fleet = DayTable.fleet(key)
        let hits = scanned.intersection(fleet).count
        let done = scanned.count >= 14 || hits == 7
        Text("\(14-scanned.count) scans left · \(hits) of 7 found").font(.headline).monospacedDigit()
        LazyVGrid(columns:Array(repeating:GridItem(.flexible(),spacing:5),count:6),spacing:5) {
            ForEach(0..<36,id:\.self) { i in
                let known = scanned.contains(i)
                let hit = fleet.contains(i)
                let sonar = fleet.filter { abs($0/6 - i/6) <= 1 && abs($0%6 - i%6) <= 1 }.count
                let label = known ? (hit ? "★" : String(sonar)) : (done && hit ? "×" : "·")
                Button { if !done { scanned.insert(i) } } label: {
                    Text(label).font(.headline).frame(maxWidth:.infinity,minHeight:40)
                        .foregroundStyle(known && hit ? Brand.ink : Brand.ice)
                        .background(known && hit ? Brand.mint : known ? Brand.panel : Brand.indigo.opacity(0.3),
                                    in:RoundedRectangle(cornerRadius:8))
                }
                .accessibilityLabel("Scan \(i+1) · " + label)
                .buttonStyle(.plain).disabled(done || known)
            }
        }
        if done {
            Button("Finish sweep") { submit(DayTable.fleetScore(hits,scanned.count)) }.buttonStyle(.borderedProminent)
        }
    }
}

private struct DayTriviaView: View {
    let deck: [DayTable.Question]
    let submit: (Int) -> Void
    @State private var index = 0
    @State private var chosen: String?
    @State private var points = 0

    var body: some View {
        let question = deck[index]
        Text("Question \(index+1) of 5 · \(points) points").font(.headline)
        Text(question.prompt).font(.title3)
        if let chosen {
            Text(chosen == question.correct ? "Correct · +200" : "Answer · " + question.correct).foregroundStyle(Brand.ice)
            Button(index == 4 ? "Finish quiz" : "Next question") {
                if index == 4 { submit(points) }
                else { index += 1; self.chosen = nil }
            }.buttonStyle(.borderedProminent)
        } else {
            ForEach(question.options,id:\.self) { answer in
                Button {
                    guard chosen == nil else { return }
                    chosen = answer
                    if answer == question.correct { points += 200 }
                } label: {
                    Text(answer).frame(maxWidth:.infinity,minHeight:36,alignment:.leading)
                }.buttonStyle(.bordered)
            }
        }
    }
}

private struct DayCourtView: View {
    let kind: DayActivity
    let key: String
    let submit: (Int) -> Void
    @State private var index = 0
    @State private var score = 0
    @State private var shot: DayShot?
    @State private var start: TimeInterval?
    @State private var ms = 0
    @State private var first: DayTap?
    @State private var target = DayPoint(500,581)
    @State private var hockey: DayHockey?
    @Environment(\.scenePhase) private var scene

    private var course: DaySport { DaySport(kind,key,index) }
    private var limit: Int { kind == .hockey ? 12_000 : course.limit }
    private var hint: String {
        if let shot { return shot.note + " · +" + String(shot.points) }
        if start == nil { return "Ready" }
        if course.signal && ms < course.cue { return "Wait for the signal" }
        switch kind {
        case .reel: return first == nil ? "Bite · tap now" : "Tap in the tension band"
        case .box: return course.duck ? "Duck below the ropes" : "Tap the opening"
        case .reaction: return "Go · tap now"
        case .shift: return index == 0 ? "Launch" : "Shift into gear \(index+1)"
        case .darts: return first == nil ? "Lock the vertical line" : "Tap again"
        case .bowl: return first == nil ? "Choose your lane" : "Set the hook"
        case .hockey: return "Drag your cyan paddle"
        default: return "Aim your shot"
        }
    }

    var body: some View {
        VStack(spacing:12) {
            HStack {
                Text("Turn \(index+1) of 5")
                Spacer()
                Text("\(score + (shot?.points ?? 0)) / 1000")
            }.font(.headline).monospacedDigit()
            GeometryReader { proxy in
                Canvas { context,size in
                    context.scaleBy(x:size.width / 1000,y:size.height / 720)
                    DayPainter(context:context).paint(course,ms:ms,first:first,shot:shot,hockey:hockey)
                }
                .clipShape(RoundedRectangle(cornerRadius:18))
                .contentShape(Rectangle())
                .gesture(DragGesture(minimumDistance:0).onChanged { drag in
                    guard kind == .hockey, start != nil else { return }
                    let point = scaled(drag.location,proxy.size)
                    if point.valid { target = point }
                }.onEnded { drag in
                    guard kind != .hockey, let start, shot == nil else { return }
                    let point = scaled(drag.location,proxy.size)
                    let tick = Int((ProcessInfo.processInfo.systemUptime - start) * 1000) >= limit ? limit : ms
                    if tick < limit && first == nil && course.second(tick) && point.valid {
                        first = DayTap(ms:tick,point:point)
                    } else { end(course.shot(DayTap(ms:tick,point:point),first:first)) }
                },including:start == nil ? .none : .all)
                .accessibilityLabel(kind.rawValue + " play area")
            }.aspectRatio(1000.0/720.0,contentMode:.fit)
            ProgressView(value:min(1,Double(ms)/Double(limit))).tint(Brand.mint)
            Text(hint).font(.headline).monospacedDigit()
            if let shot {
                Button(index == 4 ? "Finish event" : "Next turn") {
                    if index == 4 { submit(score + shot.points) }
                    else {
                        score += shot.points
                        index += 1
                        self.shot = nil
                        first = nil
                        ms = 0
                        hockey = nil
                    }
                }.buttonStyle(.borderedProminent)
            } else if start == nil {
                Button("Play",systemImage:"play.fill") {
                    if kind == .hockey {
                        hockey = DayHockey(key,index)
                        target = DayPoint(500,581)
                    }
                    start = ProcessInfo.processInfo.systemUptime
                }.buttonStyle(.borderedProminent)
            }
        }
        .onChange(of:scene) { _, phase in if phase != .active && start != nil { end(DayShot(0,"Interrupted")) } }
        .task(id:start) { @MainActor in
            guard let stamp = start else { return }
            let setup = course
            var last = 0
            while !Task.isCancelled && stamp == start {
                let elapsed = max(0,Int((ProcessInfo.processInfo.systemUptime - stamp)*1000))
                if var puck = hockey {
                    puck.step(target,ms:elapsed-last)
                    last = elapsed
                    hockey = puck
                    ms = puck.elapsed
                    if let result = puck.result { end(result); return }
                } else {
                    ms = min(elapsed,setup.limit)
                    if ms >= setup.limit { end(DayShot(0,"Time up")); return }
                }
                do { try await Task.sleep(for:.milliseconds(16)) }
                catch { return }
            }
        }
    }

    private func scaled(_ p: CGPoint,_ size: CGSize) -> DayPoint {
        DayPoint(Float(p.x / max(1,size.width) * 1000),Float(p.y / max(1,size.height) * 720))
    }
    private func end(_ value: DayShot) {
        guard start != nil, shot == nil else { return }
        start = nil
        shot = value
    }
}
