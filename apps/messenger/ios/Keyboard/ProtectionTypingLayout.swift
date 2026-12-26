// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Both keyboards share a permutation and a counter. The layout has no input
/// buffer, word history or reference to a host app, document or pasteboard.
struct ProtectionTypingLayout {
    enum Language: String, CaseIterable {
        case english = "English", french = "Français", german = "Deutsch", spanish = "Español"

        var rows: [String] {
            switch self {
            case .english: return ["qwertyuiop", "asdfghjkl", "zxcvbnm"]
            case .french: return ["azertyuiop", "qsdfghjklm", "wxcvbn", "éèêëàâçîôù"]
            case .german: return ["qwertzuiop", "asdfghjkl", "yxcvbnm", "äöüß"]
            case .spanish: return ["qwertyuiop", "asdfghjklñ", "zxcvbnm", "áéíóúü¿¡"]
            }
        }
    }

    enum Page: CaseIterable {
        case letters, numbers, symbols, emoji

        func rows(_ language: Language) -> [String] {
            switch self {
            case .letters: return language.rows
            case .numbers: return ["1234567890", "-/:;()£&@\"", ".,?!'#+=*%"]
            case .symbols: return ["[]{}<>^~\\|", "€$¥¢©®™_`•", "÷×±°§…✓"]
            case .emoji: return ["🙂😀😂🥰😎😮😢🤔", "👍🙏👏❤️💙🎉🔥✅", "🌍🌈☀️🌙🌷🐶🐱🚀"]
            }
        }
    }

    enum Timing: String, CaseIterable {
        case each = "Every character", interval = "Every four characters"
        case open = "On opening", send = "After sending", manual = "On request"
    }

    enum Theme: String, CaseIterable {
        case dark = "Dark", black = "OLED black", light = "Light"
    }

    private(set) var language = Language.english
    private(set) var timing = Timing.each
    private(set) var page = Page.letters
    private(set) var upper = false
    private(set) var shuffled = true
    private(set) var concealed = false
    private var layouts: [Page: [Character]] = [:]
    private var count = 0

    init() { arrange(page) }

    var rows: [[String]] {
        let original = page.rows(language)
        let keys = layouts[page] ?? original.flatMap { Array($0) }
        var index = 0
        return original.map { row in
            defer { index += row.count }
            return keys[index..<(index + row.count)].map { key in
                if !upper { return String(key) }
                return key == "ß" ? "ẞ" : String(key).uppercased()
            }
        }
    }

    mutating func select(_ language: Language) {
        guard self.language != language else { return }
        self.language = language
        layouts.removeAll()
        count = 0
        show(.letters)
    }

    mutating func select(_ timing: Timing) {
        self.timing = timing
        count = 0
    }

    mutating func show(_ page: Page) {
        upper = false
        self.page = page
        if layouts[page] == nil { arrange(page) }
    }

    mutating func shift() {
        if page == .letters { upper.toggle() }
    }

    mutating func toggleConcealment() { concealed.toggle() }

    mutating func toggleShuffle() {
        shuffled.toggle()
        layouts.removeAll()
        count = 0
        arrange(page)
    }

    mutating func shuffle() {
        guard shuffled else { return }
        for page in Array(layouts.keys) { arrange(page) }
        count = 0
    }

    mutating func committed() {
        upper = false
        guard shuffled else { return }
        if timing == .each { shuffle() }
        if timing == .interval {
            count += 1
            if count >= 4 { shuffle() }
        }
    }

    mutating func sent() {
        if timing == .send { shuffle() }
    }

    mutating func opened() {
        if timing == .open || timing == .send { shuffle() }
    }

    private mutating func arrange(_ page: Page) {
        let source = page.rows(language).flatMap { Array($0) }
        var keys = shuffled ? source.shuffled() : source
        if shuffled {
            let old = layouts[page]
            if keys == source || keys == old { keys.swapAt(0, 1) }
            if keys == source || keys == old { keys.swapAt(0, 2) }
        }
        layouts[page] = keys
    }
}
