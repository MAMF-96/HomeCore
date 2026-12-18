export type RoomId = 'all' | 'living_room' | 'bedroom' | 'kitchen';

export type DeviceType = 'switch' | 'light' | 'ac' | 'sensor';

export type AcMode = 'cool' | 'heat' | 'fan' | 'auto';

export type AcFanSpeed = 'low' | 'medium' | 'high' | 'auto';

export type AppTab = 'home' | 'scenes' | 'devices' | 'settings' | 'code';

export type Language = 'en' | 'ar';

export type ThemeMode = 'dark' | 'light';

export type ViewportMode = 'desktop' | 'mobile';

export type LogDirection = 'OUT' | 'IN' | 'VOICE' | 'SYSTEM' | 'ERROR';

export type ConnectionState = 'connected' | 'connecting' | 'disconnected' | 'error';

export type AssistantId = 'alexa' | 'google' | 'siri' | 'webhook';

export interface SmartDevice {
  id: string;
  name: string;
  nameAr: string;
  room: Exclude<RoomId, 'all'>;
  type: DeviceType;
  isOnline: boolean;
  isOn: boolean;
  protocol: 'MQTT' | 'Matter' | 'Wi-Fi' | 'Zigbee';
  ipAddress: string;
  firmware: string;
  // Switch / Plug
  powerWatts?: number;
  dailyKwh?: number;
  voltage?: number;
  // Light Bulb
  brightness?: number; // 0 - 100
  colorTemp?: number; // 2700 - 6500K
  rgbHex?: string;
  // Air Conditioner
  targetTemp?: number; // 16 - 30
  ambientTemp?: number;
  acMode?: AcMode;
  fanSpeed?: AcFanSpeed;
  // Environmental Sensor
  temperature?: number;
  humidity?: number;
  batteryPercent?: number;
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
  protocol: 'MQTT' | 'Matter' | 'Wi-Fi';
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
  channel: 'Device' | 'Alexa' | 'Google' | 'Siri' | 'Webhook' | 'Hub';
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
}

export interface KmpFileEntry {
  path: string;
  category: 'Gradle' | 'Common' | 'Android' | 'iOS' | 'Desktop' | 'UI';
  language: 'kotlin' | 'swift' | 'xml' | 'toml' | 'gradle';
  summary: string;
  code: string;
}
