export type RoomId = 'all' | 'living_room' | 'bedroom' | 'kitchen' | 'other';

export type DeviceType = 'switch' | 'light' | 'ac' | 'sensor' | 'camera';

export type CameraStreamKind = 'MJPEG' | 'SNAPSHOT' | 'RTSP' | 'HLS' | 'V720' | 'PV_NOVATEK';

export type CameraAction = 'IR_ON' | 'IR_OFF' | 'FLIP_ON' | 'FLIP_OFF' | 'REBOOT';

export type V720LiveMode = 'AUDIO_VIDEO' | 'VIDEO_ONLY' | 'AUDIO_ONLY';

export type AcMode = 'cool' | 'heat' | 'fan' | 'auto';

export type AcFanSpeed = 'low' | 'medium' | 'high' | 'auto';

export type AppTab = 'home' | 'cameras' | 'scenes' | 'devices' | 'settings' | 'code';

export type Language = 'en' | 'ar';

export type ThemeMode = 'dark' | 'light';

export type ViewportMode = 'desktop' | 'mobile';

export type LogDirection = 'OUT' | 'IN' | 'VOICE' | 'SYSTEM' | 'ERROR';

export type BackendType = 'LOCAL_HUB' | 'HOME_ASSISTANT' | 'HOMECORE_HUB';

export type AssistantId = 'alexa' | 'google' | 'siri' | 'webhook';

export type IntegrationKind =
  | 'MQTT'
  | 'SHELLY'
  | 'TASMOTA'
  | 'ESPHOME'
  | 'CAMERA'
  | 'V720'
  | 'PV_NOVATEK';

export type IntegrationHealth = 'online' | 'connecting' | 'stopped' | 'failed';

export interface SmartDevice {
  id: string;
  name: string;
  nameAr: string;
  room: Exclude<RoomId, 'all'>;
  type: DeviceType;
  isOnline: boolean;
  isOn: boolean;
  protocol: 'MQTT' | 'Matter' | 'Wi-Fi' | 'LAN' | 'Zigbee';
  ipAddress: string;
  firmware: string;
  // Switch / Plug
  powerWatts?: number;
  dailyKwh?: number;
  voltage?: number;
  // Light Bulb
  brightness?: number;
  colorTemp?: number;
  rgbHex?: string;
  // Air Conditioner
  targetTemp?: number;
  ambientTemp?: number;
  acMode?: AcMode;
  fanSpeed?: AcFanSpeed;
  // Environmental Sensor
  temperature?: number;
  humidity?: number;
  batteryPercent?: number;
  // Camera
  streamKind?: CameraStreamKind;
  previewImage?: string;
  hasAudio?: boolean;
  irLedOn?: boolean;
  imageFlipped?: boolean;
  statusLedOn?: boolean;
  fillLightOn?: boolean;
  motionAlertOn?: boolean;
  motionGrade?: 1 | 2 | 3;
  sdPresent?: boolean;
  sdRecording?: boolean;
  sdRecordMode?: 0 | 1 | 4;
  qualityHd?: boolean;
  speakerVolume?: number;
  hasPtz?: boolean;
  model?: string;
  v720CameraId?: string;
}

export interface FoundCamera {
  id: string;
  kind: 'ONVIF' | 'MJPEG' | 'SNAPSHOT' | 'RTSP' | 'V720' | 'PV';
  host: string;
  port: number;
  label: string;
  detail: string;
  previewImage?: string;
}

export interface MediaItem {
  id: string;
  cameraId: string;
  cameraName: string;
  name: string;
  isVideo: boolean;
  sizeBytes: number;
  modifiedMs: number;
  previewImage?: string;
}

export interface HistorySample {
  millis: number;
  value: number;
}

export type LogbookEventType =
  | 'TURNED_ON'
  | 'TURNED_OFF'
  | 'SETPOINT'
  | 'MODE'
  | 'BRIGHTNESS'
  | 'CAMERA_ACTION'
  | 'ADDED';

export interface LogbookEntry {
  id: string;
  millis: number;
  deviceId: string;
  name: string;
  nameAr: string;
  event: LogbookEventType;
  detail?: string;
}

export interface LocalIntegration {
  id: string;
  kind: IntegrationKind;
  name: string;
  host: string;
  port: number;
  enabled: boolean;
  health: IntegrationHealth;
  deviceCount: number;
  errorMsg?: string;
}

export interface SmartScene {
  id: string;
  name: string;
  nameAr: string;
  description: string;
  descriptionAr: string;
  icon: 'sun' | 'film' | 'shield' | 'moon';
  actions: Array<{
    deviceId: string;
    patch: Partial<SmartDevice>;
  }>;
  lastTriggered?: string;
}

export interface AutomationRule {
  id: string;
  name: string;
  nameAr: string;
  conditionText: string;
  conditionTextAr: string;
  actionText: string;
  actionTextAr: string;
  enabled: boolean;
  protocol: 'Local LAN' | 'MQTT' | 'Matter';
  triggerCount: number;
}

export interface DiscoverableDevice {
  id: string;
  name: string;
  nameAr: string;
  type: DeviceType;
  room: Exclude<RoomId, 'all'>;
  protocol: 'MQTT' | 'Matter' | 'Wi-Fi' | 'LAN';
  ipAddress: string;
  signalDbm: number;
  firmware: string;
}

export interface VoiceIntegration {
  id: AssistantId;
  name: string;
  subtitle: string;
  subtitleAr: string;
  connected: boolean;
  lastSync?: string;
  endpointUrl: string;
  syncedDeviceCount: number;
}

export interface HubConfig {
  backend: BackendType;
  brokerHost: string;
  mqttPort: number;
  httpPort: number;
  topicPrefix: string;
  useTls: boolean;
  webhookSecret: string;
}

export interface DebugLogEntry {
  id: string;
  timestamp: string;
  source: 'MOCK' | 'LIVE';
  direction: LogDirection;
  channel: 'Device' | 'Camera' | 'Alexa' | 'Google' | 'Siri' | 'Webhook' | 'Hub';
  summary: string;
  payload?: string;
  latencyMs?: number;
}

export interface PreferencesState {
  isDeveloperModeUnlocked: boolean;
  isMockModeEnabled: boolean;
  mockLatencyMs: number;
  simulateErrors: boolean;
  language: Language;
  theme: ThemeMode;
  hubConfig: HubConfig;
  bannerDismissed: boolean;
  cameraColumns: 1 | 2 | 3;
}

export interface KmpFileEntry {
  path: string;
  category: 'Gradle' | 'Common' | 'Android' | 'iOS' | 'Desktop' | 'UI';
  language: 'kotlin' | 'swift' | 'xml' | 'toml' | 'gradle';
  summary: string;
  code: string;
}
