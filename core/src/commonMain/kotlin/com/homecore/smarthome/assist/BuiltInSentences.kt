package com.homecore.smarthome.assist

/** A group of sentence templates for one intent and language; [slots] are fixed values every match gets (`domain: lock`). */
data class IntentSentences(
    val intent: String,
    val language: String,
    val sentences: List<String>,
    val slots: Map<String, String> = emptyMap(),
)

/** Intent names (Home Assistant's, plus HomeCore's own for automation drafting and confirmation). */
object Intents {
    const val TURN_ON = "HassTurnOn"
    const val TURN_OFF = "HassTurnOff"
    const val TOGGLE = "HassToggle"
    const val LIGHT_SET = "HassLightSet"
    const val CLIMATE_SET_TEMPERATURE = "HassClimateSetTemperature"
    const val GET_STATE = "HassGetState"
    const val COVER_OPEN = "HassCoverOpen"
    const val COVER_CLOSE = "HassCoverClose"
    const val MEDIA_PAUSE = "HassMediaPause"
    const val MEDIA_UNPAUSE = "HassMediaUnpause"
    const val MEDIA_NEXT = "HassMediaNext"
    const val SET_VOLUME = "HassSetVolume"
    const val START_TIMER = "HassStartTimer"
    const val CANCEL_TIMER = "HassCancelTimer"
    const val LIST_ADD = "HassListAddItem"
    const val SHOPPING_LIST_ADD = "HassShoppingListAddItem"
    const val NEVERMIND = "HassNevermind"
    const val CREATE_AUTOMATION = "HomeCoreCreateAutomation"
}

/**
 * The built-in sentences, English and Arabic (normalised spelling is not required: templates are normalised too).
 * Arabic covers Modern Standard plus common Gulf, Levantine and Egyptian verbs.
 */
object BuiltInSentences {
    /** Domain words a `{domain}` slot accepts. Keys are normalised. */
    val DOMAIN_WORDS: Map<String, String> = buildMap {
        fun add(domain: String, vararg words: String) = words.forEach { put(TextNormalizer.normalize(it), domain) }
        add("light", "light", "lights", "lamp", "lamps", "lighting", "ضوء", "اضواء", "الضوء", "الاضواء", "نور", "انوار", "النور", "الانوار", "لمبه", "اللمبه", "الإضاءة", "اضاءه")
        add("switch", "switch", "switches", "plug", "plugs", "socket", "sockets", "مفتاح", "المفتاح", "فيش", "الفيش", "بريزه")
        add("fan", "fan", "fans", "مروحه", "المروحه", "مراوح", "المراوح")
        add("cover", "blind", "blinds", "curtain", "curtains", "shade", "shades", "shutter", "shutters", "cover", "covers", "ستاره", "الستاره", "ستائر", "الستائر", "برادي", "شيش", "الشيش")
        add("climate", "ac", "air conditioner", "air conditioning", "heater", "heating", "thermostat", "مكيف", "المكيف", "التكييف", "تكييف", "الدفايه", "دفايه", "المدفاه")
        add("media_player", "tv", "television", "speaker", "speakers", "music", "media", "تلفزيون", "التلفزيون", "التلفاز", "سماعه", "السماعه", "الموسيقى", "موسيقى", "الاغاني")
        add("lock", "lock", "locks", "قفل", "القفل", "اقفال")
        add("vacuum", "vacuum", "robot", "vacuum cleaner", "مكنسه", "المكنسه")
        add("switch", "outlet", "outlets")
        add("humidifier", "humidifier", "مرطب", "المرطب")
        add("water_heater", "water heater", "boiler", "سخان", "السخان")
        add("valve", "valve", "valves", "محبس", "المحبس")
    }

