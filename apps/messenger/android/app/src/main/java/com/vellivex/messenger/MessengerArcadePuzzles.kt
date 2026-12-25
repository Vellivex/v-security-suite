package com.vellivex.messenger

import java.util.Collections
import java.util.Random

/** Identical practice courses on both phones. No account details, hidden-hand claims or prizes. */
internal fun arcadeRandom(key: String, part: String): Random {
    var seed = 7L
    for (c in "$part/$key") seed = seed * 101 + c.code
    return Random(seed)
}

private fun <T> List<T>.mix(key: String, part: String): List<T> =
    toMutableList().also { Collections.shuffle(it, arcadeRandom(key, part)) }

internal fun pokerCards(key: String, held: Int): List<Int> {
    val deck = (0..51).toList().mix(key, "cards")
    return List(5) { if (held and (1 shl it) != 0) deck[it] else deck[it + 5] }
}

internal fun cardLabel(id: Int) = "23456789TJQKA"[id % 13].let { if (it == 'T') "10" else it.toString() } + "♣♦♠♥"[id / 13]

/** Standard five-card high hands. The lowest straight is A 2 3 4 5. */
internal fun pokerScore(cards: List<Int>): Int {
    val ranks = cards.map { it % 13 + 2 }.sortedDescending()
    val group = ranks.groupingBy { it }.eachCount()
    val order = group.keys.sortedWith(compareByDescending<Int> { group.getValue(it) }.thenByDescending { it })
    val flush = cards.all { it / 13 == cards.first() / 13 }
    val straight = when {
        ranks == listOf(14, 5, 4, 3, 2) -> 5
        group.size == 5 && ranks.first() - ranks.last() == 4 -> ranks.first()
        else -> 0
    }
    val strength = when {
        flush && straight != 0 -> 8
        4 in group.values -> 7
        3 in group.values && 2 in group.values -> 6
        flush -> 5
        straight != 0 -> 4
        3 in group.values -> 3
        group.values.count { it == 2 } == 2 -> 2
        2 in group.values -> 1
        else -> 0
    }
    val ties = if (straight != 0) listOf(straight) else order
    return (0..4).fold(strength) { n, i -> 15 * n + ties.getOrElse(i) { 0 } }
}

internal fun pokerName(cards: List<Int>) = listOf(
    "High card", "One pair", "Two pairs", "Three of a kind", "Straight", "Flush",
    "Full house", "Four of a kind", "Straight flush"
)[pokerScore(cards) / 759375]

internal fun fleetCells(key: String): Set<Int> {
    val occupied = mutableSetOf<Int>()
    for ((index, length) in listOf(3, 2, 2).withIndex()) {
        val options = buildList {
            for (y in 0..5) for (x in 0..5) {
                if (x + length <= 6) add(List(length) { y * 6 + x + it })
                if (y + length <= 6) add(List(length) { (y + it) * 6 + x })
            }
        }.filter { boat -> boat.none { it in occupied } }
        occupied.addAll(options[arcadeRandom(key, "boat$index").nextInt(options.size)])
    }
    return occupied
}

internal fun sonar(key: String, tile: Int) = fleetCells(key).count {
    kotlin.math.abs(it / 6 - tile / 6) <= 1 && kotlin.math.abs(it % 6 - tile % 6) <= 1
}

internal fun fleetPoints(hits: Int, attempts: Int) = if (hits == 7)
    (1000 - (attempts - 7) * 20).coerceIn(700, 1000) else hits.coerceIn(0, 6) * 100

internal fun drawingPrompt(key: String) = listOf(
    "Lighthouse", "Fox", "Clock", "Cup of tea", "Sailing boat", "Rocket",
    "Robot", "Dragon", "Sunrise", "Cake", "Palm tree", "Butterfly", "Crown", "Owl"
).mix(key, "pixel").first()

internal fun sketchBits(cells: Set<Int>) = buildString {
    repeat(64) { i ->
        val nibble = (0..3).fold(0) { n, b -> if (i * 4 + b in cells) n or (1 shl b) else n }
        append(nibble.digitToChar(16))
    }
}

internal fun sketchCells(bits: String): Set<Int> = (0..255).filterTo(mutableSetOf()) {
    bits[it / 4].digitToInt(16) and (1 shl (it % 4)) != 0
}

internal data class ArcadeQuestion(val ask: String, val choices: List<String>, val correct: Int = -1)

private fun question(key: String, label: String, right: String, vararg others: String): ArcadeQuestion {
    val options = (listOf(right) + others).mix(key, label)
    return ArcadeQuestion(label, options, options.indexOf(right))
}

