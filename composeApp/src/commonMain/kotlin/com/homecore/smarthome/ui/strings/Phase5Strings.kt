package com.homecore.smarthome.ui.strings

/**
 * Strings of Assist, the alarm panel, the new tile features, plugins and suggestions (Phase 5). Same flat-table scheme
 * as [P4Strings]; a test checks that both languages have the same keys. Reach it with `LocalStrings.current.p5["key"]`.
 */
class P5Strings(private val table: Map<String, String>) {
    operator fun get(key: String): String = table[key] ?: key
    val keys: Set<String> get() = table.keys
    /** [key] with `{name}` placeholders filled from [args]. */
    fun fmt(key: String, vararg args: Pair<String, String>): String = args.fold(get(key)) { s, (k, v) -> s.replace("{$k}", v) }
}

val Strings.p5: P5Strings get() = if (this === ArStrings) ArP5 else EnP5

val EnP5 = P5Strings(mapOf(
    // sections
    "section_assist" to "Assist", "section_plugins" to "Plugins", "section_suggestions" to "Suggestions",
    // assist dialog
    "assist" to "Assist", "assist_hint" to "Ask or tell your home...", "send" to "Send", "listening" to "Listening...", "speak" to "Speak",
    "assist_welcome" to "Hi! Try \"turn on the kitchen light\", \"what is the temperature in the living room\" or \"add milk to my shopping list\".",
    "assist_failed" to "Assist could not answer: {error}", "yes" to "Yes", "no" to "No", "open_in_editor" to "Open in the automation editor",
    "draft_ready" to "An automation draft is ready. Review it before saving.", "voice_unavailable" to "Speech input is not available on this device; type instead.",
    "speak_replies" to "Read answers aloud", "you" to "You",
    "examples" to "Try", "ex_1" to "Turn on the living room lights", "ex_2" to "Set the bedroom to 22 degrees", "ex_3" to "Add milk to my shopping list",
    "ex_4" to "When the front door opens after sunset turn on the hall light",
    // assist settings
    "assist_settings" to "Assist settings", "default_language" to "Default language", "lang_en" to "English", "lang_ar" to "Arabic",
    "exposure" to "Entities Assist may control", "exposure_note" to "Assist only acts on exposed entities. Locks, garage doors and gates ask for a spoken yes; alarm panels are never disarmed by voice.",
    "exposed" to "Exposed", "needs_confirmation" to "asks first", "speech_services" to "Speech services (Wyoming)",
    "stt" to "Speech to text (Whisper)", "tts" to "Text to speech (Piper)", "host" to "Host", "port" to "Port", "voice" to "Voice (optional)",
    "wyoming_note" to "Only an admin can point Assist at a speech service. Audio goes to this host on your network only.",
    "save" to "Save", "saved" to "Saved", "remove" to "Remove", "admin_only" to "Admin access is needed to change this.", "search" to "Search entities",
    // alarm
    "alarm_panel" to "Alarm panel", "code" to "Code", "clear" to "Clear", "disarm" to "Disarm", "arm_home" to "Home", "arm_away" to "Away", "arm_night" to "Night",
    "arm_vacation" to "Vacation", "arm_custom_bypass" to "Custom", "locked_out" to "Too many wrong codes. Try again later.",
    "alarm_disarmed" to "Disarmed", "alarm_armed_home" to "Armed home", "alarm_armed_away" to "Armed away", "alarm_armed_night" to "Armed night",
    "alarm_armed_vacation" to "Armed vacation", "alarm_armed_custom_bypass" to "Armed custom", "alarm_arming" to "Arming", "alarm_pending" to "Pending",
    "alarm_triggered" to "Triggered", "alarm_disarming" to "Disarming", "code_note" to "The code is checked by the hub; the app never stores it.",
    // tile features
    "open" to "Open", "close" to "Close", "stop" to "Stop", "position" to "Position", "tilt" to "Tilt", "speed" to "Speed", "oscillate" to "Oscillate",
    "start" to "Start", "pause" to "Pause", "return_home" to "Dock", "locate" to "Locate", "mow" to "Mow", "press" to "Press", "mode" to "Mode",
    "value" to "Value", "target" to "Target", "humidity" to "Humidity", "install" to "Install", "skip" to "Skip", "turn_on" to "On", "turn_off" to "Off",
    "set" to "Set", "fire" to "Ring", "lock" to "Lock", "unlock" to "Unlock",
    // plugins
    "plugins" to "Plugins", "plugin_store" to "Plugin store", "installed" to "Installed", "no_plugins" to "No plugins installed.",
    "uninstall" to "Uninstall", "enable" to "Enable", "disable" to "Disable", "enabled" to "Enabled", "signed_by" to "Signed by {name}", "unsigned" to "Unsigned (imported by an admin)",
    "update_to" to "Update to {version}", "catalog" to "Catalog", "catalog_off" to "The catalog is off. Set an index URL to browse plugins; nothing is fetched until then.",
    "catalog_url" to "Catalog index URL (https://)", "refresh_catalog" to "Refresh", "import" to "Import a plugin file", "manifest" to "plugin.yaml or JSON",
    "signature" to "Ed25519 signature (base64)", "allow_unsigned" to "Allow an unsigned plugin", "unsigned_warning" to "Only import unsigned plugins you wrote or fully trust: a plugin can add dashboards, blueprints and entities.",
    "trusted_keys" to "Trusted publishers", "add_key" to "Trust a key", "key_name" to "Publisher name", "public_key" to "Ed25519 public key (base64)", "no_keys" to "No trusted publishers.",
    "consent_title" to "Approve permissions for {name}", "consent_body" to "This plugin asks for the following. It can do only what these allow:", "consent_none" to "This plugin asks for no permissions.", "consent_approve" to "Approve and install", "consent_cancel" to "Cancel", "key_plugin_ids" to "Plugin ids this key may sign (comma separated)",
    "permissions" to "Permissions", "contents" to "Contents", "plugin_note" to "Plugins are declarative: they bundle blueprints, dashboards, cards, template sensors and REST polling. No code from a plugin runs in HomeCore.",
    "perm_blueprints" to "Blueprints", "perm_dashboards" to "Dashboards", "perm_cards" to "Card presets", "perm_template_entities" to "Template sensors",
    "perm_virtual_entities" to "Virtual entities", "perm_wyoming" to "Speech services", "perm_command_line" to "Runs commands on the server", "perm_sentences" to "Assist sentences", "perm_rest" to "Polls {host}",
    "command_line_off" to "Command-line plugins are disabled on this server.", "installed_ok" to "Plugin installed",
    // suggestions
    "suggestions" to "Suggestions", "no_suggestions" to "No suggestions yet. They appear after a few days of history.", "needs_recorder" to "Suggestions need the recorder (history).",
    "create" to "Create automation", "dismiss" to "Dismiss", "confidence" to "Confidence", "suggestions_note" to "Found on this server from your own history; nothing leaves your home.",
    "kind_routine" to "Routine", "kind_presence" to "Presence", "kind_energy" to "Energy saving",
    // repairs
    "retry" to "Retry", "disable_integration" to "Disable",
))