    /** Colour words → RGB. */
    val COLORS: Map<String, List<Int>> = buildMap {
        fun add(rgb: List<Int>, vararg words: String) = words.forEach { put(TextNormalizer.normalize(it), rgb) }
        add(listOf(255, 0, 0), "red", "أحمر", "احمر", "الأحمر", "حمراء")
        add(listOf(0, 255, 0), "green", "أخضر", "الأخضر", "خضراء")
        add(listOf(0, 0, 255), "blue", "أزرق", "الأزرق", "زرقاء")
        add(listOf(255, 255, 0), "yellow", "أصفر", "الأصفر", "صفراء")
        add(listOf(255, 255, 255), "white", "أبيض", "الأبيض", "بيضاء")
        add(listOf(255, 165, 0), "orange", "برتقالي", "البرتقالي")
        add(listOf(128, 0, 128), "purple", "violet", "بنفسجي", "البنفسجي", "موف")
        add(listOf(255, 105, 180), "pink", "وردي", "الوردي", "بمبي")
        add(listOf(0, 255, 255), "cyan", "سماوي", "السماوي")
        add(listOf(255, 180, 107), "warm white", "warm", "دافئ", "اصفر دافئ")
    }

    /** State words for "is the door locked?" → the HA state they mean. */
    val STATE_WORDS: Map<String, String> = buildMap {
        fun add(state: String, vararg words: String) = words.forEach { put(TextNormalizer.normalize(it), state) }
        add("on", "on", "شغال", "مشغل", "مضاء", "مفتوح النور", "يعمل", "منور")
        add("off", "off", "مطفي", "مطفأ", "مطفئ", "طافي")
        add("open", "open", "opened", "مفتوح", "مفتوحه")
        add("closed", "closed", "shut", "مغلق", "مغلقه", "مسكر", "مسكره", "مقفول")
        add("locked", "locked", "مقفل", "مقفله", "مقفول بالقفل")
        add("unlocked", "unlocked", "غير مقفل", "مش مقفل", "مفتوح القفل")
        add("home", "home", "at home", "في البيت", "بالبيت", "موجود")
        add("not_home", "away", "out", "خارج البيت", "برا")
        add("playing", "playing", "يشغل", "شغال صوت")
        add("cleaning", "cleaning", "ينظف")
    }

    private val EN_RULES = mapOf(
        "the" to "the|my|our",
        "in_area" to "(in|on|at) [the] {area}",
        "percent" to "percent|per cent|%",
    )

    private val AR_RULES = mapOf(
        "in_area" to "(في|ب|بال|عند) {area}",
        "to" to "على|الى|ل|لـ|ع",
    )

