import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertTriangle,
  Bolt,
  ChevronRight,
  Code2,
  Home,
  Leaf,
  Mic,
  Monitor,
  Radar,
  Settings,
  Smartphone,
  Sparkles,
  ToggleRight,
  Video,
  X,
} from 'lucide-react';
import { CamerasView } from './components/CamerasView';
import { DeviceCard } from './components/DeviceCard';
import { DeviceInspector } from './components/DeviceInspector';
import { DiscoveryView } from './components/DiscoveryView';
import { EnergyBreakdown, LogbookList } from './components/HistoryWidgets';
import { HomeHero, QuickScenes, RoomTabs } from './components/HomeHero';
import { KmpCodeExplorer } from './components/KmpCodeExplorer';
import { ScenesView } from './components/ScenesView';
import { SettingsView } from './components/SettingsView';
import { VoiceCommandPalette } from './components/VoiceCommandPalette';
import {
  CAM_FRONT_DOOR_IMG,
  CAM_INDOOR_IMG,
  INITIAL_DEVICES,
  INITIAL_FOUND_CAMERAS,
  INITIAL_INTEGRATIONS,
  INITIAL_LOCAL_INTEGRATIONS,
  INITIAL_MEDIA,
  INITIAL_RULES,
  INITIAL_SCENES,
} from './data/seedData';
import { STRINGS } from './i18n/strings';
import { PreferencesStorage } from './services/preferencesStorage';
import {
  buildAlexaDirective,
  buildGoogleExecutePayload,
  buildGoogleSyncPayload,
  buildSiriIntentPayload,
} from './services/voiceAssistantAdapter';
import { parseVoiceCommand } from './services/voiceCommandHandler';
import type {
  AppTab,
  AssistantId,
  AutomationRule,
  DebugLogEntry,
  DiscoverableDevice,
  FoundCamera,
  HubConfig,
  IntegrationKind,
  LocalIntegration,
  LogbookEntry,
  MediaItem,
  PreferencesState,
  RoomId,
  SmartDevice,
  SmartScene,
  ViewportMode,
  VoiceIntegration,
} from './types/smartHome';

const AMBIENT_BG_SRC = '/src/assets/images/smart_home_ambient_bg_1797617689806.jpg';

function nowTime(): string {
  return new Date().toLocaleTimeString([], {
    hour12: false,
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
  });
}

