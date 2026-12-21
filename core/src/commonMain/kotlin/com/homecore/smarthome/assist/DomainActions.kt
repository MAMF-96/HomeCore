package com.homecore.smarthome.assist

/** What "on", "off", "open" and "close" mean for each domain, shared by the conversation agent and the automation drafter. */
object DomainActions {
    enum class Verb { ON, OFF, TOGGLE, OPEN, CLOSE }

    /** The `domain.service` for [verb] on an entity of [domain], or null when it means nothing there. */
    fun service(domain: String, verb: Verb): String? = when (verb) {
        Verb.ON -> when (domain) {
            "cover" -> "open_cover"; "valve" -> "open_valve"; "lock" -> "lock"
            "scene", "script" -> "turn_on"; "button", "input_button" -> "press"; "automation" -> "trigger"
            "vacuum" -> "start"; "lawn_mower" -> "start_mowing"
            "light", "switch", "fan", "input_boolean", "media_player", "climate", "humidifier", "siren", "water_heater" -> "turn_on"
            else -> null
        }
        Verb.OFF -> when (domain) {
            "cover" -> "close_cover"; "valve" -> "close_valve"; "lock" -> "unlock"
            "vacuum" -> "return_to_base"; "lawn_mower" -> "dock"; "automation" -> "turn_off"
            "light", "switch", "fan", "input_boolean", "media_player", "climate", "humidifier", "siren", "water_heater" -> "turn_off"
            else -> null
        }
        Verb.TOGGLE -> when (domain) {
            "cover" -> "toggle"; "light", "switch", "fan", "input_boolean", "media_player", "climate", "humidifier", "siren", "automation" -> "toggle"
            else -> null
        }
        Verb.OPEN -> when (domain) {
            "cover" -> "open_cover"; "valve" -> "open_valve"; "lock" -> "unlock"
            else -> service(domain, Verb.ON)
        }
        Verb.CLOSE -> when (domain) {
            "cover" -> "close_cover"; "valve" -> "close_valve"; "lock" -> "lock"
            else -> service(domain, Verb.OFF)
        }
    }

    /** True when [verb] on [domain] makes things less secure (unlocking, opening a garage); used for confirmations. */
    fun isUnsafe(domain: String, verb: Verb): Boolean =
        (domain == "lock" && (verb == Verb.OFF || verb == Verb.OPEN || verb == Verb.TOGGLE)) || domain == "alarm_control_panel"
}
