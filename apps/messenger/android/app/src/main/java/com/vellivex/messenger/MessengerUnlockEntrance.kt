package com.vellivex.messenger

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp

// Presentation only. The activity has already accepted the unlock before this can be drawn.
internal const val UnlockDurationMillis = 840

internal data class UnlockMotion(
    val approach: Float, val inset: Float, val light: Float,
    val opening: Float, val markAlpha: Float, val insetAlpha: Float,
)

internal fun unlockMotion(progress: Float): UnlockMotion {
    fun ease(start: Float, end: Float): Float {
        val t = ((progress - start) / (end - start)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
    return UnlockMotion(
        approach = 1f - ease(0f, .41f),
        inset = 1f - ease(.14f, .43f),
        light = ease(.05f, .42f) * (1f - ease(.46f, .56f)),
        opening = ease(.56f, 1f),
        markAlpha = ease(0f, .16f) * (1f - ease(.63f, .92f)),
        insetAlpha = ease(.14f, .33f) * (1f - ease(.49f, .56f)),
    )
}

internal fun playUnlockMotion(
    resumed: Boolean, motionEnabled: Boolean, incoming: Boolean, onCall: Boolean, callRequested: Boolean,
) = resumed && motionEnabled && !incoming && !onCall && !callRequested

@Composable
internal fun MessengerUnlockEntrance(onFinished: () -> Unit) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        progress.animateTo(1f, tween(UnlockDurationMillis, easing = LinearEasing))
        onFinished()
    }
    // Intercept touches over the moving panels. Never add a focusable control or speak the logo.
    Canvas(Modifier.fillMaxSize().clearAndSetSemantics { }.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent().changes.forEach { it.consume() }
        }
    }) {
        if (size.minDimension <= 0f) return@Canvas
        val m = unlockMotion(progress.value)
        val u = minOf(132.dp.toPx(), size.minDimension * .34f) / 64f
        val paper = Color(0xFF0C151B)
        val ice = Color(0xFFA5E5ED)
        val gap = center.x * m.opening
        val slant = minOf(6f * u, center.x * .12f) * 4f * m.opening * (1f - m.opening)
        if (m.opening == 0f) {
            drawRect(paper)
        } else {
            for (direction in listOf(-1f, 1f)) {
                val outside = center.x * (1f + direction)
                drawPath(Path().apply {
                    moveTo(outside, 0f)
                    lineTo(center.x + direction * (gap + slant), 0f)
                    lineTo(center.x + direction * (gap - slant), size.height)
                    lineTo(outside, size.height)
                    close()
                }, paper)
            }
        }
        if (m.light > 0f && m.opening == 0f) {
            drawCircle(Brush.radialGradient(
                listOf(ice.copy(alpha = .14f * m.light), ice.copy(alpha = 0f)),
                center = center, radius = 60f * u,
            ), radius = 60f * u)
        }
        // The two halves and centre triangle use the original 64-unit launcher artwork.
        val join = if (m.approach == 0f && m.opening == 0f) .5f else 0f
        for (direction in listOf(-1f, 1f)) {
            translate(center.x + direction * (26f * u * m.approach + gap), center.y + 4f * u * m.approach) {
                rotate(direction * 8f * m.approach, Offset.Zero) {
                    drawPath(Path().apply {
                        moveTo(direction * 26f * u, -22f * u)
                        lineTo(direction * 14f * u, -22f * u)
                        lineTo(-direction * join, 10f * u)
                        lineTo(-direction * join, 24f * u)
                        lineTo(direction * 6f * u, 24f * u)
                        close()
                    }, ice, alpha = m.markAlpha)
                }
            }
        }
        if (m.insetAlpha > 0f) {
            translate(center.x, center.y - 12f * u * m.inset) {
                drawPath(Path().apply {
                    moveTo(-7f * u, -22f * u)
                    lineTo(7f * u, -22f * u)
                    lineTo(0f, -6f * u)
                    close()
                }, ice, alpha = m.insetAlpha)
            }
        }
    }
}
