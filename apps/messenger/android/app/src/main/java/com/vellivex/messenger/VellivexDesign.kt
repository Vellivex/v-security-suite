package com.vellivex.messenger

import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import java.util.Locale

/** Keep ordinary screen capture, content collection and untrusted overlays off Messenger.
 * Accessibility remains available. The device owner still needs to trust enabled services. */
internal fun android.view.Window.protectVellivexContent() {
    addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    decorView.filterTouchesWhenObscured = true
    if (android.os.Build.VERSION.SDK_INT >= 31) setHideOverlayWindows(true)
    if (android.os.Build.VERSION.SDK_INT >= 30) {
        decorView.importantForContentCapture = android.view.View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
    }
}

internal val VxInk = Color(0xFF0C151B)
internal val VxPanel = Color(0xFF13212D)
internal val VxRaised = Color(0xFF1D3141)
// Same blue as the launch icon and web/brand/vellivex-mark.svg.
internal val VxBlue = Color(0xFFA5E5ED)
internal val VxSky = Color(0xFF91C8FF)
internal val VxWhite = Color(0xFFF0F6F9)
internal val VxMuted = Color(0xFFB5CBD9)
internal val VxDisabled = Color(0xFF9BB1BF)
internal val VxCoral = Color(0xFFFF868D)

// Keep the interceptor stable so recomposition cannot restart an active keyboard session.
// Android keyboards decide whether to honour this request to skip personalised learning.
@OptIn(ExperimentalComposeUiApi::class)
private val messengerKeyboard = PlatformTextInputInterceptor { request, next ->
    next.startInputMethod(PlatformTextInputMethodRequest { info ->
        val connection = request.createInputConnection(info)
        info.imeOptions = info.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        connection
    })
}

private val typeScale = Typography().let { base ->
    base.copy(
        headlineMedium = base.headlineMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-.65).sp),
        headlineSmall = base.headlineSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-.45).sp),
        titleLarge = base.titleLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-.3).sp),
        titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        bodyLarge = base.bodyLarge.copy(letterSpacing = .1.sp, lineHeight = 23.sp),
        bodyMedium = base.bodyMedium.copy(letterSpacing = .1.sp, lineHeight = 21.sp),
        labelLarge = base.labelLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = .1.sp),
    )
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun VxTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        typography = typeScale,
        colorScheme = darkColorScheme(
            primary = VxBlue, onPrimary = VxInk, primaryContainer = Color(0xFF254B55),
            onPrimaryContainer = Color(0xFFD1F5FA), secondary = VxSky, onSecondary = VxInk,
            secondaryContainer = VxRaised, onSecondaryContainer = VxWhite,
            background = VxInk, onBackground = VxWhite, surface = VxPanel, onSurface = VxWhite,
            surfaceVariant = VxRaised, onSurfaceVariant = VxMuted, surfaceDim = VxInk,
            surfaceContainerLowest = VxInk, surfaceContainerLow = Color(0xFF101E28),
            surfaceContainer = VxPanel, surfaceContainerHigh = VxRaised,
            surfaceContainerHighest = Color(0xFF28434E), surfaceTint = VxBlue,
            outline = Color(0xFF6F8B9C), outlineVariant = Color(0xFF344956),
            error = Color(0xFFFFACB1), onError = VxInk,
            errorContainer = Color(0xFF46232F), onErrorContainer = Color(0xFFFFD9DA),
            tertiary = Color(0xFFA5E8C8), onTertiary = VxInk,
            tertiaryContainer = Color(0xFF193F37), onTertiaryContainer = Color(0xFFCFF8DE),
            inverseSurface = VxWhite, inverseOnSurface = VxInk, inversePrimary = Color(0xFF155363),
        ),
        shapes = Shapes(small = RoundedCornerShape(14.dp), medium = RoundedCornerShape(18.dp),
            large = RoundedCornerShape(24.dp), extraLarge = RoundedCornerShape(28.dp)),
    ) {
        // MaterialTheme does not set LocalContentColor. Dialogs and settings
        // drawn outside a Surface must never inherit the platform black default.
        androidx.compose.runtime.CompositionLocalProvider(
            LocalContentColor provides MaterialTheme.colorScheme.onBackground,
        ) {
            MessengerPrivacyProvider {
                InterceptPlatformTextInput(interceptor = messengerKeyboard, content = content)
            }
        }
    }
}