val ArP5 = P5Strings(mapOf(
    "section_assist" to "المساعد", "section_plugins" to "الإضافات", "section_suggestions" to "الاقتراحات",
    "assist" to "المساعد", "assist_hint" to "اسأل منزلك أو أعطه أمراً...", "send" to "إرسال", "listening" to "أستمع...", "speak" to "تحدث",
    "assist_welcome" to "مرحباً! جرّب \"شغل نور المطبخ\" أو \"كم درجة الحرارة في الصالة\" أو \"أضف حليب إلى قائمة التسوق\".",
    "assist_failed" to "تعذّر على المساعد الرد: {error}", "yes" to "نعم", "no" to "لا", "open_in_editor" to "افتح في محرر الأتمتة",
    "draft_ready" to "مسودة أتمتة جاهزة. راجعها قبل الحفظ.", "voice_unavailable" to "الإدخال الصوتي غير متاح على هذا الجهاز؛ اكتب بدلاً منه.",
    "speak_replies" to "اقرأ الردود بصوت عالٍ", "you" to "أنت",
    "examples" to "جرّب", "ex_1" to "شغل أنوار الصالة", "ex_2" to "اضبط غرفة النوم على 22 درجة", "ex_3" to "أضف حليب إلى قائمة التسوق",
    "ex_4" to "عندما يفتح الباب الأمامي بعد الغروب شغل نور الممر",
    "assist_settings" to "إعدادات المساعد", "default_language" to "اللغة الافتراضية", "lang_en" to "الإنجليزية", "lang_ar" to "العربية",
    "exposure" to "الكيانات التي يتحكم بها المساعد", "exposure_note" to "يتصرف المساعد فقط في الكيانات المكشوفة له. الأقفال وأبواب المرآب والبوابات تطلب تأكيداً بـ\"نعم\"، ولا يُلغى تسليح الإنذار بالصوت أبداً.",
    "exposed" to "مكشوف", "needs_confirmation" to "يطلب تأكيداً", "speech_services" to "خدمات الكلام (Wyoming)",
    "stt" to "تحويل الكلام إلى نص (Whisper)", "tts" to "تحويل النص إلى كلام (Piper)", "host" to "المضيف", "port" to "المنفذ", "voice" to "الصوت (اختياري)",
    "wyoming_note" to "المسؤول وحده يحدد خدمة الكلام. يذهب الصوت إلى هذا المضيف في شبكتك فقط.",
    "save" to "حفظ", "saved" to "تم الحفظ", "remove" to "إزالة", "admin_only" to "تحتاج صلاحية المسؤول لتغيير هذا.", "search" to "ابحث في الكيانات",
    "alarm_panel" to "لوحة الإنذار", "code" to "الرمز", "clear" to "مسح", "disarm" to "إلغاء التسليح", "arm_home" to "المنزل", "arm_away" to "خارج المنزل", "arm_night" to "ليلي",
    "arm_vacation" to "إجازة", "arm_custom_bypass" to "مخصص", "locked_out" to "رموز خاطئة كثيرة. حاول لاحقاً.",
    "alarm_disarmed" to "غير مسلّح", "alarm_armed_home" to "مسلّح (المنزل)", "alarm_armed_away" to "مسلّح (خارج المنزل)", "alarm_armed_night" to "مسلّح (ليلي)",
    "alarm_armed_vacation" to "مسلّح (إجازة)", "alarm_armed_custom_bypass" to "مسلّح (مخصص)", "alarm_arming" to "جارٍ التسليح", "alarm_pending" to "بانتظار الرمز",
    "alarm_triggered" to "منطلق", "alarm_disarming" to "جارٍ إلغاء التسليح", "code_note" to "يتحقق المحور من الرمز؛ لا يخزّنه التطبيق أبداً.",
    "open" to "فتح", "close" to "إغلاق", "stop" to "إيقاف", "position" to "الموضع", "tilt" to "الميل", "speed" to "السرعة", "oscillate" to "تأرجح",
    "start" to "بدء", "pause" to "إيقاف مؤقت", "return_home" to "العودة للقاعدة", "locate" to "تحديد الموقع", "mow" to "قص", "press" to "ضغط", "mode" to "الوضع",
    "value" to "القيمة", "target" to "الهدف", "humidity" to "الرطوبة", "install" to "تثبيت", "skip" to "تخطي", "turn_on" to "تشغيل", "turn_off" to "إيقاف",
    "set" to "ضبط", "fire" to "رنين", "lock" to "قفل", "unlock" to "فتح القفل",
    "plugins" to "الإضافات", "plugin_store" to "متجر الإضافات", "installed" to "المثبّتة", "no_plugins" to "لا توجد إضافات مثبّتة.",
    "uninstall" to "إزالة التثبيت", "enable" to "تفعيل", "disable" to "تعطيل", "enabled" to "مفعّلة", "signed_by" to "موقّعة من {name}", "unsigned" to "غير موقّعة (استوردها مسؤول)",
    "update_to" to "تحديث إلى {version}", "catalog" to "الفهرس", "catalog_off" to "الفهرس معطّل. أضف رابط فهرس لتصفح الإضافات؛ لا يُجلب شيء قبل ذلك.",
    "catalog_url" to "رابط فهرس الإضافات (https://)", "refresh_catalog" to "تحديث", "import" to "استيراد ملف إضافة", "manifest" to "plugin.yaml أو JSON",
    "signature" to "توقيع Ed25519 (base64)", "allow_unsigned" to "السماح بإضافة غير موقّعة", "unsigned_warning" to "لا تستورد إضافات غير موقّعة إلا إذا كتبتها أو تثق بها تماماً: يمكن للإضافة إضافة لوحات ومخططات وكيانات.",
    "trusted_keys" to "الناشرون الموثوقون", "add_key" to "الوثوق بمفتاح", "key_name" to "اسم الناشر", "public_key" to "مفتاح Ed25519 العام (base64)", "no_keys" to "لا يوجد ناشرون موثوقون.",
    "consent_title" to "الموافقة على صلاحيات {name}", "consent_body" to "تطلب هذه الإضافة ما يلي، ولا تستطيع إلا ما تسمح به هذه الصلاحيات:", "consent_none" to "لا تطلب هذه الإضافة أي صلاحيات.", "consent_approve" to "الموافقة والتثبيت", "consent_cancel" to "إلغاء", "key_plugin_ids" to "معرّفات الإضافات التي يمكن لهذا المفتاح توقيعها (مفصولة بفواصل)",
    "permissions" to "الصلاحيات", "contents" to "المحتوى", "plugin_note" to "الإضافات وصفية: تجمع مخططات ولوحات وبطاقات وحساسات قوالب واستطلاع REST. لا تُشغَّل أي شيفرة من الإضافة داخل HomeCore.",
    "perm_blueprints" to "مخططات", "perm_dashboards" to "لوحات تحكم", "perm_cards" to "بطاقات جاهزة", "perm_template_entities" to "حساسات قوالب",
    "perm_virtual_entities" to "كيانات افتراضية", "perm_wyoming" to "خدمات الكلام", "perm_command_line" to "تشغّل أوامر على الخادم", "perm_sentences" to "جمل المساعد", "perm_rest" to "تستطلع {host}",
    "command_line_off" to "إضافات سطر الأوامر معطّلة على هذا الخادم.", "installed_ok" to "تم تثبيت الإضافة",
    "suggestions" to "الاقتراحات", "no_suggestions" to "لا توجد اقتراحات بعد. تظهر بعد بضعة أيام من السجل.", "needs_recorder" to "تحتاج الاقتراحات إلى المسجّل (السجل).",
    "create" to "إنشاء أتمتة", "dismiss" to "تجاهل", "confidence" to "الثقة", "suggestions_note" to "استُخرجت على هذا الخادم من سجلك؛ لا يخرج شيء من منزلك.",
    "kind_routine" to "روتين", "kind_presence" to "الحضور", "kind_energy" to "توفير الطاقة",
    "retry" to "إعادة المحاولة", "disable_integration" to "تعطيل",
))
