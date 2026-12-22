package com.vellivex.messenger

import android.net.Uri
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow

// A selection and its grant are in memory only and never survive App Lock.
internal class ClipSelection(val uri: Uri, val info: ClipInfo, val target: PhotoSelection, val share: RoutedShare?) {
    val percent = MutableStateFlow(0)
    fun valid(state: MessengerState, currentShare: RoutedShare?): Boolean {
        val now = SystemClock.elapsedRealtime()
        return target.matches(state) && target.current(now) && currentShare === share &&
            (share == null || share.matches(state.userId, state.selectedRoomId, now))
    }
}

internal fun clipSize(size: Long): String = String.format(Locale.ROOT, "%.1f MiB", size / 1_048_576.0)

@Composable
internal fun VideoCompressionReview(clip: ClipSelection, preparing: Boolean, compress: (Boolean) -> Unit,
    skip: (() -> Unit)?, close: () -> Unit) {
    val info = clip.info
    var sound by remember(clip) { mutableStateOf(info.canKeepSound) }
    val plan = info.plan(sound)
    val progress by clip.percent.collectAsState()
    val rotated = info.rotation % 180 != 0
    val resolution = if (rotated) "${plan.height} × ${plan.width}" else "${plan.width} × ${plan.height}"
    val percent = progress % 100
    BackHandler(onBack = close)
    Column(Modifier.fillMaxSize().testTag("clip_review").verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(if (preparing) "Preparing your video" else "Make a smaller copy", style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold)
        Text("To ${clip.target.room.title}", color = VxMuted)
        Column(Modifier.fillMaxWidth().background(Brush.linearGradient(listOf(VxBlue.copy(alpha = .15f), VxPanel)),
            RoundedCornerShape(24.dp)).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("VIDEO  ·  ${info.seconds} s", color = VxBlue, style = MaterialTheme.typography.labelLarge)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Original", color = VxMuted)
                    Text(clipSize(info.size), style = MaterialTheme.typography.titleLarge)
                }
                Text("→", color = VxBlue, style = MaterialTheme.typography.titleLarge)
                Column(Modifier.weight(1f)) {
                    Text("Send limit", color = VxMuted)
                    Text("12 MiB", style = MaterialTheme.typography.titleLarge, color = VxBlue)
                }
            }
            if (preparing) {
                Text(if (progress >= 100) "Fitting a smaller copy · $percent%" else "Compressing · $percent%")
                LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
            } else {
                Text("MP4  ·  Up to $resolution  ·  ${plan.fps} fps", style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (preparing) {
            Text("Keep this chat open. Leaving it cancels compression. You can watch the copy before sending.")
        } else {
            when {
                info.canKeepSound -> Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).toggleable(sound,
                    role = Role.Checkbox, onValueChange = { sound = it }).testTag("clip_sound"),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = sound, onCheckedChange = null)
                    Text("Keep original sound", modifier = Modifier.padding(start = 10.dp))
                }
                info.audioBytes != null -> Text("This soundtrack is too large or unsupported. You can create a silent copy or choose another video.",
                    color = MaterialTheme.colorScheme.error)
                else -> Text("The original has no soundtrack.", color = VxMuted)
            }
            Text("Messenger reduces quality on this phone and removes the original filename and location tags. Your original stays unchanged.")
            Text("You’ll review the copy before sending.", color = VxBlue)
            Button(modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp).testTag("clip_compress"),
                onClick = { compress(sound) }) {
                Text(if (!sound && info.audioBytes != null) "Create silent copy" else "Compress video")
            }
            if (skip != null) TextButton(onClick = skip) { Text("Skip this video") }
        }
        TextButton(onClick = close) { Text(if (skip != null) "Cancel remaining files" else "Cancel") }
    }
}
