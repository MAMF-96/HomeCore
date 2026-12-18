package com.homecore.smarthome.ui.command

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.homecore.smarthome.platform.VoiceInputState
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.strings.LocalStrings

private val EnExamples = listOf("Turn on living room light", "Set AC to 22", "Bedroom lamp 30%", "Movie night", "Turn off everything", "What's the temperature in the bedroom?")
private val ArExamples = listOf("شغل نور الصالة", "اضبط المكيف على 22", "طفي الغلاية", "ليلة فيلم", "وضع تبريد لمكيف غرفة النوم", "كم درجة الحرارة في غرفة النوم")

/** Mic + text command palette. On Desktop it doubles as the keyboard-first command palette. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CommandPalette(vm: SmartHomeViewModel, arabic: Boolean) {
    val s = LocalStrings.current
    val state by vm.palette.collectAsState()
    val voice by vm.voiceInput.state.collectAsState()
    if (!state.open) return
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val listening = voice is VoiceInputState.Listening || voice is VoiceInputState.Partial

    Dialog(onDismissRequest = { vm.closePalette() }) {
        GlassPanel(Modifier.widthIn(max = 560.dp).fillMaxWidth(), strong = true, opaque = true, contentPadding = 20.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(s.commandTitle, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = state.text,
                        onValueChange = vm::updatePaletteText,
                        placeholder = { Text(if (listening) s.listening else s.commandHint) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { vm.submitCommand() }),
                        modifier = Modifier.weight(1f).focusRequester(focus).onPreviewKeyEvent {
                            if (it.key == Key.Escape) { vm.closePalette(); true } else false
                        },
                    )
                    if (vm.voiceInput.isSupported) {
                        val pulse by rememberInfiniteTransition().animateFloat(1f, 1.15f, infiniteRepeatable(tween(600), RepeatMode.Reverse))
                        FilledIconButton(
                            onClick = { if (listening) vm.stopListening() else vm.startListening() },
                            modifier = Modifier.padding(start = 8.dp).scale(if (listening) pulse else 1f),
                        ) { Icon(if (listening) Icons.Rounded.MicOff else Icons.Rounded.Mic, null) }
                    }
                    IconButton(onClick = { vm.submitCommand() }, enabled = !state.busy) {
                        if (state.busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        else Icon(Icons.AutoMirrored.Rounded.Send, s.send)
                    }
                }
                if (!vm.voiceInput.isSupported) {
                    Text(s.voiceUnsupported, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                AnimatedVisibility(state.lastResult != null) {
                    state.lastResult?.let {
                        Text(it.text, color = if (it.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Text(s.tryPhrases, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    (if (arabic) ArExamples else EnExamples).forEach { ex ->
                        AssistChip(onClick = { vm.updatePaletteText(ex); vm.submitCommand(ex) }, label = { Text(ex) })
                    }
                }
            }
        }
    }
}
