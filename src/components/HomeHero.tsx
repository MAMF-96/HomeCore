import { useState } from 'react';
import {
  Check,
  Droplets,
  Film,
  Moon,
  Power,
  Shield,
  Sparkles,
  Sun,
  Thermometer,
} from 'lucide-react';
import { STRINGS } from '../i18n/strings';
import type { Language, RoomId, SmartDevice, SmartScene } from '../types/smartHome';

interface HomeHeroProps {
  devices: SmartDevice[];
  language: Language;
  statusLine: string;
  statusIsError: boolean;
}

export function HomeHero({
  devices,
  language,
  statusLine,
  statusIsError,
}: HomeHeroProps) {
  const arabic = language === 'ar';
  const hour = new Date().getHours();

  const greeting =
    hour >= 5 && hour <= 11
      ? arabic ? 'صباح الخير' : 'Good morning'
      : hour >= 12 && hour <= 16
      ? arabic ? 'طاب يومك' : 'Good afternoon'
      : hour >= 17 && hour <= 21
      ? arabic ? 'مساء الخير' : 'Good evening'
      : arabic ? 'ليلة هادئة' : 'Good night';

  const glowColor =
    hour >= 5 && hour <= 11
      ? '#FFB74D'
      : hour >= 12 && hour <= 16
      ? '#4FD8EB'
      : hour >= 17 && hour <= 21
      ? '#8B7CF6'
      : '#7CC7FF';

  const temps = devices
    .map((d) => d.temperature ?? d.ambientTemp)
    .filter((v): v is number => typeof v === 'number');
  const hums = devices
    .map((d) => d.humidity)
    .filter((v): v is number => typeof v === 'number');

  const avgTemp = temps.length
    ? (temps.reduce((a, b) => a + b, 0) / temps.length).toFixed(1)
    : null;
  const avgHum = hums.length
    ? Math.round(hums.reduce((a, b) => a + b, 0) / hums.length)
    : null;

  const insight = (() => {
    if (!devices.length) return null;
    const lightsOn = devices.filter((d) => d.type === 'light' && d.isOn).length;
    const ac = devices.find((d) => d.type === 'ac' && d.isOn);
    const lowBat = devices.find((d) => (d.batteryPercent ?? 100) < 20);
    const offline = devices.filter((d) => !d.isOnline).length;
    const hungry = devices
      .filter((d) => d.isOn && (d.powerWatts ?? 0) > 500)
      .sort((a, b) => (b.powerWatts ?? 0) - (a.powerWatts ?? 0))[0];

    if (offline > 0) {
      return arabic
        ? `${offline} جهاز غير متصل — تحقق من الشبكة`
        : `${offline} device${offline > 1 ? 's are' : ' is'} offline — check the network`;
    }
    if (lowBat) {
      return arabic
        ? `بطارية ${lowBat.nameAr} منخفضة (${lowBat.batteryPercent}%)`
        : `${lowBat.name} battery is low (${lowBat.batteryPercent}%)`;
    }
    if (hungry) {
      return arabic
        ? `${hungry.nameAr} يستهلك ${Math.round(hungry.powerWatts ?? 0)} واط الآن`
        : `${hungry.name} is drawing ${Math.round(hungry.powerWatts ?? 0)} W right now`;
    }
    if ((hour >= 23 || hour < 5) && lightsOn > 0) {
      return arabic
        ? `${lightsOn} أضواء ما زالت مضاءة — وقت النوم؟`
        : `${lightsOn} light${lightsOn > 1 ? 's are' : ' is'} still on — bedtime?`;
    }
    if (ac) {
      return arabic
        ? `المكيف يعمل على ${ac.targetTemp}° — 24° توفر الطاقة`
        : `AC set to ${ac.targetTemp}° — 24° saves energy`;
    }
    if (lightsOn === 0) {
      return arabic ? 'كل الأضواء مطفأة' : 'All lights are off';
    }
    return arabic
      ? 'اضغط Ctrl+K لفتح لوحة الأوامر السريعة'
      : 'Press Ctrl/Cmd + K anytime for quick voice or text commands';
  })();

  return (
    <div className="glass-surface relative overflow-hidden rounded-2xl p-5 sm:p-6">
      <div
        aria-hidden="true"
        className="pointer-events-none absolute -top-16 -end-16 h-48 w-48 rounded-full opacity-20 blur-3xl"
        style={{ backgroundColor: glowColor }}
      />
      <div className="relative flex flex-wrap items-center justify-between gap-4">
        <div className="min-w-0">
          <h1 className="font-display text-2xl sm:text-3xl font-bold tracking-tight text-slate-900 dark:text-[#E8ECF6]">
            {greeting}
          </h1>
          <p
            className={[
              'mt-1 text-xs sm:text-sm',
              statusIsError
                ? 'text-rose-600 dark:text-[#FF6B6B]'
                : 'text-slate-600 dark:text-[#9AA6C2]',
            ].join(' ')}
          >
            {statusLine}
          </p>
        </div>

        {(avgTemp || avgHum !== null) && (
          <div className="flex items-center gap-4 text-sm font-semibold tabular-nums">
            {avgTemp && (
              <span className="flex items-center gap-1.5 text-rose-600 dark:text-[#FF6B6B]">
                <Thermometer className="h-4 w-4" />
                {avgTemp}°
              </span>
            )}
            {avgHum !== null && (
              <span className="flex items-center gap-1.5 text-sky-700 dark:text-[#7CC7FF]">
                <Droplets className="h-4 w-4" />
                {avgHum}%
              </span>
            )}
          </div>
        )}
      </div>

      {insight && (
        <div
          className="relative mt-4 flex items-center gap-2.5 rounded-xl px-3.5 py-2.5 text-xs text-slate-800 dark:text-[#E8ECF6]"
          style={{ backgroundColor: `${glowColor}1A` }}
        >
          <Sparkles className="h-3.5 w-3.5 shrink-0" style={{ color: glowColor }} />
          <span>{insight}</span>
        </div>
      )}
    </div>
  );
}

