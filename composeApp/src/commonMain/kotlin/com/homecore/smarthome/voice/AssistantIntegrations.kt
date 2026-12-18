package com.homecore.smarthome.voice

import com.homecore.smarthome.debug.DebugLogger
import com.homecore.smarthome.debug.LogChannel
import com.homecore.smarthome.debug.LogDirection
import com.homecore.smarthome.model.CommandFailedException
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.platform.AssistantIntentPublisher
import com.homecore.smarthome.platform.currentTimeMillis
import com.homecore.smarthome.repository.SmartHomeRepository
import com.homecore.smarthome.storage.PreferencesStorage
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

enum class AssistantKind(val id: String, val title: String, val channel: LogChannel) {
    ALEXA("alexa", "Amazon Alexa", LogChannel.ALEXA),
    GOOGLE("google", "Google Assistant", LogChannel.GOOGLE),
    SIRI("siri", "Apple Siri / HomeKit", LogChannel.SIRI),
    WEBHOOK("webhook", "Webhook / IFTTT", LogChannel.WEBHOOK),
}

data class AssistantStatus(
    val kind: AssistantKind,
    val linked: Boolean,
    val busy: Boolean = false,
    val lastSyncMillis: Long? = null,
    val lastMessage: String? = null,
)

/**
 * Account linking, SYNC and directive simulation for every assistant ecosystem.
 * Mock Mode simulates OAuth + cloud round-trips locally; Live Mode calls the hub, which owns the
 * Alexa skill / Google Smart Home Action credentials and forwards directives to the app's devices.
 */
