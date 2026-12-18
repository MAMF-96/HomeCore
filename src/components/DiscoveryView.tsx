import { useState } from 'react';
import {
  Check,
  Fan,
  Lightbulb,
  Loader2,
  PlugZap,
  Plus,
  Radar,
  Thermometer,
  Wifi,
} from 'lucide-react';
import { DISCOVERABLE_POOL } from '../data/seedData';
import { STRINGS } from '../i18n/strings';
import type { DiscoverableDevice, Language, SmartDevice } from '../types/smartHome';

interface DiscoveryViewProps {
  existingIds: Set<string>;
  language: Language;
  onPairDevice: (item: DiscoverableDevice) => void;
  existingDevices: SmartDevice[];
}

export function DiscoveryView({
  existingIds,
  existingDevices,
  language,
  onPairDevice,
}: DiscoveryViewProps) {
  const t = STRINGS[language];
  const [scanning, setScanning] = useState(false);
  const [protocolFilter, setProtocolFilter] = useState<'ALL' | 'MQTT' | 'Matter' | 'Wi-Fi'>('ALL');
  const [found, setFound] = useState<DiscoverableDevice[]>(DISCOVERABLE_POOL);

  const handleScan = () => {
    setScanning(true);
    setTimeout(() => {
      setFound(DISCOVERABLE_POOL);
      setScanning(false);
    }, 950);
  };

  const visible = found.filter(
    (item) => protocolFilter === 'ALL' || item.protocol === protocolFilter
  );

  return (
    <div className="space-y-6">
      <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-4">
        <div>
          <h1 className="font-display text-2xl font-semibold tracking-tight text-slate-900 dark:text-white">
            {t.discoveryTitle}
          </h1>
          <p className="mt-1 text-sm text-slate-500 dark:text-slate-400">
            {t.discoverySubtitle}
          </p>
        </div>

        <button
          type="button"
          onClick={handleScan}
          disabled={scanning}
          className="flex items-center justify-center gap-2 rounded-xl bg-amber-500 px-4 py-2.5 text-sm font-semibold text-slate-950 hover:bg-amber-400 disabled:opacity-60 transition-colors whitespace-nowrap shrink-0"
        >
          {scanning ? (
            <Loader2 className="h-4 w-4 animate-spin" />
          ) : (
            <Radar className="h-4 w-4" />
          )}
          {scanning ? t.scanning : t.scanNetwork}
        </button>
      </div>

      {/* Protocol filter segmented bar */}
      <div className="inline-flex items-center gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
        {(['ALL', 'Matter', 'MQTT', 'Wi-Fi'] as const).map((proto) => (
          <button
            key={proto}
            type="button"
            onClick={() => setProtocolFilter(proto)}
            className={[
              'rounded-lg px-3.5 py-1.5 text-xs font-medium transition-colors whitespace-nowrap',
              protocolFilter === proto
                ? 'bg-white dark:bg-slate-800 text-slate-900 dark:text-white shadow-sm'
                : 'text-slate-600 dark:text-slate-400 hover:text-slate-900 dark:hover:text-white',
            ].join(' ')}
          >
            {proto === 'ALL' ? 'All Protocols' : proto}
          </button>
        ))}
      </div>

      {/* Discovery results */}
      <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-4">
        {visible.map((item) => {
          const paired = existingIds.has(item.id);
          const Icon =
            item.type === 'light'
              ? Lightbulb
              : item.type === 'ac'
              ? Fan
              : item.type === 'sensor'
              ? Thermometer
              : PlugZap;

          return (
            <div
              key={item.id}
              className="glass-surface flex flex-col justify-between rounded-2xl p-5"
            >
              <div>
                <div className="flex items-start justify-between gap-3">
                  <div className="flex h-11 w-11 items-center justify-center rounded-xl bg-slate-200/70 dark:bg-white/8 text-slate-700 dark:text-slate-200">
                    <Icon className="h-5 w-5" />
                  </div>
                  <span className="flex items-center gap-1 font-mono text-xs tabular-nums text-slate-500 dark:text-slate-400">
                    <Wifi className="h-3.5 w-3.5" />
                    {item.signalDbm} dBm
                  </span>
                </div>

                <h3 className="mt-4 font-display text-base font-semibold text-slate-900 dark:text-white">
                  {language === 'ar' ? item.nameAr : item.name}
                </h3>
                <p className="mt-1 font-mono text-xs text-slate-500 dark:text-slate-400 tabular-nums">
                  {item.protocol} · {item.ipAddress} · {item.firmware}
                </p>
              </div>

              <button
                type="button"
                disabled={paired}
                onClick={() => onPairDevice(item)}
                className={[
                  'mt-5 flex w-full items-center justify-center gap-1.5 rounded-xl px-4 py-2.5 text-xs font-semibold transition-colors',
                  paired
                    ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-300 cursor-default'
                    : 'bg-slate-900 dark:bg-white text-white dark:text-slate-950 hover:opacity-90',
                ].join(' ')}
              >
                {paired ? <Check className="h-3.5 w-3.5" /> : <Plus className="h-3.5 w-3.5" />}
                {paired ? t.added : t.addDevice}
              </button>
            </div>
          );
        })}
      </div>

      {/* Currently paired inventory table */}
      <section className="pt-4">
        <h2 className="font-display text-base font-semibold text-slate-900 dark:text-white mb-3">
          Paired Hardware ({existingDevices.length})
        </h2>
        <div className="glass-surface overflow-x-auto rounded-2xl">
          <table className="w-full text-start text-xs">
            <thead>
              <tr className="border-b border-slate-200/70 dark:border-white/8 text-slate-500 dark:text-slate-400">
                <th className="px-4 py-3 text-start font-medium">Device</th>
                <th className="px-4 py-3 text-start font-medium">Protocol</th>
                <th className="px-4 py-3 text-start font-medium">IP Address</th>
                <th className="px-4 py-3 text-start font-medium">Firmware</th>
                <th className="px-4 py-3 text-end font-medium">State</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-200/60 dark:divide-white/6">
              {existingDevices.map((d) => (
                <tr key={d.id} className="hover:bg-slate-100/60 dark:hover:bg-white/[0.03]">
                  <td className="px-4 py-3 font-medium text-slate-900 dark:text-slate-100">
                    {language === 'ar' ? d.nameAr : d.name}
                  </td>
                  <td className="px-4 py-3 text-slate-600 dark:text-slate-300">{d.protocol}</td>
                  <td className="px-4 py-3 font-mono tabular-nums text-slate-600 dark:text-slate-300">
                    {d.ipAddress}
                  </td>
                  <td className="px-4 py-3 font-mono tabular-nums text-slate-500 dark:text-slate-400">
                    {d.firmware}
                  </td>
                  <td className="px-4 py-3 text-end font-medium text-slate-700 dark:text-slate-200">
                    {d.type === 'sensor'
                      ? `${d.temperature?.toFixed(1)}°C`
                      : d.isOn
                      ? t.on
                      : t.off}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>
    </div>
  );
}