export default function App() {
  const [prefs, setPrefs] = useState<PreferencesState>(() =>
    PreferencesStorage.getPreferences()
  );
  const [devices, setDevices] = useState<SmartDevice[]>(() =>
    PreferencesStorage.getDevices(INITIAL_DEVICES)
  );
  const [scenes, setScenes] = useState<SmartScene[]>(() =>
    PreferencesStorage.getScenes(INITIAL_SCENES)
  );
  const [rules, setRules] = useState<AutomationRule[]>(() =>
    PreferencesStorage.getRules(INITIAL_RULES)
  );
  const [integrations, setIntegrations] = useState<VoiceIntegration[]>(() =>
    PreferencesStorage.getIntegrations(INITIAL_INTEGRATIONS)
  );
  const [localIntegrations, setLocalIntegrations] = useState<LocalIntegration[]>(() =>
    PreferencesStorage.getLocalIntegrations(INITIAL_LOCAL_INTEGRATIONS)
  );
  const [media, setMedia] = useState<MediaItem[]>(() =>
    PreferencesStorage.getMedia(INITIAL_MEDIA)
  );
  const [foundCameras, setFoundCameras] = useState<FoundCamera[]>(INITIAL_FOUND_CAMERAS);

  const [logbook, setLogbook] = useState<LogbookEntry[]>(() => [
    {
      id: 'lb-1',
      millis: Date.now() - 1000 * 60 * 14,
      deviceId: 'ac_living',
      name: 'Living Room AC',
      nameAr: 'مكيف الصالة',
      event: 'SETPOINT',
      detail: '23°C',
    },
    {
      id: 'lb-2',
      millis: Date.now() - 1000 * 60 * 32,
      deviceId: 'light_living',
      name: 'Living Room Light',
      nameAr: 'نور الصالة',
      event: 'TURNED_ON',
    },
    {
      id: 'lb-3',
      millis: Date.now() - 1000 * 60 * 58,
      deviceId: 'cam_v720_hall',
      name: 'Hallway V720 Cam',
      nameAr: 'كاميرا الممر V720',
      event: 'ADDED',
    },
  ]);

  const [activeTab, setActiveTab] = useState<AppTab>('home');
  const [selectedRoom, setSelectedRoom] = useState<RoomId>('all');
  const [selectedDeviceId, setSelectedDeviceId] = useState<string | null>(
    INITIAL_DEVICES[0].id
  );
  const [energyExpanded, setEnergyExpanded] = useState(false);
  const [mobileSheetOpen, setMobileSheetOpen] = useState(false);
  const [voiceOpen, setVoiceOpen] = useState(false);
  const [viewportMode, setViewportMode] = useState<ViewportMode>('desktop');
  const [pendingIds, setPendingIds] = useState<Set<string>>(() => new Set());
  const [versionTapCount, setVersionTapCount] = useState(0);
  const [toast, setToast] = useState<{ message: string; isError?: boolean } | null>(null);
  const [bgFailed, setBgFailed] = useState(false);

  const [logs, setLogs] = useState<DebugLogEntry[]>(() => [
    {
      id: 'init-1',
      timestamp: nowTime(),
      source: prefs.isMockModeEnabled ? 'MOCK' : 'LIVE',
      direction: 'SYSTEM',
      channel: 'Hub',
      summary: `DynamicSmartHomeRepository booted (${prefs.hubConfig.backend} · ${prefs.isMockModeEnabled ? 'Mock' : 'Live'})`,
    },
    {
      id: 'init-2',
      timestamp: nowTime(),
      source: prefs.isMockModeEnabled ? 'MOCK' : 'LIVE',
      direction: 'VOICE',
      channel: 'Google',
      summary: 'SYNC graph initialized (10 controllable/sensor endpoints)',
      payload: buildGoogleSyncPayload(INITIAL_DEVICES.slice(0, 2)),
    },
  ]);

  const toastTimer = useRef<number | null>(null);
  const showToast = useCallback((message: string, isError = false) => {
    setToast({ message, isError });
    if (toastTimer.current) window.clearTimeout(toastTimer.current);
    toastTimer.current = window.setTimeout(() => setToast(null), 3200);
  }, []);

  const appendLog = useCallback(
    (entry: Omit<DebugLogEntry, 'id' | 'timestamp' | 'source'>) => {
      const next: DebugLogEntry = {
        ...entry,
        id: `log-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
        timestamp: nowTime(),
        source: prefs.isMockModeEnabled ? 'MOCK' : 'LIVE',
      };
      setLogs((prev) => [next, ...prev].slice(0, 120));
    },
    [prefs.isMockModeEnabled]
  );

  const appendLogbook = useCallback(
    (device: SmartDevice, event: LogbookEntry['event'], detail?: string) => {
      setLogbook((prev) =>
        [
          {
            id: `lb-${Date.now()}-${Math.random().toString(36).slice(2, 5)}`,
            millis: Date.now(),
            deviceId: device.id,
            name: device.name,
            nameAr: device.nameAr,
            event,
            detail,
          },
          ...prev,
        ].slice(0, 40)
      );
    },
    []
  );

  // Sync Ctrl/Cmd + K global command palette shortcut (matches App.kt)
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        setVoiceOpen((v) => !v);
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, []);

  // Persist settings, locale direction, dark class
  useEffect(() => {
    PreferencesStorage.savePreferences(prefs);
    const root = document.documentElement;
    root.classList.toggle('dark', prefs.theme === 'dark');
    root.dir = prefs.language === 'ar' ? 'rtl' : 'ltr';
    root.lang = prefs.language;
  }, [prefs]);

  useEffect(() => { PreferencesStorage.saveDevices(devices); }, [devices]);
  useEffect(() => { PreferencesStorage.saveScenes(scenes); }, [scenes]);
  useEffect(() => { PreferencesStorage.saveRules(rules); }, [rules]);
  useEffect(() => { PreferencesStorage.saveIntegrations(integrations); }, [integrations]);
  useEffect(() => { PreferencesStorage.saveLocalIntegrations(localIntegrations); }, [localIntegrations]);
  useEffect(() => { PreferencesStorage.saveMedia(media); }, [media]);

  // Simulated sensor & watt drift in Mock Mode
  useEffect(() => {
    if (!prefs.isMockModeEnabled) return;
    const id = window.setInterval(() => {
      setDevices((prev) =>
        prev.map((d) => {
          if (d.type === 'sensor') {
            return {
              ...d,
              temperature: Number(((d.temperature ?? 24) + (Math.random() - 0.5) * 0.2).toFixed(1)),
              humidity: Math.min(80, Math.max(25, (d.humidity ?? 48) + (Math.random() > 0.65 ? (Math.random() > 0.5 ? 1 : -1) : 0))),
            };
          }
          if (d.type === 'switch' && d.isOn && (d.powerWatts ?? 0) > 0) {
            return { ...d, powerWatts: Math.max(5, Math.round((d.powerWatts ?? 86) + (Math.random() - 0.5) * 5)) };
          }
          return d;
        })
      );
    }, 6000);
    return () => window.clearInterval(id);
  }, [prefs.isMockModeEnabled]);

  const t = STRINGS[prefs.language];

  const updatePrefs = useCallback((patch: Partial<PreferencesState>) => {
    setPrefs((prev) => ({ ...prev, ...patch }));
  }, []);

  const executeDeviceCommand = useCallback(
    async (
      deviceId: string,
      patch: Partial<SmartDevice>,
      channel: DebugLogEntry['channel'] = 'Device',
      customPayload?: string
    ) => {
      const target = devices.find((d) => d.id === deviceId);
      if (!target) return;

      setPendingIds((prev) => new Set(prev).add(deviceId));
      const payloadJson = customPayload ?? buildAlexaDirective(target, patch);

      if (prefs.isMockModeEnabled) {
        const latency = prefs.mockLatencyMs;
        await new Promise((res) => window.setTimeout(res, latency));

        if (prefs.simulateErrors && Math.random() < 0.4) {
          setPendingIds((prev) => {
            const copy = new Set(prev);
            copy.delete(deviceId);
            return copy;
          });
          appendLog({
            direction: 'ERROR',
            channel,
            summary: `ACK timeout on ${target.name}`,
            payload: payloadJson,
            latencyMs: latency,
          });
          showToast(t.mockErrorInjected, true);
          return;
        }

        setDevices((prev) => prev.map((d) => (d.id === deviceId ? { ...d, ...patch } : d)));
        appendLog({
          direction: channel === 'Device' || channel === 'Camera' ? 'OUT' : 'VOICE',
          channel,
          summary: `${target.name} → ${Object.entries(patch).map(([k, v]) => `${k}=${v}`).join(', ')}`,
          payload: payloadJson,
          latencyMs: latency,
        });

        if (patch.isOn !== undefined && patch.isOn !== target.isOn) {
          appendLogbook(target, patch.isOn ? 'TURNED_ON' : 'TURNED_OFF');
        } else if (typeof patch.targetTemp === 'number') {
          appendLogbook(target, 'SETPOINT', `${patch.targetTemp}°C`);
        } else if (typeof patch.brightness === 'number') {
          appendLogbook(target, 'BRIGHTNESS', `${patch.brightness}%`);
        } else if (patch.acMode) {
          appendLogbook(target, 'MODE', patch.acMode);
        }
      } else {
        const scheme = prefs.hubConfig.useTls ? 'https' : 'http';
        const url = `${scheme}://${prefs.hubConfig.brokerHost}:${prefs.hubConfig.httpPort}/api/devices/${deviceId}`;
        const start = performance.now();
        try {
          const controller = new AbortController();
          const timeout = window.setTimeout(() => controller.abort(), 2200);
          const resp = await fetch(url, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(patch),
            signal: controller.signal,
          });
          window.clearTimeout(timeout);
          if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
          setDevices((prev) => prev.map((d) => (d.id === deviceId ? { ...d, ...patch } : d)));
          appendLog({
            direction: 'OUT',
            channel,
            summary: `LIVE OK → ${target.name}`,
            payload: payloadJson,
            latencyMs: Math.round(performance.now() - start),
          });
        } catch (err) {
          appendLog({
            direction: 'ERROR',
            channel: 'Hub',
            summary: `LIVE unreachable (${url}): ${err instanceof Error ? err.message : 'Network error'}`,
            payload: payloadJson,
            latencyMs: Math.round(performance.now() - start),
          });
          showToast(t.liveRepoError, true);
        }
      }

      setPendingIds((prev) => {
        const copy = new Set(prev);
        copy.delete(deviceId);
        return copy;
      });
    },
    [appendLog, appendLogbook, devices, prefs.hubConfig, prefs.isMockModeEnabled, prefs.mockLatencyMs, prefs.simulateErrors, showToast, t.liveRepoError, t.mockErrorInjected]
  );

  const handleCameraAction = useCallback(
    (device: SmartDevice, actionLabel: string) => {
      appendLog({
        direction: 'OUT',
        channel: 'Camera',
        summary: `${device.name} → ${actionLabel}`,
      });
      appendLogbook(device, 'CAMERA_ACTION', actionLabel);
      showToast(`${prefs.language === 'ar' ? device.nameAr : device.name}: ${actionLabel}`);
    },
    [appendLog, appendLogbook, prefs.language, showToast]
  );

  const handleCaptureMedia = useCallback(
    (cam: SmartDevice, isVideo: boolean) => {
      const ext = isVideo ? 'avi' : 'jpg';
      const item: MediaItem = {
        id: `media-${Date.now()}`,
        cameraId: cam.id,
        cameraName: prefs.language === 'ar' ? cam.nameAr : cam.name,
        name: `${cam.id}_${Date.now().toString().slice(-6)}.${ext}`,
        isVideo,
        sizeBytes: isVideo ? 3_420_000 : 392_000,
        modifiedMs: Date.now(),
        previewImage: cam.previewImage,
      };
      setMedia((prev) => [item, ...prev]);
      appendLog({
        direction: 'IN',
        channel: 'Camera',
        summary: `Saved ${isVideo ? 'video' : 'snapshot'}: ${item.name}`,
      });
      showToast(`Saved ${isVideo ? 'recording' : 'snapshot'} to Media`);
    },
    [appendLog, prefs.language, showToast]
  );

  const handleAddFoundCamera = useCallback(
    (fc: FoundCamera) => {
      const newCam: SmartDevice = {
        id: fc.id.replace(/[^a-z0-9]/gi, '_'),
        name: fc.label,
        nameAr: fc.label,
        room: 'other',
        type: 'camera',
        isOnline: true,
        isOn: true,
        protocol: fc.kind === 'V720' || fc.kind === 'PV' ? 'Wi-Fi' : 'LAN',
        ipAddress: fc.host,
        firmware: 'v2.1.0',
        streamKind: fc.kind === 'PV' ? 'PV_NOVATEK' : fc.kind === 'V720' ? 'V720' : 'MJPEG',
        previewImage: fc.previewImage ?? CAM_FRONT_DOOR_IMG,
        hasAudio: true,
        irLedOn: false,
        imageFlipped: false,
        ...(fc.kind === 'V720' ? { hasPtz: true, batteryPercent: 90, speakerVolume: 50, sdPresent: true } : {}),
      };
      setDevices((prev) => (prev.some((d) => d.id === newCam.id) ? prev : [...prev, newCam]));
      setFoundCameras((prev) => prev.filter((x) => x.id !== fc.id));
      appendLog({ direction: 'IN', channel: 'Camera', summary: `Added discovered camera: ${fc.label} (${fc.host})` });
      appendLogbook(newCam, 'ADDED');
      showToast(`Added ${fc.label}`);
    },
    [appendLog, appendLogbook, showToast]
  );

  const handleAddManualCamera = useCallback(
    (kind: 'CAMERA' | 'V720' | 'PV_NOVATEK', name: string, host: string) => {
      const newCam: SmartDevice = {
        id: `cam_${Date.now()}`,
        name,
        nameAr: name,
        room: 'other',
        type: 'camera',
        isOnline: true,
        isOn: true,
        protocol: kind === 'CAMERA' ? 'LAN' : 'Wi-Fi',
        ipAddress: host,
        firmware: 'v1.4.2',
        streamKind: kind === 'V720' ? 'V720' : kind === 'PV_NOVATEK' ? 'PV_NOVATEK' : 'MJPEG',
        previewImage: kind === 'V720' ? CAM_INDOOR_IMG : CAM_FRONT_DOOR_IMG,
        hasAudio: true,
        ...(kind === 'V720' ? { hasPtz: true, batteryPercent: 86, speakerVolume: 55, sdPresent: true } : {}),
      };
      setDevices((prev) => [...prev, newCam]);
      appendLog({ direction: 'IN', channel: 'Camera', summary: `Added manual ${kind} camera: ${name} (${host})` });
      appendLogbook(newCam, 'ADDED');
      showToast(`Added ${name}`);
    },
    [appendLog, appendLogbook, showToast]
  );

  const handleTriggerScene = useCallback(
    async (scene: SmartScene) => {
      const label = prefs.language === 'ar' ? scene.nameAr : scene.name;
      if (prefs.isMockModeEnabled && prefs.mockLatencyMs > 0) {
        await new Promise((r) => setTimeout(r, Math.min(prefs.mockLatencyMs, 500)));
      }
      setDevices((prev) =>
        prev.map((d) => {
          const match = scene.actions.find((a) => a.deviceId === d.id);
          return match ? { ...d, ...match.patch } : d;
        })
      );
      setScenes((prev) => prev.map((s) => (s.id === scene.id ? { ...s, lastTriggered: 'Just now' } : s)));
      appendLog({
        direction: 'OUT',
        channel: 'Device',
        summary: `Scene activated: ${scene.name} (${scene.actions.length} actions)`,
        payload: buildSiriIntentPayload(scene.name, 'ActivateSceneIntent'),
      });
      showToast(`${label} activated`);
    },
    [appendLog, prefs.isMockModeEnabled, prefs.language, prefs.mockLatencyMs, showToast]
  );

  const handleVoicePhrase = useCallback(
    async (phrase: string) => {
      const parsed = parseVoiceCommand(phrase, devices, scenes);
      if (parsed.kind === 'scene' && parsed.sceneId) {
        const scene = scenes.find((s) => s.id === parsed.sceneId);
        if (scene) {
          await handleTriggerScene(scene);
          return;
        }
      }
      if (parsed.kind === 'bulk_off') {
        const away = scenes.find((s) => s.id === 'away_mode');
        if (away) {
          await handleTriggerScene(away);
          return;
        }
      }
      if (parsed.kind === 'device' && parsed.deviceId && parsed.patch) {
        await executeDeviceCommand(parsed.deviceId, parsed.patch, 'Alexa', parsed.alexaJson);
        showToast(parsed.summary);
        return;
      }
      appendLog({ direction: 'ERROR', channel: 'Device', summary: `Unmatched phrase: "${phrase}"` });
      showToast(parsed.summary, true);
    },
    [appendLog, devices, executeDeviceCommand, handleTriggerScene, scenes, showToast]
  );

  const handlePairDevice = useCallback(
    (item: DiscoverableDevice) => {
      const newDev: SmartDevice = {
        id: item.id,
        name: item.name,
        nameAr: item.nameAr,
        room: item.room,
        type: item.type,
        isOnline: true,
        isOn: item.type === 'sensor',
        protocol: item.protocol,
        ipAddress: item.ipAddress,
        firmware: item.firmware,
        ...(item.type === 'switch' ? { powerWatts: 0, dailyKwh: 0.0, voltage: 230 } : {}),
        ...(item.type === 'light' ? { brightness: 80, colorTemp: 3500, rgbHex: '#FFD8A8' } : {}),
        ...(item.type === 'sensor' ? { temperature: 23.1, humidity: 48, batteryPercent: 100 } : {}),
      };
      setDevices((prev) => (prev.some((d) => d.id === item.id) ? prev : [...prev, newDev]));
      appendLogbook(newDev, 'ADDED');
      appendLog({ direction: 'IN', channel: 'Hub', summary: `Paired ${item.name} (${item.protocol})` });
      showToast(`Paired ${prefs.language === 'ar' ? item.nameAr : item.name}`);
    },
    [appendLog, appendLogbook, prefs.language, showToast]
  );

  const handleSaveHubConfig = useCallback(
    (config: HubConfig) => {
      updatePrefs({ hubConfig: config });
      appendLog({ direction: 'SYSTEM', channel: 'Hub', summary: `Backend=${config.backend} (${config.brokerHost}:${config.mqttPort})` });
    },
    [appendLog, updatePrefs]
  );

  const handleToggleIntegration = useCallback((id: AssistantId) => {
    setIntegrations((prev) =>
      prev.map((item) =>
        item.id === id
          ? {
              ...item,
              connected: !item.connected,
              syncedDeviceCount: !item.connected ? devices.length : 0,
              lastSync: !item.connected ? 'Just now' : undefined,
            }
          : item
      )
    );
  }, [devices.length]);

  const handleSyncIntegration = useCallback((id: AssistantId) => {
    const payload = id === 'google' ? buildGoogleSyncPayload(devices) : buildAlexaDirective(devices[0], { isOn: devices[0].isOn });
    setIntegrations((prev) => prev.map((item) => (item.id === id ? { ...item, lastSync: 'Just now', syncedDeviceCount: devices.length } : item)));
    appendLog({ direction: 'VOICE', channel: id === 'google' ? 'Google' : id === 'siri' ? 'Siri' : 'Alexa', summary: `Graph synced (${devices.length} endpoints)`, payload });
    showToast(`Synced ${devices.length} devices`);
  }, [appendLog, devices, showToast]);

  const handleVersionTap = () => {
    if (prefs.isDeveloperModeUnlocked) return;
    const next = versionTapCount + 1;
    setVersionTapCount(next);
    if (next >= 5) {
      updatePrefs({ isDeveloperModeUnlocked: true });
      showToast(t.devModeUnlocked);
    } else if (next >= 2) {
      showToast(`${5 - next} taps away from Developer Mode`);
    }
  };

  const handleTestHub = async () => {
    const { brokerHost, mqttPort } = prefs.hubConfig;
    if (prefs.isMockModeEnabled) {
      await new Promise((r) => setTimeout(r, Math.min(prefs.mockLatencyMs, 400)));
      appendLog({ direction: 'IN', channel: 'Hub', summary: `Mock broker reachable at ${brokerHost}:${mqttPort}` });
      showToast(`Mock hub OK (${brokerHost}:${mqttPort})`);
      return;
    }
    showToast(t.liveRepoError, true);
  };

  const handleSimulateAlexa = () => {
    const lamp = devices.find((d) => d.type === 'light') ?? devices[0];
    const nextBrightness = (lamp.brightness ?? 50) > 50 ? 25 : 90;
    executeDeviceCommand(lamp.id, { isOn: true, brightness: nextBrightness }, 'Alexa', buildAlexaDirective(lamp, { isOn: true, brightness: nextBrightness }));
    showToast(`Alexa SetBrightness(${nextBrightness}%) → ${lamp.name}`);
  };

  const handleSimulateGoogle = () => {
    const ac = devices.find((d) => d.type === 'ac') ?? devices[0];
    const nextTemp = (ac.targetTemp ?? 22) === 22 ? 20 : 22;
    executeDeviceCommand(ac.id, { isOn: true, targetTemp: nextTemp, acMode: 'cool', powerWatts: 1200 }, 'Google', buildGoogleExecutePayload(ac, { isOn: true, targetTemp: nextTemp }));
    showToast(`Google EXECUTE (${nextTemp}°C) → ${ac.name}`);
  };

  const handleSimulateSiri = () => {
    const movie = scenes.find((s) => s.id === 'movie_night');
    if (movie) {
      handleTriggerScene(movie);
      appendLog({ direction: 'VOICE', channel: 'Siri', summary: 'Siri ActivateSceneIntent(Movie Night)', payload: buildSiriIntentPayload('Movie Night', 'ActivateSceneIntent') });
    }
  };

  const smartDevices = useMemo(() => devices.filter((d) => d.type !== 'camera'), [devices]);
  const cameras = useMemo(() => devices.filter((d) => d.type === 'camera'), [devices]);
  const visibleDevices = useMemo(
    () => (selectedRoom === 'all' ? smartDevices : smartDevices.filter((d) => d.room === selectedRoom)),
    [selectedRoom, smartDevices]
  );

  const selectedDevice = useMemo(() => devices.find((d) => d.id === selectedDeviceId) ?? null, [devices, selectedDeviceId]);
  const activeCount = useMemo(() => smartDevices.filter((d) => d.type !== 'sensor' && d.isOn).length, [smartDevices]);
  const controllableCount = useMemo(() => smartDevices.filter((d) => d.type !== 'sensor').length, [smartDevices]);

  const energyList = useMemo(
    () =>
      smartDevices
        .filter((d) => d.type !== 'sensor')
        .map((d) => ({
          id: d.id,
          name: d.name,
          nameAr: d.nameAr,
          watts: d.isOn
            ? d.type === 'light'
              ? 9 * ((d.brightness ?? 100) / 100)
              : d.type === 'ac'
              ? d.powerWatts ?? 1200
              : d.powerWatts ?? 0
            : 0,
        })),
    [smartDevices]
  );
  const totalWatts = useMemo(() => energyList.reduce((sum, x) => sum + x.watts, 0), [energyList]);
  const existingIds = useMemo(() => new Set(devices.map((d) => d.id)), [devices]);
  const visibleOnCount = visibleDevices.filter((d) => d.isOn && d.type !== 'sensor').length;

  const navItems: Array<{ id: AppTab; label: string; icon: typeof Home; badge?: number }> = [
    { id: 'home', label: t.navHome, icon: Home },
    { id: 'cameras', label: t.navCameras, icon: Video, badge: foundCameras.length },
    { id: 'scenes', label: t.navScenes, icon: Sparkles },
    { id: 'devices', label: t.navDevices, icon: Radar },
    { id: 'settings', label: t.navSettings, icon: Settings },
    { id: 'code', label: t.navCode, icon: Code2 },
  ];

  const isPhonePreview = viewportMode === 'mobile';
  const showSideInspector = !isPhonePreview && (activeTab === 'home' || activeTab === 'cameras');

  const renderMainContent = () => {
    if (activeTab === 'cameras') {
      return (
        <CamerasView
          cameras={cameras}
          foundCameras={foundCameras}
          media={media}
          columns={prefs.cameraColumns}
          selectedId={selectedDeviceId}
          language={prefs.language}
          onColumnsChange={(n) => updatePrefs({ cameraColumns: n })}
          onSelectCamera={(id) => {
            setSelectedDeviceId(id);
            if (isPhonePreview || window.innerWidth < 1280) setMobileSheetOpen(true);
          }}
          onAddFoundCamera={handleAddFoundCamera}
          onDismissFoundCamera={(id) => setFoundCameras((prev) => prev.filter((c) => c.id !== id))}
          onScanCameras={() => setFoundCameras(INITIAL_FOUND_CAMERAS)}
          onCaptureMedia={handleCaptureMedia}
          onDeleteMedia={(id) => setMedia((prev) => prev.filter((m) => m.id !== id))}
          onAddManualCamera={handleAddManualCamera}
        />
      );
    }

    if (activeTab === 'scenes') {
      return (
        <ScenesView
          scenes={scenes}
          rules={rules}
          language={prefs.language}
          onTriggerScene={handleTriggerScene}
          onToggleRule={(ruleId) => setRules((prev) => prev.map((r) => (r.id === ruleId ? { ...r, enabled: !r.enabled } : r)))}
          onAddRule={(rule) => setRules((prev) => [rule, ...prev])}
        />
      );
    }

    if (activeTab === 'devices') {
      return (
        <DiscoveryView
          existingIds={existingIds}
          existingDevices={devices}
          language={prefs.language}
          onPairDevice={handlePairDevice}
        />
      );
    }

    if (activeTab === 'settings') {
      return (
        <SettingsView
          prefs={prefs}
          integrations={integrations}
          localIntegrations={localIntegrations}
          logs={logs}
          onUpdatePrefs={updatePrefs}
          onSaveHubConfig={handleSaveHubConfig}
          onToggleIntegration={handleToggleIntegration}
          onSyncIntegration={handleSyncIntegration}
          onToggleLocalIntegration={(id) =>
            setLocalIntegrations((prev) =>
              prev.map((li) => (li.id === id ? { ...li, enabled: !li.enabled, health: !li.enabled ? 'online' : 'stopped' } : li))
            )
          }
          onRemoveLocalIntegration={(id) => setLocalIntegrations((prev) => prev.filter((li) => li.id !== id))}
          onAddLocalIntegration={(kind: IntegrationKind, name: string, host: string, port: number) =>
            setLocalIntegrations((prev) => [
              ...prev,
              { id: `int-${Date.now()}`, kind, name, host, port, enabled: true, health: 'online', deviceCount: 0 },
            ])
          }
          onTestHub={handleTestHub}
          onSimulateAlexa={handleSimulateAlexa}
          onSimulateGoogle={handleSimulateGoogle}
          onSimulateSiri={handleSimulateSiri}
          onClearLogs={() => setLogs([])}
          onVersionTap={handleVersionTap}
          versionTapCount={versionTapCount}
        />
      );
    }

    if (activeTab === 'code') {
      return <KmpCodeExplorer language={prefs.language} />;
    }

    // Home Dashboard matching updated KMP HomeScreen.kt
    return (
      <div className="space-y-5">
        <HomeHero
          devices={smartDevices}
          language={prefs.language}
          statusLine={`${prefs.hubConfig.backend.replace('_', ' ')} · ${prefs.isMockModeEnabled ? t.statusMock : t.statusNominal}`}
          statusIsError={false}
        />

        {/* 3 Summary Tiles: Active, Power, Expandable Energy */}
        <div className="space-y-3">
          <div className="grid grid-cols-3 gap-3">
            <div className="glass-surface rounded-2xl p-4">
              <div className="flex h-8 w-8 items-center justify-center rounded-lg bg-[#4FD8EB]/18 text-[#006A7A] dark:text-[#4FD8EB]">
                <ToggleRight className="h-4 w-4" />
              </div>
              <p className="mt-2.5 font-mono text-lg font-bold tabular-nums text-slate-900 dark:text-white">
                {activeCount} / {controllableCount}
              </p>
              <p className="text-[11px] text-slate-500 dark:text-[#9AA6C2]">{t.activeDevices}</p>
            </div>

            <div className="glass-surface rounded-2xl p-4">
              <div className="flex h-8 w-8 items-center justify-center rounded-lg bg-[#FFB74D]/18 text-amber-700 dark:text-[#FFB74D]">
                <Bolt className="h-4 w-4" />
              </div>
              <p className="mt-2.5 font-mono text-lg font-bold tabular-nums text-slate-900 dark:text-white">
                {(totalWatts / 1000).toFixed(2)} kW
              </p>
              <p className="text-[11px] text-slate-500 dark:text-[#9AA6C2]">{t.totalPower}</p>
            </div>

            <button
              type="button"
              onClick={() => setEnergyExpanded((e) => !e)}
              className="glass-surface rounded-2xl p-4 text-start hover:border-[#5BE3A8]/50 transition-colors"
            >
              <div className="flex h-8 w-8 items-center justify-center rounded-lg bg-[#5BE3A8]/18 text-emerald-700 dark:text-[#5BE3A8]">
                <Leaf className="h-4 w-4" />
              </div>
              <p className="mt-2.5 font-mono text-lg font-bold tabular-nums text-slate-900 dark:text-white">
                {(totalWatts * 0.0042 + 1.84).toFixed(1)} kWh
              </p>
              <p className="text-[11px] text-slate-500 dark:text-[#9AA6C2]">
                {t.energyToday} {energyExpanded ? '▴' : '▾'}
              </p>
            </button>
          </div>

          {energyExpanded && <EnergyBreakdown devices={energyList} language={prefs.language} />}
        </div>

        {/* Cameras Shortcut Row */}
        {cameras.length > 0 && (
          <button
            type="button"
            onClick={() => setActiveTab('cameras')}
            className="glass-surface flex w-full items-center justify-between gap-3 rounded-2xl px-4 py-3 text-start hover:border-[#4FD8EB]/50 transition-colors"
          >
            <div className="flex items-center gap-3">
              <div className="flex h-8 w-8 items-center justify-center rounded-lg bg-[#4FD8EB]/18 text-[#006A7A] dark:text-[#4FD8EB]">
                <Video className="h-4 w-4" />
              </div>
              <span className="text-sm font-semibold text-slate-900 dark:text-[#E8ECF6]">
                {prefs.language === 'ar'
                  ? `الكاميرات: ${cameras.filter((c) => c.isOnline).length} متصلة من ${cameras.length}`
                  : `Cameras: ${cameras.filter((c) => c.isOnline).length} online of ${cameras.length}`}
              </span>
            </div>
            <ChevronRight className="h-4 w-4 text-slate-500 dark:text-[#9AA6C2]" />
          </button>
        )}

        {/* Quick Scenes Strip */}
        <section className="space-y-2.5">
          <p className="text-xs font-semibold text-slate-500 dark:text-[#9AA6C2]">
            {t.oneTapScenes}
          </p>
          <QuickScenes scenes={scenes} language={prefs.language} onRun={handleTriggerScene} />
        </section>

        {/* Room Filter Tabs + Turn off N */}
        <RoomTabs
          devices={smartDevices}
          selected={selectedRoom}
          language={prefs.language}
          onSelect={setSelectedRoom}
          visibleOnCount={visibleOnCount}
          onTurnOffVisible={() => {
            visibleDevices
              .filter((d) => d.isOn && d.type !== 'sensor')
              .forEach((d) => executeDeviceCommand(d.id, { isOn: false, powerWatts: 0 }));
          }}
        />

        {/* Devices Grid */}
        <div
          className={
            isPhonePreview
              ? 'grid grid-cols-1 gap-3'
              : 'grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-4'
          }
        >
          {visibleDevices.map((device) => (
            <DeviceCard
              key={device.id}
              device={device}
              language={prefs.language}
              selected={selectedDeviceId === device.id}
              pending={pendingIds.has(device.id)}
              onSelect={() => {
                setSelectedDeviceId(device.id);
                if (isPhonePreview || window.innerWidth < 1280) setMobileSheetOpen(true);
              }}
              onToggle={(e) => {
                e.stopPropagation();
                executeDeviceCommand(device.id, {
                  isOn: !device.isOn,
                  ...(device.type === 'switch'
                    ? { powerWatts: !device.isOn ? (device.id.includes('coffee') ? 1180 : 86) : 0 }
                    : {}),
                  ...(device.type === 'ac' ? { powerWatts: !device.isOn ? 1200 : 0 } : {}),
                });
              }}
            />
          ))}
        </div>

        {/* Logbook Timeline matching HistoryViews.kt */}
        <section className="glass-surface rounded-2xl p-5 space-y-2.5">
          <h2 className="font-display text-sm font-semibold text-slate-900 dark:text-[#E8ECF6]">
            {t.logbookTitle}
          </h2>
          <LogbookList entries={logbook} language={prefs.language} />
        </section>
      </div>
    );
  };

  return (
    <div className="relative min-h-screen w-full overflow-x-hidden hc-ambient-light dark:hc-ambient-dark text-slate-900 dark:text-[#E8ECF6] transition-colors duration-200">
      {!bgFailed && (
        <div aria-hidden="true" className="pointer-events-none fixed inset-0 z-0 opacity-0 dark:opacity-100 transition-opacity duration-300">
          <img src={AMBIENT_BG_SRC} alt="" referrerPolicy="no-referrer" onError={() => setBgFailed(true)} className="h-full w-full object-cover opacity-22" />
          <div className="absolute inset-0 bg-gradient-to-br from-[#0B1226]/90 via-[#070B14]/84 to-[#151034]/90" />
        </div>
      )}

      {/* Dismissible Mock Banner */}
      {prefs.isMockModeEnabled && !prefs.bannerDismissed && (
        <div className="relative z-30 flex items-center justify-between gap-4 border-b border-[#FFB74D]/25 bg-[#FFB74D]/15 backdrop-blur-md px-4 sm:px-6 py-2 text-xs text-amber-900 dark:text-[#FFB74D]">
          <div className="flex items-center gap-2 min-w-0">
            <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
            <span className="font-semibold whitespace-nowrap">{t.mockBanner}</span>
            <span className="hidden sm:inline opacity-80 truncate">· {t.mockBannerDetail}</span>
          </div>
          <div className="flex items-center gap-3 shrink-0">
            <button type="button" onClick={() => updatePrefs({ isMockModeEnabled: false })} className="font-semibold underline underline-offset-2 whitespace-nowrap">
              {t.switchToLive}
            </button>
            <button type="button" onClick={() => updatePrefs({ bannerDismissed: true })} aria-label={t.dismiss}>
              <X className="h-3.5 w-3.5" />
            </button>
          </div>
        </div>
      )}

      <div
        className={[
          'relative z-10 mx-auto flex min-h-screen',
          isPhonePreview
            ? 'max-w-[430px] flex-col my-6 rounded-[2.25rem] border border-slate-300/60 dark:border-white/15 shadow-2xl overflow-hidden bg-slate-100/95 dark:bg-[#070B14]/95'
            : 'w-full',
        ].join(' ')}
      >
        {/* Desktop Navigation Rail */}
        {!isPhonePreview && (
          <aside className="hidden lg:flex w-60 shrink-0 flex-col justify-between border-e border-slate-200/80 dark:border-white/8 glass-surface p-4 sticky top-0 h-screen">
            <div>
              <div className="px-3 py-3 mb-4 flex items-center justify-between">
                <span className="font-display text-lg font-bold tracking-tight text-[#006A7A] dark:text-[#4FD8EB] whitespace-nowrap">
                  {t.appName}
                </span>
              </div>

              <nav className="space-y-1">
                {navItems.map((item) => {
                  const Icon = item.icon;
                  const active = activeTab === item.id;
                  return (
                    <button
                      key={item.id}
                      type="button"
                      onClick={() => setActiveTab(item.id)}
                      className={[
                        'flex w-full items-center justify-between rounded-xl px-3.5 py-2.5 text-sm font-medium transition-colors whitespace-nowrap',
                        active
                          ? 'bg-[#006A7A]/12 dark:bg-[#4FD8EB]/15 text-[#006A7A] dark:text-[#4FD8EB]'
                          : 'text-slate-600 dark:text-[#9AA6C2] hover:bg-slate-200/60 dark:hover:bg-white/6 hover:text-slate-900 dark:hover:text-white',
                      ].join(' ')}
                    >
                      <span className="flex items-center gap-3">
                        <Icon className="h-4 w-4 shrink-0" strokeWidth={1.9} />
                        <span>{item.label}</span>
                      </span>
                      {item.badge !== undefined && item.badge > 0 && (
                        <span className="font-mono text-[11px] font-bold tabular-nums text-[#FF6B6B]">
                          {item.badge}
                        </span>
                      )}
                    </button>
                  );
                })}
              </nav>
            </div>

            <div className="space-y-2.5 pt-4 border-t border-slate-200/70 dark:border-white/8">
              <button
                type="button"
                onClick={() => setVoiceOpen(true)}
                className="flex w-full items-center justify-center gap-2 rounded-xl bg-[#006A7A] dark:bg-[#4FD8EB] py-2.5 text-xs font-semibold text-white dark:text-[#00222A] hover:opacity-90"
              >
                <Mic className="h-3.5 w-3.5" />
                {t.voiceCommand}
              </button>

              <div className="grid grid-cols-2 gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
                <button
                  type="button"
                  onClick={() => setViewportMode('desktop')}
                  className="flex items-center justify-center gap-1 rounded-lg bg-white dark:bg-[#1A2236] py-1.5 text-[11px] font-medium text-slate-900 dark:text-white shadow-sm"
                >
                  <Monitor className="h-3 w-3" />
                  {t.desktopView}
                </button>
                <button
                  type="button"
                  onClick={() => setViewportMode('mobile')}
                  className="flex items-center justify-center gap-1 rounded-lg py-1.5 text-[11px] font-medium text-slate-600 dark:text-[#9AA6C2] hover:text-slate-900 dark:hover:text-white"
                >
                  <Smartphone className="h-3 w-3" />
                  {t.mobileView}
                </button>
              </div>
            </div>
          </aside>
        )}

        {/* Content Column */}
        <div className="flex-1 flex flex-col min-w-0">
          <header
            className={[
              'flex items-center justify-between gap-4 px-5 py-4 border-b border-slate-200/70 dark:border-white/8',
              isPhonePreview ? '' : 'lg:hidden',
            ].join(' ')}
          >
            <span className="font-display text-base font-bold tracking-tight text-[#006A7A] dark:text-[#4FD8EB]">
              {t.appName}
            </span>
            {isPhonePreview ? (
              <button
                type="button"
                onClick={() => setViewportMode('desktop')}
                className="flex items-center gap-1.5 rounded-lg border border-slate-300 dark:border-white/15 px-2.5 py-1 text-xs font-medium"
              >
                <Monitor className="h-3.5 w-3.5" />
                {t.desktopView}
              </button>
            ) : (
              <button
                type="button"
                onClick={() => setVoiceOpen(true)}
                className="flex items-center gap-1.5 rounded-lg bg-[#006A7A] dark:bg-[#4FD8EB] px-3 py-1.5 text-xs font-semibold text-white dark:text-[#00222A]"
              >
                <Mic className="h-3.5 w-3.5" />
                {t.voiceCommand}
              </button>
            )}
          </header>

          <main
            className={[
              'flex-1',
              isPhonePreview ? 'p-4 pb-24 overflow-y-auto max-h-[700px]' : 'p-5 sm:p-8 pb-24 lg:pb-10',
            ].join(' ')}
          >
            {renderMainContent()}
          </main>

          {/* Bottom Nav on Mobile / Phone Preview */}
          <nav
            className={[
              'glass-surface-strong grid grid-cols-6 border-t border-slate-200/80 dark:border-white/10 px-1 py-2',
              isPhonePreview ? 'sticky bottom-0' : 'lg:hidden fixed bottom-0 inset-x-0 z-30',
            ].join(' ')}
          >
            {navItems.map((item) => {
              const Icon = item.icon;
              const active = activeTab === item.id;
              return (
                <button
                  key={item.id}
                  type="button"
                  onClick={() => setActiveTab(item.id)}
                  className={[
                    'flex flex-col items-center justify-center gap-1 py-1 text-[10px] font-medium',
                    active ? 'text-[#006A7A] dark:text-[#4FD8EB]' : 'text-slate-500 dark:text-[#9AA6C2]',
                  ].join(' ')}
                >
                  <Icon className="h-4 w-4" strokeWidth={active ? 2.2 : 1.8} />
                  <span className="truncate max-w-full px-0.5">{item.label}</span>
                </button>
              );
            })}
          </nav>
        </div>

        {/* Persistent Inspector Side Panel on Home & Cameras (matching App.kt!) */}
        {showSideInspector && (
          <aside className="hidden xl:block w-[360px] shrink-0 p-4 sticky top-0 h-screen">
            <DeviceInspector
              device={selectedDevice}
              language={prefs.language}
              pending={selectedDevice ? pendingIds.has(selectedDevice.id) : false}
              onClose={selectedDevice ? () => setSelectedDeviceId(null) : undefined}
              onUpdate={(id, patch) => executeDeviceCommand(id, patch)}
              onCameraAction={handleCameraAction}
              onCapturePhoto={(cam) => handleCaptureMedia(cam, false)}
            />
          </aside>
        )}
      </div>

      {/* Mobile Bottom Sheet Inspector */}
      {mobileSheetOpen && selectedDevice && (
        <div className="fixed inset-0 z-40 flex items-end justify-center bg-black/55 backdrop-blur-xs" onClick={() => setMobileSheetOpen(false)}>
          <div className="w-full max-w-lg" onClick={(e) => e.stopPropagation()}>
            <DeviceInspector
              device={selectedDevice}
              language={prefs.language}
              pending={pendingIds.has(selectedDevice.id)}
              isSheet
              onClose={() => setMobileSheetOpen(false)}
              onUpdate={(id, patch) => executeDeviceCommand(id, patch)}
              onCameraAction={handleCameraAction}
              onCapturePhoto={(cam) => handleCaptureMedia(cam, false)}
            />
          </div>
        </div>
      )}

      {/* Command Palette (Ctrl/Cmd + K) */}
      <VoiceCommandPalette open={voiceOpen} language={prefs.language} onClose={() => setVoiceOpen(false)} onExecute={handleVoicePhrase} />

      {/* Toast */}
      {toast && (
        <div className="fixed bottom-20 lg:bottom-6 left-1/2 -translate-x-1/2 z-50 px-4 pointer-events-none">
          <div
            className={[
              'rounded-xl px-4 py-2.5 text-xs font-medium shadow-xl backdrop-blur-md border',
              toast.isError
                ? 'bg-rose-950/92 border-[#FF6B6B]/40 text-rose-100'
                : 'bg-[#0E1422]/94 border-white/15 text-[#E8ECF6]',
            ].join(' ')}
          >
            {toast.message}
          </div>
        </div>
      )}
    </div>
  );
}
