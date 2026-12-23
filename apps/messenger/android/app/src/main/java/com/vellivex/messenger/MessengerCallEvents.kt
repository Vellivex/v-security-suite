package com.vellivex.messenger

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.delay

internal val callEmoji = mapOf("wave" to "👋", "yes" to "👍", "no" to "👎", "heart" to "❤️", "clap" to "👏", "laugh" to "😂")

/** Controls stay in this session. No text, identifiers or chat events travel over the activity channel. */
internal class MessengerLiveCallEvents {
    var ready by mutableStateOf(emptySet<Int>())
        private set
    var hands by mutableStateOf(emptySet<Int>())
        private set
    var ownHand by mutableStateOf(false)
        private set
    var feedback by mutableStateOf<Map<Int, Pair<Long, String>>>(emptyMap())
        private set
    private var sequence = 0L

    fun receive(seat: Int, value: String) {
        if (seat !in 0..1) return
        when {
            value == "ready" -> ready = ready + seat
            value == "left" -> {
                ready = ready - seat
                hands = hands - seat
                feedback = feedback - seat
                if (ready.isEmpty()) ownHand = false
            }
            value == "camerr" -> feedback = feedback + (seat to (++sequence to "Camera switch unavailable"))
            seat !in ready -> return
            value == "up" -> hands = hands + seat
            value == "down" -> hands = hands - seat
            value in callEmoji -> feedback = feedback + (seat to (++sequence to callEmoji.getValue(value)))
        }
    }

    fun react(value: String, send: (String) -> Unit) {
        if (ready.isEmpty()) return
        when (value) {
            "up", "down" -> ownHand = value == "up"
            in callEmoji -> feedback = feedback + (-1 to (++sequence to callEmoji.getValue(value)))
            else -> return
        }
        send(value)
    }
    fun clear(seat: Int, number: Long) {
        if (feedback[seat]?.first == number) feedback = feedback - seat
    }
}

@Composable
internal fun CallGestures(events: MessengerLiveCallEvents, peers: List<String>, send: (String) -> Unit) {
    CallFeedback(events, peers)
    CallReactionButtons(events, peers, send)
}

@Composable
internal fun CallFeedback(events: MessengerLiveCallEvents, peers: List<String>) {
    for (seat in events.hands) peers.getOrNull(seat)?.let { Text("$it raised a hand") }
    for ((seat, event) in events.feedback) {
        LaunchedEffect(seat, event.first) {
            delay(3_000)
            events.clear(seat, event.first)
        }
        val sender = if (seat == -1) "You" else peers.getOrNull(seat)
        if (event.second in callEmoji.values) Text("${sender.orEmpty()} ${event.second}")
        else Text(event.second, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun CallReactionButtons(events: MessengerLiveCallEvents, peers: List<String>, send: (String) -> Unit) {
    if (events.ready.isEmpty()) return
    if (events.ready.size < peers.size) Text("Reactions reach updated phones only.", style = MaterialTheme.typography.bodySmall)
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        TextButton(onClick = { events.react(if (events.ownHand) "down" else "up", send) }) {
            Text(if (events.ownHand) "Lower hand" else "Raise hand")
        }
        for ((code, emoji) in callEmoji) {
            TextButton(onClick = { events.react(code, send) },
                modifier = Modifier.semantics { contentDescription = "React with $code" }) {
                Text(emoji)
            }
        }
    }
}