class AssistantIntegrations(
    private val scope: CoroutineScope,
    private val repository: SmartHomeRepository,
    private val prefs: PreferencesStorage,
    private val adapter: VoiceAssistantAdapter,
    private val logger: DebugLogger,
    private val client: HttpClient,
    private val intents: AssistantIntentPublisher,
) {
    private val _status = MutableStateFlow(AssistantKind.entries.associateWith { AssistantStatus(it, it.id in prefs.linkedAssistants.value) })
    val status: StateFlow<Map<AssistantKind, AssistantStatus>> = _status.asStateFlow()

    private val mock get() = prefs.isMockModeEnabled.value

    init {
        // Push device changes to the webhook when linked.
        scope.launch {
            var previous: Map<String, SmartDevice> = emptyMap()
            repository.devices.collect { list ->
                val changed = list.filter { previous[it.id] != null && previous[it.id] != it && previous[it.id]?.isOn != it.isOn }
                previous = list.associateBy { it.id }
                if (_status.value[AssistantKind.WEBHOOK]?.linked == true) changed.forEach { postWebhook(it) }
            }
        }
    }

    fun toggleLink(kind: AssistantKind) = scope.launch {
        val current = _status.value.getValue(kind)
        if (current.linked) {
            prefs.setAssistantLinked(kind.id, false)
            update(kind) { it.copy(linked = false, lastMessage = "Unlinked") }
            logger.log(kind.channel, LogDirection.INFO, "${kind.title} unlinked")
            return@launch
        }
        update(kind) { it.copy(busy = true, lastMessage = "Linking…") }
        try {
            if (kind == AssistantKind.WEBHOOK && prefs.webhookUrl.value.isBlank()) throw CommandFailedException("Set a webhook URL first")
            if (mock) {
                logger.log(kind.channel, LogDirection.OUT, "OAuth2 account-linking (simulated)")
                delay(900)
            } else if (kind != AssistantKind.SIRI && kind != AssistantKind.WEBHOOK) {
                val r = client.post("${prefs.hubConfig.value.baseUrl}/api/v1/assistants/${kind.id}/link")
                if (!r.status.isSuccess()) throw CommandFailedException("Hub ${r.status.value}")
                logger.log(kind.channel, LogDirection.IN, "Link response", r.bodyAsText())
            }
            prefs.setAssistantLinked(kind.id, true)
            update(kind) { it.copy(linked = true, busy = false, lastMessage = "Linked") }
            sync(kind)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            update(kind) { it.copy(busy = false, lastMessage = e.message) }
            logger.log(kind.channel, LogDirection.ERROR, "Link failed: ${e.message}")
        }
    }

    fun sync(kind: AssistantKind) = scope.launch {
        update(kind) { it.copy(busy = true) }
        val devices = repository.devices.value
        val scenes = repository.scenes.value
        try {
            when (kind) {
                AssistantKind.ALEXA -> {
                    val payload = adapter.alexaDiscoveryResponse(devices, scenes, "sync-${currentTimeMillis()}")
                    logger.log(kind.channel, LogDirection.OUT, "Alexa.Discovery Discover.Response (${devices.size + scenes.size} endpoints)", adapter.pretty(payload))
                    pushToHub(kind, payload)
                }
                AssistantKind.GOOGLE -> {
                    val payload = adapter.googleSync(devices, "sync-${currentTimeMillis()}", "homecore-user")
                    logger.log(kind.channel, LogDirection.OUT, "action.devices.SYNC response (${devices.size} devices)", adapter.pretty(payload))
                    pushToHub(kind, payload)
                }
                AssistantKind.SIRI -> {
                    scenes.forEach { intents.publishScene(it.id, it.name) }
                    devices.filter { it.isControllable }.forEach { intents.publishDevice(it.id, it.name) }
                    val sample = adapter.siriIntentPayload("RunSceneIntent", scenes.firstOrNull()?.id ?: "", "Hey Siri, ${scenes.firstOrNull()?.name} in HomeCore")
                    logger.log(kind.channel, LogDirection.OUT, "Donated ${scenes.size} scene + device shortcuts", adapter.pretty(sample))
                }
                AssistantKind.WEBHOOK -> devices.firstOrNull()?.let { postWebhook(it) }
            }
            update(kind) { it.copy(busy = false, lastSyncMillis = currentTimeMillis(), lastMessage = "Synced ${devices.size} devices") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            update(kind) { it.copy(busy = false, lastMessage = e.message) }
            logger.log(kind.channel, LogDirection.ERROR, "Sync failed: ${e.message}")
        }
    }

    /**
     * Feeds a raw Alexa or Google JSON request through the adapter and the repository,
     * logging the incoming directive, the internal commands and the outgoing response.
     */
    suspend fun simulateDirective(kind: AssistantKind, raw: String): Result<String> = runCatching {
        logger.log(kind.channel, LogDirection.IN, "Directive received", raw)
        val devices = repository.devices.value
        val request = when (kind) {
            AssistantKind.ALEXA -> adapter.parseAlexaDirective(raw, devices)
            AssistantKind.GOOGLE -> adapter.parseGoogleRequest(raw, devices)
            else -> null
        } ?: throw CommandFailedException("Unsupported directive")

        val errors = mutableMapOf<String, String>()
        request.sceneId?.let { id -> repository.runScene(id).onFailure { errors[id] = it.message ?: "error" } }
        request.commands.forEach { cmd ->
            logger.log(LogChannel.SYSTEM, LogDirection.INFO, "→ ${cmd.deviceId}", cmdJson(cmd))
            repository.sendCommand(cmd).onFailure { errors[cmd.deviceId] = it.message ?: "error" }
        }
        val response = adapter.pretty(request.respond(repository.devices.value, errors))
        logger.log(kind.channel, if (errors.isEmpty()) LogDirection.OUT else LogDirection.ERROR, "Response", response)
        response
    }

    private val compactJson = kotlinx.serialization.json.Json { encodeDefaults = false }

    private fun cmdJson(cmd: com.homecore.smarthome.model.DeviceCommand) =
        compactJson.encodeToString(com.homecore.smarthome.model.DeviceCommand.serializer(), cmd)

    private suspend fun pushToHub(kind: AssistantKind, payload: JsonElement) {
        if (mock) { delay(500); return }
        val r = client.post("${prefs.hubConfig.value.baseUrl}/api/v1/assistants/${kind.id}/sync") {
            contentType(ContentType.Application.Json); setBody(adapter.pretty(payload))
        }
        if (!r.status.isSuccess()) throw CommandFailedException("Hub ${r.status.value}")
    }

    private suspend fun postWebhook(d: SmartDevice) {
        val url = prefs.webhookUrl.value.takeIf { it.startsWith("http") } ?: return
        val body = adapter.pretty(adapter.webhookEvent(d))
        logger.log(LogChannel.WEBHOOK, LogDirection.OUT, "POST $url", body)
        if (mock) return
        runCatching {
            client.post(url) { contentType(ContentType.Application.Json); setBody(body) }
        }.onSuccess { logger.log(LogChannel.WEBHOOK, LogDirection.IN, "Webhook ${it.status.value}") }
            .onFailure { if (it is CancellationException) throw it; logger.log(LogChannel.WEBHOOK, LogDirection.ERROR, "Webhook failed: ${it.message}") }
    }

    private fun update(kind: AssistantKind, f: (AssistantStatus) -> AssistantStatus) =
        _status.update { it + (kind to f(it.getValue(kind))) }
}
