package com.vellivex.keyboard

import java.security.SecureRandom

internal enum class ShuffleTrigger(val label: String) {
    Open("On opening"), Each("Every character"), Interval("After a count"),
    Manual("Only on request"), Send("After sending")
}
internal enum class KeyTheme(val label: String) { Light("Light"), Dark("Dark"), Oled("OLED black") }
internal enum class KeyHand { Both, Left, Right }
internal enum class KeyLanguage(val rows: List<String>) {
    English(listOf("qwertyuiop", "asdfghjkl", "zxcvbnm")),
    French(listOf("azertyuiop", "qsdfghjklm", "wxcvbn", "éèêëàâçîôù")),
    German(listOf("qwertzuiop", "asdfghjkl", "yxcvbnm", "äöüß")),
    Spanish(listOf("qwertyuiop", "asdfghjklñ", "zxcvbnm", "áéíóúü¿¡"))
}
internal enum class KeyPage { Letters, Digits, Symbols, Emoji, Pin }

internal data class KeyOptions(
    val trigger: ShuffleTrigger = ShuffleTrigger.Open,
    val interval: Int = 4,
    val language: KeyLanguage = KeyLanguage.English,
    val theme: KeyTheme = KeyTheme.Dark,
    val hand: KeyHand = KeyHand.Both,
    val height: Int = 48,
    val gap: Int = 2,
    val brightness: Int = 100,
    val contrast: Int = 100,
    val opacity: Int = 100,
    val hidden: Boolean = false,
    val sound: Boolean = false,
    val vibrate: Boolean = false,
    val animate: Boolean = false,
    val previews: Boolean = false
) {
    init {
        require(interval in 2..100 && height in 36..68 && gap in 0..4)
        require(brightness in 60..120 && contrast in 60..120 && opacity in 20..100)
    }
}

private fun characterRows(vararg rows: String) = rows.map { row -> row.map(Char::toString) }

private val commonRows = mapOf(
    KeyPage.Pin to characterRows("123", "456", "789", "0"),
    KeyPage.Digits to characterRows("1234567890", "-/:;()£&@\"", ".,?!'#+=*%"),
    KeyPage.Symbols to characterRows("[]{}<>^~\\|", "€$¥¢©®™_`•", "÷×±°§…✓"),
    KeyPage.Emoji to listOf(
        listOf("🙂", "😀", "😂", "🥰", "😎", "😮", "😢", "🤔"),
        listOf("👍", "🙏", "👏", "❤️", "💙", "🎉", "🔥", "✅"),
        listOf("🌍", "🌈", "☀️", "🌙", "🌷", "🐶", "🐱", "🚀")
    )
)

/** Retains a permutation and a count only. Neither key presses nor text are stored. */
internal class SecureKeyLayout(
    val options: KeyOptions,
    secure: Boolean,
    val pin: Boolean = false,
    private val password: Boolean = false,
    private val random: SecureRandom = SecureRandom()
) {
    var secure = secure || password
        private set
    var page = if (pin) KeyPage.Pin else KeyPage.Letters
        private set
    var upperCase = false
        private set
    private var count = 0
    private val pages = mutableMapOf<KeyPage, List<List<String>>>()

    private fun base(page: KeyPage) = if (page == KeyPage.Letters)
        characterRows(*options.language.rows.toTypedArray()) else commonRows.getValue(page)

    fun rows(): List<List<String>> {
        val original = base(page)
        val rows = if (!secure) original else pages.getOrPut(page) {
            reshuffle(original, original)
        }
        if (page != KeyPage.Letters || !upperCase) return rows
        return rows.map { row -> row.map { if (it == "ß") "ẞ" else it.uppercase() } }
    }

    private fun reshuffle(source: List<List<String>>, previous: List<List<String>>): List<List<String>> {
        val keys = source.flatten().toMutableList()
        for (index in keys.lastIndex downTo 1) {
            val swap = random.nextInt(index + 1)
            val value = keys[index]
            keys[index] = keys[swap]
            keys[swap] = value
        }
        // Keep the visual change reliable even if a short permutation happened to repeat.
        if (keys == previous.flatten() || keys == source.flatten()) {
            java.util.Collections.swap(keys, 0, 1)
            if (keys == previous.flatten() || keys == source.flatten()) {
                java.util.Collections.swap(keys, 0, 2)
            }
        }
        var offset = 0
        return source.map { row ->
            val result = keys.subList(offset, offset + row.size).toList()
            offset += row.size
            result
        }
    }

    fun toggleSecure(): Boolean {
        if (password) return false
        secure = !secure
        pages.clear()
        count = 0
        return true
    }

    fun show(next: KeyPage) {
        if (pin || next == KeyPage.Pin) return
        page = next
    }

    fun shift() { upperCase = !upperCase }

    fun shuffle(): Boolean {
        if (!secure) return false
        for ((page, previous) in pages.toMap()) pages[page] = reshuffle(base(page), previous)
        count = 0
        return true
    }

    fun opened(sendAvailable: Boolean = true): Boolean =
        (options.trigger == ShuffleTrigger.Open ||
            (options.trigger == ShuffleTrigger.Send && !sendAvailable)) && shuffle()

    fun committed(): Boolean {
        if (!secure) return false
        return when (options.trigger) {
            ShuffleTrigger.Each -> shuffle()
            ShuffleTrigger.Interval -> ++count >= options.interval && shuffle()
            else -> false
        }
    }

    fun sent(): Boolean = options.trigger == ShuffleTrigger.Send && shuffle()
    fun clear() {
        pages.clear()
        upperCase = false
        page = if (pin) KeyPage.Pin else KeyPage.Letters
        count = 0
    }
}
