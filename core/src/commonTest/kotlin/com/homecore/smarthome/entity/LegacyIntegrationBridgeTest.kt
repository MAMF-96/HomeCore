package com.homecore.smarthome.entity

import com.homecore.smarthome.integration.Integration
import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.CameraAction
import com.homecore.smarthome.model.CameraStreamKind
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.Protocol
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.storage.InMemoryKeyValueStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LegacyIntegrationBridgeTest {

    private val light = SmartDevice(
        id = "mq:lamp", name = "Kitchen Lamp", nameAr = "مصباح المطبخ", room = RoomId.KITCHEN, type = DeviceType.LIGHT,
        isOn = true, protocol = Protocol.MQTT, ipAddress = "10.0.0.5", brightness = 50, colorTempKelvin = 3000, rgbHex = "#FFD8A8",
    )
    private val plug = SmartDevice(
        id = "mq:plug", name = "TV Plug", nameAr = "قابس", room = RoomId.LIVING_ROOM, type = DeviceType.SWITCH,
        isOn = false, powerWatts = 12.5,
    )
    private val ac = SmartDevice(
        id = "sh:ac", name = "Bedroom AC", nameAr = "مكيف", room = RoomId.BEDROOM, type = DeviceType.AC,
        isOn = true, targetTempC = 22, ambientTempC = 26.5, acMode = AcMode.COOL,
    )
    private val sensor = SmartDevice(
        id = "mq:th", name = "Hall Sensor", nameAr = "حساس", room = RoomId.OTHER, type = DeviceType.SENSOR,
        temperatureC = 21.5, humidityPercent = 40, batteryPercent = 87,
    )
    private val camera = SmartDevice(
        id = "cam:1", name = "Door Cam", nameAr = "كاميرا", room = RoomId.OTHER, type = DeviceType.CAMERA, isOn = true,
        protocol = Protocol.WIFI, streamUrl = "rtsp://10.0.0.9/live", snapshotUrl = "http://10.0.0.9/snap.jpg",
        streamKind = CameraStreamKind.RTSP, hasAudio = true, irLedOn = false, imageFlipped = true, firmwareVersion = "1.2", model = "X1",
    )

    private class Harness(scope: TestScope, vararg ints: FakeIntegration, store: InMemoryKeyValueStore = InMemoryKeyValueStore()) {
        val rt = EntityRuntime(store, FakeTime())
        val running = MutableStateFlow<Map<String, Integration>>(ints.associateBy { it.config.id })
        val bridge = LegacyIntegrationBridge(scope.backgroundScope, running, rt.states, rt.registries, rt.services).also { it.start() }
    }

    @Test
    fun mirrorsDevicesIntoEntities() = runTest {
        val mq = FakeIntegration("mq", listOf(light, plug, sensor))
        val h = Harness(this, mq, FakeIntegration("sh", listOf(ac)), FakeIntegration("cam", listOf(camera)))
        runCurrent()
        val s = h.rt.states.states.value
        assertEquals(
            setOf(
                "light.kitchen_lamp", "switch.tv_plug", "sensor.tv_plug_power", "sensor.hall_sensor_temperature",
                "sensor.hall_sensor_humidity", "sensor.hall_sensor_battery", "climate.bedroom_ac", "camera.door_cam",
            ),
            s.keys,
        )
        val l = s.getValue("light.kitchen_lamp")
        assertEquals("on", l.state)
        assertEquals(128, l.attributes["brightness"]!!.jsonPrimitive.int, "50 % → 128/255")
        assertEquals(listOf(255, 216, 168), l.attributes["rgb_color"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertEquals("cool", s.getValue("climate.bedroom_ac").state)
        assertEquals("12.5", s.getValue("sensor.tv_plug_power").state)
        assertEquals("21.5", s.getValue("sensor.hall_sensor_temperature").state)
        assertEquals("streaming", s.getValue("camera.door_cam").state)
        assertEquals("kitchen", h.rt.registries.areaOf("light.kitchen_lamp"))
        assertEquals("mq:lamp", h.rt.registries.entity("light.kitchen_lamp")?.deviceId)

        // Device changes flow through; vanished devices and stopped integrations remove their entities.
        mq.devices.value = listOf(light.copy(isOn = false), sensor.copy(isOnline = false))
        runCurrent()
        assertEquals("off", h.rt.states["light.kitchen_lamp"]?.state)
        assertEquals("unavailable", h.rt.states["sensor.hall_sensor_temperature"]?.state)
        assertNull(h.rt.states["switch.tv_plug"])
        assertNull(h.rt.states["sensor.tv_plug_power"])

        h.running.value = h.running.value - "sh"
        runCurrent()
        assertNull(h.rt.states["climate.bedroom_ac"])
        assertNotNull(h.rt.registries.device("sh:ac"), "device registry keeps devices that went away")
    }

    @Test
    fun syncPublishesDeviceEntitiesInOneSwap() = runTest {
        val mq = FakeIntegration("mq", listOf(plug))
        val h = Harness(this, mq)
        val snapshots = mutableListOf<Set<String>>()
        backgroundScope.launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
            h.rt.states.states.collect { snapshots += it.keys }
        }
        runCurrent()
        mq.devices.value = listOf(plug, light)
        runCurrent()
        val all = setOf("switch.tv_plug", "sensor.tv_plug_power")
        assertTrue(snapshots.all { it.intersect(all).let { i -> i.isEmpty() || i == all } }, "no partial device: $snapshots")
        assertTrue(snapshots.last().contains("light.kitchen_lamp"))
    }

    @Test
    fun projectionRoundTripsEveryDeviceKind() = runTest {
        val all = listOf(light, plug, ac, sensor, camera)
        val h = Harness(this, FakeIntegration("mq", listOf(light, plug, sensor)), FakeIntegration("sh", listOf(ac)), FakeIntegration("cam", listOf(camera)))
        runCurrent()
        assertEquals(all.sortedBy { it.id }, h.bridge.devices.value.sortedBy { it.id })

        // Also through a reload of the persisted registries.
        val offAc = ac.copy(isOn = false)
        val pure = EntityRuntime(InMemoryKeyValueStore())
        LegacyIntegrationBridge(backgroundScope, MutableStateFlow(emptyMap()), pure.states, pure.registries, pure.services).sync("sh", listOf(offAc))
        assertEquals(listOf(offAc), EntityToSmartDevice.project(pure.states.states.value, pure.registries.entities.value, pure.registries.devices.value))
    }

    @Test
    fun standardServicesBecomeDeviceCommands() = runTest {
        val mq = FakeIntegration("mq", listOf(light, plug))
        val sh = FakeIntegration("sh", listOf(ac))
        val cam = FakeIntegration("cam", listOf(camera))
        val h = Harness(this, mq, sh, cam)
        runCurrent()
        val svc = h.rt.services

        svc.call("light", "turn_on", buildJsonObject {
            put("entity_id", "light.kitchen_lamp"); put("brightness", 255); put("color_temp_kelvin", 4000)
            putJsonArray("rgb_color") { add(255); add(0); add(16) }
        }).getOrThrow()
        assertEquals(DeviceCommand("mq:lamp", isOn = true, brightness = 100, colorTempKelvin = 4000, rgbHex = "#FF0010"), mq.sent.last())

        svc.call("light", "toggle", target = ServiceTarget.entities("light.kitchen_lamp")).getOrThrow()
        assertEquals(DeviceCommand("mq:lamp", isOn = false), mq.sent.last(), "lamp was on → toggle turns it off")

        svc.call("switch", "turn_on", target = ServiceTarget(areaIds = setOf("living_room"))).getOrThrow()
        assertEquals(DeviceCommand("mq:plug", isOn = true), mq.sent.last())

        svc.call("climate", "set_temperature", buildJsonObject { put("temperature", 24.4); put("hvac_mode", "heat") }, ServiceTarget(deviceIds = setOf("sh:ac"))).getOrThrow()
        assertEquals(DeviceCommand("sh:ac", isOn = true, targetTempC = 24, acMode = AcMode.HEAT), sh.sent.last())
        svc.call("climate", "set_hvac_mode", buildJsonObject { put("entity_id", "climate.bedroom_ac"); put("hvac_mode", "off") }).getOrThrow()
        assertEquals(DeviceCommand("sh:ac", isOn = false), sh.sent.last())

        svc.call("camera", "set_ir_led", buildJsonObject { put("entity_id", "camera.door_cam"); put("on", true) }).getOrThrow()
        assertEquals(DeviceCommand("cam:1", cameraAction = CameraAction.IR_ON), cam.sent.last())

        // Failures: no target, offline device, integration error.
        assertTrue(svc.call("light", "turn_on").isFailure)
        mq.devices.value = listOf(light.copy(isOnline = false), plug)
        runCurrent()
        assertTrue(svc.call("light", "turn_on", target = ServiceTarget.entities("light.kitchen_lamp")).exceptionOrNull()!!.message!!.contains("offline"))
        mq.failWith = "broker down"
        assertTrue(svc.call("switch", "turn_off", target = ServiceTarget.entities("switch.tv_plug")).exceptionOrNull()!!.message!!.contains("broker down"))
    }

    @Test
    fun legacyCommandsRoundTripThroughServices() = runTest {
        val mq = FakeIntegration("mq", listOf(light, plug))
        val sh = FakeIntegration("sh", listOf(ac))
        val h = Harness(this, mq, sh)
        runCurrent()
        suspend fun viaServices(device: SmartDevice, cmd: DeviceCommand, sink: FakeIntegration): DeviceCommand {
            val (d, s, data) = LegacyIntegrationBridge.serviceCallFor(device, cmd)!!
            h.rt.services.call(d, s, data, ServiceTarget.entities(h.bridge.mainEntityOf(device.id)!!)).getOrThrow()
            return sink.sent.last()
        }
        val lightCmd = DeviceCommand("mq:lamp", isOn = true, brightness = 33, colorTempKelvin = 2700, rgbHex = "#102030")
        assertEquals(lightCmd, viaServices(light, lightCmd, mq))
        assertEquals(DeviceCommand("mq:lamp", isOn = false), viaServices(light, DeviceCommand("mq:lamp", isOn = false), mq))
        assertEquals(DeviceCommand("mq:plug", isOn = true), viaServices(plug, DeviceCommand("mq:plug", isOn = true), mq))
        val acCmd = DeviceCommand("sh:ac", isOn = true, targetTempC = 20, acMode = AcMode.FAN)
        assertEquals(acCmd, viaServices(ac, acCmd, sh))
        assertEquals(DeviceCommand("sh:ac", isOn = true, acMode = AcMode.AUTO), viaServices(ac, DeviceCommand("sh:ac", acMode = AcMode.AUTO), sh))
        assertNull(LegacyIntegrationBridge.serviceCallFor(sensor, DeviceCommand("mq:th", isOn = true)))
    }
}
