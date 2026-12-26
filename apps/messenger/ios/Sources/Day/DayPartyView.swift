// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

struct DayPartyView: View {
    let kind: DayActivity
    let key: String
    let moves: String
    let solo: Bool
    let finish: (String) -> Void
    @State private var choices = [Int:Int]()
    @State private var first = ""
    @State private var second = ""
    @State private var unlocked = ""
    @State private var incorrect = false
    @State private var tiles = Set<Int>()
    @State private var erase = false

    var body: some View {
        switch kind {
        case .chess: DayChessView(history:moves,solo:solo,finish:finish)
        case .sketch: drawing
        case .friends: friendship
        case .escape: locks
        case .dare,.either: options
        default: EmptyView()
        }
    }

    private var drawing: some View {
        VStack(alignment:.leading,spacing:12) {
            Text("Draw · " + DayTable.drawing(key)).font(.title2.bold())
            DaySketch(tiles:tiles)
                .overlay {
                    GeometryReader { size in
                        Color.clear.contentShape(Rectangle())
                            .gesture(DragGesture(minimumDistance:0).onChanged { drag in
                                let x = drag.location.x / max(1,size.size.width)
                                let y = drag.location.y / max(1,size.size.height)
                                guard (0..<1).contains(x), (0..<1).contains(y) else { return }
                                let cell = Int(x*16) + Int(y*16)*16
                                if erase { tiles.remove(cell) } else { tiles.insert(cell) }
                            })
                    }
                }
            HStack {
                Picker("Tool",selection:$erase) {
                    Text("Draw").tag(false)
                    Text("Erase").tag(true)
                }.pickerStyle(.segmented)
                Button("Clear") { tiles.removeAll() }
            }
            Button(solo ? "Finish drawing" : "Review drawing") { finish(DayTable.sketch(tiles)) }
                .buttonStyle(.borderedProminent).disabled(tiles.isEmpty)
        }
    }

    @ViewBuilder private var locks: some View {
        let current = solo ? unlocked : moves
        Text(DayTable.room(key)).font(.title2.bold())
        if let lock = DayTable.lock(key,current.count) {
            Text("Lock \(current.count + 1) of 4").foregroundStyle(Brand.ice)
            Text(lock.prompt)
            ForEach(lock.options.indices,id:\.self) { i in
                Button {
                    let next = current + String(i)
                    if DayTable.opens(key,current,next) {
                        incorrect = false
                        if solo { unlocked = next }
                        else { finish(next) }
                    } else { incorrect = true }
                } label: {
                    Text(lock.options[i]).frame(maxWidth:.infinity,minHeight:32)
                }.buttonStyle(.bordered)
            }
            if incorrect { Text("Still locked. Try another answer.").foregroundStyle(.orange) }
        } else {
            Label("Room unlocked",systemImage:"lock.open.fill").font(.title2.bold()).foregroundStyle(Brand.mint)
        }
    }

    @ViewBuilder private var options: some View {
        let prompts = DayTable.options(kind,key)
        if solo && !second.isEmpty {
            Text("First player · " + first)
            Text("Second player · " + second)
            Button("Play again") { first = ""; second = "" }.buttonStyle(.bordered)
        } else {
            if solo { Text(first.isEmpty ? "First player" : "Pass to the second player").font(.headline) }
            ForEach(prompts.indices,id:\.self) { n in
                Button {
                    if !solo { finish(String(n)) }
                    else if first.isEmpty { first = prompts[n] }
                    else { second = prompts[n] }
                } label: {
                    Text(prompts[n]).frame(maxWidth:.infinity,minHeight:44,alignment:.leading)
                }.buttonStyle(.bordered)
            }
        }
    }

