import { useMemo, useState } from 'react';
import {
  ArrowDown,
  ArrowLeft,
  ArrowRight,
  ArrowUp,
  Camera,
  Check,
  Code2,
  Copy,
  Droplets,
  Fan,
  Lightbulb,
  Mic,
  Minus,
  PlugZap,
  Plus,
  Power,
  RotateCcw,
  Thermometer,
  Video,
  X,
} from 'lucide-react';
import { COLOR_PRESETS } from '../data/seedData';
import { STRINGS } from '../i18n/strings';
import { buildDeviceQueryResponse } from '../services/voiceAssistantAdapter';
import type {
  AcFanSpeed,
  AcMode,
  HistorySample,
  Language,
  SmartDevice,
  V720LiveMode,
} from '../types/smartHome';
import { HistoryChart } from './HistoryWidgets';

interface DeviceInspectorProps {
  device: SmartDevice | null;
  language: Language;
  pending?: boolean;
  isSheet?: boolean;
  onClose?: () => void;
  onUpdate: (deviceId: string, patch: Partial<SmartDevice>) => void;
  onCameraAction?: (device: SmartDevice, actionLabel: string) => void;
  onCapturePhoto?: (device: SmartDevice) => void;
}

function buildDemoHistory(device: SmartDevice): HistorySample[] {
  const now = Date.now();
  const base =
    device.type === 'sensor'
      ? device.temperature ?? 24.5
      : device.type === 'ac'
      ? device.targetTemp ?? 22
      : device.type === 'light'
      ? device.brightness ?? 70
      : device.powerWatts ?? 80;
  return Array.from({ length: 12 }, (_, i) => ({
    millis: now - (11 - i) * 5 * 60_000,
    value: Number(
      Math.max(
        0,
        base + Math.sin(i * 0.7) * (device.type === 'switch' ? 14 : device.type === 'light' ? 12 : 1.1)
      ).toFixed(1)
    ),
  }));
}

