import type { HistorySample, Language, LogbookEntry } from '../types/smartHome';

function formatClock(ms: number): string {
  const d = new Date(ms);
  const p = (v: number) => String(v).padStart(2, '0');
  return `${p(d.getHours())}:${p(d.getMinutes())}`;
}

export function HistoryChart({
  samples,
  color = '#4FD8EB',
  unit,
}: {
  samples: HistorySample[];
  color?: string;
  unit: string;
}) {
  if (samples.length < 2) {
    return <p className="text-xs text-slate-500 dark:text-[#9AA6C2]">Waiting for samples…</p>;
  }

  const values = samples.map((s) => s.value);
  const min = Math.min(...values);
  const max = Math.max(...values);
  const span = Math.max(max - min, 0.1);
  const width = 320;
  const height = 84;

  const points = samples.map((s, idx) => {
    const x = (idx / (samples.length - 1)) * width;
    const y = height - ((s.value - min) / span) * (height * 0.82) - height * 0.09;
    return `${x.toFixed(1)},${y.toFixed(1)}`;
  });

  const linePath = `M ${points.join(' L ')}`;
  const areaPath = `${linePath} L ${width},${height} L 0,${height} Z`;

  return (
    <div className="space-y-1.5">
      <div className="flex items-center justify-between font-mono text-[10.5px] tabular-nums text-slate-500 dark:text-[#9AA6C2]">
        <span>{max.toFixed(1)}{unit} max</span>
        <span>{min.toFixed(1)}{unit} min</span>
      </div>
      <svg viewBox={`0 0 ${width} ${height}`} className="w-full h-20 overflow-visible">
        <defs>
          <linearGradient id={`grad-${color.replace('#', '')}`} x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stopColor={color} stopOpacity="0.32" />
            <stop offset="100%" stopColor={color} stopOpacity="0" />
          </linearGradient>
        </defs>
        {[0, 0.33, 0.66, 1].map((r) => (
          <line
            key={r}
            x1="0"
            x2={width}
            y1={height * r}
            y2={height * r}
            stroke="currentColor"
            className="text-slate-300/40 dark:text-white/[0.06]"
            strokeWidth="1"
          />
        ))}
        <path d={areaPath} fill={`url(#grad-${color.replace('#', '')})`} />
        <path
          d={linePath}
          fill="none"
          stroke={color}
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        />
      </svg>
      <div className="flex items-center justify-between font-mono text-[10.5px] tabular-nums text-slate-500 dark:text-[#9AA6C2]">
        <span>{formatClock(samples[0].millis)}</span>
        <span>{formatClock(samples[samples.length - 1].millis)}</span>
      </div>
    </div>
  );
}

export function EnergyBreakdown({
  devices,
  language,
}: {
  devices: Array<{ id: string; name: string; nameAr: string; watts: number }>;
  language: Language;
}) {
  const sorted = [...devices].sort((a, b) => b.watts - a.watts).slice(0, 6);
  const totalW = sorted.reduce((s, d) => s + d.watts, 0);
  const max = Math.max(sorted[0]?.watts ?? 1, 1);

  return (
    <div className="glass-surface rounded-2xl p-5 space-y-3">
      <div className="flex items-baseline justify-between gap-2">
        <span className="font-mono text-lg font-bold tabular-nums text-amber-600 dark:text-[#FFB74D]">
          {(totalW / 1000).toFixed(2)} kW
        </span>
        <span className="text-xs text-slate-500 dark:text-[#9AA6C2] tabular-nums">
          {language === 'ar' ? 'الاستهلاك اللحظي للأجهزة' : 'Live load breakdown'}
        </span>
      </div>
      <div className="space-y-2">
        {sorted.map((item) => (
          <div key={item.id} className="flex items-center gap-3 text-xs">
            <span className="w-32 truncate text-slate-700 dark:text-[#E8ECF6]">
              {language === 'ar' ? item.nameAr : item.name}
            </span>
            <div className="h-2 flex-1 rounded-full bg-slate-200/80 dark:bg-white/[0.06] overflow-hidden">
              <div
                className="h-full rounded-full bg-[#FFB74D] transition-all duration-300"
                style={{ width: `${Math.max(4, (item.watts / max) * 100)}%` }}
              />
            </div>
            <span className="w-14 text-end font-mono tabular-nums text-slate-600 dark:text-[#9AA6C2]">
              {Math.round(item.watts)} W
            </span>
          </div>
        ))}
      </div>
    </div>
  );
}

export function LogbookList({
  entries,
  language,
}: {
  entries: LogbookEntry[];
  language: Language;
}) {
  const arabic = language === 'ar';
  if (!entries.length) {
    return (
      <p className="text-xs text-slate-500 dark:text-[#9AA6C2]">
        {arabic ? 'لا توجد أحداث بعد' : 'No events recorded yet.'}
      </p>
    );
  }
  return (
    <div className="divide-y divide-slate-200/60 dark:divide-white/6">
      {entries.slice(0, 14).map((e) => {
        const n = arabic ? e.nameAr : e.name;
        const text =
          e.event === 'TURNED_ON'
            ? arabic ? `${n} تم تشغيله` : `${n} turned on`
            : e.event === 'TURNED_OFF'
            ? arabic ? `${n} تم إيقافه` : `${n} turned off`
            : e.event === 'SETPOINT'
            ? arabic ? `${n} ضُبط على ${e.detail}` : `${n} set to ${e.detail}`
            : e.event === 'BRIGHTNESS'
            ? arabic ? `${n} السطوع ${e.detail}` : `${n} brightness ${e.detail}`
            : e.event === 'MODE'
            ? arabic ? `${n} الوضع: ${e.detail}` : `${n} mode → ${e.detail}`
            : e.event === 'CAMERA_ACTION'
            ? `${n} · ${e.detail ?? 'action'}`
            : arabic ? `${n} أُضيف` : `${n} was added`;

        return (
          <div key={e.id} className="flex items-center justify-between gap-3 py-2 text-xs">
            <span className="text-slate-700 dark:text-[#E8ECF6] truncate">{text}</span>
            <span className="font-mono text-[10.5px] tabular-nums text-slate-500 dark:text-[#9AA6C2] shrink-0">
              {formatClock(e.millis)}
            </span>
          </div>
        );
      })}
    </div>
  );
}
