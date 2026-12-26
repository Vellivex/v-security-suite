// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

enum DaySpecial: String {
    case vote = "Vote", reveal = "Reveal"
}

extension DayTable {
    static func drawing(_ key: String) -> String {
        mixed(["Lighthouse","Fox","Clock","Cup of tea","Sailing boat","Rocket","Robot","Dragon","Sunrise",
               "Cake","Palm tree","Butterfly","Crown","Owl"],key:key,part:"pixel")[0]
    }
    static func sketch(_ cells: Set<Int>) -> String {
        var result = ""
        for i in 0..<64 {
            var bits = 0
            for j in 0...3 where cells.contains(i*4+j) { bits |= 1 << j }
            result += String(bits,radix:16)
        }
        return result
    }
    static func cells(_ sketch: String) -> Set<Int>? {
        guard sketch.utf8.count == 64 else { return nil }
        var result = Set<Int>()
        for (i,byte) in sketch.utf8.enumerated() {
            guard (48...57).contains(byte) || (97...102).contains(byte) else { return nil }
            let bits = Int(byte) - (byte < 97 ? 48 : 87)
            for j in 0...3 where bits & (1 << j) != 0 { result.insert(i*4+j) }
        }
        return result.isEmpty ? nil : result
    }
    private static let truth = [
        ("What would your ideal day off look like?","Describe your day using five emoji"),
        ("Which food would you take to a desert island?","Make up a new ice cream flavour"),
        ("What made you laugh recently?","Invent a two-line poem about a spoon"),
        ("Which animal would you like to be for a day?","Describe a film without naming it"),
        ("What is one skill you would love to learn?","Give a weather report from another planet"),
        ("Which season do you like best?","Make up a name for a tiny island"),
        ("What’s your favourite snack?","Write a slogan for a talking plant"),
    ]
    private static let either = [
        ("Talk to animals","Breathe underwater"),
        ("Live by the sea","Live in the mountains"),
        ("See 100 years into the future","Visit the distant past"),
        ("Explore space","Explore the deep sea"),
        ("Have a personal chef","Have a personal pilot"),
        ("Always find a seat","Never wait in a queue"),
        ("Have a treehouse","Have a houseboat"),
        ("Fly like a bird","Run like a cheetah"),
        ("Have endless summer","Have endless spring"),
        ("Read any language","Play any instrument"),
    ]
    private static let predictions = [
        "Perfect weekend|By the sea|City break|At home",
        "First pick|Comedy|Mystery|Adventure",
        "Sweet treat|Cake|Ice cream|Fruit",
        "Favourite weather|Hot sun|Snow|Soft rain",
        "Best day out|Theme park|Museum|Hiking",
        "Dream journey|Rail|Road|Boat",
        "Best pet|Cat|Dog|Something unusual",
        "Snack|Crisps|Popcorn|Nuts",
        "Pick a colour|Ocean blue|Forest green|Sunset red",
        "Favourite time|Sunrise|Afternoon|Midnight",
    ]
    private static let puzzles = [
        "A brass dial doubles with each flash. The lamps blink 3, 6, 12, 24. What comes next?|48|36|30|42",
        "The tide clock shows 21.40. The bottom hatch opens 50 minutes later. When?|22.30|22.20|21.50|23.10",
        "A map says N, E, S, W, N, ?. Set the next bearing.|East|North|South|West",
        "The lamp needs exactly 4 litres. A tank holds 5 litres. Fill it, pour out 3, empty the 3-litre jug, then pour in what remains. How much space is left in the jug?|1 litre|2 litres|3 litres|4 litres",
        "The lens reads 5, 8, 11, 14, ?. Choose the next focus.|17|18|19|16",
        "A probe returns every 12 hours. A second returns every 8 hours. Both are here now. When will both be back together?|24 hours|20 hours|36 hours|16 hours",
        "The safe says A=1, B=2, C=3. Decode 19 21 14.|SUN|SEA|SKY|SAT",
        "There are nine crystals. One is heavier. Find it with a balance and no weights. How few weighings guarantee a result?|2|1|3|4",
        "On a 12-hour dial, rotate three hours clockwise from eleven. Where are you?|2|3|8|1",
        "Each gear reverses its neighbour. Five gears form a chain. The first turns clockwise. Which way does the last turn?|Clockwise|Anticlockwise|Both ways|It stops",
        "The lock reads IX + IV. Which key fits?|XIII|XIV|XI|XII",
        "A bell strikes six times in ten seconds. With equal gaps, how long do twelve strikes take from first to last?|22 seconds|20 seconds|24 seconds|18 seconds",
    ]

    static func options(_ kind: DayActivity,_ key: String) -> [String] {
        let challenge = kind == .dare
        let pair = mixed(challenge ? truth : either,key:key,part:"question")[0]
        if challenge { return ["Truth · " + pair.0,"Dare · " + pair.1,"Pass"] }
        return ["A · " + pair.0,"B · " + pair.1]
    }
    static func friendship(_ key: String) -> [[String]] {
        mixed(predictions,key:key,part:"friends").prefix(5).map { $0.components(separatedBy:"|") }
    }
    static func room(_ key: String) -> String {
        mixed(["Beacon","Observatory","Clocktower"],key:key,part:"room")[0]
    }
    static func lock(_ key: String,_ index: Int) -> Question? {
        guard (0..<4).contains(index) else { return nil }
        let title = room(key)
        let offset = title == "Beacon" ? 0 : title == "Observatory" ? 4 : 8
        let row = puzzles[offset+index].components(separatedBy:"|")
        let answers = mixed(Array(row.dropFirst()),key:key,part:row[0])
        return Question(prompt:row[0],options:answers,correct:row[1])
    }
    static func opens(_ key: String,_ previous: String,_ line: String) -> Bool {
        guard let question = lock(key,previous.count), let answer = question.options.firstIndex(of:question.correct)
        else { return false }
        return line == previous + String(answer)
    }
}

extension DayPost {
    var tableDetail: String? {
        switch kind {
        case .chess:
            let moves = value.split(separator:".")
            return "Move \(moves.count) · \(moves.last ?? "")"
        case .sketch:
            return (special == .vote ? "Voted · " : "Sketch · ") + DayTable.drawing(course)
        case .friends:
            if special == .reveal { return "My five answers are in" }
            return reply ? "Five predictions posted" : "Predict my five favourites"
        case .either,.dare:
            let options = DayTable.options(kind,course)
            guard let n = Int(value), options.indices.contains(n) else { return "" }
            return options[n]
        case .escape: return "Room \(DayTable.room(course)) · \(value.count) of 4 locks open"
        default: return nil
        }
    }
    var validTableValue: Bool {
        if special == .vote && kind != .sketch { return false }
        if special == .reveal && kind != .friends { return false }
        switch kind {
        case .chess: return DayChess.validLine(value)
        case .escape: return (1...4).contains(value.utf8.count) && value.utf8.allSatisfy { (48...51).contains($0) }
        case .sketch: return DayTable.cells(value) != nil
        case .either: return ["0","1"].contains(value)
        case .dare: return ["0","1","2"].contains(value)
        case .friends:
            return reply ? value.utf8.count == 5 && value.utf8.allSatisfy { (48...50).contains($0) } : value == "?"
        default: return false
        }
    }
}
