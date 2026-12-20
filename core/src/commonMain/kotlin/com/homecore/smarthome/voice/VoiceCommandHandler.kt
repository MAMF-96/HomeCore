package com.homecore.smarthome.voice

import com.homecore.smarthome.model.AcMode
import com.homecore.smarthome.model.DeviceCommand
import com.homecore.smarthome.model.DeviceType
import com.homecore.smarthome.model.RoomId
import com.homecore.smarthome.model.SmartDevice
import com.homecore.smarthome.model.smartHomeOnly
import com.homecore.smarthome.model.SmartScene
import com.homecore.smarthome.repository.SmartHomeRepository

sealed interface VoiceIntent {
    data class Control(val commands: List<DeviceCommand>, val targets: List<SmartDevice>) : VoiceIntent
    data class RunScene(val scene: SmartScene) : VoiceIntent
    data class Query(val devices: List<SmartDevice>) : VoiceIntent
    data class Unknown(val reason: String) : VoiceIntent
}

data class VoiceResult(val success: Boolean, val message: String, val intent: VoiceIntent)

/**
 * Rule-based bilingual (English / Arabic, incl. Gulf & Levantine verbs) command parser.
 * Deterministic and offline, so it runs identically on Android, iOS and Desktop and can be fed
 * from the mic, the text palette, Siri/App Actions free-text, or webhook payloads.
 */
class VoiceCommandHandler {

    suspend fun execute(text: String, repository: SmartHomeRepository, arabic: Boolean): VoiceResult {
        val intent = parse(text, repository.devices.value.smartHomeOnly(), repository.scenes.value)
        return when (intent) {
            is VoiceIntent.Unknown -> VoiceResult(false, if (arabic) "لم أفهم الأمر: \"$text\"" else "Sorry, I didn't understand \"$text\"", intent)
            is VoiceIntent.RunScene -> repository.runScene(intent.scene.id).fold(
                { VoiceResult(true, (if (arabic) "تم تشغيل مشهد " else "Scene activated: ") + intent.scene.displayName(arabic), intent) },
                { VoiceResult(false, it.message ?: "Error", intent) },
            )
            is VoiceIntent.Query -> VoiceResult(true, intent.devices.joinToString("\n") { describe(it, arabic) }, intent)
            is VoiceIntent.Control -> {
                val failures = intent.commands.mapNotNull { cmd -> repository.sendCommand(cmd).exceptionOrNull()?.message }
                if (failures.isEmpty()) VoiceResult(true, summarize(intent, arabic), intent)
                else VoiceResult(false, failures.distinct().joinToString("; "), intent)
            }
        }
    }