export function DeviceInspector({
  device,
  language,
  pending = false,
  isSheet = false,
  onClose,
  onUpdate,
  onCameraAction,
  onCapturePhoto,
}: DeviceInspectorProps) {
  const t = STRINGS[language];
  const arabic = language === 'ar';
  const [showJson, setShowJson] = useState(false);
  const [copied, setCopied] = useState(false);
  const [v720Mode, setV720Mode] = useState<V720LiveMode>('AUDIO_VIDEO');
  const [talking, setTalking] = useState(false);
  const [expOpen, setExpOpen] = useState(false);

  const history = useMemo(() => (device ? buildDemoHistory(device) : []), [device]);

  if (!device) {
    return (
      <div className="glass-surface flex h-full flex-col items-center justify-center rounded-2xl p-8 text-center">
        <p className="text-sm font-medium text-slate-700 dark:text-[#E8ECF6]">
          {t.deviceDetails}
        </p>
        <p className="mt-2 max-w-[240px] text-xs leading-relaxed text-slate-500 dark:text-[#9AA6C2]">
          {t.selectDevicePrompt}
        </p>
      </div>
    );
  }

  const displayName = arabic ? device.nameAr : device.name;
  const isSensor = device.type === 'sensor';
  const isCamera = device.type === 'camera';
  const isV720 = isCamera && device.streamKind === 'V720';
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
      : device.type === 'camera'
      ? Video
      : PlugZap;

  const historyUnit =
    device.type === 'sensor'
      ? '°C'
      : device.type === 'ac'
      ? '°'
      : device.type === 'light'
      ? '%'
      : 'W';

  return (
    <div
      className={[
        'glass-surface-strong flex flex-col',
        isSheet
          ? 'rounded-t-3xl border-b-0 p-6 max-h-[84vh] overflow-y-auto'
          : 'h-full max-h-[calc(100vh-48px)] rounded-2xl p-6 overflow-y-auto',
      ].join(' ')}
    >
      {isSheet && (
        <div className="mx-auto mb-4 h-1 w-10 rounded-full bg-slate-400/40" />
      )}

      {/* Header */}
      <div className="flex items-start justify-between gap-3">
        <div className="flex items-center gap-3 min-w-0">
          <div className="flex h-11 w-11 shrink-0 items-center justify-center rounded-xl bg-[#006A7A]/12 dark:bg-[#4FD8EB]/15 text-[#006A7A] dark:text-[#4FD8EB]">
            <Icon className="h-5 w-5" />
          </div>
          <div className="min-w-0">
            <h2 className="font-display text-base font-semibold text-slate-900 dark:text-[#E8ECF6] truncate">
              {displayName}
            </h2>
            <p className="mt-0.5 text-xs text-slate-500 dark:text-[#9AA6C2] font-mono tabular-nums truncate">
              {device.protocol} · {device.ipAddress} · {device.firmware}
            </p>
          </div>
        </div>

        {onClose && (
          <button
            type="button"
            onClick={onClose}
            aria-label="Close panel"
            className="flex h-9 w-9 shrink-0 items-center justify-center rounded-xl text-slate-500 hover:bg-slate-200/70 dark:text-[#9AA6C2] dark:hover:bg-white/10 transition-colors"
          >
            <X className="h-4 w-4" />
          </button>
        )}
      </div>

      {/* Power Toggle (controllable only) */}
      {!isSensor && !isCamera && (
        <button
          type="button"
          disabled={pending}
          onClick={() =>
            onUpdate(device.id, {
              isOn: !device.isOn,
              ...(device.type === 'switch'
                ? { powerWatts: !device.isOn ? (device.id.includes('coffee') ? 1180 : 86) : 0 }
                : {}),
              ...(device.type === 'ac'
                ? { powerWatts: !device.isOn ? 1200 : 0 }
                : {}),
            })
          }
          className={[
            'mt-5 flex w-full items-center justify-center gap-2.5 rounded-xl px-4 py-3 text-sm font-semibold transition-all duration-150',
            device.isOn
              ? 'bg-[#006A7A] dark:bg-[#4FD8EB] text-white dark:text-[#00222A] hover:opacity-90'
              : 'bg-slate-200 dark:bg-white/10 text-slate-800 dark:text-slate-100 hover:bg-slate-300 dark:hover:bg-white/15',
            pending ? 'opacity-60 cursor-wait' : '',
          ].join(' ')}
        >
          <Power className="h-4 w-4" />
          <span>{device.isOn ? t.on : t.off}</span>
        </button>
      )}

      {/* Body */}
      <div className="mt-5 space-y-5">
        {isCamera && (
          <div className="space-y-4">
            {/* Preview frame */}
            <div className="relative overflow-hidden rounded-xl border border-white/10 bg-black aspect-video">
              {device.previewImage ? (
                <img
                  src={device.previewImage}
                  alt={displayName}
                  referrerPolicy="no-referrer"
                  className={[
                    'h-full w-full object-cover transition-all duration-300',
                    device.irLedOn ? 'grayscale contrast-125 brightness-95' : '',
                    device.imageFlipped ? 'rotate-180' : '',
                  ].join(' ')}
                />
              ) : (
                <div className="flex h-full items-center justify-center text-[#9AA6C2]">
                  <Video className="h-8 w-8" />
                </div>
              )}
              <div className="absolute bottom-2 inset-x-2 flex items-center justify-between">
                <span className="rounded-md bg-black/60 px-2 py-0.5 font-mono text-[10px] text-white">
                  {device.streamKind} {device.irLedOn ? '· IR' : ''} {device.imageFlipped ? '· FLIP' : ''}
                </span>
                {onCapturePhoto && (
                  <button
                    type="button"
                    onClick={() => onCapturePhoto(device)}
                    className="flex items-center gap-1 rounded-md bg-black/65 px-2.5 py-1 text-[11px] font-medium text-white hover:bg-black/85"
                  >
                    <Camera className="h-3 w-3" />
                    {t.photoBtn}
                  </button>
                )}
              </div>
            </div>

            {/* Common camera controls */}
            <div className="flex flex-wrap gap-2">
              <button
                type="button"
                onClick={() => {
                  onUpdate(device.id, { irLedOn: !device.irLedOn });
                  onCameraAction?.(device, !device.irLedOn ? 'IR_ON' : 'IR_OFF');
                }}
                className={[
                  'rounded-lg px-3 py-1.5 text-xs font-medium border transition-colors',
                  device.irLedOn
                    ? 'border-[#4FD8EB] bg-[#4FD8EB]/20 text-[#006A7A] dark:text-[#4FD8EB]'
                    : 'border-slate-300 dark:border-white/12 text-slate-700 dark:text-[#E8ECF6]',
                ].join(' ')}
              >
                {arabic ? 'رؤية ليلية (IR)' : 'Night IR'}
              </button>
              <button
                type="button"
                onClick={() => {
                  onUpdate(device.id, { imageFlipped: !device.imageFlipped });
                  onCameraAction?.(device, !device.imageFlipped ? 'FLIP_ON' : 'FLIP_OFF');
                }}
                className={[
                  'rounded-lg px-3 py-1.5 text-xs font-medium border transition-colors',
                  device.imageFlipped
                    ? 'border-[#4FD8EB] bg-[#4FD8EB]/20 text-[#006A7A] dark:text-[#4FD8EB]'
                    : 'border-slate-300 dark:border-white/12 text-slate-700 dark:text-[#E8ECF6]',
                ].join(' ')}
              >
                {arabic ? 'قلب الصورة' : 'Flip image'}
              </button>
              <button
                type="button"
                onClick={() => onCameraAction?.(device, 'REBOOT')}
                className="flex items-center gap-1 rounded-lg border border-slate-300 dark:border-white/12 px-3 py-1.5 text-xs font-medium text-slate-700 dark:text-[#E8ECF6] hover:bg-white/10"
              >
                <RotateCcw className="h-3 w-3" />
                {arabic ? 'إعادة تشغيل' : 'Reboot'}
              </button>
            </div>

            {/* V720-specific controls matching V720Controls.kt */}
            {isV720 && (
              <div className="space-y-4 pt-4 border-t border-slate-200/70 dark:border-white/8">
                <div className="flex items-center justify-between">
                  <span className="text-xs font-semibold text-[#006A7A] dark:text-[#4FD8EB]">
                    V720 Camera Controls
                  </span>
                  <span className="font-mono text-[10.5px] text-amber-600 dark:text-[#FFB74D]">
                    Experimental
                  </span>
                </div>

                {/* Live Mode */}
                <div className="grid grid-cols-3 gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
                  {(
                    [
                      { id: 'AUDIO_VIDEO', label: 'A/V' },
                      { id: 'VIDEO_ONLY', label: 'Video' },
                      { id: 'AUDIO_ONLY', label: 'Audio' },
                    ] as const
                  ).map((m) => (
                    <button
                      key={m.id}
                      type="button"
                      onClick={() => {
                        setV720Mode(m.id);
                        onCameraAction?.(device, `V720_${m.id}`);
                      }}
                      className={[
                        'rounded-lg py-1.5 text-xs font-medium transition-colors',
                        v720Mode === m.id
                          ? 'bg-white dark:bg-[#1A2236] text-slate-900 dark:text-[#4FD8EB] shadow-sm'
                          : 'text-slate-600 dark:text-[#9AA6C2]',
                      ].join(' ')}
                    >
                      {m.label}
                    </button>
                  ))}
                </div>

                {/* PTZ D-pad + Hold to Talk */}
                <div className="flex items-center justify-between gap-4">
                  <div className="grid grid-cols-3 gap-1.5 w-fit">
                    <div />
                    <button
                      type="button"
                      onClick={() => onCameraAction?.(device, 'PTZ_UP')}
                      aria-label="Pan up"
                      className="flex h-9 w-9 items-center justify-center rounded-lg bg-slate-200/80 dark:bg-white/10 hover:bg-[#4FD8EB]/25"
                    >
                      <ArrowUp className="h-4 w-4" />
                    </button>
                    <div />
                    <button
                      type="button"
                      onClick={() => onCameraAction?.(device, 'PTZ_LEFT')}
                      aria-label="Pan left"
                      className="flex h-9 w-9 items-center justify-center rounded-lg bg-slate-200/80 dark:bg-white/10 hover:bg-[#4FD8EB]/25"
                    >
                      <ArrowLeft className="h-4 w-4" />
                    </button>
                    <div />
                    <button
                      type="button"
                      onClick={() => onCameraAction?.(device, 'PTZ_RIGHT')}
                      aria-label="Pan right"
                      className="flex h-9 w-9 items-center justify-center rounded-lg bg-slate-200/80 dark:bg-white/10 hover:bg-[#4FD8EB]/25"
                    >
                      <ArrowRight className="h-4 w-4" />
                    </button>
                    <div />
                    <button
                      type="button"
                      onClick={() => onCameraAction?.(device, 'PTZ_DOWN')}
                      aria-label="Pan down"
                      className="flex h-9 w-9 items-center justify-center rounded-lg bg-slate-200/80 dark:bg-white/10 hover:bg-[#4FD8EB]/25"
                    >
                      <ArrowDown className="h-4 w-4" />
                    </button>
                    <div />
                  </div>

                  <div className="flex-1 space-y-2.5">
                    <button
                      type="button"
                      onMouseDown={() => {
                        setTalking(true);
                        onCameraAction?.(device, 'TALK_START');
                      }}
                      onMouseUp={() => setTalking(false)}
                      onMouseLeave={() => setTalking(false)}
                      onClick={() => onCameraAction?.(device, 'TALK_PULSE')}
                      className={[
                        'flex w-full items-center justify-center gap-2 rounded-xl px-3 py-2.5 text-xs font-semibold transition-colors',
                        talking
                          ? 'bg-[#FF6B6B] text-white'
                          : 'bg-[#8B7CF6]/20 text-[#5B4CC4] dark:text-[#8B7CF6] hover:bg-[#8B7CF6]/30',
                      ].join(' ')}
                    >
                      <Mic className="h-3.5 w-3.5" />
                      {talking ? 'Talking…' : 'Hold to talk'}
                    </button>
                    <div>
                      <div className="flex justify-between text-[11px] text-slate-500 dark:text-[#9AA6C2] mb-1">
                        <span>Speaker vol</span>
                        <span className="font-mono tabular-nums">{device.speakerVolume ?? 55}%</span>
                      </div>
                      <input
                        type="range"
                        min={0}
                        max={100}
                        value={device.speakerVolume ?? 55}
                        onChange={(e) => onUpdate(device.id, { speakerVolume: Number(e.target.value) })}
                        className="control-slider w-full bg-slate-300 dark:bg-white/15"
                      />
                    </div>
                  </div>
                </div>

                {/* V720 Toggles */}
                <div className="flex flex-wrap gap-1.5">
                  <button
                    type="button"
                    onClick={() => onUpdate(device.id, { statusLedOn: !device.statusLedOn })}
                    className={`rounded-lg px-2.5 py-1 text-[11px] font-medium border ${device.statusLedOn ? 'border-[#5BE3A8] bg-[#5BE3A8]/15 text-emerald-700 dark:text-[#5BE3A8]' : 'border-slate-300 dark:border-white/12 text-slate-600 dark:text-[#9AA6C2]'}`}
                  >
                    Status LED
                  </button>
                  <button
                    type="button"
                    onClick={() => onUpdate(device.id, { fillLightOn: !device.fillLightOn })}
                    className={`rounded-lg px-2.5 py-1 text-[11px] font-medium border ${device.fillLightOn ? 'border-[#FFB74D] bg-[#FFB74D]/15 text-amber-700 dark:text-[#FFB74D]' : 'border-slate-300 dark:border-white/12 text-slate-600 dark:text-[#9AA6C2]'}`}
                  >
                    Fill light
                  </button>
                  <button
                    type="button"
                    onClick={() => onUpdate(device.id, { qualityHd: !device.qualityHd })}
                    className={`rounded-lg px-2.5 py-1 text-[11px] font-medium border ${device.qualityHd ? 'border-[#4FD8EB] bg-[#4FD8EB]/15 text-[#006A7A] dark:text-[#4FD8EB]' : 'border-slate-300 dark:border-white/12 text-slate-600 dark:text-[#9AA6C2]'}`}
                  >
                    {device.qualityHd ? 'HD' : 'SD'}
                  </button>
                  <button
                    type="button"
                    onClick={() => onUpdate(device.id, { motionAlertOn: !device.motionAlertOn })}
                    className={`rounded-lg px-2.5 py-1 text-[11px] font-medium border ${device.motionAlertOn ? 'border-[#8B7CF6] bg-[#8B7CF6]/15 text-[#5B4CC4] dark:text-[#8B7CF6]' : 'border-slate-300 dark:border-white/12 text-slate-600 dark:text-[#9AA6C2]'}`}
                  >
                    Motion alert
                  </button>
                  <button
                    type="button"
                    onClick={() => onUpdate(device.id, { sdRecording: !device.sdRecording })}
                    className={`rounded-lg px-2.5 py-1 text-[11px] font-medium border ${device.sdRecording ? 'border-[#FF6B6B] bg-[#FF6B6B]/15 text-rose-700 dark:text-[#FF6B6B]' : 'border-slate-300 dark:border-white/12 text-slate-600 dark:text-[#9AA6C2]'}`}
                  >
                    SD Rec {device.sdRecording ? 'On' : 'Off'}
                  </button>
                </div>

                {/* Expandable Experimental Cloud-only cmds */}
                <div>
                  <button
                    type="button"
                    onClick={() => setExpOpen((s) => !s)}
                    className="text-[11px] font-medium text-slate-500 dark:text-[#9AA6C2] hover:text-white"
                  >
                    {expOpen ? '▾' : '▸'} Experimental (cloud/502 wrapper)
                  </button>
                  {expOpen && (
                    <div className="mt-2 flex flex-wrap gap-1.5">
                      {['PIR (213)', 'IR grade (214)', 'OSD (244)', 'Tracker (248)', 'TZ sync (245)'].map((lbl) => (
                        <button
                          key={lbl}
                          type="button"
                          onClick={() => onCameraAction?.(device, lbl)}
                          className="rounded-lg border border-white/10 bg-white/5 px-2.5 py-1 text-[11px] text-slate-600 dark:text-[#E8ECF6] hover:bg-white/10"
                        >
                          {lbl}
                        </button>
                      ))}
                    </div>
                  )}
                </div>
              </div>
            )}
          </div>
        )}

        {device.type === 'light' && (
          <>
            <div>
              <div className="flex items-center justify-between text-xs font-medium text-slate-600 dark:text-[#9AA6C2] mb-2">
                <span>{t.brightness}</span>
                <span className="font-mono tabular-nums text-slate-900 dark:text-white">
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

            <div>
              <div className="flex items-center justify-between text-xs font-medium text-slate-600 dark:text-[#9AA6C2] mb-2">
                <span>{t.colorTemp}</span>
                <span className="font-mono tabular-nums text-slate-900 dark:text-white">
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
                  background: 'linear-gradient(90deg, #FFB74D 0%, #FFFFFF 52%, #7CC7FF 100%)',
                }}
              />
            </div>

            <div>
              <p className="text-xs font-medium text-slate-600 dark:text-[#9AA6C2] mb-2">
                {t.colorPreset}
              </p>
              <div className="grid grid-cols-6 gap-2">
                {COLOR_PRESETS.map((preset) => (
                  <button
                    key={preset.label}
                    type="button"
                    title={preset.label}
                    onClick={() =>
                      onUpdate(device.id, { rgbHex: preset.hex, colorTemp: preset.temp, isOn: true })
                    }
                    className={[
                      'h-8 rounded-xl transition-transform hover:scale-105',
                      device.rgbHex === preset.hex ? 'ring-2 ring-[#4FD8EB]' : '',
                    ].join(' ')}
                    style={{ backgroundColor: preset.hex }}
                  />
                ))}
              </div>
            </div>
          </>
        )}

        {device.type === 'ac' && (
          <>
            <div className="flex flex-col items-center py-4 border-y border-slate-200/70 dark:border-white/8">
              <p className="text-xs text-slate-500 dark:text-[#9AA6C2]">{t.targetTemp}</p>
              <div className="mt-3 flex items-center gap-6">
                <button
                  type="button"
                  onClick={() =>
                    onUpdate(device.id, {
                      targetTemp: Math.max(16, (device.targetTemp ?? 22) - 1),
                      isOn: true,
                      powerWatts: 1200,
                    })
                  }
                  className="flex h-10 w-10 items-center justify-center rounded-full border border-slate-300 dark:border-white/15 bg-slate-100 dark:bg-white/6 hover:bg-slate-200 dark:hover:bg-white/12"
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
                      powerWatts: 1050,
                    })
                  }
                  className="flex h-10 w-10 items-center justify-center rounded-full border border-slate-300 dark:border-white/15 bg-slate-100 dark:bg-white/6 hover:bg-slate-200 dark:hover:bg-white/12"
                >
                  <Plus className="h-4 w-4" />
                </button>
              </div>
              <p className="mt-2 text-xs text-slate-500 dark:text-[#9AA6C2] tabular-nums">
                {t.ambientTemp}: {device.ambientTemp?.toFixed(1) ?? '26.4'}°C
              </p>
            </div>

            <div className="grid grid-cols-4 gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
              {(['cool', 'heat', 'fan', 'auto'] as AcMode[]).map((mode) => (
                <button
                  key={mode}
                  type="button"
                  onClick={() => onUpdate(device.id, { acMode: mode, isOn: true })}
                  className={[
                    'rounded-lg py-1.5 text-xs font-medium transition-colors',
                    device.acMode === mode
                      ? 'bg-white dark:bg-[#1A2236] text-slate-900 dark:text-[#4FD8EB] shadow-sm'
                      : 'text-slate-600 dark:text-[#9AA6C2]',
                  ].join(' ')}
                >
                  {t[mode]}
                </button>
              ))}
            </div>

            <div className="grid grid-cols-4 gap-1 rounded-xl bg-slate-200/70 dark:bg-white/6 p-1">
              {(['low', 'medium', 'high', 'auto'] as AcFanSpeed[]).map((spd) => (
                <button
                  key={spd}
                  type="button"
                  onClick={() => onUpdate(device.id, { fanSpeed: spd })}
                  className={[
                    'rounded-lg py-1.5 text-xs font-medium transition-colors',
                    device.fanSpeed === spd
                      ? 'bg-white dark:bg-[#1A2236] text-slate-900 dark:text-[#4FD8EB] shadow-sm'
                      : 'text-slate-600 dark:text-[#9AA6C2]',
                  ].join(' ')}
                >
                  {t[spd]}
                </button>
              ))}
            </div>
          </>
        )}

        {device.type === 'switch' && (
          <div className="grid grid-cols-3 gap-3 py-4 border-y border-slate-200/70 dark:border-white/8">
            <div>
              <p className="text-xs text-slate-500 dark:text-[#9AA6C2]">{t.totalPower}</p>
              <p className="mt-1 font-mono text-lg font-semibold tabular-nums text-amber-600 dark:text-[#FFB74D]">
                {device.isOn ? Math.round(device.powerWatts ?? 0) : 0} W
              </p>
            </div>
            <div>
              <p className="text-xs text-slate-500 dark:text-[#9AA6C2]">Daily</p>
              <p className="mt-1 font-mono text-lg font-semibold tabular-nums text-slate-900 dark:text-white">
                {device.dailyKwh?.toFixed(2) ?? '0.00'}
              </p>
            </div>
            <div>
              <p className="text-xs text-slate-500 dark:text-[#9AA6C2]">Voltage</p>
              <p className="mt-1 font-mono text-lg font-semibold tabular-nums text-slate-900 dark:text-white">
                {device.voltage ?? 230} V
              </p>
            </div>
          </div>
        )}

        {device.type === 'sensor' && (
          <div className="grid grid-cols-2 gap-3 py-4 border-y border-slate-200/70 dark:border-white/8">
            <div className="flex items-center gap-3">
              <Thermometer className="h-5 w-5 text-[#FF6B6B]" />
              <div>
                <p className="text-xs text-slate-500 dark:text-[#9AA6C2]">{t.temperature}</p>
                <p className="font-mono text-xl font-semibold tabular-nums text-slate-900 dark:text-white">
                  {device.temperature?.toFixed(1) ?? '24.0'}°C
                </p>
              </div>
            </div>
            <div className="flex items-center gap-3">
              <Droplets className="h-5 w-5 text-[#7CC7FF]" />
              <div>
                <p className="text-xs text-slate-500 dark:text-[#9AA6C2]">{t.humidity}</p>
                <p className="font-mono text-xl font-semibold tabular-nums text-slate-900 dark:text-white">
                  {device.humidity ?? 48}%
                </p>
              </div>
            </div>
          </div>
        )}

        {/* History sparkline chart matching HistoryViews.kt */}
        {!isCamera && (
          <div className="pt-2 border-t border-slate-200/70 dark:border-white/8 space-y-2">
            <p className="text-xs font-medium text-slate-600 dark:text-[#9AA6C2]">
              {t.historyLabel} (1h)
            </p>
            <HistoryChart
              samples={history}
              unit={historyUnit}
              color={
                device.type === 'sensor'
                  ? '#FF6B6B'
                  : device.type === 'switch'
                  ? '#FFB74D'
                  : '#4FD8EB'
              }
            />
          </div>
        )}

        {/* JSON Query State toggle */}
        <div className="pt-2 border-t border-slate-200/70 dark:border-white/8">
          <button
            type="button"
            onClick={() => setShowJson((s) => !s)}
            className="flex w-full items-center justify-between text-xs font-medium text-slate-600 dark:text-[#9AA6C2] hover:text-slate-900 dark:hover:text-white py-1"
          >
            <span className="flex items-center gap-2">
              <Code2 className="h-3.5 w-3.5" />
              State JSON Schema
            </span>
            <span>{showJson ? 'Hide' : 'Show'}</span>
          </button>

          {showJson && (
            <div className="mt-2 relative rounded-xl bg-[#070B14] p-3.5 border border-white/10">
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