    @ViewBuilder private var friendship: some View {
        if moves.isEmpty && !solo {
            Text("Your contact predicts five of your favourites. You can reveal your picks after they answer.")
            Button("Review challenge") { finish("?") }.buttonStyle(.borderedProminent)
        } else if !second.isEmpty {
            DayAnswers(key:key,predictions:first,answers:second)
        } else {
            let reveal = moves == "reveal" || !first.isEmpty
            let deck = DayTable.friendship(key)
            Text(reveal ? "Choose your favourites" : "Predict their favourites").font(.title3.bold())
            if solo && reveal { Text("Pass the phone to the person you made predictions about.") }
            ForEach(deck.indices,id:\.self) { index in
                VStack(alignment:.leading) {
                    Text(deck[index][0]).font(.headline)
                    Picker(deck[index][0],selection:Binding(get:{ choices[index] ?? -1 },set:{ choices[index] = $0 })) {
                        Text("Select").tag(-1)
                        ForEach(0..<3,id:\.self) { answer in Text(deck[index][answer+1]).tag(answer) }
                    }.pickerStyle(.menu)
                }
            }
            Button(solo ? "Confirm choices" : "Review choices") {
                let values = (0..<5).compactMap { choices[$0] }.filter { (0...2).contains($0) }
                guard values.count == 5 else { return }
                let text = values.map { String($0) }.joined()
                if !solo { finish(text) }
                else if first.isEmpty { first = text; choices.removeAll() }
                else { second = text }
            }.buttonStyle(.borderedProminent).disabled(choices.filter { $0.value >= 0 }.count != 5)
        }
    }
}

struct DayAnswers: View {
    let key: String
    let predictions: String
    let answers: String

    var body: some View {
        let first = predictions.compactMap(\.wholeNumberValue)
        let second = answers.compactMap(\.wholeNumberValue)
        let deck = DayTable.friendship(key)
        if first.count == 5 && second.count == 5 && (first+second).allSatisfy({ $0 < 3 }) {
            let count = zip(first,second).filter { $0 == $1 }.count
            Text("Matched \(count) of 5").font(.headline)
            ForEach(deck.indices,id:\.self) { i in
                HStack {
                    Image(systemName:first[i] == second[i] ? "checkmark.circle.fill" : "circle")
                    VStack(alignment:.leading) {
                        Text(deck[i][0])
                        Text("Prediction · " + deck[i][first[i]+1]).font(.caption)
                        Text("Answer · " + deck[i][second[i]+1]).font(.caption)
                    }
                }
            }
        }
    }
}

struct DaySketch: View {
    let tiles: Set<Int>
    var body: some View {
        Canvas { context,size in
            let step = size.width / 16
            for i in 0..<256 {
                let rect = CGRect(x:CGFloat(i%16)*step,y:CGFloat(i/16)*step,width:step-1,height:step-1)
                context.fill(Path(rect),with:.color(tiles.contains(i) ? Brand.ice : Brand.panel))
            }
        }
        .aspectRatio(1,contentMode:.fit)
        .accessibilityLabel("Drawing · \(tiles.count) filled squares")
    }
}

struct DayTableRound: View {
    let round: DayRound
    let play: () -> Void
    let vote: (String) -> Void

    private var kind: DayActivity { round.root.kind }
    var body: some View {
        switch kind {
        case .chess:
            DayChessBoard(board:round.chess).frame(maxWidth:220)
            Text(round.chessEnd ?? (round.myMove ? "Your move" : "Waiting for the next move"))
            if round.myMove { Button("Make a move",action:play) }
        case .escape:
            Text(round.history.count == 4 ? "Room unlocked" : "Next lock · \(round.history.count+1) of 4")
            if round.myMove { Button("Open next lock",action:play) }
        case .sketch:
            Text("Draw · " + DayTable.drawing(round.root.key)).font(.headline)
            HStack {
                sketch(round.mine,"You",voted:round.theirVote != nil)
                sketch(round.theirs,"Contact",voted:round.myVote != nil)
            }
            if round.myMove { Button("Draw your entry",action:play) }
            if let picture = round.theirs, round.myVote == nil { Button("Vote for their drawing") { vote(picture) } }
        case .friends:
            if let answers = round.reveal, let prediction = round.own ? round.theirs : round.mine {
                DayAnswers(key:round.root.key,predictions:prediction,answers:answers)
            } else if round.myMove {
                Button(round.own ? "Reveal your favourites" : "Make predictions",action:play)
            } else { Text(round.own ? "Waiting for predictions" : "Waiting for their answers") }
        default:
            if let mine = round.mine { Text("You · " + prompt(mine)) }
            if let theirs = round.theirs { Text("Contact · " + prompt(theirs)) }
            if round.myMove { Button("Choose your answer",action:play) }
        }
    }
    private func prompt(_ answer: String) -> String {
        DayPost(kind:kind,key:round.root.key,reply:true,value:answer).result
    }
    @ViewBuilder private func sketch(_ value: String?,_ name: String,voted: Bool) -> some View {
        if let value, let cells = DayTable.cells(value) {
            VStack(alignment:.leading) {
                DaySketch(tiles:cells)
                Text(name + (voted ? " · 1 vote" : "")).font(.caption)
            }
        }
    }
}