    fun parse(raw: String, devices: List<SmartDevice>, scenes: List<SmartScene>): VoiceIntent {
        val text = normalize(raw)
        if (text.isBlank()) return VoiceIntent.Unknown("empty")
        val words = text.split(' ').filter { it.isNotBlank() }

        // 1) Scenes
        SCENE_KEYWORDS.entries.firstOrNull { (_, keys) -> keys.any { text.has(it) } }?.let { (id, _) ->
            scenes.firstOrNull { it.id == id }?.let { return VoiceIntent.RunScene(it) }
        }
        scenes.firstOrNull { text.has(normalize(it.name)) || text.has(normalize(it.nameAr)) }
            ?.let { return VoiceIntent.RunScene(it) }

        val number = NUMBER.find(text)?.value?.toIntOrNull()
        val power = detectPower(words, text)
        val acMode = AC_MODE_WORDS.entries.firstOrNull { (_, keys) -> keys.any { text.has(it) } }?.key
        val wantsTemperature = TEMP_WORDS.any { text.has(it) }
        val wantsBrightness = BRIGHTNESS_WORDS.any { text.has(it) } || text.contains('%')
        val everything = ALL_WORDS.any { text.has(it) }

        // 2) Resolve type + room
        var type = TYPE_WORDS.entries.firstOrNull { (_, keys) -> keys.any { text.has(it) } }?.key
        if (type == null && acMode != null) type = DeviceType.AC
        if (type == null && wantsBrightness && number != null) type = DeviceType.LIGHT
        val room = ROOM_WORDS.entries.firstOrNull { (_, keys) -> keys.any { text.has(it) } }?.key

        // Exact device name match wins (e.g. "kettle", "tv", "coffee maker").
        val byName = devices.filter { d ->
            DEVICE_ALIASES[d.id]?.any { text.has(it) } == true ||
                text.has(normalize(d.name)) || text.has(normalize(d.nameAr))
        }

        val isQuestion = QUERY_WORDS.any { text.has(it) } && power == null && number == null

        var targets = when {
            byName.isNotEmpty() -> byName
            everything && type == null -> devices.filter { it.isControllable }
            else -> devices.filter { d -> (type == null || d.type == type) && (room == null || d.room == room) }
                .takeIf { type != null || room != null } ?: emptyList()
        }

        if (isQuestion) {
            val sensors = targets.filter { it.type == DeviceType.SENSOR || it.type == DeviceType.AC }
                .ifEmpty { devices.filter { it.type == DeviceType.SENSOR && (room == null || it.room == room) } }
            return if (sensors.isEmpty()) VoiceIntent.Unknown("no sensor") else VoiceIntent.Query(sensors)
        }

        // "set the temperature to 22" with no explicit AC → ACs in room (or all ACs).
        if (targets.isEmpty() && wantsTemperature && number != null) {
            targets = devices.filter { it.type == DeviceType.AC && (room == null || it.room == room) }
        }
        targets = targets.filter { it.isControllable }
        if (targets.isEmpty()) return VoiceIntent.Unknown("no device")

        // If several types matched only via room, prefer the type implied by the parameter.
        if (number != null && type == null && byName.isEmpty()) {
            val preferred = if (wantsBrightness) DeviceType.LIGHT else if (wantsTemperature || number in 16..30) DeviceType.AC else null
            if (preferred != null) targets.filter { it.type == preferred }.takeIf { it.isNotEmpty() }?.let { targets = it }
        }

        val commands = targets.mapNotNull { d ->
            when (d.type) {
                DeviceType.LIGHT -> {
                    val brightness = if (number != null && number in 0..100) number else null
                    when {
                        brightness != null -> DeviceCommand(d.id, isOn = brightness > 0, brightness = brightness)
                        DIM_WORDS.any { text.has(it) } -> DeviceCommand(d.id, isOn = true, brightness = ((d.brightness ?: 50) - 25).coerceAtLeast(5))
                        BRIGHTEN_WORDS.any { text.has(it) } -> DeviceCommand(d.id, isOn = true, brightness = ((d.brightness ?: 50) + 25).coerceAtMost(100))
                        power != null -> DeviceCommand(d.id, isOn = power)
                        else -> null
                    }
                }
                DeviceType.AC -> {
                    val temp = number?.takeIf { it in 10..40 }
                    if (temp == null && acMode == null && power == null) null
                    else DeviceCommand(d.id, isOn = power ?: true, targetTempC = temp, acMode = acMode)
                }
                DeviceType.SWITCH -> power?.let { DeviceCommand(d.id, isOn = it) }
                DeviceType.SENSOR, DeviceType.CAMERA -> null
            }
        }
        if (commands.isEmpty()) return VoiceIntent.Unknown("no action")
        return VoiceIntent.Control(commands, targets.filter { t -> commands.any { it.deviceId == t.id } })
    }

    private fun detectPower(words: List<String>, text: String): Boolean? {
        val off = OFF_WORDS.any { text.has(it) }
        val on = ON_WORDS.any { text.has(it) }
        return when {
            off -> false
            on -> true
            else -> null
        }
    }

    private fun summarize(intent: VoiceIntent.Control, arabic: Boolean): String {
        val names = intent.targets.joinToString(if (arabic) "، " else ", ") { it.displayName(arabic) }
        val c = intent.commands.first()
        val action = when {
            c.targetTempC != null -> if (arabic) "على ${c.targetTempC}°" else "to ${c.targetTempC}°C"
            c.acMode != null -> if (arabic) "وضع ${c.acMode.name}" else "mode ${c.acMode.name.lowercase()}"
            c.brightness != null -> if (arabic) "سطوع ${c.brightness}%" else "brightness ${c.brightness}%"
            c.isOn == true -> if (arabic) "تشغيل" else "on"
            else -> if (arabic) "إيقاف" else "off"
        }
        return if (arabic) "تم: $names ← $action" else "Done: $names → $action"
    }

    private fun describe(d: SmartDevice, arabic: Boolean): String = when (d.type) {
        DeviceType.SENSOR -> if (arabic) "${d.nameAr}: ${d.temperatureC}° · رطوبة ${d.humidityPercent}%"
        else "${d.name}: ${d.temperatureC}°C · ${d.humidityPercent}% humidity"
        DeviceType.AC -> if (arabic) "${d.nameAr}: الغرفة ${d.ambientTempC}° · الهدف ${d.targetTempC}°"
        else "${d.name}: room ${d.ambientTempC}°C · target ${d.targetTempC}°C"
        else -> d.displayName(arabic)
    }

