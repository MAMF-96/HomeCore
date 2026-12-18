package com.homecore.smarthome

import com.homecore.smarthome.integration.LanScanner
import com.homecore.smarthome.integration.http.ShellyParser
import com.homecore.smarthome.integration.http.TasmotaHttpParser
import com.homecore.smarthome.integration.mqtt.DiscoveryParser
import com.homecore.smarthome.integration.mqtt.MqttCodec
import com.homecore.smarthome.integration.mqtt.TasmotaDiscoveryParser
import com.homecore.smarthome.integration.mqtt.ValueTemplate
import com.homecore.smarthome.integration.mqtt.Z2mDevice
import com.homecore.smarthome.integration.mqtt.Z2mParser
import com.homecore.smarthome.integration.mqtt.parseJsonOrNull
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.IntegrationConfig
import com.homecore.smarthome.model.IntegrationKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IntegrationParsersTest {
    private val cfg = IntegrationConfig("x", IntegrationKind.SHELLY, "Dev", "10.0.0.5")

    @Test
    fun mqttPublishRoundTripsAndTopicFiltersMatch() {
        val bytes = MqttCodec.publish("a/b", "hello", retain = true)
        assertEquals(0x31, bytes[0].toInt() and 0xFF)
        val (msg, id) = MqttCodec.decodePublish(bytes[0].toInt() and 0xFF, bytes.copyOfRange(2, bytes.size))
        assertEquals("a/b", msg.topic); assertEquals("hello", msg.payload); assertTrue(msg.retained); assertNull(id)
        assertEquals(listOf(0x80.toByte(), 0x01), MqttCodec.encodeLength(128))
        assertTrue(MqttCodec.matches("homeassistant/+/+/config", "homeassistant/light/x/config"))
        assertFalse(MqttCodec.matches("homeassistant/+/+/config", "homeassistant/light/n/x/config"))
        assertTrue(MqttCodec.matches("tele/#", "tele/a/b/c"))
    }

    @Test
    fun valueTemplatesCoverCommonForms() {
        assertEquals("21.5", ValueTemplate.render("{{ value_json.temperature | round(1) }}", """{"temperature":21.5}"""))
        assertEquals("ON", ValueTemplate.render("{{ value_json['POWER'] }}", """{"POWER":"ON"}"""))
        assertEquals("12", ValueTemplate.render("{{value_json.ENERGY.Power}}", """{"ENERGY":{"Power":12}}"""))
        assertEquals("raw", ValueTemplate.render(null, "raw"))
        assertNull(ValueTemplate.render("{% if x %}", "raw"))
    }

    @Test
    fun discoveryExpandsAbbreviationsAndTilde() {
        val e = DiscoveryParser.parse(
            "homeassistant/switch/plug/relay/config",
            """{"~":"esp/plug","name":"Relay","uniq_id":"p1","stat_t":"~/state","cmd_t":"~/set","dev":{"ids":["plug"],"name":"Desk"}}""",
            "homeassistant",
        )
        assertNotNull(e)
        assertEquals("esp/plug/state", e.stateTopic); assertEquals("esp/plug/set", e.commandTopic)
        assertEquals("Desk Relay", e.name); assertEquals("plug", e.deviceKey); assertEquals("p1", e.uniqueId)
        assertNull(DiscoveryParser.parse("homeassistant/vacuum/x/config", "{}", "homeassistant"))
    }

    @Test
    fun zigbee2mqttExposesBecomeDeviceKinds() {
        val list = Z2mParser.parseDevices(
            """[{"type":"Coordinator","friendly_name":"C"},
               {"friendly_name":"Bulb","ieee_address":"0x1","definition":{"exposes":[{"type":"light","features":[
                 {"type":"binary","property":"state"},{"type":"numeric","property":"brightness","value_max":254},{"type":"numeric","property":"color_temp"}]}]}},
               {"friendly_name":"TRV","ieee_address":"0x2","definition":{"exposes":[{"type":"climate","features":[
                 {"type":"numeric","property":"occupied_heating_setpoint"},{"type":"enum","property":"system_mode","values":["off","heat"]}]}]}},
               {"friendly_name":"Temp","ieee_address":"0x3","definition":{"exposes":[{"type":"numeric","property":"temperature"}]}}]""",
        )
        assertEquals(listOf(Z2mDevice.Kind.LIGHT, Z2mDevice.Kind.CLIMATE, Z2mDevice.Kind.SENSOR), list.map { it.kind })
        assertTrue(list[0].hasColorTemp)
        assertEquals("occupied_heating_setpoint", list[1].setpointProperty)
        assertEquals(listOf("off", "heat"), list[1].systemModes)
    }

    @Test
    fun tasmotaNativeDiscoveryBuildsTopics() {
        val n = TasmotaDiscoveryParser.parse("""{"t":"sonoff_1","ft":"%prefix%/%topic%/","fn":["Lamp",null],"rl":[1,1,0],"mac":"AA"}""")
        assertNotNull(n)
        assertEquals("cmnd/sonoff_1", n.topicFor("cmnd")); assertEquals("Lamp", n.name); assertEquals(listOf(1, 1, 0), n.relays)
    }

    @Test
    fun shellyGen1AndGen2StatusParse() {
        val g2 = ShellyParser.gen2(cfg, "Plug", parseJsonOrNull("""{"switch:0":{"output":true,"apower":42.5}}""")!!, emptyMap())
        assertEquals(1, g2.size); assertTrue(g2[0].isOn); assertEquals(42.5, g2[0].powerWatts); assertEquals("x:switch:0", g2[0].id)
        val g1 = ShellyParser.gen1(cfg, "Relay", parseJsonOrNull("""{"relays":[{"ison":false},{"ison":true}],"meters":[{"power":0},{"power":5}]}""")!!)
        assertEquals(listOf("Relay 1", "Relay 2"), g1.map { it.name }); assertEquals(5.0, g1[1].powerWatts)
    }

    @Test
    fun tasmotaHttpStatusParse() {
        val l = TasmotaHttpParser.parse(cfg, parseJsonOrNull(
            """{"Status":{"FriendlyName":["Porch"]},"StatusSTS":{"POWER":"ON","Dimmer":55},"StatusSNS":{"AM2301":{"Temperature":20.1,"Humidity":50}}}""",
        )!!)
        assertEquals(DeviceType.LIGHT, l[0].type); assertEquals(55, l[0].brightness); assertTrue(l[0].isOn)
        assertEquals(20.1, l[1].temperatureC)
    }

    @Test
    fun scannerAddressesRoundTrip() {
        val a = LanScanner.address(IntegrationKind.ESPHOME, "192.168.1.7")
        assertEquals(IntegrationKind.ESPHOME to "192.168.1.7", LanScanner.parseAddress(a))
        assertEquals("192.168.1", LanScanner.subnetOf("192.168.1.42"))
    }
}
