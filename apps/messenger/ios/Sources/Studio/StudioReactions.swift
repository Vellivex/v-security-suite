// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Alpha 59 reaction IDs, labels, pack order and local search terms.
struct StudioReaction: Hashable, Codable, CustomStringConvertible {
    let label, pack, tags: String
    let clip: String?
    let design: Int
    var description: String { "Reaction" }

    private init(_ clip: String?, _ label: String, _ tags: String, _ pack: String, _ design: Int = -1) {
        self.clip = clip
        self.label = label
        self.tags = tags
        self.pack = pack
        self.design = design
    }

    static let gifs: [Self] = [
        .init("hello","Hello","hello hi hey wave greeting","Greetings"),
        .init("thanks","Thank you","thanks appreciate grateful","Replies"),
        .init("love","Love it","love heart favourite like","Feelings"),
        .init("yes","Yes!","yes okay ok agree great","Replies"),
        .init("no","Nope","no disagree negative","Replies"),
        .init("laugh","Ha ha!","laugh lol funny happy joke","Feelings"),
        .init("cheers","Cheers!","cheers party celebrate toast","Cheers"),
        .init("wow","Wow!","wow surprise amazed","Feelings"),
        .init("bravo","Bravo!","well done congratulations clap","Cheers"),
        .init("goodnight","Good night","bed sleep night moon","Greetings")
    ]

    static let stickers: [Self] = {
        let items = [
            "Got it","On my way","Yep!","Nope","All good","Thanks","Be right back","Sounds good",
            "Love this","Hugs","Wow!","Miss you","Oops","Sorry","So funny","Thinking of you",
            "Well done!","You got this","Amazing","Good luck","Happy birthday","Proud of you","Let's go!","We did it"
        ]
        let terms = [0:"okay understood",1:"travel coming",2:"agree yes",3:"no disagree",
                     5:"thank you grateful",6:"brb",8:"heart favourite",9:"hug care",10:"surprise amazed",
                     14:"laugh joke lol",16:"bravo congratulations",17:"encourage support",
                     20:"cake party",23:"win success"]
        return items.enumerated().map { n,text in
            Self(nil,text,terms[n] ?? "",["Replies","Feelings","Cheers"][n / 8],n)
        }
    }()

    static func custom(_ text: String, _ design: Int) -> Self? {
        guard stickers.indices.contains(design), (1...24).contains(text.utf16.count),
              text == text.trimmingCharacters(in:.whitespacesAndNewlines),
              text.rangeOfCharacter(from:.controlCharacters.union(.newlines)) == nil else { return nil }
        return Self(nil,text,"","My stickers",design)
    }

    var custom: Bool { self == Self.custom(label,design) }

    func matches(_ query: String) -> Bool {
        let text = "\(label) \(tags) \(pack)"
        return query.prefix(80).split(whereSeparator:\.isWhitespace).allSatisfy {
            text.range(of:String($0),options:[.caseInsensitive,.diacriticInsensitive]) != nil
        }
    }
}

struct StudioStickerBook: Codable, Equatable {
    let owner: UUID
    var mine = [StudioReaction]()
    var stars = Set<StudioReaction>()

    func valid(for id: UUID) -> Bool {
        owner == id && mine.count <= 128 && Set(mine).count == mine.count &&
        mine.allSatisfy(\.custom) && stars.isSubset(of: Set(mine + StudioReaction.stickers + StudioReaction.gifs))
    }

    mutating func replace(_ old: StudioReaction?, with next: StudioReaction?) {
        if let old, let index = mine.firstIndex(of:old) {
            mine.remove(at:index)
            let starred = stars.remove(old) != nil
            if let next {
                mine.insert(next,at:index)
                if starred { stars.insert(next) }
            }
        } else if old == nil, let next { mine.append(next) }
    }

    func results(gifs: Bool, pack: String, query: String) -> [StudioReaction] {
        let source = gifs ? StudioReaction.gifs : mine + StudioReaction.stickers
        return source.filter { item in
            (pack == "All" || pack == item.pack || (pack == "Favourites" && stars.contains(item))) && item.matches(query)
        }
    }
}