internal fun quizDeck(key: String) = listOf(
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
).mix(key, "questions").take(5).map {
    val row = it.split('|')
    question(key, row[0], row[1], row[2], row[3], row[4])
}

internal data class ArcadePrompt(val first: String, val second: String, val dare: Boolean) {
    fun detail(index: Int): String = if (dare) when (index) {
        0 -> "Truth · $first"
        1 -> "Dare · $second"
        else -> "Pass"
    } else "${if (index == 0) "A" else "B"} · ${if (index == 0) first else second}"
}

internal fun partyCard(game: ArcadeGame, seed: String): ArcadePrompt {
    val dare = game == ArcadeGame.Dare
    val choices = if (dare) listOf(
        "What would your ideal day off look like?" to "Describe your day using five emoji",
        "Which food would you take to a desert island?" to "Make up a new ice cream flavour",
        "What made you laugh recently?" to "Invent a two-line poem about a spoon",
        "Which animal would you like to be for a day?" to "Describe a film without naming it",
        "What is one skill you would love to learn?" to "Give a weather report from another planet",
        "Which season do you like best?" to "Make up a name for a tiny island",
        "What’s your favourite snack?" to "Write a slogan for a talking plant"
    ) else listOf(
        "Talk to animals" to "Breathe underwater", "Live by the sea" to "Live in the mountains",
        "See 100 years into the future" to "Visit the distant past", "Explore space" to "Explore the deep sea",
        "Have a personal chef" to "Have a personal pilot", "Always find a seat" to "Never wait in a queue",
        "Have a treehouse" to "Have a houseboat", "Fly like a bird" to "Run like a cheetah",
        "Have endless summer" to "Have endless spring", "Read any language" to "Play any instrument"
    )
    val pair = choices.mix(seed, "question").first()
    return ArcadePrompt(pair.first, pair.second, dare)
}

internal fun friendshipDeck(seed: String) = listOf(
    "Perfect weekend|By the sea|City break|At home", "First pick|Comedy|Mystery|Adventure",
    "Sweet treat|Cake|Ice cream|Fruit", "Favourite weather|Hot sun|Snow|Soft rain",
    "Best day out|Theme park|Museum|Hiking", "Dream journey|Rail|Road|Boat",
    "Best pet|Cat|Dog|Something unusual", "Snack|Crisps|Popcorn|Nuts",
    "Pick a colour|Ocean blue|Forest green|Sunset red", "Favourite time|Sunrise|Afternoon|Midnight"
).mix(seed, "friends").take(5).map {
    val row = it.split('|')
    ArcadeQuestion(row.first(), row.drop(1))
}

private val rooms = listOf("Beacon", "Observatory", "Clocktower")
internal fun escapeName(key: String) = rooms.mix(key, "room").first()

internal fun escapeLock(key: String, index: Int): ArcadeQuestion {
    val row = when (escapeName(key)) {
        "Beacon" -> listOf(
            "A brass dial doubles with each flash. The lamps blink 3, 6, 12, 24. What comes next?|48|36|30|42",
            "The tide clock shows 21.40. The bottom hatch opens 50 minutes later. When?|22.30|22.20|21.50|23.10",
            "A map says N, E, S, W, N, ?. Set the next bearing.|East|North|South|West",
            "The lamp needs exactly 4 litres. A tank holds 5 litres. Fill it, pour out 3, empty the 3-litre jug, then pour in what remains. How much space is left in the jug?|1 litre|2 litres|3 litres|4 litres"
        )
        "Observatory" -> listOf(
            "The lens reads 5, 8, 11, 14, ?. Choose the next focus.|17|18|19|16",
            "A probe returns every 12 hours. A second returns every 8 hours. Both are here now. When will both be back together?|24 hours|20 hours|36 hours|16 hours",
            "The safe says A=1, B=2, C=3. Decode 19 21 14.|SUN|SEA|SKY|SAT",
            "There are nine crystals. One is heavier. Find it with a balance and no weights. How few weighings guarantee a result?|2|1|3|4"
        )
        else -> listOf(
            "On a 12-hour dial, rotate three hours clockwise from eleven. Where are you?|2|3|8|1",
            "Each gear reverses its neighbour. Five gears form a chain. The first turns clockwise. Which way does the last turn?|Clockwise|Anticlockwise|Both ways|It stops",
            "The lock reads IX + IV. Which key fits?|XIII|XIV|XI|XII",
            "A bell strikes six times in ten seconds. With equal gaps, how long do twelve strikes take from first to last?|22 seconds|20 seconds|24 seconds|18 seconds"
        )
    }[index].split('|')
    return question(key, row[0], row[1], row[2], row[3], row[4])
}
