import { useState } from 'react';
import {
  Check,
  Code2,
  Copy,
  Droplets,
  Fan,
  Lightbulb,
  Minus,
  PlugZap,
  Plus,
  Power,
  Thermometer,
  X,
} from 'lucide-react';
import { COLOR_PRESETS } from '../data/seedData';
import { STRINGS } from '../i18n/strings';
import { buildDeviceQueryResponse } from '../services/voiceAssistantAdapter';
import type { AcFanSpeed, AcMode, Language, SmartDevice } from '../types/smartHome';

interface DeviceInspectorProps {
  device: SmartDevice | null;
  language: Language;
  pending?: boolean;
  isSheet?: boolean;
  onClose?: () => void;
  onUpdate: (deviceId: string, patch: Partial<SmartDevice>) => void;
}

export function DeviceInspector({
  device,
  language,
  pending = false,
  isSheet = false,
  onClose,
  onUpdate,
}: DeviceInspectorProps) {
  const t = STRINGS[language];
  const [showJson, setShowJson] = useState(false);
  const [copied, setCopied] = useState(false);

  if (!device) {
    return (
      <div className="glass-surface flex h-full flex-col items-center justify-center rounded-2xl p-8 text-center">
        <p className="text-sm font-medium text-slate-700 dark:text-slate-200">
          {t.deviceDetails}
        </p>
        <p className="mt-2 max-w-[240px] text-xs leading-relaxed text-slate-500 dark:text-slate-400">
          {t.selectDevicePrompt}
        </p>
      </div>
    );
  }

  const displayName = language === 'ar' ? device.nameAr : device.name;
  const isSensor = device.type === 'sensor';
  const queryJson = buildDeviceQueryResponse(device);

  const handleCopyJson = async () => {
    try {
      await navigator.clipboard.writeText(queryJson);
      setCopied(true);
      setTimeout(() => setCopied(false), 1500);
    } catch {
      // Clipboard blocked
    }
  };

  const Icon =
    device.type === 'light'
      ? Lightbulb
      : device.type === 'ac'
      ? Fan
      : device.type === 'sensor'
      ? Thermometer
      : PlugZap;

  return (
    <div
      className={[
        'glass-surface-strong flex flex-col',
        isSheet
          ? 'rounded-t-3xl border-b-0 p-6 max-h-[82vh] overflow-y-auto'
          : 'h-full rounded-2xl p-6 overflow-y-auto',
      ].join(' ')}
    >
      {/* Drag handle on mobile sheet */}
      {isSheet && (
        <div className="mx-auto mb-4 h-1 w-10 rounded-full bg-slate-400/40" />
      )}

      {/* Header */}
      <div className="flex items-start justify-between gap-3">
        <div className="flex items-center gap-3 min-w-0">
          <div className="flex h-11 w-11 shrink-0 items-center justify-center rounded-xl bg-amber-500/15 text-amber-600 dark:text-amber-300">
            <Icon className="h-5 w-5" />
          </div>
          <div className="min-w-0">
            <h2 className="font-display text-base font-semibold text-slate-900 dark:text-slate-50 truncate">
              {displayName}
            </h2>
            <p className="mt-0.5 text-xs text-slate-500 dark:text-slate-400 font-mono tabular-nums">
              {device.protocol} · {device.ipAddress} · {device.firmware}
            </p>
          </div>
        </div>

        {onClose && (
          <button
            type="button"
            onClick={onClose}
            aria-label="Close panel"
            className="flex h-9 w-9 shrink-0 items-center justify-center rounded-xl text-slate-500 hover:bg-slate-200/70 dark:text-slate-400 dark:hover:bg-white/10 transition-colors"
          >
            <X className="h-4 w-4" />
          </button>
        )}
      </div>

      {/* Primary Power Toggle (non-sensor) */}
      {!isSensor && (
        <button
          type="button"
          disabled={pending}
          onClick={() =>
            onUpdate(device.id, {
              isOn: !device.isOn,
              ...(device.type === 'switch'
                ? { powerWatts: !device.isOn ? (device.id.includes('espresso') ? 1180 : 124) : 0 }
                : {}),
              ...(device.type === 'ac'
                ? { powerWatts: !device.isOn ? 940 : 0 }
                : {}),
            })
          }
          className={[
            'mt-6 flex w-full items-center justify-center gap-2.5 rounded-xl px-4 py-3 text-sm font-semibold transition-all duration-150 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-amber-500',
            device.isOn
              ? device.type === 'ac'
                ? 'bg-sky-500 text-slate-950 hover:bg-sky-400'
                : 'bg-amber-500 text-slate-950 hover:bg-amber-400'
              : 'bg-slate-200 dark:bg-white/10 text-slate-800 dark:text-slate-100 hover:bg-slate-300 dark:hover:bg-white/15',
            pending ? 'opacity-60 cursor-wait' : '',
          ].join(' ')}
        >
          <Power className="h-4 w-4" />
          <span>{device.isOn ? t.on : t.off}</span>
        </button>
      )}

      {/* Device-Specific Controls */}
      <div className="mt-6 space-y-6">
        {device.type === 'light' && (
          <>
            {/* Brightness */}
            <div>
              <div className="flex items-center justify-between text-xs font-medium text-slate-600 dark:text-slate-300 mb-2.5">
                <span>{t.brightness}</span>
                <span className="font-mono tabular-nums text-slate-900 dark:text-slate-100">
                  {device.brightness ?? 75}%
                </span>
              </div>
              <input
                type="range"
                min={0}
                max={100}
                value={device.brightness ?? 75}
                onChange={(e) => {
                  const val = Number(e.target.value);
                  onUpdate(device.id, { brightness: val, isOn: val > 0 });
                }}
                className="control-slider w-full bg-slate-300 dark:bg-white/15"
              />
            </div>

            {/* Color Temperature */}
            <div>
              <div className="flex items-center justify-between text-xs font-medium text-slate-600 dark:text-slate-300 mb-2.5">
                <span>{t.colorTemp}</span>
                <span className="font-mono tabular-nums text-slate-900 dark:text-slate-100">
                  {device.colorTemp ?? 3200}K
                </span>
              </div>
              <input
                type="range"
                min={2700}
                max={6500}
                step={100}
                value={device.colorTemp ?? 3200}
                onChange={(e) =>
                  onUpdate(device.id, { colorTemp: Number(e.target.value), isOn: true })
                }
                className="control-slider w-full"
                style={{
                  background: 'linear-gradient(90deg, #f59e0b 0%, #fef3c7 52%, #93c5fd 100%)',
                }}
              />
            </div>

            {/* RGB Presets */}
            <div>
              <p className="text-xs font-medium text-slate-600 dark:text-slate-300 mb-2.5">
                {t.colorPreset}
              </p>
              <div className="grid grid-cols-6 gap-2">
                {COLOR_PRESETS.map((preset) => {
                  const isActive = device.rgbHex === preset.hex;
                  return (
                    <button
                      key={preset.label}
                      type="button"
                      title={preset.label}
                      onClick={() =>
                        onUpdate(device.id, {
                          rgbHex: preset.hex,
                          colorTemp: preset.temp,
                          isOn: true,
                        })
                      }
                      className={[
                        'h-9 rounded-xl transition-transform duration-150 hover:scale-105 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-amber-500',
                        isActive ? 'ring-2 ring-slate-900 dark:ring-white ring-offset-2 ring-offset-transparent' : '',
                      ].join(' ')}
                      style={{ backgroundColor: preset.hex }}
                    />
                  );
                })}
              </div>
            </div>
          </>
        )}

        {device.type === 'ac' && (
          <>
            {/* Temperature Dial / Stepper */}
            <div className="flex flex-col items-center py-4 border-y border-slate-200/70 dark:border-white/8">
              <p className="text-xs text-slate-500 dark:text-slate-400">{t.targetTemp}</p>
              <div className="mt-3 flex items-center gap-6">
                <button
                  type="button"
                  onClick={() =>
                    onUpdate(device.id, {
                      targetTemp: Math.max(16, (device.targetTemp ?? 22) - 1),
                      isOn: true,
                      powerWatts: 960,
                    })
                  }
                  aria-label="Decrease temperature"
                  className="flex h-11 w-11 items-center justify-center rounded-full border border-slate-300 dark:border-white/15 bg-slate-100 dark:bg-white/6 text-slate-900 dark:text-white hover:bg-slate-200 dark:hover:bg-white/12 transition-colors"
                >
                  <Minus className="h-4 w-4" />
                </button>

                <span className="font-mono text-4xl font-semibold tabular-nums text-slate-900 dark:text-white">
                  {device.targetTemp ?? 22}°
                </span>

                <button
                  type="button"
                  onClick={() =>
                    onUpdate(device.id, {
                      targetTemp: Math.min(30, (device.targetTemp ?? 22) + 1),
                      isOn: true,
                      powerWatts: 820,
                    })
                  }
                  aria-label="Increase temperature"
                  className="flex h-11 w-11 items-center justify-center rounded-full border border-slate-300 dark:border-white/15 bg-slate-100 dark:bg-white/6 text-slate-900 dark:text-white hover:bg-slate-200 dark:hover:bg-white/12 transition-colors"
                >
                  <Plus className="h-4 w-4" />
                </button>
              </div>
              <p className="mt-2.5 text-xs text-slate-500 dark:text-slate-400 tabular-nums">
                {t.ambientTemp}: {device.ambientTemp?.toFixed(1) ?? '24.4'}°C · {Math.round(device.powerWatts ?? 0)} {t.watts}
              </p>
            </div>

            {/* AC Mode selector */}
            <div>
              <p className="text-xs font-medium text-slate-600 dark:text-slate-300 mb-2">
                {t.mode}
              </p>
              <div className="grid grid-cols-4 gap-1.5 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
                {(['cool', 'heat', 'fan', 'auto'] as AcMode[]).map((mode) => (
                  <button
                    key={mode}
                    type="button"
                    onClick={() => onUpdate(device.id, { acMode: mode, isOn: true })}
                    className={[
                      'rounded-lg py-2 text-xs font-medium transition-colors whitespace-nowrap',
                      device.acMode === mode
                        ? 'bg-white dark:bg-slate-800 text-slate-900 dark:text-white shadow-sm'
                        : 'text-slate-600 dark:text-slate-400 hover:text-slate-900 dark:hover:text-white',
                    ].join(' ')}
                  >
                    {t[mode]}
                  </button>
                ))}
              </div>
            </div>

            {/* Fan Speed */}
            <div>
              <p className="text-xs font-medium text-slate-600 dark:text-slate-300 mb-2">
                {t.fanSpeed}
              </p>
              <div className="grid grid-cols-4 gap-1.5 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
                {(['low', 'medium', 'high', 'auto'] as AcFanSpeed[]).map((spd) => (
                  <button
                    key={spd}
                    type="button"
                    onClick={() => onUpdate(device.id, { fanSpeed: spd })}
                    className={[
                      'rounded-lg py-2 text-xs font-medium transition-colors whitespace-nowrap',
                      device.fanSpeed === spd
                        ? 'bg-white dark:bg-slate-800 text-slate-900 dark:text-white shadow-sm'
                        : 'text-slate-600 dark:text-slate-400 hover:text-slate-900 dark:hover:text-white',
                    ].join(' ')}
                  >
                    {t[spd]}
                  </button>
                ))}
              </div>
            </div>
          </>
        )}

        {device.type === 'switch' && (
          <div className="grid grid-cols-3 gap-3 py-4 border-y border-slate-200/70 dark:border-white/8">
            <div>
              <p className="text-xs text-slate-500 dark:text-slate-400">{t.totalPower}</p>
              <p className="mt-1 font-mono text-lg font-semibold tabular-nums text-slate-900 dark:text-white">
                {device.isOn ? Math.round(device.powerWatts ?? 0) : 0} W
              </p>
            </div>
            <div>
              <p className="text-xs text-slate-500 dark:text-slate-400">Daily</p>
              <p className="mt-1 font-mono text-lg font-semibold tabular-nums text-slate-900 dark:text-white">
                {device.dailyKwh?.toFixed(2) ?? '0.00'}
              </p>
              <p className="text-[11px] text-slate-500 dark:text-slate-400">kWh</p>
            </div>
            <div>
              <p className="text-xs text-slate-500 dark:text-slate-400">Voltage</p>
              <p className="mt-1 font-mono text-lg font-semibold tabular-nums text-slate-900 dark:text-white">
                {device.voltage ?? 230} V
              </p>
            </div>
          </div>
        )}

        {device.type === 'sensor' && (
          <div className="space-y-4">
            <div className="grid grid-cols-2 gap-3 py-4 border-y border-slate-200/70 dark:border-white/8">
              <div className="flex items-center gap-3">
                <Thermometer className="h-5 w-5 text-amber-500" />
                <div>
                  <p className="text-xs text-slate-500 dark:text-slate-400">{t.temperature}</p>
                  <p className="font-mono text-xl font-semibold tabular-nums text-slate-900 dark:text-white">
                    {device.temperature?.toFixed(1) ?? '23.0'}°C
                  </p>
                </div>
              </div>
              <div className="flex items-center gap-3">
                <Droplets className="h-5 w-5 text-sky-400" />
                <div>
                  <p className="text-xs text-slate-500 dark:text-slate-400">{t.humidity}</p>
                  <p className="font-mono text-xl font-semibold tabular-nums text-slate-900 dark:text-white">
                    {device.humidity ?? 46}%
                  </p>
                </div>
              </div>
            </div>
            <p className="text-xs leading-relaxed text-slate-500 dark:text-slate-400">
              {t.readOnlySensor} Battery: <span className="font-mono tabular-nums">{device.batteryPercent ?? 88}%</span>
            </p>
          </div>
        )}

        {/* JSON Query State toggle */}
        <div className="pt-2 border-t border-slate-200/70 dark:border-white/8">
          <button
            type="button"
            onClick={() => setShowJson((s) => !s)}
            className="flex w-full items-center justify-between text-xs font-medium text-slate-600 dark:text-slate-300 hover:text-slate-900 dark:hover:text-white py-1"
          >
            <span className="flex items-center gap-2">
              <Code2 className="h-3.5 w-3.5" />
              State JSON Schema
            </span>
            <span>{showJson ? 'Hide' : 'Show'}</span>
          </button>

          {showJson && (
            <div className="mt-2 relative rounded-xl bg-slate-950 p-3.5 border border-white/10">
              <button
                type="button"
                onClick={handleCopyJson}
                className="absolute top-2.5 right-2.5 flex items-center gap-1 rounded-lg bg-white/10 px-2 py-1 text-[11px] font-medium text-slate-200 hover:bg-white/20"
              >
                {copied ? <Check className="h-3 w-3" /> : <Copy className="h-3 w-3" />}
                {copied ? t.copied : t.copyJson}
              </button>
              <pre className="font-mono text-[11px] leading-relaxed text-slate-300 overflow-x-auto pr-12" dir="ltr">
                {queryJson}
              </pre>
            </div>
          )}
        </div>
      </div>
    </div>
  );
}