interface QuickScenesProps {
  scenes: SmartScene[];
  language: Language;
  onRun: (scene: SmartScene) => void;
}

export function QuickScenes({ scenes, language, onRun }: QuickScenesProps) {
  const [firedId, setFiredId] = useState<string | null>(null);
  const arabic = language === 'ar';

  const handleRun = (sc: SmartScene) => {
    setFiredId(sc.id);
    onRun(sc);
    window.setTimeout(() => setFiredId((prev) => (prev === sc.id ? null : prev)), 1200);
  };

  return (
    <div className="flex items-center gap-2.5 overflow-x-auto pb-1">
      {scenes.map((sc) => {
        const active = firedId === sc.id;
        const Icon =
          sc.icon === 'sun'
            ? Sun
            : sc.icon === 'film'
            ? Film
            : sc.icon === 'shield'
            ? Shield
            : Moon;
        const tint =
          sc.icon === 'sun'
            ? '#FFB74D'
            : sc.icon === 'film'
            ? '#8B7CF6'
            : sc.icon === 'shield'
            ? '#4FD8EB'
            : '#7CC7FF';

        return (
          <button
            key={sc.id}
            type="button"
            onClick={() => handleRun(sc)}
            className="flex shrink-0 items-center gap-2.5 rounded-xl border border-slate-300/60 dark:border-white/12 px-3.5 py-2 text-xs font-semibold text-slate-800 dark:text-[#E8ECF6] transition-transform duration-150 hover:scale-[1.02] whitespace-nowrap"
            style={{
              background: `linear-gradient(90deg, ${tint}${active ? '44' : '22'}, transparent)`,
              borderColor: active ? tint : undefined,
            }}
          >
            <span
              className="flex h-6 w-6 items-center justify-center rounded-lg"
              style={{ backgroundColor: `${tint}33`, color: tint }}
            >
              {active ? <Check className="h-3.5 w-3.5" /> : <Icon className="h-3.5 w-3.5" />}
            </span>
            <span>
              {active ? (arabic ? 'تم' : 'Done') : arabic ? sc.nameAr : sc.name}
            </span>
          </button>
        );
      })}
    </div>
  );
}

interface RoomTabsProps {
  devices: SmartDevice[];
  selected: RoomId;
  language: Language;
  onSelect: (room: RoomId) => void;
  onTurnOffVisible?: () => void;
  visibleOnCount: number;
}

export function RoomTabs({
  devices,
  selected,
  language,
  onSelect,
  onTurnOffVisible,
  visibleOnCount,
}: RoomTabsProps) {
  const t = STRINGS[language];
  const allRooms: Array<{ id: RoomId; label: string }> = [
    { id: 'all', label: t.roomAll },
    { id: 'living_room', label: t.roomLiving },
    { id: 'bedroom', label: t.roomBedroom },
    { id: 'kitchen', label: t.roomKitchen },
    { id: 'other', label: t.roomOther },
  ];
  const rooms = allRooms.filter((r) => r.id === 'all' || devices.some((d) => d.room === r.id));

  return (
    <div className="flex flex-wrap items-center justify-between gap-3">
      <div className="flex flex-wrap items-center gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
        {rooms.map((r) => {
          const onCount = devices.filter(
            (d) =>
              (r.id === 'all' || d.room === r.id) &&
              d.isOn &&
              d.type !== 'sensor' &&
              d.type !== 'camera'
          ).length;
          const active = selected === r.id;
          return (
            <button
              key={r.id}
              type="button"
              onClick={() => onSelect(r.id)}
              className={[
                'flex items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-medium transition-colors whitespace-nowrap shrink-0',
                active
                  ? 'bg-white dark:bg-[#1A2236] text-slate-900 dark:text-[#4FD8EB] shadow-sm'
                  : 'text-slate-600 dark:text-[#9AA6C2] hover:text-slate-900 dark:hover:text-white',
              ].join(' ')}
            >
              <span>{r.label}</span>
              {onCount > 0 && (
                <span className="font-mono text-[11px] tabular-nums text-amber-600 dark:text-[#FFB74D]">
                  {onCount}
                </span>
              )}
            </button>
          );
        })}
      </div>

      {visibleOnCount > 1 && onTurnOffVisible && (
        <button
          type="button"
          onClick={onTurnOffVisible}
          className="flex items-center gap-1.5 rounded-xl bg-rose-500/15 px-3 py-1.5 text-xs font-semibold text-rose-700 dark:text-[#FF6B6B] hover:bg-rose-500/25 transition-colors whitespace-nowrap"
        >
          <Power className="h-3.5 w-3.5" />
          {t.turnOffRoom} {visibleOnCount}
        </button>
      )}
    </div>
  );
}
