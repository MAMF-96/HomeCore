package com.homecore.smarthome.repository

import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.AutomationRule
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.Protocol
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.SmartScene
import com.homecore.smarthome.model.AutomationAction
import com.homecore.smarthome.model.AutomationCondition
import com.homecore.smarthome.model.AutomationTrigger
import com.homecore.smarthome.model.Metric

object SeedData {
    val devices = listOf(
        SmartDevice("light_living", "Living Room Light", "نور الصالة", RoomId.LIVING_ROOM, DeviceType.LIGHT,
            isOn = true, protocol = Protocol.WIFI, ipAddress = "192.168.1.41", brightness = 72, colorTempKelvin = 3200, rgbHex = "#FFD8A8"),
        SmartDevice("ac_living", "Living Room AC", "مكيف الصالة", RoomId.LIVING_ROOM, DeviceType.AC,
            isOn = true, protocol = Protocol.LAN, ipAddress = "192.168.1.42", targetTempC = 23, ambientTempC = 26.4, acMode = AcMode.COOL),
        SmartDevice("plug_tv", "TV Plug", "فيشة التلفزيون", RoomId.LIVING_ROOM, DeviceType.SWITCH,
            isOn = true, protocol = Protocol.MQTT, ipAddress = "192.168.1.43", powerWatts = 86.0),
        SmartDevice("sensor_living", "Living Room Climate", "حساس الصالة", RoomId.LIVING_ROOM, DeviceType.SENSOR,
            protocol = Protocol.MQTT, ipAddress = "192.168.1.44", temperatureC = 25.8, humidityPercent = 48, batteryPercent = 91),
        SmartDevice("light_bedroom", "Bedroom Lamp", "أباجورة غرفة النوم", RoomId.BEDROOM, DeviceType.LIGHT,
            isOn = false, protocol = Protocol.MATTER, ipAddress = "192.168.1.51", brightness = 35, colorTempKelvin = 2700, rgbHex = "#FFB36B"),
        SmartDevice("ac_bedroom", "Bedroom AC", "مكيف غرفة النوم", RoomId.BEDROOM, DeviceType.AC,
            isOn = false, protocol = Protocol.LAN, ipAddress = "192.168.1.52", targetTempC = 22, ambientTempC = 27.1, acMode = AcMode.AUTO),
        SmartDevice("sensor_bedroom", "Bedroom Sensor", "حساس غرفة النوم", RoomId.BEDROOM, DeviceType.SENSOR,
            protocol = Protocol.MQTT, ipAddress = "192.168.1.53", temperatureC = 24.3, humidityPercent = 52, batteryPercent = 67),
        SmartDevice("plug_kettle", "Kettle", "الغلاية", RoomId.KITCHEN, DeviceType.SWITCH,
            isOn = false, protocol = Protocol.MQTT, ipAddress = "192.168.1.61", powerWatts = 0.0),
        SmartDevice("light_kitchen", "Kitchen Light", "نور المطبخ", RoomId.KITCHEN, DeviceType.LIGHT,
            isOn = true, protocol = Protocol.WIFI, ipAddress = "192.168.1.62", brightness = 100, colorTempKelvin = 5000, rgbHex = "#FFFFFF"),
        SmartDevice("plug_coffee", "Coffee Maker", "ماكينة القهوة", RoomId.KITCHEN, DeviceType.SWITCH,
            isOn = false, protocol = Protocol.WIFI, ipAddress = "192.168.1.63", powerWatts = 0.0),
    )

    val scenes = listOf(
        SmartScene("good_morning", "Good Morning", "صباح الخير", "sunny", listOf(
            DeviceCommand("light_bedroom", isOn = true, brightness = 80, colorTempKelvin = 5000),
            DeviceCommand("light_kitchen", isOn = true, brightness = 100),
            DeviceCommand("plug_coffee", isOn = true),
            DeviceCommand("ac_bedroom", isOn = false),
        )),
        SmartScene("movie_night", "Movie Night", "ليلة فيلم", "movie", listOf(
            DeviceCommand("light_living", isOn = true, brightness = 15, colorTempKelvin = 2700),
            DeviceCommand("plug_tv", isOn = true),
            DeviceCommand("ac_living", isOn = true, targetTempC = 22, acMode = com.homecore.smarthome.model.AcMode.COOL),
            DeviceCommand("light_kitchen", isOn = false),
        )),
        SmartScene("away_mode", "Away Mode", "وضع الخروج", "away", listOf(
            DeviceCommand("light_living", isOn = false),
            DeviceCommand("light_bedroom", isOn = false),
            DeviceCommand("light_kitchen", isOn = false),
            DeviceCommand("ac_living", isOn = false),
            DeviceCommand("ac_bedroom", isOn = false),
            DeviceCommand("plug_tv", isOn = false),
            DeviceCommand("plug_kettle", isOn = false),
            DeviceCommand("plug_coffee", isOn = false),
        )),
        SmartScene("good_night", "Good Night", "تصبح على خير", "night", listOf(
            DeviceCommand("light_living", isOn = false),
            DeviceCommand("light_kitchen", isOn = false),
            DeviceCommand("light_bedroom", isOn = true, brightness = 5, colorTempKelvin = 2700),
            DeviceCommand("ac_bedroom", isOn = true, targetTempC = 24, acMode = com.homecore.smarthome.model.AcMode.AUTO),
        )),
    )

    val automations = listOf(
        AutomationRule(
            "auto_hot", "Cool down when hot",
            triggers = listOf(AutomationTrigger.NumericState("sensor_living", Metric.TEMPERATURE, above = 28.0)),
            conditions = listOf(AutomationCondition.State("ac_living", on = false)),
            actions = listOf(
                AutomationAction.Device(DeviceCommand("ac_living", isOn = true, targetTempC = 23, acMode = AcMode.COOL)),
                AutomationAction.Notify("Living room above 28°C — AC started"),
            ),
        ),
        AutomationRule(
            "auto_sunset", "Evening lights",
            triggers = listOf(AutomationTrigger.Time("18:30")),
            actions = listOf(AutomationAction.Device(DeviceCommand("light_living", isOn = true, brightness = 60))),
        ),
        AutomationRule(
            "auto_kettle", "Kettle safety off",
            triggers = listOf(AutomationTrigger.State("plug_kettle", on = true)),
            actions = listOf(AutomationAction.Delay(600), AutomationAction.Device(DeviceCommand("plug_kettle", isOn = false))),
            enabled = false,
        ),
        AutomationRule(
            "auto_dry", "Humidity alert",
            triggers = listOf(AutomationTrigger.NumericState("sensor_bedroom", Metric.HUMIDITY, below = 35.0)),
            conditions = listOf(AutomationCondition.TimeWindow("07:00", "23:00")),
            actions = listOf(AutomationAction.Notify("Bedroom air is dry")),
        ),
    )
}