    val SENTENCES: List<IntentSentences> = listOf(
        // ----------------------------------------------------------------------------------------- English
        IntentSentences(Intents.TURN_ON, "en", listOf(
            "(turn|switch|power) on [<the>] {name}", "(turn|switch|power) [<the>] {name} on",
            "(turn|switch) on [<the>] [all] [<the>] {domain} <in_area>", "(turn|switch) on [<the>] {area} {domain}",
            "(turn|switch) [<the>] {area} {domain} on", "(turn|switch) on [all] [<the>] {domain}",
            "(activate|run|start|enable|execute|trigger) [<the>] {name} [scene|script|automation]",
        )),
        IntentSentences(Intents.TURN_OFF, "en", listOf(
            "(turn|switch|power) off [<the>] {name}", "(turn|switch|power) [<the>] {name} off",
            "(turn|switch) off [<the>] [all] [<the>] {domain} <in_area>", "(turn|switch) off [<the>] {area} {domain}",
            "(turn|switch) [<the>] {area} {domain} off", "(turn|switch) off [all] [<the>] {domain}",
            "(disable|deactivate) [<the>] {name}",
        )),
        IntentSentences(Intents.TOGGLE, "en", listOf("toggle [<the>] {name}", "toggle [<the>] {area} {domain}")),
        IntentSentences(Intents.LIGHT_SET, "en", listOf(
            "(set|dim|brighten|turn) [<the>] {name} [brightness] to {brightness} [<percent>]",
            "(set|dim|brighten) [<the>] {area} [lights|light] to {brightness} [<percent>]",
            "(set|change) [<the>] brightness of [<the>] {name} to {brightness} [<percent>]",
            "(set|dim|brighten) [<the>] lights <in_area> to {brightness} [<percent>]",
            "(set|make|turn|change) [<the>] {name} [color] [to] {color}",
            "(set|make|turn|change) [<the>] {area} lights [color] [to] {color}",
            "(set|change) [<the>] color of [<the>] {name} to {color}",
        )),
        IntentSentences(Intents.CLIMATE_SET_TEMPERATURE, "en", listOf(
            "set [<the>] (temperature|thermostat|heat|heating|ac|air conditioning) [<in_area>] to {temperature} [degrees|degree|°]",
            "set [<the>] {area} (temperature|thermostat|ac) to {temperature} [degrees|degree]",
            "set [<the>] {name} to {temperature} (degrees|degree|°)",
            "(make|set) it {temperature} degrees [<in_area>]",
        )),
        IntentSentences(Intents.GET_STATE, "en", listOf(
            "(is|are) [<the>] {name} {state}", "(is|are) [<the>] {name} (still) {state}",
            "(what is|whats|what's) [<the>] (state|status) of [<the>] {name}", "(what is|whats) [<the>] {name}",
            "(what is|whats|how) [<the>] (temperature|warm|hot|cold) [is it] <in_area>",
            "(what is|whats) [<the>] {area} temperature", "(is|are) [any|all] [<the>] {domain} <in_area> {state}",
            "(which|what) {domain} (is|are) {state}", "(are|is) [any|all] [<the>] {domain} {state}",
        )),
        IntentSentences(Intents.COVER_OPEN, "en", listOf("(open|raise|lift) [<the>] {name}", "unlock [<the>] {name}", "(open|raise) [<the>] {area} {domain}", "(open|raise) [<the>] {domain} <in_area>")),
        IntentSentences(Intents.COVER_CLOSE, "en", listOf("(close|lower|shut) [<the>] {name}", "lock [<the>] {name}", "(close|lower|shut) [<the>] {area} {domain}", "(close|lower|shut) [<the>] {domain} <in_area>")),
        IntentSentences(Intents.MEDIA_PAUSE, "en", listOf("pause [<the>] {name}", "pause [<the>] (music|media|tv|playback|song)", "pause")),
        IntentSentences(Intents.MEDIA_UNPAUSE, "en", listOf("(resume|unpause|continue) [<the>] {name}", "(resume|unpause|continue) [<the>] (music|media|tv|playback|song)", "(resume|unpause)")),
        IntentSentences(Intents.MEDIA_NEXT, "en", listOf("(next|skip) [track|song] [on [<the>] {name}]", "(play|skip to) [<the>] next (track|song) [on [<the>] {name}]")),
        IntentSentences(Intents.SET_VOLUME, "en", listOf(
            "set [<the>] volume [of [<the>] {name}] to {volume} [<percent>]", "set [<the>] {name} volume to {volume} [<percent>]",
            "(turn|change) [<the>] volume [on [<the>] {name}] to {volume} [<percent>]",
        )),
        IntentSentences(Intents.START_TIMER, "en", listOf(
            "(set|start) [a|the] timer for {minutes} (minute|minutes|min|mins)", "(set|start) [a|the] {minutes} minute timer",
            "(set|start) [a|the] timer for {seconds} (second|seconds|sec|secs)", "(set|start) [a|the] timer for {hours} (hour|hours)",
            "(set|start) [a|the] {seconds} second timer", "timer for {minutes} (minute|minutes)",
        )),
        IntentSentences(Intents.CANCEL_TIMER, "en", listOf("(cancel|stop|delete|clear) [<the>] [all] (timer|timers)")),
        IntentSentences(Intents.SHOPPING_LIST_ADD, "en", listOf("add {item} to [<the>] (shopping|grocery) list", "put {item} on [<the>] (shopping|grocery) list")),
        IntentSentences(Intents.LIST_ADD, "en", listOf("add {item} to [<the>] {list} [list]", "add {item} to [<the>] {list} (todo|to do|to-do) [list]")),
        IntentSentences(Intents.NEVERMIND, "en", listOf("(nevermind|never mind|cancel|forget it)")),
        IntentSentences(Intents.CREATE_AUTOMATION, "en", listOf(
            "(create|make|add|build) [an|a|new] automation [that|to|which|for] {text}", "automate {text}", "automation {text}",
        )),
        // A sentence that starts like a rule ("when the door opens ... turn on ...") is drafted too.
        IntentSentences(Intents.CREATE_AUTOMATION, "en", listOf("(when|whenever|once) {text}"), mapOf("lead" to "when")),
        IntentSentences(Intents.CREATE_AUTOMATION, "en", listOf("every day at {text}"), mapOf("lead" to "at")),
        // ----------------------------------------------------------------------------------------- Arabic
        IntentSentences(Intents.TURN_ON, "ar", listOf(
            "(شغل|شغلي|ولع|ولعي|اشعل|اشعلي|نور|نوري|فعل|فعلي|ضوي|قوم) {name}",
            "(شغل|شغلي|ولع|ولعي|اشعل|نور|ضوي) [كل] {domain} [<in_area>]",
            "(شغل|شغلي|ولع|اشعل|ضوي) [كل] {domain} {area}",
            "(شغل|نفذ|فعل) (مشهد|سكربت|المشهد|السكربت) {name}",
        )),
        IntentSentences(Intents.TURN_OFF, "ar", listOf(
            "(اطفي|اطفئ|طفي|اطفيء|طف|اطفى|وقف|وقفي|عطل|بطل) {name}",
            "(اطفي|اطفئ|طفي|طف|اطفى|وقف) [كل] {domain} [<in_area>]",
            "(اطفي|اطفئ|طفي|طف|اطفى|وقف) [كل] {domain} {area}",
        )),
        IntentSentences(Intents.TOGGLE, "ar", listOf("(بدل|عكس|غير حاله) {name}")),
        IntentSentences(Intents.LIGHT_SET, "ar", listOf(
            "(اضبط|خلي|حط|غير|اجعل|خفف|زود|ارفع) [اضاءه|سطوع|درجه اضاءه] {name} [<to>] {brightness} [%|بالميه|في الميه|بالمئه]",
            "(اضبط|خلي|حط|اجعل|خفف) {domain} [<in_area>] [<to>] {brightness} [%|بالميه|في الميه|بالمئه]",
            "(اضبط|خلي|حط|اجعل|خفف) {domain} {area} [<to>] {brightness} [%|بالميه|في الميه|بالمئه]",
            "(اضبط|خلي|حط|غير|اجعل|لون) [لون] {name} [<to>] [لون|باللون|اللون] {color}",
            "(خلي|غير|اجعل|لون) [لون] {domain} {area} [<to>] [لون|باللون|اللون] {color}",
        )),
        IntentSentences(Intents.CLIMATE_SET_TEMPERATURE, "ar", listOf(
            "(اضبط|خلي|حط|غير|اجعل) [درجه] [حراره|الحراره|التكييف|المكيف] [<in_area>] [<to>] {temperature} [درجه|درجات|مئويه]",
            "(اضبط|خلي|حط|غير|اجعل) [درجه] (حراره|الحراره) {area} [<to>] {temperature} [درجه|درجات|مئويه]",
            "(اضبط|خلي|حط|غير|اجعل) {name} [<to>] {temperature} (درجه|درجات|مئويه)",
        )),
        IntentSentences(Intents.GET_STATE, "ar", listOf(
            "(هل|ه) {name} {state}", "{name} {state}", "(ما|ايش|شو|وش|ايه) (حاله|وضع) {name}", "حاله {name}",
            "(كم|ما|ايش|شو|وش|ايه) [هي] [درجه] (حراره|الحراره) [<in_area>]", "(كم|ما|ايش|شو|وش) [هي] [درجه] حراره {area}",
            "(هل|ه) [في|يوجد] {domain} {state} [<in_area>]",
        )),
        IntentSentences(Intents.COVER_OPEN, "ar", listOf("(افتح|افتحي|ارفع|ارفعي) {name}", "(افتح|فك) قفل {name}", "(افتح|ارفع|شغل) {domain} [<in_area>]", "(افتح|ارفع|شغل) {domain} {area}")),
        IntentSentences(Intents.COVER_CLOSE, "ar", listOf("(اغلق|اغلقي|سكر|سكري|نزل|نزلي|اقفل|اقفلي|قفل) {name}", "(اغلق|سكر|نزل|طفي|اطفي) {domain} [<in_area>]", "(اغلق|سكر|نزل|طفي|اطفي) {domain} {area}")),
        IntentSentences(Intents.MEDIA_PAUSE, "ar", listOf("(ايقاف مؤقت|وقف مؤقتا|وقف مؤقت|اوقف مؤقتا) [{name}]", "(وقف|اوقف) (الموسيقى|الاغنيه|التشغيل)")),
        IntentSentences(Intents.MEDIA_UNPAUSE, "ar", listOf("(كمل|استانف|تابع|كملي) [تشغيل] [{name}]", "(كمل|استانف|تابع) (الموسيقى|الاغنيه|التشغيل)")),
        IntentSentences(Intents.MEDIA_NEXT, "ar", listOf("(الاغنيه التاليه|التالي|اللي بعدها|بعدها|المقطع التالي|شغل التالي) [في|على] [{name}]")),
        IntentSentences(Intents.SET_VOLUME, "ar", listOf(
            "(اضبط|خلي|حط|غير|اجعل) [مستوى] الصوت [في|على|ل] [{name}] [<to>] {volume} [%|بالميه|في الميه]",
            "(اضبط|خلي|حط|غير) صوت {name} [<to>] {volume} [%|بالميه|في الميه]",
        )),
        IntentSentences(Intents.START_TIMER, "ar", listOf(
            "(اضبط|شغل|ابدا|حط|ركب) (مؤقت|موقت|تايمر|المؤقت) [لمده|ل|على] {minutes} (دقيقه|دقايق|دقائق|دقيقتين)",
            "(اضبط|شغل|ابدا|حط) (مؤقت|موقت|تايمر) [لمده|ل|على] {seconds} (ثانيه|ثواني|ثوان)",
            "(اضبط|شغل|ابدا|حط) (مؤقت|موقت|تايمر) [لمده|ل|على] {hours} (ساعه|ساعات)",
            "(مؤقت|تايمر) {minutes} (دقيقه|دقايق|دقائق)",
        )),
        IntentSentences(Intents.CANCEL_TIMER, "ar", listOf("(الغ|الغي|الغاء|اوقف|وقف|امسح|احذف) (المؤقت|الموقت|التايمر|المؤقتات)")),
        IntentSentences(Intents.SHOPPING_LIST_ADD, "ar", listOf(
            "(اضف|ضيف|حط|زيد|سجل) {item} (الى|على|في|ل|لـ) [قائمه] (التسوق|المشتريات|الطلبات|المقاضي)",
            "(اضف|ضيف|حط|سجل) {item} (لقائمه|بقائمه) (التسوق|المشتريات|الطلبات|المقاضي)",
        )),
        IntentSentences(Intents.LIST_ADD, "ar", listOf("(اضف|ضيف|حط|سجل) {item} (الى|على|في|ل) قائمه {list}")),
        IntentSentences(Intents.NEVERMIND, "ar", listOf("(لا تهتم|انسى|انسي|الغاء|خلاص|ولا شي)")),
        IntentSentences(Intents.CREATE_AUTOMATION, "ar", listOf(
            "(انشئ|اعمل|سوي|اضف|انشاء) [اتمته|تلقائيه|اتمتة|قاعده] [جديده] {text}", "(اتمته|اتمتة|قاعده) {text}",
        )),
        IntentSentences(Intents.CREATE_AUTOMATION, "ar", listOf("(عندما|عند|لما|حين|اذا|كلما) {text}"), mapOf("lead" to "عندما")),
    )

    fun rules(language: String): Map<String, String> = if (language == "ar") AR_RULES else EN_RULES

    /** "Yes" in either language, for confirmations. */
    val YES: Set<String> = setOf("yes", "yeah", "yep", "sure", "confirm", "do it", "ok", "okay", "go ahead", "نعم", "ايوه", "ايوا", "اي", "اكيد", "اكد", "تمام", "موافق", "ماشي", "يلا", "اه")
        .map { TextNormalizer.normalize(it) }.toSet()

    val NO: Set<String> = setOf("no", "nope", "cancel", "stop", "لا", "لأ", "الغاء", "الغ", "بلاش").map { TextNormalizer.normalize(it) }.toSet()
}
