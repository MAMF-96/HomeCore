import { useState } from 'react';
import {
  Check,
  Copy,
  Globe,
  Link2,
  Moon,
  Plus,
  RefreshCw,
  Server,
  ShieldAlert,
  Sun,
  Terminal,
  Trash2,
  Unlink2,
  Wrench,
} from 'lucide-react';
import { STRINGS } from '../i18n/strings';
import type {
  AssistantId,
  BackendType,
  DebugLogEntry,
  HubConfig,
  IntegrationKind,
  Language,
  LocalIntegration,
  PreferencesState,
  ThemeMode,
  VoiceIntegration,
} from '../types/smartHome';

interface SettingsViewProps {
  prefs: PreferencesState;
  integrations: VoiceIntegration[];
  localIntegrations: LocalIntegration[];
  logs: DebugLogEntry[];
  onUpdatePrefs: (patch: Partial<PreferencesState>) => void;
  onSaveHubConfig: (config: HubConfig) => void;
  onToggleIntegration: (id: AssistantId) => void;
  onSyncIntegration: (id: AssistantId) => void;
  onToggleLocalIntegration: (id: string) => void;
  onRemoveLocalIntegration: (id: string) => void;
  onAddLocalIntegration: (kind: IntegrationKind, name: string, host: string, port: number) => void;
  onTestHub: () => void;
  onSimulateAlexa: () => void;
  onSimulateGoogle: () => void;
  onSimulateSiri: () => void;
  onClearLogs: () => void;
  onVersionTap: () => void;
  versionTapCount: number;
}

const INTEGRATION_DEFAULTS: Record<IntegrationKind, { label: string; port: number; color: string }> = {
  MQTT: { label: 'MQTT Broker', port: 1883, color: '#8B7CF6' },
  SHELLY: { label: 'Shelly', port: 80, color: '#4FD8EB' },
  TASMOTA: { label: 'Tasmota', port: 80, color: '#FFB74D' },
  ESPHOME: { label: 'ESPHome', port: 80, color: '#5BE3A8' },
  CAMERA: { label: 'IP Camera', port: 80, color: '#FF6B6B' },
  V720: { label: 'V720 (AP)', port: 6123, color: '#FF6B6B' },
  PV_NOVATEK: { label: 'PV / LawMate', port: 80, color: '#FF6B6B' },
};

