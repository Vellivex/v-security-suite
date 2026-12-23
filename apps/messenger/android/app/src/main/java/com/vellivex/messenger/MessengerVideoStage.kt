package com.vellivex.messenger

import android.content.Context
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.Deferred
import kotlin.math.ceil

/** This bridge can only request a layout change. It cannot change audio or camera state. */
internal class VideoOverlay(val ready: Deferred<Unit>, val position: (String) -> Unit) {
    var taps by mutableIntStateOf(0)
        private set
    fun tap() { taps++ }
}

// Insets are measured on the actual secure dialog. Match the page's initial-scale=1 viewport
// even when the device has a cutout, three-button navigation, or enlarged type.
internal fun videoInsetsScript(density: Float, top: Int, bottom: Int, left: Int, right: Int): String {
    require(density.isFinite() && density > 0)
    val edges = listOf(top, bottom, left, right).joinToString(",") {
        ceil(it.coerceAtLeast(0) / density).toInt().toString()
    }
    return "window.callPreviewInsets?.($edges)"
}

@Composable
internal fun VideoStage(
    overlay: VideoOverlay, attach: (Context) -> FrameLayout, title: String, status: String,
    connectedAt: Long?, connected: Boolean, end: () -> Unit,
    notice: @Composable ColumnScope.() -> Unit,
    details: @Composable ColumnScope.() -> Unit,
    actions: @Composable RowScope.() -> Unit,
) {
    // Never remove or move the WebView when showing controls. It owns the live media session.
    var hidden by remember(overlay, connected) { mutableStateOf(false) }
    var more by remember(overlay, connected) { mutableStateOf(false) }
    var seen by remember(overlay) { mutableIntStateOf(overlay.taps) }
    LaunchedEffect(overlay, overlay.taps) {
        if (seen != overlay.taps) {
            seen = overlay.taps
            if (more) more = false else if (connected) hidden = !hidden
        }
    }
    Dialog(onDismissRequest = {
        when {
            more -> more = false
            hidden -> hidden = false
            else -> end()
        }
    }, properties = DialogProperties(dismissOnClickOutside = false, usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false, securePolicy = SecureFlagPolicy.SecureOn)) {
        Surface(Modifier.fillMaxSize().testTag("video_stage"), color = CallColors.night, contentColor = CallColors.white) {
            Box(Modifier.fillMaxSize()) {
                AndroidView(factory = attach, onRelease = { it.removeAllViews() },
                    modifier = Modifier.matchParentSize().testTag("video_surface"))
                val density = LocalDensity.current
                val direction = LocalLayoutDirection.current
                val safe = WindowInsets.safeDrawing
                val left = safe.getLeft(density, direction)
                val right = safe.getRight(density, direction)
                val top = safe.getTop(density)
                val bottom = safe.getBottom(density)
                var header by remember(overlay) { mutableIntStateOf(0) }
                var footer by remember(overlay) { mutableIntStateOf(0) }
                val script = videoInsetsScript(density.density, top + header,
                    bottom + if (hidden) 0 else footer, left, right)
                LaunchedEffect(overlay, script) {
                    overlay.ready.await()
                    overlay.position(script)
                }
                val shade = CallColors.night.copy(alpha = .88f)
                Column(Modifier.fillMaxSize().safeDrawingPadding(),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Column(Modifier.fillMaxWidth().onSizeChanged { header = it.height }
                        .background(Brush.verticalGradient(listOf(shade, shade.copy(alpha = .72f), Color.Transparent)))
                        .padding(horizontal = 12.dp, vertical = 6.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!hidden) {
                                Column(Modifier.weight(1f)) {
                                    Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                                    Text(status, Modifier.testTag("call_connection")
                                        .semantics { liveRegion = LiveRegionMode.Polite },
                                        color = CallColors.sky, fontSize = 13.sp, lineHeight = 16.sp,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                connectedAt?.let { CallTimer(it) }
                            } else Spacer(Modifier.weight(1f))
                            if (connected) {
                                TextButton(onClick = { if (hidden) hidden = false else more = !more },
                                    modifier = Modifier.background(shade, RoundedCornerShape(24.dp)).testTag("video_options")) {
                                    Text(when { hidden -> "Show controls"; more -> "Done"; else -> "More" },
                                        color = CallColors.white)
                                }
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp),
                        contentAlignment = Alignment.TopCenter) {
                        if (more) {
                            Column(Modifier.widthIn(max = 440.dp).fillMaxWidth().background(shade, RoundedCornerShape(22.dp))
                                .verticalScroll(rememberScrollState()).padding(12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                details()
                                TextButton(onClick = { more = false; hidden = true }) {
                                    Text("Hide controls", color = CallColors.sky)
                                }
                            }
                        } else {
                            Column(Modifier.widthIn(max = 440.dp).background(shade, RoundedCornerShape(16.dp))
                                .verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally,
                                content = notice)
                        }
                    }
                    if (!hidden) {
                        Row(Modifier.fillMaxWidth().onSizeChanged { footer = it.height }
                            .background(Brush.verticalGradient(listOf(Color.Transparent, shade, shade)))
                            .padding(horizontal = 8.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically) {
                            actions()
                            CallAction("End call", CallSymbol.HangUp, Modifier.weight(1f).widthIn(max = 160.dp),
                                tint = CallColors.coral, solid = true, stacked = true, onClick = end)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun VideoNotice(text: String) {
    Text(text, Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        style = MaterialTheme.typography.bodyMedium, color = CallColors.white)
}
