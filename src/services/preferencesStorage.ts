import { DEFAULT_HUB_CONFIG } from '../data/seedData';
import type {
  AutomationRule,
  LocalIntegration,
  MediaItem,
  PreferencesState,
  SmartDevice,
  SmartScene,
  VoiceIntegration,
} from '../types/smartHome';

const KEYS = {
  PREFS: 'homecore_kmp_prefs_v2',
  DEVICES: 'homecore_kmp_devices_v2',
  SCENES: 'homecore_kmp_scenes_v2',
  RULES: 'homecore_kmp_rules_v2',
  INTEGRATIONS: 'homecore_kmp_integrations_v2',
  LOCAL_INTEGRATIONS: 'homecore_kmp_local_int_v2',
  MEDIA: 'homecore_kmp_media_v2',
} as const;

export const DEFAULT_PREFERENCES: PreferencesState = {
  isDeveloperModeUnlocked: false,
  isMockModeEnabled: true,
  mockLatencyMs: 280,
  simulateErrors: false,
  language: 'en',
  theme: 'dark',
  hubConfig: DEFAULT_HUB_CONFIG,
  bannerDismissed: false,
  cameraColumns: 2,
};

function safeRead<T>(key: string, fallback: T): T {
  try {
    const raw = localStorage.getItem(key);
    if (!raw) return fallback;
    return JSON.parse(raw) as T;
  } catch {
    return fallback;
  }
}

function safeWrite<T>(key: string, value: T): void {
  try {
    localStorage.setItem(key, JSON.stringify(value));
  } catch {
    // Ignore storage quota errors
  }
}

export const PreferencesStorage = {
  getPreferences(): PreferencesState {
    const stored = safeRead<Partial<PreferencesState>>(KEYS.PREFS, {});
    return {
      ...DEFAULT_PREFERENCES,
      ...stored,
      hubConfig: {
        ...DEFAULT_HUB_CONFIG,
        ...(stored.hubConfig ?? {}),
      },
    };
  },
  savePreferences(prefs: PreferencesState): void {
    safeWrite(KEYS.PREFS, prefs);
  },
  getDevices(fallback: SmartDevice[]): SmartDevice[] {
    return safeRead<SmartDevice[]>(KEYS.DEVICES, fallback);
  },
  saveDevices(devices: SmartDevice[]): void {
    safeWrite(KEYS.DEVICES, devices);
  },
  getScenes(fallback: SmartScene[]): SmartScene[] {
    return safeRead<SmartScene[]>(KEYS.SCENES, fallback);
  },
  saveScenes(scenes: SmartScene[]): void {
    safeWrite(KEYS.SCENES, scenes);
  },
  getRules(fallback: AutomationRule[]): AutomationRule[] {
    return safeRead<AutomationRule[]>(KEYS.RULES, fallback);
  },
  saveRules(rules: AutomationRule[]): void {
    safeWrite(KEYS.RULES, rules);
  },
  getIntegrations(fallback: VoiceIntegration[]): VoiceIntegration[] {
    return safeRead<VoiceIntegration[]>(KEYS.INTEGRATIONS, fallback);
  },
  saveIntegrations(integrations: VoiceIntegration[]): void {
    safeWrite(KEYS.INTEGRATIONS, integrations);
  },
  getLocalIntegrations(fallback: LocalIntegration[]): LocalIntegration[] {
    return safeRead<LocalIntegration[]>(KEYS.LOCAL_INTEGRATIONS, fallback);
  },
  saveLocalIntegrations(list: LocalIntegration[]): void {
    safeWrite(KEYS.LOCAL_INTEGRATIONS, list);
  },
  getMedia(fallback: MediaItem[]): MediaItem[] {
    return safeRead<MediaItem[]>(KEYS.MEDIA, fallback);
  },
  saveMedia(list: MediaItem[]): void {
    safeWrite(KEYS.MEDIA, list);
  },
};
