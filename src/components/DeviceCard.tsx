import {
  Fan,
  Lightbulb,
  PlugZap,
  Power,
  Thermometer,
  Video,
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
      : device.room === 'kitchen'
      ? t.roomKitchen
      : t.roomOther;

  const isSensor = device.type === 'sensor';
  const isCamera = device.type === 'camera';
  const active = device.isOn && device.isOnline && !isSensor && !isCamera;

  const Icon =
    device.type === 'light'
      ? Lightbulb
      : device.type === 'ac'
      ? Fan
      : device.type === 'sensor'
      ? Thermometer
      : device.type === 'camera'
      ? Video
      : PlugZap;

  const accentHex =
    device.type === 'light'
      ? '#FFB74D'
      : device.type === 'ac'
      ? '#7CC7FF'
      : device.type === 'sensor'
      ? '#5BE3A8'
      : device.type === 'camera'
      ? '#FF6B6B'
      : '#4FD8EB';

  const primaryMetric = (() => {
    if (device.type === 'light') return active ? `${device.brightness ?? 100}%` : t.off;
    if (device.type === 'ac')
      return active
        ? `${device.targetTemp ?? 22}°C`
        : `${device.ambientTemp?.toFixed(1) ?? '26.4'}°C`;
    if (device.type === 'switch')
      return active ? `${Math.round(device.powerWatts ?? 0)} ${t.watts}` : `0 ${t.watts}`;
    if (device.type === 'camera') return device.streamKind ?? 'LIVE';
    return `${device.temperature?.toFixed(1) ?? '24.0'}°C`;
  })();

  const secondaryMetric = (() => {
    if (device.type === 'light') return `${device.colorTemp ?? 3200}K`;
    if (device.type === 'ac') {
      const m =
        device.acMode === 'heat'
          ? t.heat
          : device.acMode === 'fan'
          ? t.fan
          : device.acMode === 'auto'
          ? t.auto
          : t.cool;
      return active ? m : t.off;
    }
    if (device.type === 'switch') return `${device.dailyKwh?.toFixed(2) ?? '0.00'} kWh`;
    if (device.type === 'camera') return device.isOnline ? 'Online' : t.offline;
    return `${device.humidity ?? 48}% RH`;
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
        'group relative flex flex-col justify-between rounded-2xl p-5 text-start transition-all duration-200 cursor-pointer focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[#4FD8EB]/70',
        selected
          ? 'glass-surface-strong ring-1 ring-[#4FD8EB]/65 shadow-lg shadow-cyan-950/20'
          : 'glass-surface hover:border-slate-300 dark:hover:border-white/20',
      ].join(' ')}
    >
      {active && (
        <div
          aria-hidden="true"
          className="pointer-events-none absolute inset-0 rounded-2xl opacity-16 transition-opacity duration-300"
          style={{
            background: `radial-gradient(circle at 18% 18%, ${accentHex}, transparent 68%)`,
          }}
        />
      )}

      <div className="relative flex items-start justify-between gap-3">
        <div
          className="flex h-11 w-11 items-center justify-center rounded-xl transition-colors duration-200"
          style={{
            backgroundColor: active || isSensor ? `${accentHex}28` : 'rgba(148, 163, 184, 0.14)',
            color: active || isSensor ? accentHex : undefined,
          }}
        >
          <Icon className="h-5 w-5" strokeWidth={1.9} />
        </div>

        {!isSensor && !isCamera && (
          <button
            type="button"
            onClick={onToggle}
            disabled={pending || !device.isOnline}
            aria-label={`${displayName} ${device.isOn ? t.off : t.on}`}
            className={[
              'flex h-10 w-10 items-center justify-center rounded-xl border transition-all duration-150',
              active
                ? 'border-transparent text-[#00222A] hover:opacity-90'
                : 'border-slate-300/80 dark:border-white/12 bg-slate-100/80 dark:bg-white/5 text-slate-500 dark:text-[#9AA6C2] hover:bg-slate-200 dark:hover:bg-white/10',
              pending ? 'opacity-50 cursor-wait' : '',
            ].join(' ')}
            style={active ? { backgroundColor: accentHex } : undefined}
          >
            <Power className="h-4 w-4" strokeWidth={2.2} />
          </button>
        )}
      </div>

      <div className="relative mt-5">
        <h3 className="font-display text-[15px] font-semibold tracking-tight text-slate-900 dark:text-[#E8ECF6] truncate">
          {displayName}
        </h3>
        <div className="mt-1 flex items-center gap-1.5 text-xs text-slate-500 dark:text-[#9AA6C2]">
          <span className="truncate">{roomLabel}</span>
          <span aria-hidden="true">·</span>
          <span>{device.protocol}</span>
          {!device.isOnline && (
            <>
              <span aria-hidden="true">·</span>
              <span className="text-[#FF6B6B]">{t.offline}</span>
            </>
          )}
        </div>
      </div>

      <div className="relative mt-5 flex items-baseline justify-between gap-2 pt-3 border-t border-slate-200/70 dark:border-white/8">
        <span className="font-mono text-lg font-medium tabular-nums text-slate-900 dark:text-white">
          {primaryMetric}
        </span>
        <span className="text-xs font-medium tabular-nums text-slate-500 dark:text-[#9AA6C2]">
          {pending ? '…' : secondaryMetric}
        </span>
      </div>
    </div>
  );
}