export function SettingsView({
  prefs,
  integrations,
  localIntegrations,
  logs,
  onUpdatePrefs,
  onSaveHubConfig,
  onToggleIntegration,
  onSyncIntegration,
  onToggleLocalIntegration,
  onRemoveLocalIntegration,
  onAddLocalIntegration,
  onTestHub,
  onSimulateAlexa,
  onSimulateGoogle,
  onSimulateSiri,
  onClearLogs,
  onVersionTap,
  versionTapCount,
}: SettingsViewProps) {
  const t = STRINGS[prefs.language];
  const [hubDraft, setHubDraft] = useState<HubConfig>(prefs.hubConfig);
  const [hubSaved, setHubSaved] = useState(false);
  const [logFilter, setLogFilter] = useState<'ALL' | 'Camera' | 'Alexa' | 'Google' | 'Siri' | 'ERROR'>('ALL');
  const [copiedLogId, setCopiedLogId] = useState<string | null>(null);
  const [addingInt, setAddingInt] = useState(false);
  const [intKind, setIntKind] = useState<IntegrationKind>('SHELLY');
  const [intName, setIntName] = useState('');
  const [intHost, setIntHost] = useState('192.168.1.50');

  const visibleLogs = logs.filter((entry) => {
    if (logFilter === 'ALL') return true;
    if (logFilter === 'ERROR') return entry.direction === 'ERROR';
    return entry.channel === logFilter;
  });

  const handleSaveHub = (e: React.FormEvent) => {
    e.preventDefault();
    onSaveHubConfig(hubDraft);
    setHubSaved(true);
    setTimeout(() => setHubSaved(false), 1600);
  };

  const handleCopyPayload = async (id: string, payload: string) => {
    try {
      await navigator.clipboard.writeText(payload);
      setCopiedLogId(id);
      setTimeout(() => setCopiedLogId(null), 1400);
    } catch {
      // ignore
    }
  };

  const tapsRemaining = Math.max(0, 5 - versionTapCount);

  return (
    <div className="space-y-8 max-w-5xl">
      <h1 className="font-display text-2xl font-bold tracking-tight text-slate-900 dark:text-[#E8ECF6]">
        {t.settingsTitle}
      </h1>

      {/* Appearance & Locale */}
      <section className="glass-surface rounded-2xl p-6 space-y-5">
        <div className="flex items-center gap-2.5">
          <Globe className="h-4 w-4 text-[#006A7A] dark:text-[#4FD8EB]" />
          <h2 className="font-display text-base font-semibold text-slate-900 dark:text-[#E8ECF6]">
            {t.appearanceTitle}
          </h2>
        </div>

        <div className="grid grid-cols-1 md:grid-cols-2 gap-6">
          <div className="flex items-center justify-between gap-4">
            <span className="text-sm text-slate-700 dark:text-[#E8ECF6]">{t.themeLabel}</span>
            <div className="inline-flex items-center gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
              {(['dark', 'light'] as ThemeMode[]).map((mode) => (
                <button
                  key={mode}
                  type="button"
                  onClick={() => onUpdatePrefs({ theme: mode })}
                  className={[
                    'flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-medium transition-colors whitespace-nowrap',
                    prefs.theme === mode
                      ? 'bg-white dark:bg-[#1A2236] text-slate-900 dark:text-[#4FD8EB] shadow-sm'
                      : 'text-slate-600 dark:text-[#9AA6C2]',
                  ].join(' ')}
                >
                  {mode === 'dark' ? <Moon className="h-3.5 w-3.5" /> : <Sun className="h-3.5 w-3.5" />}
                  {mode === 'dark' ? t.dark : t.light}
                </button>
              ))}
            </div>
          </div>

          <div className="flex items-center justify-between gap-4">
            <span className="text-sm text-slate-700 dark:text-[#E8ECF6]">{t.languageLabel}</span>
            <div className="inline-flex items-center gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
              {(['en', 'ar'] as Language[]).map((lang) => (
                <button
                  key={lang}
                  type="button"
                  onClick={() => onUpdatePrefs({ language: lang })}
                  className={[
                    'rounded-lg px-3 py-1.5 text-xs font-medium transition-colors whitespace-nowrap',
                    prefs.language === lang
                      ? 'bg-white dark:bg-[#1A2236] text-slate-900 dark:text-[#4FD8EB] shadow-sm'
                      : 'text-slate-600 dark:text-[#9AA6C2]',
                  ].join(' ')}
                >
                  {lang === 'en' ? 'English (LTR)' : 'العربية (RTL)'}
                </button>
              ))}
            </div>
          </div>
        </div>
      </section>

      {/* Hub Backend Selector + Local Integrations */}
      <section className="glass-surface rounded-2xl p-6 space-y-5">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <h2 className="font-display text-base font-semibold text-slate-900 dark:text-[#E8ECF6]">
              {t.integrationsTitle}
            </h2>
            <p className="mt-1 text-xs text-slate-500 dark:text-[#9AA6C2]">
              {t.integrationsSubtitle}
            </p>
          </div>
          <button
            type="button"
            onClick={() => setAddingInt((v) => !v)}
            className="flex items-center gap-1.5 rounded-xl bg-[#006A7A] dark:bg-[#4FD8EB] px-3 py-2 text-xs font-semibold text-white dark:text-[#00222A] whitespace-nowrap"
          >
            <Plus className="h-3.5 w-3.5" />
            {t.addIntegration}
          </button>
        </div>

        {/* BackendType switcher matching SmartHomeModels.kt */}
        <div className="inline-flex flex-wrap items-center gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
          {(
            [
              { id: 'LOCAL_HUB', label: 'Local Hub' },
              { id: 'HOME_ASSISTANT', label: 'Home Assistant' },
              { id: 'HOMECORE_HUB', label: 'HomeCore Hub' },
            ] as Array<{ id: BackendType; label: string }>
          ).map((b) => (
            <button
              key={b.id}
              type="button"
              onClick={() => {
                const next = { ...hubDraft, backend: b.id };
                setHubDraft(next);
                onSaveHubConfig(next);
              }}
              className={[
                'rounded-lg px-3 py-1.5 text-xs font-medium transition-colors whitespace-nowrap',
                prefs.hubConfig.backend === b.id
                  ? 'bg-white dark:bg-[#1A2236] text-slate-900 dark:text-[#4FD8EB] shadow-sm'
                  : 'text-slate-600 dark:text-[#9AA6C2]',
              ].join(' ')}
            >
              {b.label}
            </button>
          ))}
        </div>

        {addingInt && (
          <div className="grid grid-cols-1 sm:grid-cols-4 gap-2.5 pt-2">
            <select
              value={intKind}
              onChange={(e) => setIntKind(e.target.value as IntegrationKind)}
              className="h-10 rounded-xl border border-slate-300 dark:border-white/12 bg-white dark:bg-[#0E1422] px-3 text-xs text-slate-900 dark:text-white"
            >
              {(Object.keys(INTEGRATION_DEFAULTS) as IntegrationKind[]).map((k) => (
                <option key={k} value={k}>
                  {INTEGRATION_DEFAULTS[k].label}
                </option>
              ))}
            </select>
            <input
              type="text"
              value={intName}
              onChange={(e) => setIntName(e.target.value)}
              placeholder="Name"
              className="h-10 rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-[#070B14]/70 px-3 text-xs"
            />
            <input
              type="text"
              dir="ltr"
              value={intHost}
              onChange={(e) => setIntHost(e.target.value)}
              placeholder="192.168.1.50"
              className="h-10 rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-[#070B14]/70 px-3 font-mono text-xs"
            />
            <button
              type="button"
              onClick={() => {
                onAddLocalIntegration(
                  intKind,
                  intName.trim() || INTEGRATION_DEFAULTS[intKind].label,
                  intHost.trim() || '192.168.1.50',
                  INTEGRATION_DEFAULTS[intKind].port
                );
                setIntName('');
                setAddingInt(false);
              }}
              className="h-10 rounded-xl bg-[#006A7A] dark:bg-[#4FD8EB] text-xs font-semibold text-white dark:text-[#00222A]"
            >
              Save
            </button>
          </div>
        )}

        <div className="divide-y divide-slate-200/70 dark:divide-white/8">
          {localIntegrations.map((li) => (
            <div key={li.id} className="flex flex-wrap items-center justify-between gap-3 py-3">
              <div className="min-w-0">
                <p className="text-sm font-semibold text-slate-900 dark:text-[#E8ECF6]">
                  {li.name}{' '}
                  <span className="font-mono text-[11px] font-normal text-slate-500 dark:text-[#9AA6C2]">
                    · {li.kind}
                  </span>
                </p>
                <p className="font-mono text-xs text-slate-500 dark:text-[#9AA6C2] tabular-nums">
                  {li.host}:{li.port} ·{' '}
                  <span
                    className={
                      li.enabled
                        ? 'text-emerald-600 dark:text-[#5BE3A8]'
                        : 'text-slate-500'
                    }
                  >
                    {li.enabled ? `Online (${li.deviceCount} devices)` : 'Paused'}
                  </span>
                </p>
              </div>
              <div className="flex items-center gap-2">
                <button
                  type="button"
                  role="switch"
                  aria-checked={li.enabled}
                  onClick={() => onToggleLocalIntegration(li.id)}
                  className={[
                    'relative h-6 w-11 rounded-full transition-colors',
                    li.enabled ? 'bg-[#006A7A] dark:bg-[#4FD8EB]' : 'bg-slate-300 dark:bg-white/15',
                  ].join(' ')}
                >
                  <span
                    className={[
                      'block h-4 w-4 rounded-full bg-white shadow transition-transform',
                      li.enabled
                        ? prefs.language === 'ar'
                          ? '-translate-x-1'
                          : 'translate-x-6'
                        : prefs.language === 'ar'
                        ? '-translate-x-6'
                        : 'translate-x-1',
                    ].join(' ')}
                  />
                </button>
                <button
                  type="button"
                  onClick={() => onRemoveLocalIntegration(li.id)}
                  className="rounded-lg p-1.5 text-slate-500 hover:bg-rose-500/15 hover:text-[#FF6B6B]"
                >
                  <Trash2 className="h-4 w-4" />
                </button>
              </div>
            </div>
          ))}
        </div>
      </section>

      {/* Voice Assistants */}
      <section className="space-y-4">
        <div>
          <h2 className="font-display text-lg font-semibold text-slate-900 dark:text-[#E8ECF6]">
            {t.voiceAssistantsTitle}
          </h2>
          <p className="mt-1 text-xs text-slate-500 dark:text-[#9AA6C2]">
            {t.voiceAssistantsSubtitle}
          </p>
        </div>

        <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
          {integrations.map((item) => (
            <div key={item.id} className="glass-surface flex flex-col justify-between rounded-2xl p-5">
              <div>
                <div className="flex items-start justify-between gap-3">
                  <h3 className="font-display text-base font-semibold text-slate-900 dark:text-white">
                    {item.name}
                  </h3>
                  <span className={item.connected ? 'text-xs font-medium text-emerald-600 dark:text-[#5BE3A8]' : 'text-xs text-slate-500 dark:text-[#9AA6C2]'}>
                    {item.connected ? t.connected : t.notConnected}
                  </span>
                </div>
                <p className="mt-1.5 text-xs text-slate-500 dark:text-[#9AA6C2]">
                  {prefs.language === 'ar' ? item.subtitleAr : item.subtitle}
                </p>
              </div>
              <div className="mt-4 flex items-center gap-2 pt-3 border-t border-slate-200/70 dark:border-white/8">
                <button
                  type="button"
                  onClick={() => onToggleIntegration(item.id)}
                  className={
                    item.connected
                      ? 'flex items-center gap-1.5 rounded-xl border border-slate-300 dark:border-white/15 px-3 py-1.5 text-xs font-medium text-slate-700 dark:text-[#E8ECF6]'
                      : 'flex items-center gap-1.5 rounded-xl bg-[#006A7A] dark:bg-[#4FD8EB] px-3 py-1.5 text-xs font-semibold text-white dark:text-[#00222A]'
                  }
                >
                  {item.connected ? <Unlink2 className="h-3.5 w-3.5" /> : <Link2 className="h-3.5 w-3.5" />}
                  {item.connected ? t.disconnect : t.connect}
                </button>
                {item.connected && (
                  <button
                    type="button"
                    onClick={() => onSyncIntegration(item.id)}
                    className="flex items-center gap-1.5 rounded-xl border border-slate-300 dark:border-white/15 px-3 py-1.5 text-xs font-medium text-slate-700 dark:text-[#E8ECF6]"
                  >
                    <RefreshCw className="h-3.5 w-3.5" />
                    {t.syncDevices}
                  </button>
                )}
              </div>
            </div>
          ))}
        </div>
      </section>

      {/* Hub & MQTT Broker Config */}
      <section className="glass-surface rounded-2xl p-6">
        <div className="flex items-center gap-2.5 mb-5">
          <Server className="h-4 w-4 text-[#006A7A] dark:text-[#4FD8EB]" />
          <h2 className="font-display text-base font-semibold text-slate-900 dark:text-[#E8ECF6]">
            {t.hubConfigTitle}
          </h2>
        </div>

        <form onSubmit={handleSaveHub} className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-4">
          <label className="space-y-1.5">
            <span className="text-xs font-medium text-slate-600 dark:text-[#9AA6C2]">{t.brokerHost}</span>
            <input type="text" dir="ltr" value={hubDraft.brokerHost} onChange={(e) => setHubDraft({ ...hubDraft, brokerHost: e.target.value })} className="h-10 w-full rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-[#070B14]/70 px-3 font-mono text-xs" />
          </label>
          <label className="space-y-1.5">
            <span className="text-xs font-medium text-slate-600 dark:text-[#9AA6C2]">{t.mqttPort}</span>
            <input type="number" dir="ltr" value={hubDraft.mqttPort} onChange={(e) => setHubDraft({ ...hubDraft, mqttPort: Number(e.target.value) })} className="h-10 w-full rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-[#070B14]/70 px-3 font-mono text-xs tabular-nums" />
          </label>
          <label className="space-y-1.5">
            <span className="text-xs font-medium text-slate-600 dark:text-[#9AA6C2]">{t.httpPort}</span>
            <input type="number" dir="ltr" value={hubDraft.httpPort} onChange={(e) => setHubDraft({ ...hubDraft, httpPort: Number(e.target.value) })} className="h-10 w-full rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-[#070B14]/70 px-3 font-mono text-xs tabular-nums" />
          </label>
          <label className="space-y-1.5">
            <span className="text-xs font-medium text-slate-600 dark:text-[#9AA6C2]">{t.topicPrefix}</span>
            <input type="text" dir="ltr" value={hubDraft.topicPrefix} onChange={(e) => setHubDraft({ ...hubDraft, topicPrefix: e.target.value })} className="h-10 w-full rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-[#070B14]/70 px-3 font-mono text-xs" />
          </label>
          <div className="sm:col-span-2 lg:col-span-4 flex items-center justify-end gap-3 pt-1">
            {hubSaved && (
              <span className="flex items-center gap-1 text-xs font-medium text-emerald-600 dark:text-[#5BE3A8]">
                <Check className="h-3.5 w-3.5" /> Saved
              </span>
            )}
            <button type="submit" className="rounded-xl bg-slate-900 dark:bg-white px-4 py-2 text-xs font-semibold text-white dark:text-[#070B14]">
              {t.saveConfig}
            </button>
          </div>
        </form>
      </section>

      {/* About / 5-tap Unlock */}
      <section className="glass-surface rounded-2xl p-6 flex flex-col sm:flex-row sm:items-center justify-between gap-4">
        <div>
          <h2 className="font-display text-base font-semibold text-slate-900 dark:text-[#E8ECF6]">
            {t.aboutTitle}
          </h2>
          <p className="mt-1 text-xs text-slate-500 dark:text-[#9AA6C2]">
            {prefs.isDeveloperModeUnlocked
              ? t.devModeUnlocked
              : versionTapCount > 0
              ? `${tapsRemaining} tap${tapsRemaining === 1 ? '' : 's'} remaining`
              : t.tapToUnlock}
          </p>
        </div>
        <button
          type="button"
          onClick={onVersionTap}
          className="rounded-xl border border-slate-300 dark:border-white/15 px-4 py-2.5 font-mono text-xs font-medium tabular-nums text-slate-800 dark:text-[#E8ECF6] hover:border-[#4FD8EB]"
        >
          {t.appVersion}
        </button>
      </section>

      {/* Developer Mode Section */}
      {prefs.isDeveloperModeUnlocked && (
        <section className="glass-surface-strong rounded-2xl p-6 space-y-6 ring-1 ring-[#4FD8EB]/35">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div className="flex items-center gap-2">
              <Wrench className="h-4 w-4 text-[#4FD8EB]" />
              <h2 className="font-display text-lg font-bold text-slate-900 dark:text-white">
                {t.devModeTitle}
              </h2>
            </div>
            <span className="font-mono text-xs text-[#006A7A] dark:text-[#4FD8EB]">
              {prefs.isMockModeEnabled ? 'MockSmartHomeRepository' : 'LiveSmartHomeRepository'}
            </span>
          </div>

          <div className="space-y-4 divide-y divide-slate-200/70 dark:divide-white/8">
            <div className="flex items-center justify-between gap-4">
              <div>
                <p className="text-sm font-semibold text-slate-900 dark:text-white">{t.mockModeToggle}</p>
                <p className="text-xs text-slate-500 dark:text-[#9AA6C2]">{t.mockModeDesc}</p>
              </div>
              <button
                type="button"
                role="switch"
                aria-checked={prefs.isMockModeEnabled}
                onClick={() => onUpdatePrefs({ isMockModeEnabled: !prefs.isMockModeEnabled, bannerDismissed: false })}
                className={`relative h-7 w-12 shrink-0 rounded-full transition-colors ${prefs.isMockModeEnabled ? 'bg-[#FFB74D]' : 'bg-slate-300 dark:bg-white/15'}`}
              >
                <span className={`block h-5 w-5 rounded-full bg-white shadow transition-transform ${prefs.isMockModeEnabled ? 'translate-x-6' : 'translate-x-1'}`} />
              </button>
            </div>

            <div className="pt-4">
              <div className="flex justify-between text-xs mb-2">
                <span>{t.networkLatency}</span>
                <span className="font-mono tabular-nums text-[#4FD8EB]">{prefs.mockLatencyMs} ms</span>
              </div>
              <input type="range" min={0} max={2000} step={50} disabled={!prefs.isMockModeEnabled} value={prefs.mockLatencyMs} onChange={(e) => onUpdatePrefs({ mockLatencyMs: Number(e.target.value) })} className="control-slider w-full bg-slate-300 dark:bg-white/15 disabled:opacity-40" />
            </div>

            <div className="pt-4 flex items-center justify-between gap-4">
              <div>
                <p className="flex items-center gap-1.5 text-sm font-semibold text-slate-900 dark:text-white">
                  <ShieldAlert className="h-4 w-4 text-[#FF6B6B]" />
                  {t.simulateErrors}
                </p>
                <p className="text-xs text-slate-500 dark:text-[#9AA6C2]">{t.simulateErrorsDesc}</p>
              </div>
              <button
                type="button"
                role="switch"
                disabled={!prefs.isMockModeEnabled}
                aria-checked={prefs.simulateErrors}
                onClick={() => onUpdatePrefs({ simulateErrors: !prefs.simulateErrors })}
                className={`relative h-7 w-12 shrink-0 rounded-full transition-colors disabled:opacity-40 ${prefs.simulateErrors ? 'bg-[#FF6B6B]' : 'bg-slate-300 dark:bg-white/15'}`}
              >
                <span className={`block h-5 w-5 rounded-full bg-white shadow transition-transform ${prefs.simulateErrors ? 'translate-x-6' : 'translate-x-1'}`} />
              </button>
            </div>
          </div>

          <div className="flex flex-wrap gap-2">
            <button type="button" onClick={onTestHub} className="rounded-xl border border-white/15 px-3 py-2 text-xs font-medium hover:bg-white/10">{t.testHubBtn}</button>
            <button type="button" onClick={onSimulateAlexa} className="rounded-xl bg-[#4FD8EB]/15 px-3 py-2 text-xs font-semibold text-[#006A7A] dark:text-[#4FD8EB]">{t.simAlexaBtn}</button>
            <button type="button" onClick={onSimulateGoogle} className="rounded-xl bg-[#FFB74D]/15 px-3 py-2 text-xs font-semibold text-amber-700 dark:text-[#FFB74D]">{t.simGoogleBtn}</button>
            <button type="button" onClick={onSimulateSiri} className="rounded-xl bg-[#8B7CF6]/15 px-3 py-2 text-xs font-semibold text-[#5B4CC4] dark:text-[#8B7CF6]">{t.simSiriBtn}</button>
          </div>

          <div className="rounded-2xl border border-white/10 bg-[#05080D] overflow-hidden">
            <div className="flex flex-wrap items-center justify-between gap-2 border-b border-white/10 px-4 py-2.5">
              <span className="flex items-center gap-2 text-xs font-medium text-slate-200">
                <Terminal className="h-3.5 w-3.5 text-[#4FD8EB]" />
                {t.consoleTitle}
              </span>
              <div className="flex flex-wrap items-center gap-1">
                {(['ALL', 'Camera', 'Alexa', 'Google', 'Siri', 'ERROR'] as const).map((f) => (
                  <button
                    key={f}
                    type="button"
                    onClick={() => setLogFilter(f)}
                    className={`rounded-md px-2 py-1 font-mono text-[11px] ${logFilter === f ? 'bg-[#4FD8EB] text-[#00222A] font-semibold' : 'text-slate-400 hover:text-white'}`}
                  >
                    {f}
                  </button>
                ))}
                <button type="button" onClick={onClearLogs} className="ms-1 px-2 py-1 text-[11px] text-slate-400 hover:text-white">
                  {t.clearLogs}
                </button>
              </div>
            </div>
            <div className="max-h-72 overflow-y-auto divide-y divide-white/5 p-3 font-mono text-[11px]" dir="ltr">
              {visibleLogs.map((entry) => (
                <div key={entry.id} className="py-2 space-y-1">
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex items-center gap-2 min-w-0">
                      <span className="text-slate-500 tabular-nums">{entry.timestamp}</span>
                      <span className={entry.source === 'MOCK' ? 'text-[#FFB74D]' : 'text-[#4FD8EB]'}>[{entry.source}]</span>
                      <span className={entry.direction === 'ERROR' ? 'text-[#FF6B6B]' : 'text-slate-300'}>{entry.channel}</span>
                      <span className="text-slate-200 truncate">{entry.summary}</span>
                    </div>
                    {entry.payload && (
                      <button type="button" onClick={() => handleCopyPayload(entry.id, entry.payload!)} className="text-slate-400 hover:text-[#4FD8EB] shrink-0">
                        {copiedLogId === entry.id ? <Check className="h-3 w-3" /> : <Copy className="h-3 w-3" />}
                      </button>
                    )}
                  </div>
                  {entry.payload && (
                    <pre className="rounded bg-white/[0.03] p-2 text-[10.5px] text-slate-400 overflow-x-auto">{entry.payload}</pre>
                  )}
                </div>
              ))}
            </div>
          </div>
        </section>
      )}
    </div>
  );
}
