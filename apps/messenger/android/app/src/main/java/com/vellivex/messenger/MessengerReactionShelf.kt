package com.vellivex.messenger

import android.animation.ValueAnimator
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.ImageView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.text.Normalizer
import java.util.Locale

internal val stickerSearchTags = mapOf(
    "Got it" to "okay understood", "On my way" to "travel coming", "Yep!" to "agree yes",
    "Nope" to "no disagree", "Thanks" to "thank you grateful", "Be right back" to "brb",
    "Love this" to "heart favourite", "Hugs" to "hug care", "Wow!" to "surprise amazed",
    "So funny" to "laugh joke lol", "Well done!" to "bravo congratulations", "Happy birthday" to "cake party",
    "We did it" to "win success", "You got this" to "encourage support",
)

private val marks = Regex("\\p{M}+")
private val spaces = Regex("\\s+")
private fun folded(text: String) = Normalizer.normalize(text, Normalizer.Form.NFD)
    .replace(marks, "").lowercase(Locale.ROOT)
internal fun reactionMatches(description: String, query: String): Boolean {
    if (query.isBlank()) return true
    val keywords = folded(description)
    return folded(query.trim().take(80)).split(spaces).all { it in keywords }
}

@Composable
internal fun ReactionSearch(label: String, query: String, update: (String) -> Unit) {
    val focus = LocalFocusManager.current
    OutlinedTextField(query, { update(it.take(80)) }, singleLine = true,
        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(19.dp),
        leadingIcon = { Icon(Icons.Outlined.Search, null, tint = VxBlue) },
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        trailingIcon = if (query.isEmpty()) null else ({
            IconButton(onClick = { update("") }) { Icon(Icons.Outlined.Close, "Clear search") }
        }))
}

@Composable
internal fun ReactionPacks(categories: List<String>, pack: String, choose: (String) -> Unit) {
    val focus = LocalFocusManager.current
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
        categories.forEach { category ->
            FilterChip(selected = category == pack, onClick = { focus.clearFocus(); choose(category) },
                label = { Text(category) }, shape = RoundedCornerShape(18.dp))
        }
    }
}

@Composable
internal fun ReactionArtwork(drawable: Drawable, play: Boolean, modifier: Modifier) {
    key(drawable) {
        AndroidView(factory = { context -> ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            // The parent button speaks the label and review action once.
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setImageDrawable(drawable)
        } }, modifier = modifier, onRelease = { view ->
            (view.drawable as? Animatable)?.stop()
            view.setImageDrawable(null)
        })
        LifecycleResumeEffect(drawable, play) {
            val animation = drawable as? Animatable
            if (play && ValueAnimator.areAnimatorsEnabled()) animation?.start() else animation?.stop()
            onPauseOrDispose { animation?.stop() }
        }
    }
}

@Composable
internal fun ReactionTile(label: String, featured: String?, enabled: Boolean, canSave: Boolean,
    starred: Boolean, select: () -> Unit, toggle: () -> Unit, edit: (() -> Unit)? = null,
    artwork: @Composable (Modifier) -> Unit) {
    val shape = RoundedCornerShape(if (featured == null) 20.dp else 26.dp)
    val surface = if (featured == null) Modifier.background(VxPanel) else
        Modifier.background(Brush.linearGradient(listOf(VxBlue.copy(alpha = .20f), VxPanel)))
    val base = Modifier.fillMaxWidth().clip(shape).then(surface)
        .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Review $label", onClick = select)
    val favourite: @Composable () -> Unit = {
        IconButton(enabled = enabled && canSave, onClick = toggle, modifier = Modifier.semantics {
            contentDescription = if (starred) "Unstar $label" else "Star $label"
            stateDescription = if (starred) "Saved" else "Not saved"
        }) {
            Text(if (starred) "★" else "☆", color = if (starred) VxBlue else VxMuted, fontSize = 24.sp)
        }
    }
    if (featured != null) {
        Row(base.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(104.dp), contentAlignment = Alignment.Center) { artwork(Modifier.fillMaxWidth()) }
            Column(Modifier.weight(1f)) {
                Text(featured, color = VxBlue, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                Text(label, color = VxWhite, style = MaterialTheme.typography.titleMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                if (edit != null) TextButton(onClick = edit, enabled = enabled) { Text("Edit") }
            }
            favourite()
        }
    } else {
        val item = if (edit == null) base else base.semantics { contentDescription = label }
        Column(item.padding(top = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            artwork(Modifier.fillMaxWidth().padding(horizontal = 6.dp))
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (edit == null) Text(label, modifier = Modifier.weight(1f), color = VxWhite,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium)
                else TextButton(modifier = Modifier.weight(1f), enabled = enabled, onClick = edit) { Text("Edit") }
                favourite()
            }
        }
    }
}
