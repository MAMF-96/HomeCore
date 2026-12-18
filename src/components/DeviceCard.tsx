import {
  Fan,
  Lightbulb,
  PlugZap,
  Power,
  Thermometer,
} from 'lucide-react';
import { STRINGS } from '../i18n/strings';
import type { Language, SmartDevice } from '../types/smartHome';

interface DeviceCardProps {
  device: SmartDevice;
  language: Language;
  selected: boolean;
  pending?: boolean;
  onSelect: () => void;
  onToggle: (e: React.MouseEvent) => void;
}

export function DeviceCard({
  device,
  language,
  selected,
  pending = false,
  onSelect,
  onToggle,
}: DeviceCardProps) {
  const t = STRINGS[language];
  const displayName = language === 'ar' ? device.nameAr : device.name;
  const roomLabel =
    device.room === 'living_room'
      ? t.roomLiving
      : device.room === 'bedroom'
      ? t.roomBedroom
      : t.roomKitchen;

  const isSensor = device.type === 'sensor';
  const active = device.isOn && device.isOnline && !isSensor;

  const Icon =
    device.type === 'light'
      ? Lightbulb
      : device.type === 'ac'
      ? Fan
      : device.type === 'sensor'
      ? Thermometer
      : PlugZap;

  const primaryMetric = (() => {
    if (device.type === 'light') {
      return active ? `${device.brightness ?? 100}%` : t.off;
    }
    if (device.type === 'ac') {
      return active
        ? `${device.targetTemp ?? 22}°C`
        : `${device.ambientTemp?.toFixed(1) ?? '24.0'}°C`;
    }
    if (device.type === 'switch') {
      return active ? `${Math.round(device.powerWatts ?? 0)} ${t.watts}` : `0 ${t.watts}`;
    }
    return `${device.temperature?.toFixed(1) ?? '23.0'}°C`;
  })();

  const secondaryMetric = (() => {
    if (device.type === 'light') {
      return `${device.colorTemp ?? 3000}K`;
    }
    if (device.type === 'ac') {
      const modeLabel =
        device.acMode === 'heat'
          ? t.heat
          : device.acMode === 'fan'
          ? t.fan
          : device.acMode === 'auto'
          ? t.auto
          : t.cool;
      return active ? modeLabel : t.off;
    }
    if (device.type === 'switch') {
      return `${device.dailyKwh?.toFixed(2) ?? '0.00'} kWh`;
    }
    return `${device.humidity ?? 45}% RH`;
  })();

  return (
    <div
      role="button"
      tabIndex={0}
      onClick={onSelect}
      onKeyDown={(e) => {
        if (e.key === 'Enter' || e.key === ' ') {
          e.preventDefault();
          onSelect();
        }
      }}
      className={[
        'group relative flex flex-col justify-between rounded-2xl p-5 text-start transition-all duration-200 cursor-pointer focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-amber-500/70',
        selected
          ? 'glass-surface-strong ring-1 ring-amber-500/60 shadow-lg shadow-amber-950/15'
          : 'glass-surface hover:border-slate-300 dark:hover:border-white/20',
      ].join(' ')}
    >
      {/* Subtle warm luminance wash when light or switch is active */}
      {active && (
        <div
          aria-hidden="true"
          className="pointer-events-none absolute inset-0 rounded-2xl opacity-15 transition-opacity duration-300"
          style={{
            background:
              device.type === 'light'
                ? `radial-gradient(circle at 18% 18%, ${device.rgbHex ?? '#f59e0b'}, transparent 68%)`
                : device.type === 'ac'
                ? 'radial-gradient(circle at 18% 18%, #38bdf8, transparent 68%)'
                : 'radial-gradient(circle at 18% 18%, #f59e0b, transparent 68%)',
          }}
        />
      )}

      {/* Top row: Icon + Power button */}
      <div className="relative flex items-start justify-between gap-3">
        <div
          className={[
            'flex h-11 w-11 items-center justify-center rounded-xl transition-colors duration-200',
            isSensor
              ? 'bg-slate-200/80 dark:bg-white/8 text-slate-700 dark:text-slate-200'
              : active
              ? device.type === 'ac'
                ? 'bg-sky-500/20 text-sky-600 dark:text-sky-300'
                : 'bg-amber-500/20 text-amber-600 dark:text-amber-300'
              : 'bg-slate-200/70 dark:bg-white/6 text-slate-500 dark:text-slate-400',
          ].join(' ')}
        >
          <Icon className="h-5 w-5" strokeWidth={1.9} />
        </div>

        {!isSensor && (
          <button
            type="button"
            onClick={onToggle}
            disabled={pending || !device.isOnline}
            aria-label={`${displayName} ${device.isOn ? t.off : t.on}`}
            className={[
              'flex h-10 w-10 items-center justify-center rounded-xl border transition-all duration-150 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-amber-500',
              active
                ? device.type === 'ac'
                  ? 'border-sky-400/50 bg-sky-500 text-slate-950 hover:bg-sky-400'
                  : 'border-amber-400/60 bg-amber-500 text-slate-950 hover:bg-amber-400'
                : 'border-slate-300/80 dark:border-white/12 bg-slate-100/80 dark:bg-white/5 text-slate-500 dark:text-slate-300 hover:bg-slate-200 dark:hover:bg-white/10',
              pending ? 'opacity-50 cursor-wait' : '',
            ].join(' ')}
          >
            <Power className="h-4 w-4" strokeWidth={2.2} />
          </button>
        )}
      </div>

      {/* Middle: Name & quiet unboxed metadata */}
      <div className="relative mt-5">
        <h3 className="font-display text-[15px] font-semibold tracking-tight text-slate-900 dark:text-slate-50 truncate">
          {displayName}
        </h3>
        <div className="mt-1 flex items-center gap-1.5 text-xs text-slate-500 dark:text-slate-400">
          <span className="truncate">{roomLabel}</span>
          <span aria-hidden="true">·</span>
          <span>{device.protocol}</span>
          {!device.isOnline && (
            <>
              <span aria-hidden="true">·</span>
              <span className="text-rose-500">{t.offline}</span>
            </>
          )}
        </div>
      </div>

      {/* Bottom: Primary tabular figure & secondary context */}
      <div className="relative mt-5 flex items-baseline justify-between gap-2 pt-3 border-t border-slate-200/70 dark:border-white/8">
        <span className="font-mono text-lg font-medium tabular-nums text-slate-900 dark:text-slate-100">
          {primaryMetric}
        </span>
        <span className="text-xs font-medium tabular-nums text-slate-500 dark:text-slate-400">
          {pending ? '…' : secondaryMetric}
        </span>
      </div>
    </div>
  );
}
