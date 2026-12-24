// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MessengerVoicePreferences(owner: String, currentAccess: Boolean) {
    val app = LocalContext.current.applicationContext
    val prefs = remember(app) { MessengerVoiceSettings(app) }
    var show by remember(owner) { mutableStateOf(false) }
    var problem by remember(owner) { mutableStateOf(false) }
    TextButton(onClick = { show = !show }) { Text(if (show) "Hide voice settings" else "Voice and camera settings") }
    if (show) {
        Text("Each choice stays on this phone until you change it. Calls start with the selected voice. For recordings, review the result before sending.")
        Text("Deep and Bright shift pitch further than Lower and Higher. Listeners may still recognise you. If a selected effect cannot start, the call stops.")
        for (use in VoiceUse.entries) key(owner,use) {
            var current by remember { mutableStateOf(runCatching { prefs.read(owner,use) }.getOrNull()) }
            Text(use.title,style = MaterialTheme.typography.titleSmall)
            if (current == null) Text("Couldn’t read the saved preference. Choose a voice to reset it.")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (effect in MessengerVoiceEffect.entries) {
                    val available = currentAccess || effect == MessengerVoiceEffect.Original
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        RadioButton(selected = current == effect,enabled = available,onClick = {
                            val saved = runCatching { prefs.write(owner,use,effect) }.getOrDefault(false)
                            if (saved) current = effect
                            problem = !saved
                        })
                        Text(effect.name,style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
        var mask by remember(owner) { mutableStateOf(runCatching { prefs.maskOnStart(owner) }.getOrNull()) }
        Row(verticalAlignment=Alignment.CenterVertically) {
            androidx.compose.material3.Checkbox(checked=mask != false,enabled=currentAccess || mask != false,
                onCheckedChange={ next ->
                    val saved = runCatching { prefs.setMaskOnStart(owner,next) }.getOrDefault(false)
                    if (saved) mask = next
                    problem = !saved
                })
            Text("Blur the whole picture when video calls start")
        }
        Text("Direct and three-person calls can follow faces or a selected area. In larger conferences the blur covers the whole picture. A solid cover hides more detail than a blur.")
        if (!currentAccess) Text("Choose Original to stop using a saved effect. New effects require Hardened access.")
        if (problem) Text("Couldn’t save the choice. Check your access and try again.")
    }
}
