package com.homecore.smarthome.ui.assist

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.homecore.smarthome.hub.HubApi
import com.homecore.smarthome.presentation.SmartHomeViewModel
import com.homecore.smarthome.platform.VoiceInputState
import com.homecore.smarthome.presentation.AppTab
import com.homecore.smarthome.ui.LocalAppContainer
import com.homecore.smarthome.ui.components.GlassPanel
import com.homecore.smarthome.ui.components.PillButton
import com.homecore.smarthome.ui.components.PillStyle
import com.homecore.smarthome.ui.strings.LocalStrings
import com.homecore.smarthome.ui.strings.p5
import com.homecore.smarthome.ui.theme.HomeColors
import com.homecore.smarthome.ui.theme.Lucide
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** An automation drafted by Assist or a suggestion, waiting for the automation editor to open it. */
object AutomationDrafts {
    val pending = MutableStateFlow<JsonObject?>(null)
}

/** One line of the Assist conversation. */
data class AssistLine(val fromUser: Boolean, val text: String, val draft: JsonObject? = null, val askConfirm: Boolean = false, val error: Boolean = false)

/** Speech input for the panel: null where the platform has none. */
class AssistVoice(val listening: Boolean, val start: () -> Unit, val stop: () -> Unit)

/** Talks to the hub's conversation agent (`conversation/process`), keeping the conversation id for follow-ups ("yes"). */
class AssistSession(private val hub: HubApi) {
    val lines = mutableStateListOf<AssistLine>()
    var busy by mutableStateOf(false)
    private var conversationId: String? = null

    suspend fun send(text: String) {
        val clean = text.trim().take(1000)
        if (clean.isEmpty() || busy) return
        lines += AssistLine(true, clean)
        busy = true
        try {
            val body = JsonObject(buildMap {
                put("text", JsonPrimitive(clean))
                conversationId?.let { put("conversation_id", JsonPrimitive(it)) }
            })
            val r = hub.command("conversation/process", body).jsonObject
            conversationId = (r["conversation_id"] as? JsonPrimitive)?.content
            val resp = r["response"]?.jsonObject
            val speech = resp?.get("speech")?.jsonObject?.get("plain")?.jsonObject?.get("speech")?.let { (it as? JsonPrimitive)?.content }.orEmpty()
            val extra = resp?.get("homecore") as? JsonObject
            lines += AssistLine(
                false, speech, draft = (extra?.get("automation_draft") as? JsonObject)?.takeIf { it.isNotEmpty() && (resp?.get("response_type") as? JsonPrimitive)?.content != "error" },
                askConfirm = (extra?.get("requires_confirmation") as? JsonPrimitive)?.content == "true",
                error = (resp?.get("response_type") as? JsonPrimitive)?.content == "error",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lines += AssistLine(false, e.message ?: "error", error = true)
        } finally {
            busy = false
        }
    }
}

/** The Assist button of the app bar: opens [AssistDialog]. */
@Composable
fun AssistButton(vm: SmartHomeViewModel, modifier: Modifier = Modifier) {
    val c = LocalAppContainer.current ?: return
    val t = LocalStrings.current.p5
    var open by remember { mutableStateOf(false) }
    Box(modifier.padding(end = 4.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = t["assist"]) { open = true }.padding(8.dp)) {
        Icon(Lucide.Bot, t["assist"], tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
    }
    if (open) {
        val hub by c.hub.collectAsState()
        val voice by vm.voiceInput.state.collectAsState()
        val session = remember(hub) { AssistSession(hub) }
        val scope = rememberCoroutineScope()
        val listening = voice is VoiceInputState.Listening || voice is VoiceInputState.Partial
        Dialog(onDismissRequest = { vm.voiceTarget = null; vm.stopListening(); open = false }) {
            AssistPanel(
                session,
                voice = if (vm.voiceInput.isSupported) AssistVoice(listening, { vm.listenFor { text -> vm.voiceTarget = null; scope.launch { session.send(text) } } }, { vm.stopListening() }) else null,
                partial = (voice as? VoiceInputState.Partial)?.text,
                onOpenDraft = { draft ->
                    AutomationDrafts.pending.value = draft
                    open = false
                    vm.selectTab(AppTab.AUTOMATIONS)
                },
            )
        }
    }
}

/** The conversation, the input row (text, and the microphone where the platform has speech input) and examples. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AssistPanel(session: AssistSession, voice: AssistVoice?, partial: String? = null, onOpenDraft: (JsonObject) -> Unit, modifier: Modifier = Modifier) {
    val t = LocalStrings.current.p5
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    LaunchedEffect(session.lines.size) { if (session.lines.isNotEmpty()) list.animateScrollToItem(session.lines.size - 1) }
    fun submit(s: String = text) { if (s.isNotBlank()) { text = ""; scope.launch { session.send(s) } } }
    GlassPanel(modifier.widthIn(max = 620.dp).fillMaxWidth(), strong = true, opaque = true, contentPadding = 18.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Lucide.Bot, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                Text(t["assist"], style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 8.dp))
            }
            LazyColumn(Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 380.dp), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (session.lines.isEmpty()) item { Bubble(AssistLine(false, t["assist_welcome"])) }
                items(session.lines) { line ->
                    Column {
                        Bubble(line)
                        if (line.askConfirm) Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PillButton(t["yes"], { submit(t["yes"]) }, style = PillStyle.Primary)
                            PillButton(t["no"], { submit(t["no"]) }, style = PillStyle.Ghost)
                        }
                        line.draft?.let { d ->
                            Text(t["draft_ready"], style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                            PillButton(t["open_in_editor"], { onOpenDraft(d) }, icon = Lucide.Workflow, style = PillStyle.Outline, modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = partial ?: text, onValueChange = { text = it },
                    placeholder = { Text(if (voice?.listening == true) t["listening"] else t["assist_hint"]) },
                    singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { submit() }),
                    modifier = Modifier.weight(1f).testTag("assist-input"),
                )
                if (voice != null) IconButton({ if (voice.listening) voice.stop() else voice.start() }) {
                    Icon(if (voice.listening) Lucide.MicOff else Lucide.Mic, t["speak"], tint = if (voice.listening) HomeColors.Coral else MaterialTheme.colorScheme.primary)
                }
                IconButton({ submit() }, enabled = !session.busy) {
                    if (session.busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Icon(Lucide.Send, t["send"])
                }
            }
            if (voice == null) Text(t["voice_unavailable"], style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(t["examples"], style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("ex_1", "ex_2", "ex_3", "ex_4").forEach { k ->
                    Box(Modifier.clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)).clickable(role = Role.Button) { submit(t[k]) }.padding(horizontal = 10.dp, vertical = 6.dp)) {
                        Text(t[k], style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun Bubble(line: AssistLine) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (line.fromUser) Arrangement.End else Arrangement.Start) {
        val bg = when {
            line.fromUser -> MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
            line.error -> HomeColors.Coral.copy(alpha = 0.16f)
            else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)
        }
        Text(
            line.text, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.widthIn(max = 460.dp).clip(RoundedCornerShape(14.dp)).background(bg).padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}
