import { useEffect, useState } from 'react';
import {
  Battery,
  BatteryLow,
  Camera,
  Check,
  Film,
  Image,
  Loader2,
  Plus,
  Radar,
  Square,
  Trash2,
  Video,
  X,
} from 'lucide-react';
import { STRINGS } from '../i18n/strings';
import type {
  FoundCamera,
  Language,
  MediaItem,
  SmartDevice,
} from '../types/smartHome';

interface CamerasViewProps {
  cameras: SmartDevice[];
  foundCameras: FoundCamera[];
  media: MediaItem[];
  columns: 1 | 2 | 3;
  selectedId: string | null;
  language: Language;
  onColumnsChange: (n: 1 | 2 | 3) => void;
  onSelectCamera: (id: string) => void;
  onAddFoundCamera: (cam: FoundCamera) => void;
  onDismissFoundCamera: (id: string) => void;
  onScanCameras: () => void;
  onCaptureMedia: (cam: SmartDevice, isVideo: boolean) => void;
  onDeleteMedia: (id: string) => void;
  onAddManualCamera: (kind: 'CAMERA' | 'V720' | 'PV_NOVATEK', name: string, host: string) => void;
}

function formatSize(bytes: number): string {
  if (bytes >= 1_000_000) return `${(bytes / 1_000_000).toFixed(1)} MB`;
  if (bytes >= 1_000) return `${Math.round(bytes / 1_000)} KB`;
  return `${bytes} B`;
}