@Composable
internal fun vxMenuItemColors() = MenuDefaults.itemColors(
    textColor = VxWhite, leadingIconColor = VxBlue, trailingIconColor = VxMuted,
    disabledTextColor = VxDisabled, disabledLeadingIconColor = VxDisabled,
    disabledTrailingIconColor = VxDisabled,
)

// Colour is decoration only. Trust, unread and call state always come from the room.
private val avatarSwatches = listOf(
    0xFFC1F4FA to 0xFF77C8D8, 0xFFD7C8FF to 0xFFA091F3,
    0xFFFFD7AD to 0xFFFF997C, 0xFFBCE5FF to 0xFF74AEFF,
    0xFFFFC9DC to 0xFFE48CBA, 0xFFE2F6B0 to 0xFF90CD8B,
)
@Composable
internal fun VxAvatar(name: String, seed: String, size: Dp = 48.dp, group: Boolean = false, notes: Boolean = false) {
    val initials = remember(name) {
        val parts = name.trim().removePrefix("@").substringBefore(':').split(' ', '-', '_', '.')
            .mapNotNull { word -> word.firstOrNull(Char::isLetterOrDigit) }
        listOfNotNull(parts.firstOrNull(), parts.lastOrNull()?.takeIf { parts.size > 1 })
            .joinToString("").uppercase(Locale.ROOT).take(2).ifBlank { "V" }
    }
    val (top, bottom) = avatarSwatches[when {
        notes -> 0
        group -> 1
        else -> Math.floorMod(seed.hashCode(), avatarSwatches.size)
    }]
    Box(Modifier.size(size).clearAndSetSemantics {}.clip(if (group || notes) RoundedCornerShape(36) else CircleShape)
        .background(Brush.linearGradient(listOf(Color(top), Color(bottom))))
        .drawBehind {
            drawCircle(Color.White.copy(alpha = .16f), this.size.width * .63f, Offset(this.size.width * .22f, 0f))
        }, contentAlignment = Alignment.Center) {
        if (notes || group) Canvas(Modifier.fillMaxSize(.60f)) {
            val w = this.size.width
            val outline = Stroke(width = w * .073f, cap = StrokeCap.Round)
            if (notes) {
                drawRoundRect(VxInk, Offset(.17f*w, .09f*w), Size(.66f*w, .82f*w), CornerRadius(w * .10f), style = outline)
                for (i in 0..1) drawLine(VxInk, Offset(w*.34f, (.38f+i*.2f)*w),
                    Offset(w*(.66f-i*.1f), (.38f+i*.2f)*w), w*.065f, StrokeCap.Round)
            } else {
                drawCircle(VxInk, .16f*w, Offset(.38f*w,.34f*w), style = outline)
                drawArc(VxInk, 180f, 180f, false, Offset(.07f*w,.61f*w), Size(.62f*w,.46f*w), style = outline)
                drawArc(VxInk, -80f, 160f, false, Offset(.55f*w,.21f*w), Size(.25f*w,.28f*w), style = outline)
                drawArc(VxInk, -77f, 77f, false, Offset(.44f*w,.62f*w), Size(.50f*w,.4f*w), style = outline)
            }
        } else Text(initials, color = VxInk, fontWeight = FontWeight.Bold, maxLines = 1,
            fontSize = (size.value * if (initials.length == 1) .43f else .355f).sp)
    }
}

