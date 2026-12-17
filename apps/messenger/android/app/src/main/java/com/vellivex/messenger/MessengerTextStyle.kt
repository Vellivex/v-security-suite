package com.vellivex.messenger

internal enum class ChatStyle(val title: String, val marker: String) {
    Bold("Bold", "**"), Italic("Italic", "_"), Strike("Strikethrough", "~~"),
    Mono("Monospace", "`"), Spoiler("Spoiler", "||")
}

internal data class ChatSpan(val start: Int, val end: Int, val style: ChatStyle)
internal data class ChatDisplay(val text: String, val spans: List<ChatSpan>)

private class ChatDelimiter(val style: ChatStyle, val opening: Int, var start: Int = 0)

/** Plain-text markup travels inside the encrypted body. Parse only balanced delimiters.
 * Concealed spoilers are omitted from the accessibility text until the user reveals them. */
internal fun parseChatDisplay(input: String, reveal: Boolean = false): ChatDisplay {
    if (ChatStyle.entries.none { input.contains(it.marker) }) return ChatDisplay(input, emptyList())
    // Match each style independently. Skipping the inside of a bold or monospace span
    // would expose spoilers nested inside it, including in replies and pinned previews.
    val markers = arrayOfNulls<ChatDelimiter>(input.length)
    for (style in ChatStyle.entries) {
        val marker = style.marker
        var opening = input.indexOf(marker)
        while (opening >= 0) {
            val first = opening + marker.length
            val end = input.indexOf(marker, first)
            if (end < 0) break
            if (end == first || input[first].isWhitespace() || input[end - 1].isWhitespace() ||
                (style == ChatStyle.Italic && ((opening > 0 && input[opening - 1].isLetterOrDigit()) ||
                    (end + 1 < input.length && input[end + 1].isLetterOrDigit())))) {
                opening = end
                continue
            }
            val pair = ChatDelimiter(style, opening)
            markers[opening] = pair
            markers[end] = pair
            opening = input.indexOf(marker, end + marker.length)
        }
    }
    val rendered = StringBuilder()
    val spans = mutableListOf<ChatSpan>()
    var concealed = false
    var i = 0
    while (i < input.length) {
        val pair = markers[i]
        if (pair == null) {
            if (!concealed) rendered.append(input[i])
            i++
            continue
        }
        if (i == pair.opening) {
            pair.start = rendered.length
            if (pair.style == ChatStyle.Spoiler && !reveal) {
                concealed = true
                rendered.append("[Spoiler]")
            }
        } else {
            if (pair.style == ChatStyle.Spoiler) concealed = false
            if (pair.start < rendered.length) spans.add(ChatSpan(pair.start, rendered.length, pair.style))
        }
        i += pair.style.marker.length
    }
    return ChatDisplay(rendered.toString(), spans)
}