    companion object {
        /** Whole-word / whole-phrase match on normalized text. */
        private fun String.has(phrase: String) = phrase.isNotEmpty() && " $this ".contains(" $phrase ")

        private val NUMBER = Regex("\\d{1,3}")

        fun normalize(input: String): String {
            val sb = StringBuilder()
            for (ch in input.lowercase()) {
                val c = when (ch) {
                    in '\u0660'..'\u0669' -> '0' + (ch - '\u0660')   // Arabic-Indic digits
                    in '\u06F0'..'\u06F9' -> '0' + (ch - '\u06F0')   // Persian digits
                    'أ', 'إ', 'آ', 'ٱ' -> 'ا'
                    'ة' -> 'ه'
                    'ى' -> 'ي'
                    'ؤ' -> 'و'
                    'ئ' -> 'ي'
                    '٪' -> '%'
                    else -> ch
                }
                if (c in '\u064B'..'\u0652' || c == 'ـ') continue   // tashkeel + tatweel
                sb.append(if (c.isLetterOrDigit() || c == '%') c else ' ')
            }
            return sb.toString().replace(Regex("\\s+"), " ").trim()
                // detach Arabic definite article / prepositions so "بالصاله", "للمطبخ" still match
                .split(' ').joinToString(" ") { w ->
                    when {
                        w.length > 4 && (w.startsWith("بال") || w.startsWith("وال") || w.startsWith("فال")) -> w.substring(1)
                        w.length > 3 && w.startsWith("لل") -> "ال" + w.substring(2)
                        else -> w
                    }
                }
        }

        private val ON_WORDS = listOf("turn on", "switch on", "on", "start", "enable", "activate", "open",
            "شغل", "شغلي", "ولع", "افتح", "فتح", "تشغيل", "شعل")
        private val OFF_WORDS = listOf("turn off", "switch off", "off", "stop", "disable", "shut", "kill", "close",
            "طفي", "اطفي", "اطفئ", "سكر", "وقف", "اقفل", "اغلق", "ايقاف", "طفيه", "بطل")
        private val ALL_WORDS = listOf("everything", "all devices", "all", "الكل", "كل شي", "كل الاجهزه", "كلها")
        private val QUERY_WORDS = listOf("what", "how", "temperature in", "humidity", "status", "كم", "شو", "ايش", "وش", "الرطوبه", "درجه الحراره")
        private val TEMP_WORDS = listOf("temperature", "degrees", "degree", "temp", "حراره", "درجه", "درجات")
        private val BRIGHTNESS_WORDS = listOf("brightness", "bright", "percent", "dim", "سطوع", "اضاءه", "خفف", "نسبه")
        private val DIM_WORDS = listOf("dim", "darker", "lower light", "خفف", "وطي")
        private val BRIGHTEN_WORDS = listOf("brighter", "brighten", "زود الاضاءه", "علي الاضاءه")

        private val TYPE_WORDS: Map<DeviceType, List<String>> = linkedMapOf(
            DeviceType.AC to listOf("air conditioner", "aircon", "ac", "a c", "cooling", "مكيف", "المكيف", "تكييف", "التكييف"),
            DeviceType.LIGHT to listOf("light", "lights", "lamp", "bulb", "نور", "النور", "انوار", "الانوار", "ضوء", "الضوء", "لمبه", "اللمبه", "اباجوره", "الاباجوره"),
            DeviceType.SWITCH to listOf("plug", "socket", "outlet", "switch", "فيشه", "الفيشه", "مقبس", "بريزه", "مفتاح"),
            DeviceType.SENSOR to listOf("sensor", "حساس", "الحساس"),
        )
        private val ROOM_WORDS: Map<RoomId, List<String>> = linkedMapOf(
            RoomId.LIVING_ROOM to listOf("living room", "living", "lounge", "salon", "hall", "صاله", "الصاله", "صالون", "الصالون", "المعيشه", "الريسبشن"),
            RoomId.BEDROOM to listOf("bedroom", "bed room", "غرفه النوم", "غرفة النوم", "النوم", "الغرفه"),
            RoomId.KITCHEN to listOf("kitchen", "مطبخ", "المطبخ"),
        )
        private val AC_MODE_WORDS: Map<AcMode, List<String>> = linkedMapOf(
            AcMode.COOL to listOf("cool", "cooling", "cold", "تبريد", "بارد"),
            AcMode.HEAT to listOf("heat", "heating", "warm", "تدفئه", "دافي", "حار"),
            AcMode.FAN to listOf("fan", "fan only", "مروحه", "هواء"),
            AcMode.AUTO to listOf("auto", "automatic", "تلقائي", "اوتو", "اوتوماتيك"),
        )
        private val SCENE_KEYWORDS: Map<String, List<String>> = linkedMapOf(
            "good_morning" to listOf("good morning", "morning scene", "صباح الخير", "وضع الصباح"),
            "movie_night" to listOf("movie night", "movie mode", "cinema", "ليله فيلم", "وضع السينما", "سينما"),
            "away_mode" to listOf("away mode", "i am leaving", "i'm leaving", "leaving home", "وضع الخروج", "طالع", "خارج البيت"),
            "good_night" to listOf("good night", "goodnight", "bedtime", "تصبح علي خير", "وضع النوم", "تصبحون علي خير"),
        )
        private val DEVICE_ALIASES: Map<String, List<String>> = mapOf(
            "plug_tv" to listOf("tv", "television", "تلفزيون", "التلفزيون", "تلفاز", "التلفاز", "الشاشه"),
            "plug_kettle" to listOf("kettle", "غلايه", "الغلايه", "كتل"),
            "plug_coffee" to listOf("coffee", "قهوه", "القهوه"),
        )
    }
}
