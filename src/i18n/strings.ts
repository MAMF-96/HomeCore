import type { Language } from '../types/smartHome';

export const STRINGS: Record<Language, {
  appName: string;
  navHome: string;
  navScenes: string;
  navDevices: string;
  navSettings: string;
  navCode: string;
  mockBanner: string;
  mockBannerDetail: string;
  dismiss: string;
  switchToLive: string;
  voiceCommand: string;
  voicePlaceholder: string;
  voiceHint: string;
  runCommand: string;
  listening: string;
  voiceUnsupported: string;
  roomAll: string;
  roomLiving: string;
  roomBedroom: string;
  roomKitchen: string;
  activeDevices: string;
  totalPower: string;
  homeStatus: string;
  statusNominal: string;
  statusLiveOffline: string;
  statusMock: string;
  on: string;
  off: string;
  offline: string;
  watts: string;
  brightness: string;
  colorTemp: string;
  colorPreset: string;
  temperature: string;
  humidity: string;
  targetTemp: string;
  ambientTemp: string;
  mode: string;
  fanSpeed: string;
  cool: string;
  heat: string;
  fan: string;
  auto: string;
  low: string;
  medium: string;
  high: string;
  readOnlySensor: string;
  deviceDetails: string;
  selectDevicePrompt: string;
  scenesTitle: string;
  scenesSubtitle: string;
  runScene: string;
  automationTitle: string;
  addRule: string;
  discoveryTitle: string;
  discoverySubtitle: string;
  scanNetwork: string;
  scanning: string;
  addDevice: string;
  added: string;
  noDiscovered: string;
  settingsTitle: string;
  hubConfigTitle: string;
  brokerHost: string;
  mqttPort: string;
  httpPort: string;
  topicPrefix: string;
  saveConfig: string;
  voiceAssistantsTitle: string;
  voiceAssistantsSubtitle: string;
  connect: string;
  disconnect: string;
  syncDevices: string;
  connected: string;
  notConnected: string;
  appearanceTitle: string;
  themeLabel: string;
  dark: string;
  light: string;
  languageLabel: string;
  aboutTitle: string;
  appVersion: string;
  tapToUnlock: string;
  devModeUnlocked: string;
  devModeTitle: string;
  mockModeToggle: string;
  mockModeDesc: string;
  networkLatency: string;
  simulateErrors: string;
  simulateErrorsDesc: string;
  testHubBtn: string;
  simAlexaBtn: string;
  simGoogleBtn: string;
  simSiriBtn: string;
  consoleTitle: string;
  clearLogs: string;
  copyJson: string;
  desktopView: string;
  mobileView: string;
  codeTitle: string;
  codeSubtitle: string;
  copyFile: string;
  copied: string;
  downloadFile: string;
  downloadAll: string;
  liveRepoError: string;
  mockErrorInjected: string;
  allOff: string;
  allLightsOn: string;
}> = {
  en: {
    appName: 'HomeCore',
    navHome: 'Home',
    navScenes: 'Scenes',
    navDevices: 'Devices',
    navSettings: 'Settings',
    navCode: 'KMP Code',
    mockBanner: 'Mock mode active',
    mockBannerDetail: 'Simulated devices, latency, and telemetry are enabled.',
    dismiss: 'Dismiss',
    switchToLive: 'Switch to Live',
    voiceCommand: 'Voice Command',
    voicePlaceholder: 'Try "Turn on living room light", "Set AC to 22", or "شغل نور الصالة"',
    voiceHint: 'Supports English and Arabic natural commands mapped to Alexa & Google schemas.',
    runCommand: 'Run',
    listening: 'Listening…',
    voiceUnsupported: 'Speech recognition unavailable in this browser — type a command instead.',
    roomAll: 'All Rooms',
    roomLiving: 'Living Room',
    roomBedroom: 'Bedroom',
    roomKitchen: 'Kitchen',
    activeDevices: 'Active',
    totalPower: 'Power Draw',
    homeStatus: 'Repository',
    statusNominal: 'All nominal',
    statusLiveOffline: 'Hub unreachable',
    statusMock: 'Mock active',
    on: 'On',
    off: 'Off',
    offline: 'Offline',
    watts: 'W',
    brightness: 'Brightness',
    colorTemp: 'Color Temperature',
    colorPreset: 'RGB Color',
    temperature: 'Temperature',
    humidity: 'Humidity',
    targetTemp: 'Target Temp',
    ambientTemp: 'Room Ambient',
    mode: 'Mode',
    fanSpeed: 'Fan Speed',
    cool: 'Cool',
    heat: 'Heat',
    fan: 'Fan',
    auto: 'Auto',
    low: 'Low',
    medium: 'Medium',
    high: 'High',
    readOnlySensor: 'Environmental telemetry is read-only and updates automatically.',
    deviceDetails: 'Device Controls',
    selectDevicePrompt: 'Select any device card to inspect power draw, brightness, temperature, or JSON state.',
    scenesTitle: 'Scenes & Automation',
    scenesSubtitle: 'One-tap room moods and local conditional rules across MQTT, Matter, and Wi-Fi.',
    runScene: 'Activate',
    automationTitle: 'Automation Rules',
    addRule: 'Add Rule',
    discoveryTitle: 'Device Discovery',
    discoverySubtitle: 'Scan local LAN, MQTT topics, and Matter fabrics to pair smart hardware.',
    scanNetwork: 'Scan Network',
    scanning: 'Scanning…',
    addDevice: 'Pair Device',
    added: 'Paired',
    noDiscovered: 'No unpaired devices found. Click Scan Network to broadcast mDNS discovery.',
    settingsTitle: 'Settings',
    hubConfigTitle: 'Hub & MQTT Broker',
    brokerHost: 'Broker / Hub Host',
    mqttPort: 'MQTT Port',
    httpPort: 'REST Port',
    topicPrefix: 'Topic Prefix',
    saveConfig: 'Save Configuration',
    voiceAssistantsTitle: 'Voice Assistants',
    voiceAssistantsSubtitle: 'Manage linked smart home ecosystems and trigger device graph sync.',
    connect: 'Link Account',
    disconnect: 'Unlink',
    syncDevices: 'Sync Graph',
    connected: 'Linked',
    notConnected: 'Not linked',
    appearanceTitle: 'Appearance & Locale',
    themeLabel: 'Theme',
    dark: 'Dark',
    light: 'Light',
    languageLabel: 'Language & Layout',
    aboutTitle: 'About',
    appVersion: 'Version 1.4.2 (KMP Build 42)',
    tapToUnlock: 'Tap version 5 times to unlock Developer Mode',
    devModeUnlocked: 'Developer Mode unlocked',
    devModeTitle: 'Developer Mode',
    mockModeToggle: 'Mock Mode',
    mockModeDesc: 'Switch DynamicSmartHomeRepository instantly between simulated hardware and live hub client.',
    networkLatency: 'Simulated Latency',
    simulateErrors: 'Simulate Command Errors',
    simulateErrorsDesc: 'Inject ~40% random failures in Mock Mode to verify error rollback and UI recovery.',
    testHubBtn: 'Test Hub Connection',
    simAlexaBtn: 'Simulate Alexa Directive',
    simGoogleBtn: 'Simulate Google Execute',
    simSiriBtn: 'Simulate Siri AppIntent',
    consoleTitle: 'Live Debug & Traffic Console',
    clearLogs: 'Clear',
    copyJson: 'Copy JSON',
    desktopView: 'Desktop',
    mobileView: 'Mobile',
    codeTitle: 'Kotlin Multiplatform Source',
    codeSubtitle: 'Complete Compose Multiplatform project deliverables targeting Android, iOS, and Desktop JVM.',
    copyFile: 'Copy File',
    copied: 'Copied',
    downloadFile: 'Download',
    downloadAll: 'Download Bundle',
    liveRepoError: 'Live Hub unreachable. Switch back to Mock Mode or check broker address.',
    mockErrorInjected: 'Simulated error: device ACK timeout',
    allOff: 'All Off',
    allLightsOn: 'Lights On',
  },
  ar: {
    appName: 'هوم كور',
    navHome: 'الرئيسية',
    navScenes: 'المشاهد',
    navDevices: 'الأجهزة',
    navSettings: 'الإعدادات',
    navCode: 'أكواد KMP',
    mockBanner: 'وضع المحاكاة نشط',
    mockBannerDetail: 'يتم الآن تشغيل أجهزة وبيانات وتأخير شبكة افتراضي.',
    dismiss: 'إخفاء',
    switchToLive: 'التحويل للمباشر',
    voiceCommand: 'أمر صوتي',
    voicePlaceholder: 'جرب: "شغل نور الصالة" أو "خلي التكييف على 22" أو "Turn off AC"',
    voiceHint: 'يدعم الأوامر العربية والإنجليزية ويحولها لمخططات Alexa و Google.',
    runCommand: 'تنفيذ',
    listening: 'جاري الاستماع…',
    voiceUnsupported: 'التعرف الصوتي غير مدعوم هنا — اكتب الأمر مباشرة.',
    roomAll: 'كل الغرف',
    roomLiving: 'الصالة',
    roomBedroom: 'غرفة النوم',
    roomKitchen: 'المطبخ',
    activeDevices: 'نشط',
    totalPower: 'الاستهلاك',
    homeStatus: 'المصدر',
    statusNominal: 'مستقر',
    statusLiveOffline: 'تعذر الوصول للموزع',
    statusMock: 'وضع محاكاة',
    on: 'تشغيل',
    off: 'إيقاف',
    offline: 'غير متصل',
    watts: 'واط',
    brightness: 'السطوع',
    colorTemp: 'حرارة اللون',
    colorPreset: 'لون الإضاءة',
    temperature: 'الحرارة',
    humidity: 'الرطوبة',
    targetTemp: 'الحرارة المطلوبة',
    ambientTemp: 'حرارة الغرفة',
    mode: 'الوضع',
    fanSpeed: 'سرعة المروحة',
    cool: 'تبريد',
    heat: 'تدفئة',
    fan: 'مروحة',
    auto: 'تلقائي',
    low: 'منخفض',
    medium: 'متوسط',
    high: 'عالي',
    readOnlySensor: 'قراءات المستشعر للعرض فقط وتتحدث تلقائياً.',
    deviceDetails: 'التحكم بالجهاز',
    selectDevicePrompt: 'اختر أي جهاز لعرض التحكم بالسطوع أو الحرارة أو استهلاك الطاقة.',
    scenesTitle: 'المشاهد والأتمتة',
    scenesSubtitle: 'مشاهد جاهزة بلمسة واحدة وقواعد تشغيل تلقائي محلية.',
    runScene: 'تفعيل',
    automationTitle: 'قواعد الأتمتة',
    addRule: 'إضافة قاعدة',
    discoveryTitle: 'اكتشاف الأجهزة',
    discoverySubtitle: 'ابحث عن أجهزة Wi-Fi و MQTT و Matter على الشبكة المحلية لإضافتها.',
    scanNetwork: 'فحص الشبكة',
    scanning: 'جاري الفحص…',
    addDevice: 'إضافة الجهاز',
    added: 'تمت الإضافة',
    noDiscovered: 'لا توجد أجهزة جديدة. اضغط فحص الشبكة لبدء البحث.',
    settingsTitle: 'الإعدادات',
    hubConfigTitle: 'إعدادات الموزع و MQTT',
    brokerHost: 'عنوان الخادم / الموزع',
    mqttPort: 'منفذ MQTT',
    httpPort: 'منفذ REST',
    topicPrefix: 'بادئة المسار',
    saveConfig: 'حفظ الإعدادات',
    voiceAssistantsTitle: 'المساعدات الصوتية',
    voiceAssistantsSubtitle: 'ربط ومزامنة الأجهزة مع Alexa و Google Home و Siri.',
    connect: 'ربط الحساب',
    disconnect: 'إلغاء الربط',
    syncDevices: 'مزامنة الأجهزة',
    connected: 'مرتبط',
    notConnected: 'غير مرتبط',
    appearanceTitle: 'المظهر واللغة',
    themeLabel: 'المظهر',
    dark: 'داكن',
    light: 'فاتح',
    languageLabel: 'اللغة والاتجاه',
    aboutTitle: 'حول التطبيق',
    appVersion: 'الإصدار 1.4.2 (بناء KMP 42)',
    tapToUnlock: 'اضغط على رقم الإصدار 5 مرات لفتح وضع المطور',
    devModeUnlocked: 'تم فتح وضع المطور',
    devModeTitle: 'وضع المطور',
    mockModeToggle: 'وضع المحاكاة (Mock Mode)',
    mockModeDesc: 'تبديل فوري بين المستودع الوهمي والمستودع المباشر بدون إعادة تشغيل.',
    networkLatency: 'محاكاة تأخير الشبكة',
    simulateErrors: 'محاكاة أخطاء الأوامر',
    simulateErrorsDesc: 'إطلاق أخطاء عشوائية لاختبار رسائل الخطأ واسترجاع الحالة.',
    testHubBtn: 'اختبار اتصال الموزع',
    simAlexaBtn: 'محاكاة أمر Alexa',
    simGoogleBtn: 'محاكاة أمر Google',
    simSiriBtn: 'محاكاة أمر Siri',
    consoleTitle: 'وحدة التحكم المباشرة والسجلات',
    clearLogs: 'مسح',
    copyJson: 'نسخ JSON',
    desktopView: 'سطح المكتب',
    mobileView: 'الهاتف',
    codeTitle: 'أكواد Kotlin Multiplatform',
    codeSubtitle: 'ملفات المشروع الكاملة لأنظمة Android و iOS و Desktop JVM.',
    copyFile: 'نسخ الملف',
    copied: 'تم النسخ',
    downloadFile: 'تحميل',
    downloadAll: 'تحميل الكل',
    liveRepoError: 'تعذر الاتصال بالموزع المباشر. تحقق من العنوان أو فعل وضع المحاكاة.',
    mockErrorInjected: 'خطأ محاكاة: انتهت مهلة استجابة الجهاز',
    allOff: 'إطفاء الكل',
    allLightsOn: 'تشغيل الإضاءة',
  },
};
