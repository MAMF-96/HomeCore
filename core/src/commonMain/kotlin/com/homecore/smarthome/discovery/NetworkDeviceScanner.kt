package com.homecore.smarthome.discovery

import com.homecore.smarthome.integration.camera.runCatchingCancellable
import com.homecore.smarthome.integration.discovery.FoundNetworkDevice
import com.homecore.smarthome.integration.discovery.NativeDiscovery
import com.homecore.smarthome.integration.net.NetHttp
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationKind
import com.homecore.smarthome.platform.SystemNotifier
import com.homecore.smarthome.platform.currentTimeMillis
import com.homecore.smarthome.platform.networkChanges
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

/** Finds Hue bridges, Cast devices and Sonos speakers (mDNS / SSDP). */
fun interface NetworkDeviceDetector {
    suspend fun detect(): List<FoundNetworkDevice>
}

class LanNetworkDeviceDetector(private val http: NetHttp) : NetworkDeviceDetector {
    override suspend fun detect(): List<FoundNetworkDevice> = NativeDiscovery.discover(http)
}

/** True when [d] is already one of [integrations] (same host and kind). */
fun isAlreadyAdded(d: FoundNetworkDevice, integrations: List<IntegrationConfig>): Boolean =
    integrations.any { it.kind == d.kind && it.host.equals(d.host, ignoreCase = true) }

fun filterFoundDevices(found: List<FoundNetworkDevice>, integrations: List<IntegrationConfig>, dismissed: Set<String>): List<FoundNetworkDevice> =
    found.filter { it.id !in dismissed && !isAlreadyAdded(it, integrations) }

/**
 * Tells the user about Hue bridges, Cast devices and Sonos speakers on the Wi-Fi, like [CameraAutoScanner] does for cameras
 * (same schedule, dismissals and notification switch, kept in the same [CameraDiscoveryStore]). Runs only while the app process lives.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class NetworkDeviceScanner(
    private val scope: CoroutineScope,
    private val store: CameraDiscoveryStore,
    private val integrations: StateFlow<List<IntegrationConfig>>,
    private val detector: NetworkDeviceDetector,
    private val notifier: SystemNotifier,
    private val active: Flow<Boolean> = flowOf(true),
    private val network: () -> Flow<String?> = ::networkChanges,
    private val arabic: () -> Boolean = { false },
    private val now: () -> Long = ::currentTimeMillis,
    private val minGapMs: Long = 20_000,
) {
    private val raw = MutableStateFlow<List<FoundNetworkDevice>>(emptyList())
    private val _scanning = MutableStateFlow(false)
    private val _lastScan = MutableStateFlow<Long?>(null)
    private val _foreground = MutableStateFlow(true)
    private val scanLock = Mutex()
    private var job: Job? = null

    val found: StateFlow<List<FoundNetworkDevice>> = combine(raw, integrations, store.settings.map { it.dismissed }.distinctUntilChanged()) { r, ints, d ->
        filterFoundDevices(r, ints, d)
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()
    val lastScan: StateFlow<Long?> = _lastScan.asStateFlow()

    fun setForeground(foreground: Boolean) { _foreground.value = foreground }

    fun start() {
        if (job != null) return
        job = scope.launch {
            val interval = combine(active, store.settings.map { it.autoScan to it.intervalMinutes }.distinctUntilChanged(), _foreground) { on, (auto, mins), fg ->
                if (on && auto && fg) mins else null
            }.distinctUntilChanged()
            interval.flatMapLatest { mins -> if (mins == null) emptyFlow() else triggers(mins) }.collect { forced -> scanNow(force = forced) }
        }
    }

    fun stop() { job?.cancel(); job = null }

    private fun triggers(minutes: Int): Flow<Boolean> = merge(
        flowOf(false),
        network().distinctUntilChanged().drop(1).debounce(1_500).map { true },
        flow { while (true) { delay(minutes * 60_000L); emit(false) } },
    )

    suspend fun scanNow(force: Boolean = true, timeoutMs: Long = 20_000): List<FoundNetworkDevice> {
        if (!scanLock.tryLock()) return visible(raw.value)
        try {
            val last = _lastScan.value
            if (!force && last != null && now() - last < minGapMs) return visible(raw.value)
            _scanning.value = true
            val hits = runCatchingCancellable { withTimeoutOrNull(timeoutMs) { detector.detect() } }.getOrNull().orEmpty()
            raw.value = hits.distinctBy { it.id }
            _lastScan.value = now()
            return visible(raw.value).also { announce(it) }
        } finally {
            _scanning.value = false
            scanLock.unlock()
        }
    }

    private fun visible(all: List<FoundNetworkDevice>) = filterFoundDevices(all, integrations.value, store.settings.value.dismissed)

    private fun announce(list: List<FoundNetworkDevice>) {
        val s = store.settings.value
        val fresh = list.filter { it.id !in s.notified }
        if (fresh.isEmpty()) return
        store.update { it.copy(notified = it.notified + fresh.map { d -> d.id }) }
        if (s.notifications) {
            val (title, body) = notificationText(fresh, arabic())
            notifier.notify(title, body)
        }
    }

    companion object {
        fun notificationText(fresh: List<FoundNetworkDevice>, arabic: Boolean): Pair<String, String> {
            val names = fresh.take(3).joinToString(", ") { NativeDiscovery.sanitizeName(it.label).ifBlank { NativeDiscovery.sanitizeName(it.host) } }
            val more = if (fresh.size > 3) (if (arabic) " +${fresh.size - 3}" else " +${fresh.size - 3} more") else ""
            val kinds = fresh.map { it.kind }.distinct()
            val what = when (kinds.singleOrNull()) {
                IntegrationKind.HUE -> if (arabic) "جسر Hue" else "Hue bridge"
                IntegrationKind.CAST -> if (arabic) "جهاز Cast" else "Cast device"
                IntegrationKind.SONOS -> if (arabic) "مكبر Sonos" else "Sonos speaker"
                else -> if (arabic) "أجهزة" else "devices"
            }
            return if (arabic) "تم العثور على $what" to "$names$more على شبكة Wi-Fi — افتح HomeCore لإضافتها"
            else (if (fresh.size == 1) "New $what found" else "New $what found") to "$names$more on your Wi-Fi — open HomeCore to add"
        }
    }
}