function formatMediaDate(ms: number): string {
  const d = new Date(ms);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

export function CamerasView({
  cameras,
  foundCameras,
  media,
  columns,
  selectedId,
  language,
  onColumnsChange,
  onSelectCamera,
  onAddFoundCamera,
  onDismissFoundCamera,
  onScanCameras,
  onCaptureMedia,
  onDeleteMedia,
  onAddManualCamera,
}: CamerasViewProps) {
  const t = STRINGS[language];
  const arabic = language === 'ar';
  const [section, setSection] = useState<'live' | 'media'>('live');
  const [scanning, setScanning] = useState(false);
  const [recordingIds, setRecordingIds] = useState<Record<string, number>>({});
  const [addingOpen, setAddingOpen] = useState(false);
  const [draftKind, setDraftKind] = useState<'CAMERA' | 'V720' | 'PV_NOVATEK'>('CAMERA');
  const [draftName, setDraftName] = useState('');
  const [draftHost, setDraftHost] = useState('192.168.1.95');
  const [clockText, setClockText] = useState(() =>
    new Date().toLocaleTimeString([], { hour12: false })
  );

  // Tick live overlay clock and recording timers
  useEffect(() => {
    const id = window.setInterval(() => {
      setClockText(new Date().toLocaleTimeString([], { hour12: false }));
      setRecordingIds((prev) => {
        const keys = Object.keys(prev);
        if (!keys.length) return prev;
        const next: Record<string, number> = {};
        keys.forEach((k) => {
          next[k] = prev[k] + 1;
        });
        return next;
      });
    }, 1000);
    return () => window.clearInterval(id);
  }, []);

  const onlineCount = cameras.filter((c) => c.isOnline).length;

  const handleScan = () => {
    setScanning(true);
    onScanCameras();
    window.setTimeout(() => setScanning(false), 900);
  };

  const toggleRecord = (cam: SmartDevice, e: React.MouseEvent) => {
    e.stopPropagation();
    if (recordingIds[cam.id] !== undefined) {
      setRecordingIds((prev) => {
        const copy = { ...prev };
        delete copy[cam.id];
        return copy;
      });
      onCaptureMedia(cam, true);
    } else {
      setRecordingIds((prev) => ({ ...prev, [cam.id]: 0 }));
    }
  };

  const gridClass =
    columns === 1
      ? 'grid-cols-1'
      : columns === 3
      ? 'grid-cols-1 md:grid-cols-2 2xl:grid-cols-3'
      : 'grid-cols-1 md:grid-cols-2';

  // Group media by cameraName
  const groupedMedia = media.reduce<Record<string, MediaItem[]>>((acc, item) => {
    if (!acc[item.cameraName]) acc[item.cameraName] = [];
    acc[item.cameraName].push(item);
    return acc;
  }, {});

  return (
    <div className="space-y-6">
      {/* Header */}
      <div className="flex flex-col sm:flex-row sm:items-end justify-between gap-4">
        <div>
          <h1 className="font-display text-2xl font-bold tracking-tight text-slate-900 dark:text-[#E8ECF6]">
            {t.camerasTitle}
          </h1>
          <p className="mt-1 text-xs text-slate-600 dark:text-[#9AA6C2] tabular-nums">
            {onlineCount} {arabic ? 'متصلة من' : 'online of'} {cameras.length}
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <button
            type="button"
            onClick={handleScan}
            disabled={scanning}
            className="flex items-center gap-1.5 rounded-xl border border-slate-300 dark:border-white/15 bg-white/70 dark:bg-white/6 px-3.5 py-2 text-xs font-medium text-slate-800 dark:text-[#E8ECF6] hover:bg-slate-200/70 dark:hover:bg-white/12 whitespace-nowrap"
          >
            {scanning ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <Radar className="h-3.5 w-3.5" />}
            {scanning ? t.scanning : t.scanNow}
          </button>
          <button
            type="button"
            onClick={() => setAddingOpen(true)}
            className="flex items-center gap-1.5 rounded-xl bg-[#006A7A] dark:bg-[#4FD8EB] px-3.5 py-2 text-xs font-semibold text-white dark:text-[#00222A] hover:opacity-90 whitespace-nowrap"
          >
            <Plus className="h-3.5 w-3.5" />
            {t.addCamera}
          </button>
        </div>
      </div>

      {/* Section tabs + Grid layout */}
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="inline-flex items-center gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
          <button
            type="button"
            onClick={() => setSection('live')}
            className={[
              'flex items-center gap-1.5 rounded-lg px-3.5 py-1.5 text-xs font-medium transition-colors whitespace-nowrap',
              section === 'live'
                ? 'bg-white dark:bg-[#1A2236] text-slate-900 dark:text-[#4FD8EB] shadow-sm'
                : 'text-slate-600 dark:text-[#9AA6C2]',
            ].join(' ')}
          >
            <Video className="h-3.5 w-3.5" />
            {t.liveTab}
          </button>
          <button
            type="button"
            onClick={() => setSection('media')}
            className={[
              'flex items-center gap-1.5 rounded-lg px-3.5 py-1.5 text-xs font-medium transition-colors whitespace-nowrap',
              section === 'media'
                ? 'bg-white dark:bg-[#1A2236] text-slate-900 dark:text-[#4FD8EB] shadow-sm'
                : 'text-slate-600 dark:text-[#9AA6C2]',
            ].join(' ')}
          >
            <Image className="h-3.5 w-3.5" />
            {t.mediaTab} ({media.length})
          </button>
        </div>

        {section === 'live' && (
          <div className="flex items-center gap-2">
            <span className="text-xs text-slate-500 dark:text-[#9AA6C2]">{t.layoutLabel}</span>
            <div className="inline-flex items-center gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
              {([1, 2, 3] as const).map((n) => (
                <button
                  key={n}
                  type="button"
                  onClick={() => onColumnsChange(n)}
                  className={[
                    'rounded-lg px-2.5 py-1 font-mono text-xs font-medium transition-colors',
                    columns === n
                      ? 'bg-white dark:bg-[#1A2236] text-slate-900 dark:text-[#4FD8EB] shadow-sm'
                      : 'text-slate-600 dark:text-[#9AA6C2]',
                  ].join(' ')}
                >
                  {n}
                </button>
              ))}
            </div>
          </div>
        )}
      </div>

      {/* Add Camera Modal */}
      {addingOpen && (
        <div
          className="fixed inset-0 z-50 flex items-center justify-center bg-black/60 backdrop-blur-sm px-4"
          onClick={() => setAddingOpen(false)}
        >
          <div
            className="glass-surface-strong w-full max-w-md rounded-2xl p-6 space-y-4 shadow-2xl"
            onClick={(e) => e.stopPropagation()}
          >
            <div className="flex items-center justify-between">
              <h2 className="font-display text-lg font-bold text-slate-900 dark:text-[#E8ECF6]">
                {t.addCamera}
              </h2>
              <button
                type="button"
                onClick={() => setAddingOpen(false)}
                className="rounded-lg p-1.5 text-slate-500 hover:bg-slate-200/60 dark:hover:bg-white/10"
              >
                <X className="h-4 w-4" />
              </button>
            </div>

            <div className="grid grid-cols-3 gap-1.5 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
              {(
                [
                  { id: 'CAMERA', label: 'IP / ONVIF', host: '192.168.1.95' },
                  { id: 'V720', label: 'V720 (AP)', host: '192.168.169.1' },
                  { id: 'PV_NOVATEK', label: 'PV / LawMate', host: '192.168.1.254' },
                ] as const
              ).map((opt) => (
                <button
                  key={opt.id}
                  type="button"
                  onClick={() => {
                    setDraftKind(opt.id);
                    setDraftHost(opt.host);
                  }}
                  className={[
                    'rounded-lg py-2 text-xs font-medium transition-colors whitespace-nowrap',
                    draftKind === opt.id
                      ? 'bg-white dark:bg-[#1A2236] text-slate-900 dark:text-[#4FD8EB] shadow-sm'
                      : 'text-slate-600 dark:text-[#9AA6C2]',
                  ].join(' ')}
                >
                  {opt.label}
                </button>
              ))}
            </div>

            <div className="space-y-3">
              <input
                type="text"
                value={draftName}
                onChange={(e) => setDraftName(e.target.value)}
                placeholder={arabic ? 'اسم الكاميرا' : 'Camera name (e.g. Garage Cam)'}
                className="h-10 w-full rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-[#070B14]/70 px-3 text-xs text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-[#4FD8EB]/60"
              />
              <input
                type="text"
                dir="ltr"
                value={draftHost}
                onChange={(e) => setDraftHost(e.target.value)}
                placeholder="192.168.1.95"
                className="h-10 w-full rounded-xl border border-slate-300 dark:border-white/12 bg-white/80 dark:bg-[#070B14]/70 px-3 font-mono text-xs text-slate-900 dark:text-white focus:outline-none focus:ring-2 focus:ring-[#4FD8EB]/60"
              />
            </div>

            <div className="flex justify-end gap-2 pt-2">
              <button
                type="button"
                onClick={() => setAddingOpen(false)}
                className="rounded-xl px-4 py-2 text-xs font-medium text-slate-600 dark:text-[#9AA6C2] hover:bg-slate-200/60 dark:hover:bg-white/8"
              >
                {arabic ? 'إلغاء' : 'Cancel'}
              </button>
              <button
                type="button"
                onClick={() => {
                  onAddManualCamera(
                    draftKind,
                    draftName.trim() || `${draftKind} Camera`,
                    draftHost.trim() || '192.168.1.95'
                  );
                  setDraftName('');
                  setAddingOpen(false);
                }}
                className="rounded-xl bg-[#006A7A] dark:bg-[#4FD8EB] px-4 py-2 text-xs font-semibold text-white dark:text-[#00222A] hover:opacity-90"
              >
                {arabic ? 'إضافة والاتصال' : 'Add & Connect'}
              </button>
            </div>
          </div>
        </div>
      )}

      {section === 'live' ? (
        <>
          {/* Discovered new cameras card */}
          {foundCameras.length > 0 && (
            <div className="glass-surface rounded-2xl p-5 border border-[#4FD8EB]/30 space-y-3">
              <div className="flex items-center justify-between gap-2">
                <p className="font-display text-sm font-semibold text-slate-900 dark:text-[#E8ECF6]">
                  {t.newCamerasFound} ({foundCameras.length})
                </p>
              </div>
              <div className="divide-y divide-slate-200/60 dark:divide-white/8">
                {foundCameras.map((fc) => (
                  <div
                    key={fc.id}
                    className="flex flex-wrap items-center justify-between gap-3 py-3 first:pt-1 last:pb-1"
                  >
                    <div className="min-w-0">
                      <p className="text-sm font-semibold text-slate-900 dark:text-white">
                        {fc.label}
                      </p>
                      <p className="font-mono text-xs text-slate-500 dark:text-[#9AA6C2] tabular-nums">
                        {fc.detail}
                      </p>
                    </div>
                    <div className="flex items-center gap-2 shrink-0">
                      <button
                        type="button"
                        onClick={() => onDismissFoundCamera(fc.id)}
                        className="rounded-lg px-3 py-1.5 text-xs font-medium text-slate-500 hover:bg-slate-200/60 dark:hover:bg-white/10"
                      >
                        {t.dismiss}
                      </button>
                      <button
                        type="button"
                        onClick={() => onAddFoundCamera(fc)}
                        className="flex items-center gap-1 rounded-lg bg-[#006A7A] dark:bg-[#4FD8EB] px-3 py-1.5 text-xs font-semibold text-white dark:text-[#00222A] hover:opacity-90"
                      >
                        <Check className="h-3.5 w-3.5" />
                        {arabic ? 'إضافة' : 'Add'}
                      </button>
                    </div>
                  </div>
                ))}
              </div>
            </div>
          )}

          {/* Live Camera Grid */}
          {cameras.length === 0 ? (
            <div className="glass-surface rounded-2xl p-10 text-center">
              <Video className="mx-auto h-8 w-8 text-[#4FD8EB]" />
              <p className="mt-3 text-sm font-semibold text-slate-900 dark:text-white">
                {t.noCamerasYet}
              </p>
            </div>
          ) : (
            <div className={`grid gap-4 ${gridClass}`}>
              {cameras.map((cam) => {
                const isSelected = cam.id === selectedId;
                const recSeconds = recordingIds[cam.id];
                const isRecording = recSeconds !== undefined;
                const label = arabic ? cam.nameAr : cam.name;
                return (
                  <div
                    key={cam.id}
                    role="button"
                    tabIndex={0}
                    onClick={() => onSelectCamera(cam.id)}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter' || e.key === ' ') {
                        e.preventDefault();
                        onSelectCamera(cam.id);
                      }
                    }}
                    className={[
                      'group relative overflow-hidden rounded-2xl border bg-black aspect-video cursor-pointer transition-all duration-200',
                      isSelected
                        ? 'border-[#4FD8EB] ring-1 ring-[#4FD8EB]/60'
                        : 'border-slate-300/40 dark:border-white/12 hover:border-[#4FD8EB]/50',
                    ].join(' ')}
                  >
                    {cam.previewImage ? (
                      <img
                        src={cam.previewImage}
                        alt={label}
                        referrerPolicy="no-referrer"
                        className={[
                          'h-full w-full object-cover transition-all duration-300',
                          cam.irLedOn ? 'grayscale contrast-125 brightness-95' : '',
                          cam.imageFlipped ? 'rotate-180' : '',
                        ].join(' ')}
                      />
                    ) : (
                      <div className="flex h-full w-full items-center justify-center bg-[#070B14] text-[#9AA6C2]">
                        <Video className="h-8 w-8" />
                      </div>
                    )}

                    {/* Top scrim & info */}
                    <div className="pointer-events-none absolute inset-x-0 top-0 flex items-start justify-between gap-2 bg-gradient-to-b from-black/75 via-black/30 to-transparent p-3">
                      <div className="min-w-0">
                        <p className="text-xs font-semibold text-white truncate">{label}</p>
                        <p className="font-mono text-[10px] text-white/75 tabular-nums">
                          {cam.streamKind ?? 'MJPEG'} · {clockText}
                          {cam.irLedOn ? ' · IR' : ''}
                        </p>
                      </div>

                      {typeof cam.batteryPercent === 'number' && (
                        <span className="flex items-center gap-1 font-mono text-[11px] tabular-nums text-white/90">
                          {cam.batteryPercent < 20 ? (
                            <BatteryLow className="h-3.5 w-3.5 text-[#FFB74D]" />
                          ) : (
                            <Battery className="h-3.5 w-3.5 text-white/85" />
                          )}
                          {cam.batteryPercent}%
                        </span>
                      )}
                    </div>

                    {/* Bottom scrim & quick Snapshot / Record buttons */}
                    <div className="absolute inset-x-0 bottom-0 flex items-end justify-between gap-2 bg-gradient-to-t from-black/80 via-black/35 to-transparent p-3">
                      <div>
                        {isRecording && (
                          <span className="inline-flex items-center gap-1.5 rounded-lg bg-[#FF6B6B]/90 px-2 py-0.5 font-mono text-[10px] font-bold text-white tabular-nums">
                            REC {String(Math.floor(recSeconds / 60)).padStart(2, '0')}:
                            {String(recSeconds % 60).padStart(2, '0')}
                          </span>
                        )}
                      </div>

                      <div className="flex items-center gap-1.5">
                        <button
                          type="button"
                          onClick={(e) => {
                            e.stopPropagation();
                            onCaptureMedia(cam, false);
                          }}
                          aria-label={t.photoBtn}
                          className="flex h-8 w-8 items-center justify-center rounded-lg bg-black/55 text-white hover:bg-black/80 transition-colors"
                        >
                          <Camera className="h-3.5 w-3.5" />
                        </button>
                        <button
                          type="button"
                          onClick={(e) => toggleRecord(cam, e)}
                          aria-label={isRecording ? t.stopBtn : t.recordBtn}
                          className={[
                            'flex h-8 w-8 items-center justify-center rounded-lg transition-colors',
                            isRecording
                              ? 'bg-[#FF6B6B] text-white'
                              : 'bg-black/55 text-[#FF6B6B] hover:bg-black/80',
                          ].join(' ')}
                        >
                          {isRecording ? (
                            <Square className="h-3 w-3 fill-current" />
                          ) : (
                            <span className="h-2.5 w-2.5 rounded-full bg-[#FF6B6B]" />
                          )}
                        </button>
                      </div>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </>
      ) : (
        /* Media Library Section */
        <div className="space-y-6">
          {media.length === 0 ? (
            <div className="glass-surface rounded-2xl p-10 text-center text-sm text-slate-500 dark:text-[#9AA6C2]">
              {t.noMediaYet}
            </div>
          ) : (
            Object.entries(groupedMedia).map(([camName, files]) => (
              <section key={camName} className="space-y-2.5">
                <h2 className="font-display text-sm font-bold text-[#006A7A] dark:text-[#4FD8EB]">
                  {camName} · {files.length}
                </h2>
                <div className="glass-surface divide-y divide-slate-200/70 dark:divide-white/8 rounded-2xl">
                  {files.map((item) => (
                    <div
                      key={item.id}
                      className="flex items-center gap-3.5 p-3.5"
                    >
                      {item.previewImage ? (
                        <img
                          src={item.previewImage}
                          alt={item.name}
                          referrerPolicy="no-referrer"
                          className="h-12 w-20 shrink-0 rounded-lg object-cover border border-white/10"
                        />
                      ) : (
                        <div className="flex h-12 w-20 shrink-0 items-center justify-center rounded-lg bg-slate-800 text-[#9AA6C2]">
                          {item.isVideo ? <Film className="h-4 w-4" /> : <Image className="h-4 w-4" />}
                        </div>
                      )}
                      <div className="min-w-0 flex-1">
                        <p className="text-xs font-semibold text-slate-900 dark:text-white tabular-nums">
                          {formatMediaDate(item.modifiedMs)}
                        </p>
                        <p className="mt-0.5 text-[11px] text-slate-500 dark:text-[#9AA6C2] truncate">
                          {item.isVideo ? (arabic ? 'فيديو' : 'Video') : arabic ? 'صورة' : 'Photo'} ·{' '}
                          <span className="tabular-nums">{formatSize(item.sizeBytes)}</span> · {item.name}
                        </p>
                      </div>
                      <button
                        type="button"
                        onClick={() => onDeleteMedia(item.id)}
                        aria-label="Delete"
                        className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg text-slate-500 hover:bg-rose-500/15 hover:text-[#FF6B6B] transition-colors"
                      >
                        <Trash2 className="h-4 w-4" />
                      </button>
                    </div>
                  ))}
                </div>
              </section>
            ))
          )}
        </div>
      )}
    </div>
  );
}
