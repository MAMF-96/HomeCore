package com.homecore.smarthome.ui.strings

/**
 * Strings of the System tab, notifications, presence, logbook, energy, registries, backups and remote access (Phase 4).
 * A flat table so the many small labels stay easy to keep in step in both languages (a test checks that they are);
 * reach it with `LocalStrings.current.p4["key"]`. An unknown key shows itself rather than crashing.
 */
class P4Strings(private val table: Map<String, String>) {
    operator fun get(key: String): String = table[key] ?: key
    val keys: Set<String> get() = table.keys
}

/** Phase 4 strings for the current language. */
val Strings.p4: P4Strings get() = if (this === ArStrings) ArP4 else EnP4

val EnP4 = P4Strings(mapOf(
    "system" to "System", "section_overview" to "Overview", "section_notifications" to "Notifications", "section_presence" to "People & zones",
    "section_logbook" to "Logbook", "section_energy" to "Energy", "section_registry" to "Registry", "section_backups" to "Backups", "section_remote" to "Remote access",
    "needs_server" to "This needs a HomeCore server. Switch to server mode in Settings.", "admin_only" to "Admin access is needed to see this.",
    "read_only_admin" to "Read-only: ask an admin to change things here.", "local_hub_note" to "You are using the embedded hub of this app. Backups, the logbook, energy statistics and health need a HomeCore server.",
    // generic
    "add" to "Add", "edit" to "Edit", "delete" to "Delete", "save" to "Save", "saved" to "Saved", "refresh" to "Refresh", "test" to "Test", "copy" to "Copy", "copied" to "Copied",
    "name" to "Name", "icon" to "Icon", "filter" to "Filter", "loading" to "Loading...", "off" to "Off", "default" to "default", "kind" to "Type", "password" to "Password",
    "disabled" to "Disabled", "hidden" to "Hidden", "more_results" to "More results: narrow the filter.", "configure" to "Configure", "generate" to "Generate", "export" to "Export", "import" to "Import",
    "entities" to "Entities", "devices" to "Devices", "area" to "Area", "floor" to "Floor", "level" to "Level (0 = ground)", "labels" to "Labels", "entity_id" to "Entity ID", "home" to "Home", "away" to "Away",
    // overview
    "health" to "System health", "version" to "Version", "uptime" to "Uptime", "memory" to "Memory", "time_zone" to "Time zone", "database" to "Database", "sessions" to "Open sessions", "last_backup" to "Last backup",
    "no_integrations" to "No integrations yet.", "integration_online" to "online", "integration_failed" to "failed", "integration_stopped" to "stopped", "integration_connecting" to "connecting",
    "repairs" to "Repairs", "no_repairs" to "Nothing needs attention.", "ignore" to "Ignore", "unignore" to "Show again",
    "repair_integration_failed" to "An integration is failing", "repair_automation_invalid" to "An automation has an error", "repair_script_invalid" to "A script has an error",
    "repair_no_home_location" to "The home location is not set", "repair_recorder_disabled" to "The recorder is off (no history)", "repair_no_recent_backup" to "No backup in the last 7 days",
    "updates" to "Updates", "installed_version" to "Installed", "latest_version" to "Latest", "update_available" to "An update is available", "check_updates" to "Look for new releases on GitHub",
    "check_now" to "Check now", "update_privacy" to "Off by default. When on, the server asks GitHub for the latest release once a day; nothing about your home is sent.",
    // notifications
    "notifications" to "Notifications", "no_notifications" to "No notifications.", "dismiss" to "Dismiss", "dismiss_all" to "Dismiss all",
    "notify_targets" to "Notification targets", "no_targets" to "No targets yet. Add e-mail, a webhook, ntfy or Telegram.", "notify_target" to "Notification target", "name_id" to "Name (letters, digits, _)",
    "default_target" to "Use as the default for notify.notify", "test_sent" to "Test notification sent",
    "kind_email" to "E-mail (SMTP)", "kind_webhook" to "Webhook", "kind_ntfy" to "ntfy", "kind_telegram" to "Telegram", "kind_internal" to "Home (internal)", "kind_external" to "Outside (external)",
    "field_host" to "SMTP host", "field_port" to "Port (587)", "field_security" to "Security: starttls, ssl or none", "field_username" to "User name", "field_password" to "Password", "field_from" to "From address", "field_to" to "To address(es), comma separated",
    "field_url" to "URL", "field_token" to "Token (optional)", "field_server" to "Server (optional, default ntfy.sh)", "field_topic" to "Topic", "field_bot_token" to "Bot token", "field_chat_id" to "Chat ID",
    "smtp_note" to "The connection is encrypted with STARTTLS or SSL and the certificate is checked. Passwords are never sent without TLS, except to this machine.", "secrets_note" to "Saved secrets are hidden. Leave a hidden value as it is to keep it.",
    "push_notes" to "Phone notifications", "push_note_text" to "Notifications reach the app over its connection to the server while the app is running. Push through Google (FCM) or Apple (APNs) is not configured, so a closed app is not woken up. The server keeps up to 50 messages for 24 hours.",
    // presence
    "map" to "Map", "no_locations" to "No locations yet. A person or phone needs coordinates.", "location_privacy" to "Only admins see where other people are. Everyone sees their own location.",
    "map_consent" to "Loading the map asks OpenStreetMap for tiles of the area you view.", "load_map" to "Load map",
    "persons" to "People", "no_persons" to "No people yet.", "person" to "Person", "devices_short" to "phones", "trackers" to "Phones and trackers", "no_trackers" to "No device trackers yet. Open the app on a phone first.",
    "zones" to "Zones", "zone" to "Zone", "latitude" to "Latitude", "longitude" to "Longitude", "radius_m" to "Radius (metres)",
    // logbook
    "logbook" to "Logbook", "no_events" to "Nothing happened in this period.", "range_1" to "1 hour", "range_6" to "6 hours", "range_24" to "24 hours", "range_168" to "7 days",
    "turned_on" to "turned on", "turned_off" to "turned off", "changed_to" to "changed to", "became_unavailable" to "became unavailable", "log_triggered" to "was triggered", "log_started" to "started",
    // energy
    "energy" to "Energy", "period_day" to "Today", "period_week" to "7 days", "period_month" to "30 days", "consumption" to "Consumption", "grid_import" to "From the grid", "grid_export" to "To the grid", "solar" to "Solar",
    "self_sufficiency" to "Self-sufficiency", "net_cost" to "Net cost", "usage_over_time" to "Usage (blue) and solar (amber)", "untracked" to "Other consumption", "energy_unconfigured" to "Set up the energy sources first (Configure).",
    "energy_setup" to "Energy setup", "no_energy_stats" to "No energy sensors with long-term statistics yet. A sensor needs a state_class of total_increasing.", "price_import" to "Price per kWh (grid)", "price_export" to "Compensation per kWh exported", "currency" to "Currency",
    "statistics" to "Statistics", "no_statistics" to "No statistics yet.",
    // registry
    "registry" to "Registry", "reg_entities" to "Entities", "reg_devices" to "Devices", "reg_areas" to "Areas", "reg_floors" to "Floors", "reg_labels" to "Labels",
    "new_area" to "New area", "new_floor" to "New floor", "new_label" to "New label", "disable_note" to "A disabled entity disappears from the state list, automations and dashboards.",
    "rename_note" to "Renaming changes the entity ID: automations and dashboards that use the old ID need to be updated.",
    // backups
    "backups" to "Backups", "create_backup" to "Create backup", "no_backups" to "No backups yet.", "download" to "Download", "restore" to "Restore", "backup_kind_manual" to "Manual", "backup_kind_scheduled" to "Scheduled", "encrypted_tag" to "encrypted",
    "backup_created" to "Backup created", "backup_password_hint" to "Optional password. With one, the backup is encrypted (AES-256). Without it, the backup holds your configuration in plain form. Keep the password safe: it cannot be recovered.",
    "restore_warning" to "Restoring replaces the server's configuration, users, automations, dashboards and history with this backup, then restarts the server. Your current data is kept in a rollback folder.",
    "restore_staged" to "Restore prepared ({n} files). The server restarts to apply it.", "restore_pending" to "A restore is waiting for the next server start.", "cancel_restore" to "Cancel restore",
    "backups_need_server" to "Server backups need server mode.", "schedule" to "Schedule", "scheduled_backups" to "Scheduled backups", "every_hours" to "Every (hours)", "keep_last" to "Keep the last (scheduled)", "encrypt_scheduled" to "Encrypt scheduled backups",
    "schedule_password" to "Password for scheduled backups", "password_set" to "Password set (type to change)", "schedule_password_note" to "The password is stored on the server, outside of the backups, so it can encrypt backups on its own.", "last_run" to "Last run",
    "import_confirm_title" to "Import settings that change the server?", "import_confirm_body" to "This file points the app at other server addresses. The app sends its access token to the server it is connected to, so the token will be removed (you sign in again) unless these addresses prove they belong to your server.",
    "import_anyway" to "Import and sign out", "import_verify" to "Verify my server and import", "imported_signed_out" to "Imported. The access token was removed: sign in again.",
    "repair_restore_tokens_revoked" to "A backup was restored: tokens were revoked", "repair_scheduled_backup_failed" to "The scheduled backup failed",
    "app_settings" to "This app's settings", "app_settings_note" to "Export language, theme and server addresses as text, to keep or to move to another device. The access token is never included.", "settings_json" to "Settings (JSON)", "imported" to "Settings imported",
    // remote
    "server_addresses" to "Server addresses", "addresses_note" to "Add the address you use at home and the one you use outside. The app tries them in turn and switches when the network changes.", "addresses_need_server_mode" to "Only used in server mode.",
    "current_address" to "In use", "add_address" to "Add address", "address_hint" to "host:port or https://host", "wifi_names" to "Home Wi-Fi names (optional, comma separated)", "switch_now" to "Check and switch now",
    "reverse_proxy" to "Reverse proxy and HTTPS", "reverse_proxy_note" to "To reach your server from outside safely, put it behind a reverse proxy with a certificate (Caddy and Let's Encrypt). A ready-made example is in the docs folder:",
    "wireguard" to "WireGuard helper", "wireguard_note" to "Makes a key pair and the configuration for a phone. HomeCore does not run WireGuard: paste the server part into your WireGuard server.",
    "wg_server_key" to "WireGuard server public key", "wg_endpoint" to "Server endpoint (host:port)", "wg_client_address" to "Phone address in the tunnel", "wg_allowed_ips" to "Allowed IPs (tunnel network)",
    "wg_client_config" to "Phone configuration (import into the WireGuard app)", "wg_server_peer" to "Peer block for the server", "wg_secret_note" to "The phone's private key is shown only here and is not stored by HomeCore.",
))

