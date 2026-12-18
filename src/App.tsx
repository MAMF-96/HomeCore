import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertTriangle,
  Code2,
  Home,
  Mic,
  Monitor,
  Power,
  Radar,
  Settings,
  Smartphone,
  Sparkles,
  X,
} from 'lucide-react';
import { DeviceCard } from './components/DeviceCard';
import { DeviceInspector } from './components/DeviceInspector';
import { DiscoveryView } from './components/DiscoveryView';
import { KmpCodeExplorer } from './components/KmpCodeExplorer';
import { ScenesView } from './components/ScenesView';
import { SettingsView } from './components/SettingsView';
import { VoiceCommandPalette } from './components/VoiceCommandPalette';
import {
  INITIAL_DEVICES,
  INITIAL_INTEGRATIONS,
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
  HubConfig,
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

  const [activeTab, setActiveTab] = useState<AppTab>('home');
  const [selectedRoom, setSelectedRoom] = useState<RoomId>('all');
  const [selectedDeviceId, setSelectedDeviceId] = useState<string | null>(
    INITIAL_DEVICES[0].id
  );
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
      summary: `DynamicSmartHomeRepository booted (${prefs.isMockModeEnabled ? 'Mock' : 'Live'} source active)`,
    },
    {
      id: 'init-2',
      timestamp: nowTime(),
      source: prefs.isMockModeEnabled ? 'MOCK' : 'LIVE',
      direction: 'VOICE',
      channel: 'Google',
      summary: 'SYNC graph initialized (9 endpoints registered)',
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

  // Sync preferences to localStorage, html .dark class, and RTL direction
  useEffect(() => {
    PreferencesStorage.savePreferences(prefs);
    const root = document.documentElement;
    root.classList.toggle('dark', prefs.theme === 'dark');
    root.dir = prefs.language === 'ar' ? 'rtl' : 'ltr';
    root.lang = prefs.language;
  }, [prefs]);

  useEffect(() => {
    PreferencesStorage.saveDevices(devices);
  }, [devices]);

  useEffect(() => {
    PreferencesStorage.saveScenes(scenes);
  }, [scenes]);

  useEffect(() => {
    PreferencesStorage.saveRules(rules);
  }, [rules]);

  useEffect(() => {
    PreferencesStorage.saveIntegrations(integrations);
  }, [integrations]);

  // Simulated sensor drift in Mock Mode
  useEffect(() => {
    if (!prefs.isMockModeEnabled) return;
    const id = window.setInterval(() => {
      setDevices((prev) =>
        prev.map((d) => {
          if (d.type === 'sensor') {
            const tempDelta = (Math.random() - 0.5) * 0.2;
            const humDelta = Math.random() > 0.6 ? (Math.random() > 0.5 ? 1 : -1) : 0;
            return {
              ...d,
              temperature: Number(((d.temperature ?? 23) + tempDelta).toFixed(1)),
              humidity: Math.min(80, Math.max(25, (d.humidity ?? 46) + humDelta)),
            };
          }
          if (d.type === 'switch' && d.isOn && (d.powerWatts ?? 0) > 0) {
            const jitter = (Math.random() - 0.5) * 6;
            return {
              ...d,
              powerWatts: Math.max(5, Math.round((d.powerWatts ?? 100) + jitter)),
            };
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

  // Core DynamicSmartHomeRepository command executor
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

        setDevices((prev) =>
          prev.map((d) => (d.id === deviceId ? { ...d, ...patch } : d))
        );
        appendLog({
          direction: channel === 'Device' ? 'OUT' : 'VOICE',
          channel,
          summary: `${target.name} → ${Object.entries(patch)
            .map(([k, v]) => `${k}=${v}`)
            .join(', ')}`,
          payload: payloadJson,
          latencyMs: latency,
        });
      } else {
        // Live mode: try real REST call against configured hub endpoint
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
          const latencyMs = Math.round(performance.now() - start);
          if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
          setDevices((prev) =>
            prev.map((d) => (d.id === deviceId ? { ...d, ...patch } : d))
          );
          appendLog({
            direction: 'OUT',
            channel,
            summary: `LIVE OK → ${target.name}`,
            payload: payloadJson,
            latencyMs,
          });
        } catch (err) {
          const latencyMs = Math.round(performance.now() - start);
          appendLog({
            direction: 'ERROR',
            channel: 'Hub',
            summary: `LIVE unreachable (${url}): ${err instanceof Error ? err.message : 'Network error'}`,
            payload: payloadJson,
            latencyMs,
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
    [appendLog, devices, prefs.hubConfig, prefs.isMockModeEnabled, prefs.mockLatencyMs, prefs.simulateErrors, showToast, t.liveRepoError, t.mockErrorInjected]
  );

  const handleTriggerScene = useCallback(
    async (scene: SmartScene) => {
      const label = prefs.language === 'ar' ? scene.nameAr : scene.name;
      if (prefs.isMockModeEnabled && prefs.mockLatencyMs > 0) {
        await new Promise((r) => setTimeout(r, Math.min(prefs.mockLatencyMs, 800)));
      }
      setDevices((prev) =>
        prev.map((d) => {
          const match = scene.actions.find((a) => a.deviceId === d.id);
          return match ? { ...d, ...match.patch } : d;
        })
      );
      setScenes((prev) =>
        prev.map((s) =>
          s.id === scene.id ? { ...s, lastTriggered: 'Just now' } : s
        )
      );
      appendLog({
        direction: 'OUT',
        channel: 'Device',
        summary: `Scene activated: ${scene.name} (${scene.actions.length} actions)`,
        payload: buildSiriIntentPayload(scene.name, 'ActivateSceneIntent'),
        latencyMs: prefs.isMockModeEnabled ? prefs.mockLatencyMs : undefined,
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
        const away = scenes.find((s) => s.id === 'scene-away');
        if (away) {
          await handleTriggerScene(away);
          return;
        }
      }
      if (parsed.kind === 'device' && parsed.deviceId && parsed.patch) {
        await executeDeviceCommand(
          parsed.deviceId,
          parsed.patch,
          'Alexa',
          parsed.alexaJson
        );
        showToast(parsed.summary);
        return;
      }
      appendLog({
        direction: 'ERROR',
        channel: 'Device',
        summary: `Unmatched voice phrase: "${phrase}"`,
      });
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
        ...(item.type === 'light' ? { brightness: 80, colorTemp: 3500, rgbHex: '#f5b067' } : {}),
        ...(item.type === 'sensor' ? { temperature: 23.1, humidity: 48, batteryPercent: 100 } : {}),
      };
      setDevices((prev) => (prev.some((d) => d.id === item.id) ? prev : [...prev, newDev]));
      appendLog({
        direction: 'IN',
        channel: 'Hub',
        summary: `Paired ${item.name} via ${item.protocol} (${item.ipAddress})`,
      });
      showToast(`Paired ${prefs.language === 'ar' ? item.nameAr : item.name}`);
    },
    [appendLog, prefs.language, showToast]
  );

  const handleSaveHubConfig = useCallback(
    (config: HubConfig) => {
      updatePrefs({ hubConfig: config });
      appendLog({
        direction: 'SYSTEM',
        channel: 'Hub',
        summary: `Saved hub config: ${config.brokerHost}:${config.mqttPort} (${config.topicPrefix})`,
      });
    },
    [appendLog, updatePrefs]
  );

  const handleToggleIntegration = useCallback(
    (id: AssistantId) => {
      setIntegrations((prev) =>
        prev.map((item) => {
          if (item.id !== id) return item;
          const nextConnected = !item.connected;
          appendLog({
            direction: 'SYSTEM',
            channel:
              id === 'alexa'
                ? 'Alexa'
                : id === 'google'
                ? 'Google'
                : id === 'siri'
                ? 'Siri'
                : 'Webhook',
            summary: `${item.name} ${nextConnected ? 'linked' : 'unlinked'}`,
          });
          return {
            ...item,
            connected: nextConnected,
            syncedDeviceCount: nextConnected ? devices.length : 0,
            lastSync: nextConnected ? 'Just now' : undefined,
          };
        })
      );
    },
    [appendLog, devices.length]
  );

  const handleSyncIntegration = useCallback(
    (id: AssistantId) => {
      const payload =
        id === 'google'
          ? buildGoogleSyncPayload(devices)
          : id === 'siri'
          ? buildSiriIntentPayload('All Scenes & Devices', 'ActivateSceneIntent')
          : buildAlexaDirective(devices[0], { isOn: devices[0].isOn });
      setIntegrations((prev) =>
        prev.map((item) =>
          item.id === id
            ? { ...item, lastSync: 'Just now', syncedDeviceCount: devices.length }
            : item
        )
      );
      appendLog({
        direction: 'VOICE',
        channel:
          id === 'alexa'
            ? 'Alexa'
            : id === 'google'
            ? 'Google'
            : id === 'siri'
            ? 'Siri'
            : 'Webhook',
        summary: `Graph synced (${devices.length} endpoints)`,
        payload,
      });
      showToast(`Synced ${devices.length} devices`);
    },
    [appendLog, devices, showToast]
  );

  const handleVersionTap = () => {
    if (prefs.isDeveloperModeUnlocked) return;
    const next = versionTapCount + 1;
    setVersionTapCount(next);
    if (next >= 5) {
      updatePrefs({ isDeveloperModeUnlocked: true });
      showToast(t.devModeUnlocked);
      appendLog({
        direction: 'SYSTEM',
        channel: 'Hub',
        summary: 'Developer Mode unlocked (5 taps)',
      });
    } else if (next >= 2) {
      showToast(`${5 - next} taps away from Developer Mode`);
    }
  };

  const handleTestHub = async () => {
    const { brokerHost, mqttPort, httpPort } = prefs.hubConfig;
    if (prefs.isMockModeEnabled) {
      await new Promise((r) => setTimeout(r, Math.min(prefs.mockLatencyMs, 500)));
      appendLog({
        direction: 'IN',
        channel: 'Hub',
        summary: `Mock broker reachable at ${brokerHost}:${mqttPort}`,
        latencyMs: prefs.mockLatencyMs,
      });
      showToast(`Mock hub OK (${brokerHost}:${mqttPort})`);
      return;
    }
    try {
      const resp = await fetch(`http://${brokerHost}:${httpPort}/health`);
      appendLog({
        direction: 'IN',
        channel: 'Hub',
        summary: `Live hub responded HTTP ${resp.status}`,
      });
      showToast(`Hub OK (HTTP ${resp.status})`);
    } catch {
      appendLog({
        direction: 'ERROR',
        channel: 'Hub',
        summary: `Live hub unreachable at http://${brokerHost}:${httpPort}/health`,
      });
      showToast(t.liveRepoError, true);
    }
  };

  const handleSimulateAlexa = () => {
    const lamp = devices.find((d) => d.type === 'light') ?? devices[0];
    const nextBrightness = (lamp.brightness ?? 50) > 50 ? 25 : 90;
    const patch = { isOn: true, brightness: nextBrightness };
    executeDeviceCommand(lamp.id, patch, 'Alexa', buildAlexaDirective(lamp, patch));
    showToast(`Alexa SetBrightness(${nextBrightness}%) → ${lamp.name}`);
  };

  const handleSimulateGoogle = () => {
    const ac = devices.find((d) => d.type === 'ac') ?? devices[0];
    const nextTemp = (ac.targetTemp ?? 22) === 22 ? 20 : 22;
    const patch = { isOn: true, targetTemp: nextTemp, acMode: 'cool' as const, powerWatts: 960 };
    executeDeviceCommand(ac.id, patch, 'Google', buildGoogleExecutePayload(ac, patch));
    showToast(`Google EXECUTE (${nextTemp}°C) → ${ac.name}`);
  };

  const handleSimulateSiri = () => {
    const movie = scenes.find((s) => s.id === 'scene-movie');
    if (movie) {
      handleTriggerScene(movie);
      appendLog({
        direction: 'VOICE',
        channel: 'Siri',
        summary: 'Siri ActivateSceneIntent(Movie Night)',
        payload: buildSiriIntentPayload('Movie Night', 'ActivateSceneIntent'),
      });
    }
  };

  // Derived dashboard metrics
  const filteredDevices = useMemo(
    () =>
      selectedRoom === 'all'
        ? devices
        : devices.filter((d) => d.room === selectedRoom),
    [devices, selectedRoom]
  );

  const selectedDevice = useMemo(
    () => devices.find((d) => d.id === selectedDeviceId) ?? null,
    [devices, selectedDeviceId]
  );

  const activeCount = useMemo(
    () => devices.filter((d) => d.type !== 'sensor' && d.isOn).length,
    [devices]
  );
  const controllableCount = useMemo(
    () => devices.filter((d) => d.type !== 'sensor').length,
    [devices]
  );
  const totalWatts = useMemo(
    () =>
      devices.reduce(
        (sum, d) => sum + (d.isOn && typeof d.powerWatts === 'number' ? d.powerWatts : 0),
        0
      ),
    [devices]
  );

  const existingIds = useMemo(() => new Set(devices.map((d) => d.id)), [devices]);

  const navItems: Array<{ id: AppTab; label: string; icon: typeof Home }> = [
    { id: 'home', label: t.navHome, icon: Home },
    { id: 'scenes', label: t.navScenes, icon: Sparkles },
    { id: 'devices', label: t.navDevices, icon: Radar },
    { id: 'settings', label: t.navSettings, icon: Settings },
    { id: 'code', label: t.navCode, icon: Code2 },
  ];

  const isPhonePreview = viewportMode === 'mobile';

  const renderMainContent = () => {
    if (activeTab === 'scenes') {
      return (
        <ScenesView
          scenes={scenes}
          rules={rules}
          language={prefs.language}
          onTriggerScene={handleTriggerScene}
          onToggleRule={(ruleId) =>
            setRules((prev) =>
              prev.map((r) => (r.id === ruleId ? { ...r, enabled: !r.enabled } : r))
            )
          }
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
          logs={logs}
          onUpdatePrefs={updatePrefs}
          onSaveHubConfig={handleSaveHubConfig}
          onToggleIntegration={handleToggleIntegration}
          onSyncIntegration={handleSyncIntegration}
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

    // Home Dashboard
    return (
      <div
        className={
          isPhonePreview
            ? 'space-y-5'
            : 'grid grid-cols-1 xl:grid-cols-12 gap-6 items-start'
        }
      >
        <div className={isPhonePreview ? 'space-y-5' : 'xl:col-span-8 space-y-6'}>
          {/* Compact Summary Row */}
          <div className="glass-surface grid grid-cols-3 divide-x divide-slate-200/70 dark:divide-white/8 rounded-2xl">
            <div className="p-4 sm:p-5">
              <p className="text-xs text-slate-500 dark:text-slate-400">{t.activeDevices}</p>
              <p className="mt-1 font-mono text-xl sm:text-2xl font-semibold tabular-nums text-slate-900 dark:text-white">
                {activeCount}
                <span className="text-xs font-normal text-slate-500 dark:text-slate-400">
                  /{controllableCount}
                </span>
              </p>
            </div>
            <div className="p-4 sm:p-5">
              <p className="text-xs text-slate-500 dark:text-slate-400">{t.totalPower}</p>
              <p className="mt-1 font-mono text-xl sm:text-2xl font-semibold tabular-nums text-slate-900 dark:text-white">
                {Math.round(totalWatts)}
                <span className="ms-1 text-xs font-normal text-slate-500 dark:text-slate-400">
                  {t.watts}
                </span>
              </p>
            </div>
            <div className="p-4 sm:p-5">
              <p className="text-xs text-slate-500 dark:text-slate-400">{t.homeStatus}</p>
              <p className="mt-1 font-display text-sm sm:text-base font-semibold text-amber-600 dark:text-amber-300 truncate">
                {prefs.isMockModeEnabled ? t.statusMock : t.statusNominal}
              </p>
            </div>
          </div>

          {/* Room Filter Bar + Voice Trigger */}
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div className="flex flex-wrap items-center gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
              {(
                [
                  { id: 'all', label: t.roomAll },
                  { id: 'living_room', label: t.roomLiving },
                  { id: 'bedroom', label: t.roomBedroom },
                  { id: 'kitchen', label: t.roomKitchen },
                ] as Array<{ id: RoomId; label: string }>
              ).map((room) => (
                <button
                  key={room.id}
                  type="button"
                  onClick={() => setSelectedRoom(room.id)}
                  className={[
                    'rounded-lg px-3.5 py-1.5 text-xs font-medium transition-colors whitespace-nowrap shrink-0',
                    selectedRoom === room.id
                      ? 'bg-white dark:bg-slate-800 text-slate-900 dark:text-white shadow-sm'
                      : 'text-slate-600 dark:text-slate-400 hover:text-slate-900 dark:hover:text-white',
                  ].join(' ')}
                >
                  {room.label}
                </button>
              ))}
            </div>

            <div className="flex items-center gap-2">
              <button
                type="button"
                onClick={() => {
                  const away = scenes.find((s) => s.id === 'scene-away');
                  if (away) handleTriggerScene(away);
                }}
                className="flex items-center gap-1.5 rounded-xl border border-slate-300 dark:border-white/12 bg-white/70 dark:bg-white/6 px-3 py-2 text-xs font-medium text-slate-700 dark:text-slate-200 hover:bg-slate-200/70 dark:hover:bg-white/12 whitespace-nowrap"
              >
                <Power className="h-3.5 w-3.5" />
                {t.allOff}
              </button>
              <button
                type="button"
                onClick={() => setVoiceOpen(true)}
                className="flex items-center gap-1.5 rounded-xl bg-amber-500 px-3.5 py-2 text-xs font-semibold text-slate-950 hover:bg-amber-400 transition-colors whitespace-nowrap"
              >
                <Mic className="h-3.5 w-3.5" />
                {t.voiceCommand}
              </button>
            </div>
          </div>

          {/* Device Grid */}
          <div
            className={
              isPhonePreview
                ? 'grid grid-cols-1 gap-3.5'
                : 'grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-4'
            }
          >
            {filteredDevices.map((device) => (
              <DeviceCard
                key={device.id}
                device={device}
                language={prefs.language}
                selected={selectedDeviceId === device.id}
                pending={pendingIds.has(device.id)}
                onSelect={() => {
                  setSelectedDeviceId(device.id);
                  if (isPhonePreview || window.innerWidth < 1280) {
                    setMobileSheetOpen(true);
                  }
                }}
                onToggle={(e) => {
                  e.stopPropagation();
                  executeDeviceCommand(device.id, {
                    isOn: !device.isOn,
                    ...(device.type === 'switch'
                      ? { powerWatts: !device.isOn ? (device.id.includes('espresso') ? 1180 : 124) : 0 }
                      : {}),
                    ...(device.type === 'ac'
                      ? { powerWatts: !device.isOn ? 940 : 0 }
                      : {}),
                  });
                }}
              />
            ))}
          </div>
        </div>

        {/* Desktop Persistent Side Panel Inspector */}
        {!isPhonePreview && (
          <aside className="hidden xl:block xl:col-span-4 sticky top-6">
            <DeviceInspector
              device={selectedDevice}
              language={prefs.language}
              pending={selectedDevice ? pendingIds.has(selectedDevice.id) : false}
              onUpdate={(id, patch) => executeDeviceCommand(id, patch)}
            />
          </aside>
        )}
      </div>
    );
  };

  return (
    <div className="relative min-h-screen w-full overflow-x-hidden bg-slate-100 dark:bg-[#080B10] text-slate-900 dark:text-slate-100 transition-colors duration-200">
      {/* Ambient Architectural Backdrop (Dark mode subtle depth) */}
      {!bgFailed && (
        <div
          aria-hidden="true"
          className="pointer-events-none fixed inset-0 z-0 opacity-0 dark:opacity-100 transition-opacity duration-300"
        >
          <img
            src={AMBIENT_BG_SRC}
            alt=""
            referrerPolicy="no-referrer"
            onError={() => setBgFailed(true)}
            className="h-full w-full object-cover opacity-35"
          />
          <div className="absolute inset-0 bg-gradient-to-br from-[#080B10]/90 via-[#080B10]/78 to-[#0B1018]/92" />
        </div>
      )}

      {/* Subtle dismissible Mock Mode Top Banner */}
      {prefs.isMockModeEnabled && !prefs.bannerDismissed && (
        <div className="relative z-30 flex items-center justify-between gap-4 border-b border-amber-500/25 bg-amber-500/15 backdrop-blur-md px-4 sm:px-6 py-2 text-xs text-amber-900 dark:text-amber-200">
          <div className="flex items-center gap-2 min-w-0">
            <AlertTriangle className="h-3.5 w-3.5 shrink-0 text-amber-600 dark:text-amber-400" />
            <span className="font-semibold whitespace-nowrap">{t.mockBanner}</span>
            <span className="hidden sm:inline text-amber-800/80 dark:text-amber-200/80 truncate">
              · {t.mockBannerDetail}
            </span>
          </div>
          <div className="flex items-center gap-3 shrink-0">
            <button
              type="button"
              onClick={() => updatePrefs({ isMockModeEnabled: false })}
              className="font-medium underline underline-offset-2 hover:opacity-80 whitespace-nowrap"
            >
              {t.switchToLive}
            </button>
            <button
              type="button"
              onClick={() => updatePrefs({ bannerDismissed: true })}
              aria-label={t.dismiss}
              className="hover:opacity-75"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </div>
        </div>
      )}

      {/* App Shell */}
      <div
        className={[
          'relative z-10 mx-auto flex min-h-screen',
          isPhonePreview ? 'max-w-[430px] flex-col my-6 rounded-[2.25rem] border border-slate-300/60 dark:border-white/15 shadow-2xl overflow-hidden bg-slate-100/90 dark:bg-[#0B0F17]/95' : 'w-full',
        ].join(' ')}
      >
        {/* Desktop Navigation Rail (Hidden in Phone Preview & narrow viewports) */}
        {!isPhonePreview && (
          <aside className="hidden lg:flex w-60 shrink-0 flex-col justify-between border-e border-slate-200/80 dark:border-white/8 glass-surface p-4 sticky top-0 h-screen">
            <div>
              {/* Brand Wordmark */}
              <div className="px-3 py-3 mb-4">
                <span className="font-display text-lg font-bold tracking-tight text-slate-900 dark:text-white whitespace-nowrap">
                  {t.appName}
                </span>
              </div>

              {/* Navigation links */}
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
                        'flex w-full items-center gap-3 rounded-xl px-3.5 py-2.5 text-sm font-medium transition-colors whitespace-nowrap',
                        active
                          ? 'bg-amber-500/15 text-amber-700 dark:text-amber-300'
                          : 'text-slate-600 dark:text-slate-400 hover:bg-slate-200/60 dark:hover:bg-white/6 hover:text-slate-900 dark:hover:text-white',
                      ].join(' ')}
                    >
                      <Icon className="h-4 w-4 shrink-0" strokeWidth={1.9} />
                      <span>{item.label}</span>
                    </button>
                  );
                })}
              </nav>
            </div>

            {/* Bottom adaptive preview switcher (Desktop vs Mobile) */}
            <div className="space-y-2 pt-4 border-t border-slate-200/70 dark:border-white/8">
              <div className="grid grid-cols-2 gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
                <button
                  type="button"
                  onClick={() => setViewportMode('desktop')}
                  className="flex items-center justify-center gap-1 rounded-lg bg-white dark:bg-slate-800 py-1.5 text-[11px] font-medium text-slate-900 dark:text-white shadow-sm"
                >
                  <Monitor className="h-3 w-3" />
                  {t.desktopView}
                </button>
                <button
                  type="button"
                  onClick={() => setViewportMode('mobile')}
                  className="flex items-center justify-center gap-1 rounded-lg py-1.5 text-[11px] font-medium text-slate-600 dark:text-slate-400 hover:text-slate-900 dark:hover:text-white"
                >
                  <Smartphone className="h-3 w-3" />
                  {t.mobileView}
                </button>
              </div>
            </div>
          </aside>
        )}

        {/* Main Content Viewport */}
        <div className="flex-1 flex flex-col min-w-0">
          {/* Compact Top Bar inside phone preview or mobile */}
          <header
            className={[
              'flex items-center justify-between gap-4 px-5 py-4 border-b border-slate-200/70 dark:border-white/8',
              isPhonePreview ? '' : 'lg:hidden',
            ].join(' ')}
          >
            <span className="font-display text-base font-bold tracking-tight text-slate-900 dark:text-white whitespace-nowrap">
              {t.appName}
            </span>
            {isPhonePreview ? (
              <button
                type="button"
                onClick={() => setViewportMode('desktop')}
                className="flex items-center gap-1.5 rounded-lg border border-slate-300 dark:border-white/15 px-2.5 py-1 text-xs font-medium text-slate-700 dark:text-slate-200 hover:bg-slate-200/60 dark:hover:bg-white/8 whitespace-nowrap"
              >
                <Monitor className="h-3.5 w-3.5" />
                {t.desktopView}
              </button>
            ) : (
              <button
                type="button"
                onClick={() => setVoiceOpen(true)}
                className="flex items-center gap-1.5 rounded-lg bg-amber-500 px-3 py-1.5 text-xs font-semibold text-slate-950 whitespace-nowrap"
              >
                <Mic className="h-3.5 w-3.5" />
                {t.voiceCommand}
              </button>
            )}
          </header>

          {/* Main scrollable body */}
          <main
            className={[
              'flex-1',
              isPhonePreview ? 'p-4 pb-24 overflow-y-auto max-h-[700px]' : 'p-5 sm:p-8 pb-24 lg:pb-10',
            ].join(' ')}
          >
            {renderMainContent()}
          </main>

          {/* Mobile Bottom Navigation Bar */}
          <nav
            className={[
              'glass-surface-strong grid grid-cols-5 border-t border-slate-200/80 dark:border-white/10 px-1 py-2',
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
                    'flex flex-col items-center justify-center gap-1 py-1 text-[10px] font-medium transition-colors',
                    active
                      ? 'text-amber-600 dark:text-amber-400'
                      : 'text-slate-500 dark:text-slate-400',
                  ].join(' ')}
                >
                  <Icon className="h-4 w-4" strokeWidth={active ? 2.2 : 1.8} />
                  <span className="truncate max-w-full px-1">{item.label}</span>
                </button>
              );
            })}
          </nav>
        </div>
      </div>

      {/* Mobile / Compact Modal Bottom Sheet Device Inspector */}
      {mobileSheetOpen && selectedDevice && (
        <div
          className="fixed inset-0 z-40 flex items-end justify-center bg-black/55 backdrop-blur-xs"
          onClick={() => setMobileSheetOpen(false)}
        >
          <div
            className="w-full max-w-lg"
            onClick={(e) => e.stopPropagation()}
          >
            <DeviceInspector
              device={selectedDevice}
              language={prefs.language}
              pending={pendingIds.has(selectedDevice.id)}
              isSheet
              onClose={() => setMobileSheetOpen(false)}
              onUpdate={(id, patch) => executeDeviceCommand(id, patch)}
            />
          </div>
        </div>
      )}

      {/* Voice / Text Command Palette */}
      <VoiceCommandPalette
        open={voiceOpen}
        language={prefs.language}
        onClose={() => setVoiceOpen(false)}
        onExecute={handleVoicePhrase}
      />

      {/* Toast Feedback */}
      {toast && (
        <div className="fixed bottom-20 lg:bottom-6 left-1/2 -translate-x-1/2 z-50 px-4 pointer-events-none">
          <div
            className={[
              'rounded-xl px-4 py-2.5 text-xs font-medium shadow-xl backdrop-blur-md border',
              toast.isError
                ? 'bg-rose-950/90 border-rose-500/40 text-rose-100'
                : 'bg-slate-900/92 border-white/15 text-slate-100',
            ].join(' ')}
          >
            {toast.message}
          </div>
        </div>
      )}
    </div>
  );
}
