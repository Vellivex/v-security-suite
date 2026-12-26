// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

enum DayTable {
    private static let rotation: [DayActivity] = [.reaction,.trivia,.reel,.pool,.shift,.darts,.golf,.hockey,
                                               .bowl,.draw,.box,.putt,.fleet]
    private static var utc: Calendar {
        var result = Calendar(identifier:.gregorian)
        result.timeZone = TimeZone(secondsFromGMT:0) ?? .current
        return result
    }
    static func day(_ date: Date) -> String {
        let fields = utc.dateComponents([.year,.month,.day],from:date)
        return String(format:"%04d%02d%02d",fields.year ?? 0,fields.month ?? 0,fields.day ?? 0)
    }
    static func daily(_ value: String) -> DayActivity? {
        guard value.utf8.count == 8, value.utf8.allSatisfy({ (48...57).contains($0) }),
              let y = Int(value.prefix(4)), let m = Int(value.dropFirst(4).prefix(2)), let d = Int(value.suffix(2)),
              let date = utc.date(from:DateComponents(year:y,month:m,day:d)), day(date) == value else { return nil }
        let offset = Int(floor(date.timeIntervalSince1970 / 86_400)) % rotation.count
        return rotation[(offset + rotation.count) % rotation.count]
    }

    static func mixed<Element>(_ list: [Element], key: String, part: String) -> [Element] {
        var result = list, sequence = DayGameSequence(key,part)
        for i in stride(from:list.count,through:2,by:-1) { result.swapAt(i-1,sequence.bound(i)) }
        return result
    }

    static func fleet(_ key: String) -> Set<Int> {
        var occupied = Set<Int>()
        for (slot,length) in [3,2,2].enumerated() {
            var options = [[Int]]()
            for y in 0..<6 {
                for x in 0..<6 {
                    let start = y * 6 + x
                    if x + length <= 6 { options.append((0..<length).map { start + $0 }) }
                    if y + length <= 6 { options.append((0..<length).map { start + 6 * $0 }) }
                }
            }
            options.removeAll { !occupied.isDisjoint(with:$0) }
            var sequence = DayGameSequence(key,"boat\(slot)")
            occupied.formUnion(options[sequence.bound(options.count)])
        }
        return occupied
    }
    static func fleetScore(_ hits: Int,_ attempts: Int) -> Int {
        if hits == 7 { return max(700,min(1000,1000 - (attempts - 7) * 20)) }
        return max(0,min(6,hits)) * 100
    }

    static func hand(_ key: String, mask: Int) -> (cards:[Int],name:String,rank:Int) {
        let deck = mixed(Array(0...51),key:key,part:"cards")
        let cards = (0..<5).map { deck[(mask & (1 << $0)) != 0 ? $0 : $0 + 5] }
        let ranks = cards.map { $0 % 13 + 2 }.sorted()
        let counts = Dictionary(grouping:ranks,by:{ $0 }).values.map(\.count).sorted()
        let straight = ranks == [2,3,4,5,14] || (counts.count == 5 && ranks[4] - ranks[0] == 4)
        let flush = cards.allSatisfy { $0 / 13 == cards[0] / 13 }
        let name: String
        if straight && flush { name = "Straight flush" }
        else if counts.contains(4) { name = "Four of a kind" }
        else if counts == [2,3] { name = "Full house" }
        else if flush { name = "Flush" }
        else if straight { name = "Straight" }
        else if counts.contains(3) { name = "Three of a kind" }
        else if counts == [1,2,2] { name = "Two pairs" }
        else if counts.contains(2) { name = "One pair" }
        else { name = "High card" }
        let frequency = Dictionary(grouping:ranks,by:{ $0 }).mapValues(\.count)
        let order = frequency.keys.sorted { a,b in
            let x = frequency[a] ?? 0, y = frequency[b] ?? 0
            return x == y ? a > b : x > y
        }
        let strengths = ["High card","One pair","Two pairs","Three of a kind","Straight","Flush",
                         "Full house","Four of a kind","Straight flush"]
        let ties = straight ? [ranks == [2,3,4,5,14] ? 5 : ranks[4]] : order
        let strength = strengths.firstIndex(of:name) ?? 0
        let score = (0..<5).reduce(strength) { $0 * 15 + ($1 < ties.count ? ties[$1] : 0) }
        return (cards,name,score)
    }
    static func card(_ id: Int) -> String {
        let rank = ["2","3","4","5","6","7","8","9","10","J","Q","K","A"][id % 13]
        return rank + ["♣","♦","♠","♥"][id / 13]
    }

