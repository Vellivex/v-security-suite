package com.vellivex.messenger

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs

internal fun MessengerState.allowsMessageActions(message: MessengerMessage) =
    canSend && !busy && message.openWindowMillis == 0L && connection == MessengerConnection.Synced &&
        (message.delivery == MessengerDelivery.Sent || message.delivery == MessengerDelivery.Received)

// Related events require a server event ID. A timer can elapse while a finger or the menu is down.
internal fun MessengerMessage.isReplyTargetAt(now: Long) =
    openWindowMillis == 0L && id.startsWith('$') && (expiresAt == null || expiresAt > now)

/** Distances are measured from the original touch, positive towards the centre of the conversation. */
internal class ReplyDrag(private val slop: Float, private val threshold: Float, private val longPressMillis: Long) {
    var claimed = false
        private set
    var distance = 0f
        private set
    val ready get() = distance >= threshold

    // Yield the whole gesture to scrolling, long presses and outward swipes once intent is clear.
    fun move(inward: Float, vertical: Float, elapsed: Long): Boolean {
        if (!claimed) {
            if (elapsed >= longPressMillis) return false
            if (abs(inward) < slop && abs(vertical) < slop) return true
            if (inward <= abs(vertical) * 1.35f) return false
            claimed = true
        }
        val excess = (inward - threshold).coerceIn(0f, threshold)
        distance = inward.coerceIn(0f, threshold) + excess * 0.25f
        return true
    }
}

/** Only the bubble moves. Its original touch coordinates, day separator and lazy list position stay fixed. */
@Composable
internal fun Modifier.swipeReply(roomId: String?, message: MessengerMessage, reply: (() -> Unit)?): Modifier {
    if (reply == null) return this
    val selectReply by rememberUpdatedState(reply)
    val haptics = LocalHapticFeedback.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val direction = if (message.own == rtl) 1f else -1f
    val offset = remember(roomId, message.id, direction) { mutableFloatStateOf(0f) }
    val trigger = 64.dp
    return pointerInput(offset) {
        val threshold = trigger.toPx()
        coroutineScope {
            var settle: Job? = null
            awaitEachGesture {
                // Child controls (media, reactions, polls) get first refusal on the down and each move.
                val down = awaitFirstDown()
                if (down.type != PointerType.Touch) return@awaitEachGesture
                val drag = ReplyDrag(viewConfiguration.touchSlop, threshold, viewConfiguration.longPressTimeoutMillis)
                var signalled = false
                try {
                    while (true) {
                        val change = awaitPointerEvent().changes.singleOrNull() ?: break
                        if (change.id != down.id || change.isConsumed) break
                        val delta = change.position - down.position
                        val inward = delta.x * direction
                        if (!change.pressed) {
                            if (drag.claimed) change.consume()
                            if (drag.ready && inward >= threshold) selectReply()
                            break
                        }
                        if (!drag.move(inward, delta.y, change.uptimeMillis - down.uptimeMillis)) break
                        if (!drag.claimed) continue
                        change.consume()
                        settle?.cancel()
                        settle = null
                        offset.floatValue = drag.distance
                        if (drag.ready && !signalled) {
                            haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                            signalled = true
                        }
                    }
                } finally {
                    if (drag.claimed) settle = launch {
                        animate(offset.floatValue, 0f, animationSpec = spring(stiffness = 620f)) { value, _ ->
                            offset.floatValue = value
                        }
                    }
                }
            }
        }
    }.drawWithCache {
        val threshold = trigger.toPx()
        val arrow = Path().apply {
            moveTo(-2f, -8f)
            lineTo(-9f, -1f)
            lineTo(-2f, 6f)
            moveTo(-9f, -1f)
            lineTo(1f, -1f)
            cubicTo(6f, -1f, 9f, 2f, 9f, 8f)
        }
        val line = Stroke(2.1f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val ring = Stroke(1.6f, cap = StrokeCap.Round)
        onDrawWithContent {
            val distance = offset.floatValue
            if (distance <= 0f) {
                drawContent()
                return@onDrawWithContent
            }
            val progress = (distance / threshold).coerceAtMost(1f)
            val armed = distance >= threshold
            val radiusScale = density * progress * (if (armed) 1f else 0.92f)
            val x = if (direction > 0) distance / 2 else size.width - distance / 2
            translate(x, size.height / 2) {
                scale(if (rtl) -radiusScale else radiusScale, radiusScale, Offset.Zero) {
                    drawCircle(if (armed) VxBlue else VxRaised, 18f, Offset.Zero)
                    drawArc(VxBlue, -90f, 360f * progress, false, Offset(-20f, -20f), Size(40f, 40f), style = ring)
                    drawPath(arrow, if (armed) VxInk else VxBlue, style = line)
                }
            }
            translate(left = direction * distance) { this@onDrawWithContent.drawContent() }
        }
    }
}