// Flowing contour lines echo the two strokes of the V on the welcome and pinned panels.
internal fun Modifier.vxContours() = clip(RoundedCornerShape(24.dp)).drawBehind {
    val w = size.width
    val h = size.height
    val stroke = Stroke(width = .9.dp.toPx())
    repeat(17) { index ->
        val t = index / 16f
        val curve = Path().apply {
            moveTo(.05f*w, h * (1.36f - t*.31f))
            cubicTo(w*(.82f-t*.1f), h*(1.18f-t*.75f), w*.56f, h*(-.56f+t*1.2f), w*1.1f, h*(.24f+t*.39f))
        }
        drawPath(curve, Brush.horizontalGradient(listOf(Color.Transparent, VxSky.copy(alpha=.11f),
            VxBlue.copy(alpha=.48f))), style = stroke)
    }
}

@Composable
internal fun VxGreeting(title: String, compact: Boolean = false) {
    Box(Modifier.fillMaxWidth().background(Brush.linearGradient(
        listOf(Color(0xFF1B374B), Color(0xFF11303C))), RoundedCornerShape(24.dp)).vxContours()
        .padding(horizontal = 21.dp, vertical = if (compact) 15.dp else 24.dp)) {
        val scale = androidx.compose.ui.platform.LocalDensity.current.fontScale
        val size = when { scale > 1.35f -> 23; compact -> 28; else -> 36 }
        Text(title, fontSize = size.sp, lineHeight = (size + 5).sp,
            fontWeight = FontWeight.SemiBold, letterSpacing = (-.85).sp, color = VxWhite)
    }
}

@Composable
internal fun VxNearbyGlyph() {
    val colour = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val u = this.size.width / 24f
        drawCircle(colour, 2.4f*u)
        for (r in listOf(6f, 10f)) for (start in listOf(-48f,132f)) {
            drawArc(colour, start, 96f, false, Offset((12-r)*u,(12-r)*u), Size(r*2*u,r*2*u),
                style = Stroke(width=1.8f*u, cap = StrokeCap.Round))
        }
    }
}

@Composable
internal fun VxDockButton(label: String, action: () -> Unit, selected: Boolean = false,
    icon: @Composable () -> Unit) {
    Column(Modifier.widthIn(min = 56.dp).clip(RoundedCornerShape(18.dp))
        .clickable(role = Role.Button, onClick = action).padding(5.dp, 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        androidx.compose.runtime.CompositionLocalProvider(
            LocalContentColor provides if (selected) VxBlue else VxMuted) {
            Box(Modifier.size(46.dp,28.dp).clip(CircleShape)
                .background(if (selected) VxBlue.copy(alpha=.12f) else Color.Transparent),
                contentAlignment = Alignment.Center) { icon() }
            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}

@Composable
internal fun VxEmptyArt() {
    Canvas(Modifier.size(160.dp, 110.dp)) {
        val u = size.width / 160
        drawCircle(Brush.radialGradient(listOf(VxBlue.copy(alpha=.16f), Color.Transparent)), 70*u)
        drawCircle(VxSky.copy(alpha=.38f), 52*u, style = Stroke(.9f*u))
        drawCircle(VxBlue, 3.5f*u, Offset(31*u,37*u))
        drawCircle(VxSky, 2.6f*u, Offset(120*u,20*u))
        fun bubble(x: Float, y: Float, side: Float, colour: Color) {
            drawRoundRect(colour, Offset(x*u,y*u), Size(64*u,43*u), CornerRadius(15*u))
            val corner = x + if (side > 0) 55 else 9
            drawPath(Path().apply {
                moveTo(corner*u, (y+34)*u)
                lineTo((corner+side*2)*u, (y+52)*u)
                lineTo((corner-side*18)*u, (y+40)*u)
                close()
            }, colour)
            repeat(3) { drawCircle(VxInk, 3.2f*u, Offset((x+20+it*12)*u,(y+21)*u)) }
        }
        bubble(38f, 22f, -1f, VxSky)
        bubble(68f, 46f, 1f, VxBlue)
    }
}