    struct Question {
        let prompt: String
        let options: [String]
        let correct: String
    }

    static func questions(_ key: String) -> [Question] {
        mixed(bank,key:key,part:"questions").prefix(5).map { raw in
            let row = raw.components(separatedBy:"|")
            return Question(prompt:row[0],options:mixed(Array(row.dropFirst()),key:key,part:row[0]),correct:row[1])
        }
    }
    // Shared with MessengerArcadePuzzles.kt to keep both players on one deck.
    private static let bank = [
    "Which ocean washes Kenya’s coast?|Indian|Pacific|Arctic|Atlantic",
    "Which element uses the symbol Fe?|Iron|Fluorine|Gold|Copper",
    "How many edges has a cube?|12|6|8|16",
    "Which sport uses a foil?|Fencing|Curling|Polo|Rowing",
    "Which planet spins on its side?|Uranus|Jupiter|Mars|Mercury",
    "What is the largest organ of the human body?|Skin|Heart|Liver|Brain",
    "What is a group of lions called?|Pride|School|Pod|Gaggle",
    "Which is the smallest prime number?|2|0|1|3",
    "What is the capital of New Zealand?|Wellington|Auckland|Dunedin|Christchurch",
    "How many keys are on a standard full piano?|88|64|92|76",
    "Which animal has three hearts?|Octopus|Shark|Penguin|Whale",
    "What is 13 × 7?|91|81|97|87",
    "How many sides has a dodecagon?|12|10|8|20",
    "Who wrote Pride and Prejudice?|Jane Austen|Mary Shelley|Charles Dickens|Emily Brontë",
    "How many metres are in a kilometre?|1,000|100|10,000|10",
    "Which country is home to Lake Bled?|Slovenia|Austria|Estonia|Finland",
    "Which instrument is a woodwind?|Oboe|Trombone|Viola|Cello",
    "Which metal is liquid at 20°C?|Mercury|Lead|Silver|Tin",
    "Which planet is closest to the Sun?|Mercury|Mars|Venus|Earth",
    "Which colour sits between blue and yellow on a rainbow?|Green|Red|Orange|Violet",
    "How many seconds are in three quarters of an hour?|2,700|1,800|3,600|2,400",
    "What does a seismometer measure?|Ground motion|Wind speed|Humidity|Light",
    "Which city hosted the 2012 summer Olympics?|London|Paris|Madrid|Rome",
    "Which word describes a baby kangaroo?|Joey|Kit|Calf|Cub",
    "What is the sum of the interior angles in a flat triangle?|180°|90°|270°|360°",
    "What is the only even prime number?|2|0|4|6",
    "Which city is on the River Mersey?|Liverpool|Bath|Newcastle|Oxford",
    "Which gas makes up most of Earth’s atmosphere?|Nitrogen|Oxygen|Carbon dioxide|Hydrogen",
    "Which compass bearing points due west?|270°|90°|180°|45°",
    "Which is the largest living land animal?|African bush elephant|White rhino|Giraffe|Asian elephant",
    "Which country contains the city of Kyoto?|Japan|Vietnam|China|South Korea",
    "What do silkworms eat?|Mulberry leaves|Pine cones|Grass|Rose petals",
    "How many months have exactly 30 days?|4|3|5|6",
    "What is a straight line from a circle’s centre to its edge?|Radius|Diameter|Chord|Tangent",
    "Which currency is used in Japan?|Yen|Won|Rupee|Baht",
    "What is the next square number after 49?|64|56|81|60",
    ]
}
