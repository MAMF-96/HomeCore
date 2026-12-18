import { useState } from 'react';
import {
  Check,
  Copy,
  Globe,
  Link2,
  Moon,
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
  DebugLogEntry,
  HubConfig,
  Language,
  PreferencesState,
  ThemeMode,
  VoiceIntegration,
} from '../types/smartHome';

interface SettingsViewProps {
  prefs: PreferencesState;
  integrations: VoiceIntegration[];
  logs: DebugLogEntry[];
  onUpdatePrefs: (patch: Partial<PreferencesState>) => void;
  onSaveHubConfig: (config: HubConfig) => void;
  onToggleIntegration: (id: AssistantId) => void;
  onSyncIntegration: (id: AssistantId) => void;
  onTestHub: () => void;
  onSimulateAlexa: () => void;
  onSimulateGoogle: () => void;
  onSimulateSiri: () => void;
  onClearLogs: () => void;
  onVersionTap: () => void;
  versionTapCount: number;
}

export function SettingsView({
  prefs,
  integrations,
  logs,
  onUpdatePrefs,
  onSaveHubConfig,
  onToggleIntegration,
  onSyncIntegration,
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
  const [logFilter, setLogFilter] = useState<'ALL' | 'Alexa' | 'Google' | 'Siri' | 'ERROR'>('ALL');
  const [copiedLogId, setCopiedLogId] = useState<string | null>(null);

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
      <div>
        <h1 className="font-display text-2xl font-semibold tracking-tight text-slate-900 dark:text-white">
          {t.settingsTitle}
        </h1>
      </div>

      {/* Appearance & Locale */}
      <section className="glass-surface rounded-2xl p-6 space-y-5">
        <div className="flex items-center gap-2.5">
          <Globe className="h-4 w-4 text-amber-500" />
          <h2 className="font-display text-base font-semibold text-slate-900 dark:text-white">
            {t.appearanceTitle}
          </h2>
        </div>

        <div className="grid grid-cols-1 md:grid-cols-2 gap-6">
          <div className="flex items-center justify-between gap-4">
            <span className="text-sm text-slate-700 dark:text-slate-200">{t.themeLabel}</span>
            <div className="inline-flex items-center gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
              {(['dark', 'light'] as ThemeMode[]).map((mode) => (
                <button
                  key={mode}
                  type="button"
                  onClick={() => onUpdatePrefs({ theme: mode })}
                  className={[
                    'flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-medium transition-colors whitespace-nowrap',
                    prefs.theme === mode
                      ? 'bg-white dark:bg-slate-800 text-slate-900 dark:text-white shadow-sm'
                      : 'text-slate-600 dark:text-slate-400',
                  ].join(' ')}
                >
                  {mode === 'dark' ? <Moon className="h-3.5 w-3.5" /> : <Sun className="h-3.5 w-3.5" />}
                  {mode === 'dark' ? t.dark : t.light}
                </button>
              ))}
            </div>
          </div>

          <div className="flex items-center justify-between gap-4">
            <span className="text-sm text-slate-700 dark:text-slate-200">{t.languageLabel}</span>
            <div className="inline-flex items-center gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
              {(['en', 'ar'] as Language[]).map((lang) => (
                <button
                  key={lang}
                  type="button"
                  onClick={() => onUpdatePrefs({ language: lang })}
                  className={[
                    'rounded-lg px-3 py-1.5 text-xs font-medium transition-colors whitespace-nowrap',
                    prefs.language === lang
                      ? 'bg-white dark:bg-slate-800 text-slate-900 dark:text-white shadow-sm'
                      : 'text-slate-600 dark:text-slate-400',
                  ].join(' ')}
                >
                  {lang === 'en' ? 'English (LTR)' : 'العربية (RTL)'}
                </button>
              ))}
            </div>
          </div>
        </div>
      </section>

      {/* Voice Assistants Integration */}
      <section className="space-y-4">
        <div>
          <h2 className="font-display text-lg font-semibold text-slate-900 dark:text-white">
            {t.voiceAssistantsTitle}
          </h2>
          <p className="mt-1 text-xs text-slate-500 dark:text-slate-400">
            {t.voiceAssistantsSubtitle}
          </p>
        </div>

        <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
          {integrations.map((item) => (
            <div
              key={item.id}
              className="glass-surface flex flex-col justify-between rounded-2xl p-5"
            >
              <div>
                <div className="flex items-start justify-between gap-3">
                  <h3 className="font-display text-base font-semibold text-slate-900 dark:text-white">
                    {item.name}
                  </h3>
                  <span
                    className={[
                      'text-xs font-medium',
                      item.connected
                        ? 'text-emerald-600 dark:text-emerald-400'
                        : 'text-slate-500 dark:text-slate-400',
                    ].join(' ')}
                  >
                    {item.connected ? t.connected : t.notConnected}
                  </span>
                </div>
                <p className="mt-1.5 text-xs leading-relaxed text-slate-500 dark:text-slate-400">
                  {prefs.language === 'ar' ? item.subtitleAr : item.subtitle}
                </p>
                <p className="mt-2 font-mono text-[11px] text-slate-500 dark:text-slate-400 truncate" dir="ltr">
                  {item.endpointUrl}
                </p>
                {item.connected && (
                  <p className="mt-1 text-[11px] text-slate-500 dark:text-slate-400 tabular-nums">
                    {item.syncedDeviceCount} devices synced{item.lastSync ? ` · ${item.lastSync}` : ''}
                  </p>
                )}
              </div>

              <div className="mt-4 flex items-center gap-2 pt-3 border-t border-slate-200/70 dark:border-white/8">
                <button
                  type="button"
                  onClick={() => onToggleIntegration(item.id)}
                  className={[
                    'flex items-center gap-1.5 rounded-xl px-3.5 py-2 text-xs font-semibold transition-colors whitespace-nowrap',
                    item.connected
                      ? 'border border-slate-300 dark:border-white/15 bg-transparent text-slate-700 dark:text-slate-200 hover:bg-slate-200/60 dark:hover:bg-white/8'
                      : 'bg-amber-500 text-slate-950 hover:bg-amber-400',
                  ].join(' ')}
                >
                  {item.connected ? <Unlink2 className="h-3.5 w-3.5" /> : <Link2 className="h-3.5 w-3.5" />}
                  {item.connected ? t.disconnect : t.connect}
                </button>

                {item.connected && (
                  <button
                    type="button"
                    onClick={() => onSyncIntegration(item.id)}
                    className="flex items-center gap-1.5 rounded-xl border border-slate-300 dark:border-white/15 bg-white/60 dark:bg-white/6 px-3.5 py-2 text-xs font-medium text-slate-800 dark:text-slate-100 hover:bg-slate-200/70 dark:hover:bg-white/12 transition-colors whitespace-nowrap"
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
          <Server className="h-4 w-4 text-amber-500" />
          <h2 className="font-display text-base font-semibold text-slate-900 dark:text-white">
            {t.hubConfigTitle}
          </h2>
        </div>

        <form onSubmit={handleSaveHub} className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-4">
          <label className="space-y-1.5">
            <span className="text-xs font-medium text-slate-600 dark:text-slate-300">{t.brokerHost}</span>
            <input
              type="text"
              dir="ltr"
              value={hubDraft.brokerHost}
              onChange={(e) => setHubDraft({ ...hubDraft, brokerHost: e.target.value })}
              className="h-10 w-full rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-slate-950/60 px-3 font-mono text-xs text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-amber-500/60"
            />
          </label>
          <label className="space-y-1.5">
            <span className="text-xs font-medium text-slate-600 dark:text-slate-300">{t.mqttPort}</span>
            <input
              type="number"
              dir="ltr"
              value={hubDraft.mqttPort}
              onChange={(e) => setHubDraft({ ...hubDraft, mqttPort: Number(e.target.value) })}
              className="h-10 w-full rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-slate-950/60 px-3 font-mono text-xs tabular-nums text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-amber-500/60"
            />
          </label>
          <label className="space-y-1.5">
            <span className="text-xs font-medium text-slate-600 dark:text-slate-300">{t.httpPort}</span>
            <input
              type="number"
              dir="ltr"
              value={hubDraft.httpPort}
              onChange={(e) => setHubDraft({ ...hubDraft, httpPort: Number(e.target.value) })}
              className="h-10 w-full rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-slate-950/60 px-3 font-mono text-xs tabular-nums text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-amber-500/60"
            />
          </label>
          <label className="space-y-1.5">
            <span className="text-xs font-medium text-slate-600 dark:text-slate-300">{t.topicPrefix}</span>
            <input
              type="text"
              dir="ltr"
              value={hubDraft.topicPrefix}
              onChange={(e) => setHubDraft({ ...hubDraft, topicPrefix: e.target.value })}
              className="h-10 w-full rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-slate-950/60 px-3 font-mono text-xs text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-amber-500/60"
            />
          </label>
          <div className="sm:col-span-2 lg:col-span-4 flex items-center justify-end gap-3 pt-1">
            {hubSaved && (
              <span className="flex items-center gap-1 text-xs font-medium text-emerald-600 dark:text-emerald-400">
                <Check className="h-3.5 w-3.5" /> Saved
              </span>
            )}
            <button
              type="submit"
              className="rounded-xl bg-slate-900 dark:bg-white px-4 py-2 text-xs font-semibold text-white dark:text-slate-950 hover:opacity-90 transition-opacity"
            >
              {t.saveConfig}
            </button>
          </div>
        </form>
      </section>

      {/* About / 5-tap Developer Mode Unlock */}
      <section className="glass-surface rounded-2xl p-6">
        <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-4">
          <div>
            <h2 className="font-display text-base font-semibold text-slate-900 dark:text-white">
              {t.aboutTitle}
            </h2>
            <p className="mt-1 text-xs text-slate-500 dark:text-slate-400">
              {prefs.isDeveloperModeUnlocked
                ? t.devModeUnlocked
                : versionTapCount > 0
                ? `${tapsRemaining} tap${tapsRemaining === 1 ? '' : 's'} remaining to unlock Developer Mode`
                : t.tapToUnlock}
            </p>
          </div>

          <button
            type="button"
            onClick={onVersionTap}
            className="rounded-xl border border-slate-300 dark:border-white/15 bg-white/70 dark:bg-white/6 px-4 py-2.5 font-mono text-xs font-medium tabular-nums text-slate-800 dark:text-slate-100 hover:border-amber-500/60 transition-colors whitespace-nowrap"
          >
            {t.appVersion}
          </button>
        </div>
      </section>

      {/* Developer Mode Section (Unlocked after 5 taps on App Version) */}
      {prefs.isDeveloperModeUnlocked && (
        <section className="glass-surface-strong rounded-2xl p-6 space-y-6 ring-1 ring-amber-500/35">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div className="flex items-center gap-2.5">
              <Wrench className="h-4 w-4 text-amber-500" />
              <h2 className="font-display text-lg font-semibold text-slate-900 dark:text-white">
                {t.devModeTitle}
              </h2>
            </div>

            <span className="font-mono text-xs font-medium text-amber-600 dark:text-amber-300">
              Active Repo: {prefs.isMockModeEnabled ? 'MockSmartHomeRepository' : 'LiveSmartHomeRepository'}
            </span>
          </div>

          {/* Controls */}
          <div className="space-y-5 divide-y divide-slate-200/70 dark:divide-white/8">
            {/* Mock Mode toggle */}
            <div className="flex items-center justify-between gap-4">
              <div>
                <p className="text-sm font-semibold text-slate-900 dark:text-white">
                  {t.mockModeToggle}
                </p>
                <p className="mt-0.5 text-xs text-slate-500 dark:text-slate-400">
                  {t.mockModeDesc}
                </p>
              </div>
              <button
                type="button"
                role="switch"
                aria-checked={prefs.isMockModeEnabled}
                onClick={() =>
                  onUpdatePrefs({
                    isMockModeEnabled: !prefs.isMockModeEnabled,
                    bannerDismissed: false,
                  })
                }
                className={[
                  'relative h-7 w-12 shrink-0 rounded-full transition-colors duration-200',
                  prefs.isMockModeEnabled ? 'bg-amber-500' : 'bg-slate-300 dark:bg-white/15',
                ].join(' ')}
              >
                <span
                  className={[
                    'block h-5 w-5 rounded-full bg-white shadow transition-transform duration-200',
                    prefs.isMockModeEnabled
                      ? prefs.language === 'ar'
                        ? '-translate-x-1'
                        : 'translate-x-6'
                      : prefs.language === 'ar'
                      ? '-translate-x-6'
                      : 'translate-x-1',
                  ].join(' ')}
                />
              </button>
            </div>

            {/* Simulated Latency Slider */}
            <div className="pt-5">
              <div className="flex items-center justify-between text-xs font-medium mb-2.5">
                <span className="text-slate-700 dark:text-slate-200">{t.networkLatency}</span>
                <span className="font-mono tabular-nums text-amber-600 dark:text-amber-300">
                  {prefs.mockLatencyMs} ms
                </span>
              </div>
              <input
                type="range"
                min={0}
                max={2000}
                step={50}
                disabled={!prefs.isMockModeEnabled}
                value={prefs.mockLatencyMs}
                onChange={(e) => onUpdatePrefs({ mockLatencyMs: Number(e.target.value) })}
                className="control-slider w-full bg-slate-300 dark:bg-white/15 disabled:opacity-40"
              />
            </div>

            {/* Simulate Error Toggle */}
            <div className="pt-5 flex items-center justify-between gap-4">
              <div>
                <p className="flex items-center gap-1.5 text-sm font-semibold text-slate-900 dark:text-white">
                  <ShieldAlert className="h-4 w-4 text-rose-500" />
                  {t.simulateErrors}
                </p>
                <p className="mt-0.5 text-xs text-slate-500 dark:text-slate-400">
                  {t.simulateErrorsDesc}
                </p>
              </div>
              <button
                type="button"
                role="switch"
                disabled={!prefs.isMockModeEnabled}
                aria-checked={prefs.simulateErrors}
                onClick={() => onUpdatePrefs({ simulateErrors: !prefs.simulateErrors })}
                className={[
                  'relative h-7 w-12 shrink-0 rounded-full transition-colors duration-200 disabled:opacity-40',
                  prefs.simulateErrors ? 'bg-rose-500' : 'bg-slate-300 dark:bg-white/15',
                ].join(' ')}
              >
                <span
                  className={[
                    'block h-5 w-5 rounded-full bg-white shadow transition-transform duration-200',
                    prefs.simulateErrors
                      ? prefs.language === 'ar'
                        ? '-translate-x-1'
                        : 'translate-x-6'
                      : prefs.language === 'ar'
                      ? '-translate-x-6'
                      : 'translate-x-1',
                  ].join(' ')}
                />
              </button>
            </div>
          </div>

          {/* Diagnostic & Voice Simulation Buttons */}
          <div className="flex flex-wrap items-center gap-2.5">
            <button
              type="button"
              onClick={onTestHub}
              className="rounded-xl border border-slate-300 dark:border-white/15 bg-white/70 dark:bg-white/6 px-3.5 py-2 text-xs font-medium text-slate-800 dark:text-slate-100 hover:bg-slate-200/70 dark:hover:bg-white/12 whitespace-nowrap"
            >
              {t.testHubBtn}
            </button>
            <button
              type="button"
              onClick={onSimulateAlexa}
              className="rounded-xl bg-sky-500/15 px-3.5 py-2 text-xs font-semibold text-sky-700 dark:text-sky-300 hover:bg-sky-500/25 whitespace-nowrap"
            >
              {t.simAlexaBtn}
            </button>
            <button
              type="button"
              onClick={onSimulateGoogle}
              className="rounded-xl bg-amber-500/15 px-3.5 py-2 text-xs font-semibold text-amber-700 dark:text-amber-300 hover:bg-amber-500/25 whitespace-nowrap"
            >
              {t.simGoogleBtn}
            </button>
            <button
              type="button"
              onClick={onSimulateSiri}
              className="rounded-xl bg-slate-200/80 dark:bg-white/10 px-3.5 py-2 text-xs font-semibold text-slate-800 dark:text-slate-100 hover:bg-slate-300 dark:hover:bg-white/15 whitespace-nowrap"
            >
              {t.simSiriBtn}
            </button>
          </div>

          {/* Live Debug & Traffic Console */}
          <div className="rounded-2xl border border-slate-300/60 dark:border-white/10 bg-[#05080D] overflow-hidden">
            <div className="flex flex-wrap items-center justify-between gap-2 border-b border-white/10 px-4 py-2.5">
              <div className="flex items-center gap-2 text-xs font-medium text-slate-200">
                <Terminal className="h-3.5 w-3.5 text-amber-400" />
                {t.consoleTitle}
              </div>

              <div className="flex flex-wrap items-center gap-1.5">
                {(['ALL', 'Alexa', 'Google', 'Siri', 'ERROR'] as const).map((f) => (
                  <button
                    key={f}
                    type="button"
                    onClick={() => setLogFilter(f)}
                    className={[
                      'rounded-md px-2 py-1 font-mono text-[11px] transition-colors',
                      logFilter === f
                        ? 'bg-amber-500 text-slate-950 font-semibold'
                        : 'text-slate-400 hover:text-white',
                    ].join(' ')}
                  >
                    {f}
                  </button>
                ))}
                <button
                  type="button"
                  onClick={onClearLogs}
                  aria-label={t.clearLogs}
                  className="ms-2 flex items-center gap-1 rounded-md px-2 py-1 text-[11px] text-slate-400 hover:bg-white/10 hover:text-white"
                >
                  <Trash2 className="h-3 w-3" />
                  {t.clearLogs}
                </button>
              </div>
            </div>

            <div className="max-h-80 overflow-y-auto divide-y divide-white/5 p-3 font-mono text-[11px]" dir="ltr">
              {visibleLogs.length === 0 ? (
                <p className="py-6 text-center text-slate-500">
                  No traffic logged yet. Toggle a device or simulate a voice directive.
                </p>
              ) : (
                visibleLogs.map((entry) => (
                  <div key={entry.id} className="py-2.5 px-1 space-y-1.5">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div className="flex items-center gap-2 min-w-0">
                        <span className="text-slate-500 tabular-nums">{entry.timestamp}</span>
                        <span
                          className={
                            entry.source === 'MOCK' ? 'text-amber-400' : 'text-sky-400'
                          }
                        >
                          [{entry.source}]
                        </span>
                        <span
                          className={
                            entry.direction === 'ERROR'
                              ? 'text-rose-400 font-semibold'
                              : 'text-slate-300'
                          }
                        >
                          {entry.channel}
                        </span>
                        <span className="text-slate-200 truncate">{entry.summary}</span>
                        {entry.latencyMs !== undefined && (
                          <span className="text-slate-500 tabular-nums">
                            {entry.latencyMs}ms
                          </span>
                        )}
                      </div>

                      {entry.payload && (
                        <button
                          type="button"
                          onClick={() => handleCopyPayload(entry.id, entry.payload!)}
                          className="flex items-center gap-1 text-slate-400 hover:text-amber-300 shrink-0"
                        >
                          {copiedLogId === entry.id ? (
                            <Check className="h-3 w-3" />
                          ) : (
                            <Copy className="h-3 w-3" />
                          )}
                          {copiedLogId === entry.id ? t.copied : 'JSON'}
                        </button>
                      )}
                    </div>
                    {entry.payload && (
                      <pre className="rounded-lg bg-white/[0.03] p-2.5 text-[10.5px] leading-relaxed text-slate-400 overflow-x-auto">
                        {entry.payload}
                      </pre>
                    )}
                  </div>
                ))
              )}
            </div>
          </div>
        </section>
      )}
    </div>
  );
}