val ArP4 = P4Strings(mapOf(
    "system" to "النظام", "section_overview" to "نظرة عامة", "section_notifications" to "الإشعارات", "section_presence" to "الأشخاص والمناطق",
    "section_logbook" to "السجل", "section_energy" to "الطاقة", "section_registry" to "السجل التقني", "section_backups" to "النسخ الاحتياطي", "section_remote" to "الوصول عن بعد",
    "needs_server" to "هذا يحتاج إلى خادم HomeCore. انتقل إلى وضع الخادم من الإعدادات.", "admin_only" to "تحتاج صلاحية المسؤول لرؤية هذا.",
    "read_only_admin" to "للقراءة فقط: اطلب من المسؤول التعديل هنا.", "local_hub_note" to "تستخدم المحور المدمج في هذا التطبيق. النسخ الاحتياطي والسجل وإحصاءات الطاقة وحالة النظام تحتاج إلى خادم HomeCore.",
    "add" to "إضافة", "edit" to "تعديل", "delete" to "حذف", "save" to "حفظ", "saved" to "تم الحفظ", "refresh" to "تحديث", "test" to "اختبار", "copy" to "نسخ", "copied" to "تم النسخ",
    "name" to "الاسم", "icon" to "الأيقونة", "filter" to "تصفية", "loading" to "جارٍ التحميل...", "off" to "متوقف", "default" to "افتراضي", "kind" to "النوع", "password" to "كلمة المرور",
    "disabled" to "معطّل", "hidden" to "مخفي", "more_results" to "نتائج أكثر: ضيّق التصفية.", "configure" to "إعداد", "generate" to "إنشاء", "export" to "تصدير", "import" to "استيراد",
    "entities" to "الكيانات", "devices" to "الأجهزة", "area" to "المنطقة", "floor" to "الطابق", "level" to "المستوى (0 = الأرضي)", "labels" to "الوسوم", "entity_id" to "معرّف الكيان", "home" to "في المنزل", "away" to "خارج المنزل",
    "health" to "حالة النظام", "version" to "الإصدار", "uptime" to "مدة التشغيل", "memory" to "الذاكرة", "time_zone" to "المنطقة الزمنية", "database" to "قاعدة البيانات", "sessions" to "الجلسات المفتوحة", "last_backup" to "آخر نسخة احتياطية",
    "no_integrations" to "لا توجد تكاملات بعد.", "integration_online" to "متصل", "integration_failed" to "فشل", "integration_stopped" to "متوقف", "integration_connecting" to "جارٍ الاتصال",
    "repairs" to "الإصلاحات", "no_repairs" to "لا شيء يحتاج إلى انتباه.", "ignore" to "تجاهل", "unignore" to "إظهار مجدداً",
    "repair_integration_failed" to "أحد التكاملات يفشل", "repair_automation_invalid" to "في أحد الأتمتات خطأ", "repair_script_invalid" to "في أحد النصوص خطأ",
    "repair_no_home_location" to "موقع المنزل غير محدد", "repair_recorder_disabled" to "المسجّل متوقف (لا يوجد سجل)", "repair_no_recent_backup" to "لا توجد نسخة احتياطية في آخر 7 أيام",
    "updates" to "التحديثات", "installed_version" to "المثبّت", "latest_version" to "الأحدث", "update_available" to "يتوفر تحديث", "check_updates" to "البحث عن إصدارات جديدة على GitHub",
    "check_now" to "افحص الآن", "update_privacy" to "متوقف افتراضياً. عند تفعيله يسأل الخادم GitHub عن آخر إصدار مرة يومياً، ولا يُرسل أي شيء عن منزلك.",
    "notifications" to "الإشعارات", "no_notifications" to "لا توجد إشعارات.", "dismiss" to "إخفاء", "dismiss_all" to "إخفاء الكل",
    "notify_targets" to "وجهات الإشعارات", "no_targets" to "لا توجد وجهات بعد. أضف بريداً إلكترونياً أو webhook أو ntfy أو تيليجرام.", "notify_target" to "وجهة إشعار", "name_id" to "الاسم (حروف وأرقام و _)",
    "default_target" to "اجعلها الافتراضية لـ notify.notify", "test_sent" to "أُرسل إشعار تجريبي",
    "kind_email" to "بريد إلكتروني (SMTP)", "kind_webhook" to "Webhook", "kind_ntfy" to "ntfy", "kind_telegram" to "تيليجرام", "kind_internal" to "المنزل (داخلي)", "kind_external" to "خارج المنزل (خارجي)",
    "field_host" to "مضيف SMTP", "field_port" to "المنفذ (587)", "field_security" to "الأمان: starttls أو ssl أو none", "field_username" to "اسم المستخدم", "field_password" to "كلمة المرور", "field_from" to "عنوان المرسل", "field_to" to "عنوان (عناوين) المستلم، مفصولة بفواصل",
    "field_url" to "الرابط", "field_token" to "الرمز (اختياري)", "field_server" to "الخادم (اختياري، الافتراضي ntfy.sh)", "field_topic" to "الموضوع", "field_bot_token" to "رمز البوت", "field_chat_id" to "معرّف المحادثة",
    "smtp_note" to "الاتصال مشفّر بـ STARTTLS أو SSL ويُتحقق من الشهادة. لا تُرسل كلمات المرور دون تشفير إلا إلى هذا الجهاز نفسه.", "secrets_note" to "الأسرار المحفوظة مخفية. اترك القيمة المخفية كما هي للاحتفاظ بها.",
    "push_notes" to "إشعارات الهاتف", "push_note_text" to "تصل الإشعارات إلى التطبيق عبر اتصاله بالخادم أثناء تشغيله. الدفع عبر Google (FCM) أو Apple (APNs) غير مُعدّ، لذلك لا يُوقَظ تطبيق مغلق. يحتفظ الخادم بما يصل إلى 50 رسالة لمدة 24 ساعة.",
    "map" to "الخريطة", "no_locations" to "لا توجد مواقع بعد. يحتاج الشخص أو الهاتف إلى إحداثيات.", "location_privacy" to "المسؤولون فقط يرون أين يوجد الآخرون. يرى كل شخص موقعه.",
    "map_consent" to "تحميل الخريطة يطلب من OpenStreetMap مربعات المنطقة التي تعرضها.", "load_map" to "تحميل الخريطة",
    "persons" to "الأشخاص", "no_persons" to "لا يوجد أشخاص بعد.", "person" to "شخص", "devices_short" to "هواتف", "trackers" to "الهواتف ومتتبعات الموقع", "no_trackers" to "لا توجد متتبعات بعد. افتح التطبيق على هاتف أولاً.",
    "zones" to "المناطق", "zone" to "منطقة", "latitude" to "خط العرض", "longitude" to "خط الطول", "radius_m" to "نصف القطر (أمتار)",
    "logbook" to "السجل", "no_events" to "لم يحدث شيء في هذه الفترة.", "range_1" to "ساعة", "range_6" to "6 ساعات", "range_24" to "24 ساعة", "range_168" to "7 أيام",
    "turned_on" to "اشتغل", "turned_off" to "توقف", "changed_to" to "تغيّر إلى", "became_unavailable" to "أصبح غير متاح", "log_triggered" to "تم تشغيله", "log_started" to "بدأ",
    "energy" to "الطاقة", "period_day" to "اليوم", "period_week" to "7 أيام", "period_month" to "30 يوماً", "consumption" to "الاستهلاك", "grid_import" to "من الشبكة", "grid_export" to "إلى الشبكة", "solar" to "الطاقة الشمسية",
    "self_sufficiency" to "الاكتفاء الذاتي", "net_cost" to "صافي التكلفة", "usage_over_time" to "الاستهلاك (أزرق) والشمسية (كهرماني)", "untracked" to "استهلاك آخر", "energy_unconfigured" to "أعدّ مصادر الطاقة أولاً (إعداد).",
    "energy_setup" to "إعداد الطاقة", "no_energy_stats" to "لا توجد حساسات طاقة بإحصاءات طويلة الأمد بعد. يحتاج الحساس إلى state_class بقيمة total_increasing.", "price_import" to "السعر لكل كيلوواط ساعة (الشبكة)", "price_export" to "التعويض لكل كيلوواط ساعة مُصدَّر", "currency" to "العملة",
    "statistics" to "الإحصاءات", "no_statistics" to "لا توجد إحصاءات بعد.",
    "registry" to "السجل التقني", "reg_entities" to "الكيانات", "reg_devices" to "الأجهزة", "reg_areas" to "المناطق", "reg_floors" to "الطوابق", "reg_labels" to "الوسوم",
    "new_area" to "منطقة جديدة", "new_floor" to "طابق جديد", "new_label" to "وسم جديد", "disable_note" to "يختفي الكيان المعطّل من قائمة الحالات والأتمتات ولوحات التحكم.",
    "rename_note" to "تغيير الاسم يغيّر معرّف الكيان: يجب تحديث الأتمتات ولوحات التحكم التي تستخدم المعرّف القديم.",
    "backups" to "النسخ الاحتياطي", "create_backup" to "إنشاء نسخة احتياطية", "no_backups" to "لا توجد نسخ احتياطية بعد.", "download" to "تنزيل", "restore" to "استعادة", "backup_kind_manual" to "يدوية", "backup_kind_scheduled" to "مجدولة", "encrypted_tag" to "مشفّرة",
    "backup_created" to "تم إنشاء النسخة الاحتياطية", "backup_password_hint" to "كلمة مرور اختيارية. معها تُشفَّر النسخة (AES-256). بدونها تحتوي النسخة إعداداتك بشكل مقروء. احتفظ بكلمة المرور: لا يمكن استرجاعها.",
    "restore_warning" to "تستبدل الاستعادة إعدادات الخادم والمستخدمين والأتمتات ولوحات التحكم والسجل بهذه النسخة ثم يُعاد تشغيل الخادم. تبقى بياناتك الحالية في مجلد تراجع.",
    "restore_staged" to "تم تجهيز الاستعادة ({n} ملفاً). سيُعاد تشغيل الخادم لتطبيقها.", "restore_pending" to "استعادة بانتظار التشغيل التالي للخادم.", "cancel_restore" to "إلغاء الاستعادة",
    "backups_need_server" to "نسخ الخادم الاحتياطية تحتاج إلى وضع الخادم.", "schedule" to "الجدولة", "scheduled_backups" to "نسخ احتياطية مجدولة", "every_hours" to "كل (ساعات)", "keep_last" to "الاحتفاظ بآخر (مجدولة)", "encrypt_scheduled" to "تشفير النسخ المجدولة",
    "schedule_password" to "كلمة مرور النسخ المجدولة", "password_set" to "كلمة المرور محفوظة (اكتب لتغييرها)", "schedule_password_note" to "تُحفظ كلمة المرور على الخادم خارج النسخ الاحتياطية لتشفّر النسخ تلقائياً.", "last_run" to "آخر تشغيل",
    "import_confirm_title" to "استيراد إعدادات تغيّر الخادم؟", "import_confirm_body" to "يوجّه هذا الملف التطبيق إلى عناوين خادم أخرى. يرسل التطبيق رمز الوصول إلى الخادم المتصل به، لذا سيُحذف الرمز (تسجّل الدخول من جديد) ما لم تثبت هذه العناوين أنها تخص خادمك.",
    "import_anyway" to "استيراد وتسجيل الخروج", "import_verify" to "تحقق من خادمي ثم استورد", "imported_signed_out" to "تم الاستيراد. حُذف رمز الوصول: سجّل الدخول من جديد.",
    "repair_restore_tokens_revoked" to "تمت استعادة نسخة احتياطية: أُلغيت الرموز", "repair_scheduled_backup_failed" to "فشلت النسخة الاحتياطية المجدولة",
    "app_settings" to "إعدادات هذا التطبيق", "app_settings_note" to "صدّر اللغة والمظهر وعناوين الخادم كنص للاحتفاظ به أو نقله إلى جهاز آخر. لا يتضمن رمز الدخول أبداً.", "settings_json" to "الإعدادات (JSON)", "imported" to "تم استيراد الإعدادات",
    "server_addresses" to "عناوين الخادم", "addresses_note" to "أضف العنوان الذي تستخدمه في المنزل والعنوان الذي تستخدمه خارجه. يجرّبها التطبيق بالتتابع ويبدّل عند تغيّر الشبكة.", "addresses_need_server_mode" to "تُستخدم في وضع الخادم فقط.",
    "current_address" to "المستخدم الآن", "add_address" to "إضافة عنوان", "address_hint" to "host:port أو https://host", "wifi_names" to "أسماء شبكات Wi-Fi المنزلية (اختياري، مفصولة بفواصل)", "switch_now" to "افحص وبدّل الآن",
    "reverse_proxy" to "وكيل عكسي وHTTPS", "reverse_proxy_note" to "للوصول إلى الخادم من الخارج بأمان، ضعه خلف وكيل عكسي بشهادة (Caddy وLet's Encrypt). يوجد مثال جاهز في مجلد الوثائق:",
    "wireguard" to "مساعد WireGuard", "wireguard_note" to "ينشئ زوج مفاتيح وإعداداً لهاتف. لا يشغّل HomeCore خدمة WireGuard: الصق جزء الخادم في خادم WireGuard لديك.",
    "wg_server_key" to "المفتاح العام لخادم WireGuard", "wg_endpoint" to "عنوان الخادم (host:port)", "wg_client_address" to "عنوان الهاتف في النفق", "wg_allowed_ips" to "العناوين المسموحة (شبكة النفق)",
    "wg_client_config" to "إعداد الهاتف (استورده في تطبيق WireGuard)", "wg_server_peer" to "كتلة النظير للخادم", "wg_secret_note" to "المفتاح الخاص للهاتف يظهر هنا فقط ولا يخزّنه HomeCore.",
))
