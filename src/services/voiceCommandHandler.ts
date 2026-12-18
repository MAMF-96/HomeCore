import type { SmartDevice, SmartScene } from '../types/smartHome';
import { buildAlexaDirective, buildGoogleExecutePayload } from './voiceAssistantAdapter';

export interface ParsedVoiceAction {
  kind: 'device' | 'scene' | 'bulk_off' | 'unknown';
  summary: string;
  deviceId?: string;
  sceneId?: string;
  patch?: Partial<SmartDevice>;
  alexaJson?: string;
  googleJson?: string;
}

export function parseVoiceCommand(
  rawInput: string,
  devices: SmartDevice[],
  scenes: SmartScene[]
): ParsedVoiceAction {
  const text = rawInput.trim().toLowerCase();
  if (!text) {
    return { kind: 'unknown', summary: 'Empty command' };
  }

  // 1. Check scene phrases (English & Arabic)
  if (text.includes('movie') || text.includes('سينما') || text.includes('فيلم')) {
    const s = scenes.find((x) => x.id === 'scene-movie');
    if (s) return { kind: 'scene', sceneId: s.id, summary: `Activated scene: ${s.name}` };
  }
  if (text.includes('morning') || text.includes('صباح')) {
    const s = scenes.find((x) => x.id === 'scene-morning');
    if (s) return { kind: 'scene', sceneId: s.id, summary: `Activated scene: ${s.name}` };
  }
  if (text.includes('away') || text.includes('مغادرة') || text.includes('خروج')) {
    const s = scenes.find((x) => x.id === 'scene-away');
    if (s) return { kind: 'scene', sceneId: s.id, summary: `Activated scene: ${s.name}` };
  }
  if (text.includes('sleep') || text.includes('نوم')) {
    const s = scenes.find((x) => x.id === 'scene-sleep');
    if (s) return { kind: 'scene', sceneId: s.id, summary: `Activated scene: ${s.name}` };
  }

  // 2. Bulk off
  if (
    (text.includes('turn off all') || text.includes('اطفي الكل') || text.includes('اغلق الكل'))
  ) {
    return { kind: 'bulk_off', summary: 'Turned off all controllable devices' };
  }

  // 3. Determine intent verb
  const isTurnOff =
    /\b(off|stop|close|disable|shut)\b/.test(text) ||
    text.includes('اطفي') ||
    text.includes('إطفاء') ||
    text.includes('أطفئ') ||
    text.includes('سكر') ||
    text.includes('اغلق') ||
    text.includes('اقفل');

  const isTurnOn =
    /\b(on|start|open|enable)\b/.test(text) ||
    text.includes('شغل') ||
    text.includes('تشغيل') ||
    text.includes('افتح') ||
    text.includes('اضاءة') ||
    text.includes('نور');

  // Extract numeric value (brightness or temperature)
  const numMatch = text.match(/(\d{1,3})/);
  const numberVal = numMatch ? parseInt(numMatch[1], 10) : undefined;

  // Room detection
  const isLiving =
    text.includes('living') || text.includes('lounge') || text.includes('الصالة') || text.includes('صالة') || text.includes('المعيشة');
  const isBedroom =
    text.includes('bedroom') || text.includes('bed') || text.includes('النوم') || text.includes('غرفة');
  const isKitchen =
    text.includes('kitchen') || text.includes('المطبخ') || text.includes('مطبخ');

  // Device type detection
  const isAc =
    /\b(ac|air|conditioner|cool|heat|temp|temperature|thermostat)\b/.test(text) ||
    text.includes('مكيف') ||
    text.includes('تكييف') ||
    text.includes('حرارة') ||
    text.includes('تبريد');

  const isLight =
    /\b(light|lights|lamp|bulb|dim|bright|brightness|cove|strip)\b/.test(text) ||
    text.includes('نور') ||
    text.includes('ضوء') ||
    text.includes('مصباح') ||
    text.includes('إضاءة') ||
    text.includes('اضاءة') ||
    text.includes('لمبة');

  const isPlug =
    /\b(plug|switch|tv|media|console|espresso|coffee|outlet)\b/.test(text) ||
    text.includes('قابس') ||
    text.includes('فيش') ||
    text.includes('تلفاز') ||
    text.includes('تلفزيون') ||
    text.includes('قهوة');

  let target: SmartDevice | undefined;

  if (isAc) {
    target =
      devices.find(
        (d) =>
          d.type === 'ac' &&
          (isBedroom ? d.room === 'bedroom' : d.room === 'living_room')
      ) ?? devices.find((d) => d.type === 'ac');
  } else if (isLight) {
    target =
      devices.find(
        (d) =>
          d.type === 'light' &&
          (isKitchen
            ? d.room === 'kitchen'
            : isBedroom
            ? d.room === 'bedroom'
            : d.room === 'living_room')
      ) ?? devices.find((d) => d.type === 'light');
  } else if (isPlug) {
    target =
      devices.find(
        (d) =>
          d.type === 'switch' &&
          (text.includes('espresso') || text.includes('coffee') || text.includes('قهوة') || isKitchen
            ? d.room === 'kitchen'
            : d.room === 'living_room')
      ) ?? devices.find((d) => d.type === 'switch');
  }

  // Fallback substring match against device names
  if (!target) {
    target = devices.find(
      (d) =>
        d.type !== 'sensor' &&
        (text.includes(d.name.toLowerCase()) || text.includes(d.nameAr.toLowerCase()))
    );
  }

  if (!target) {
    return {
      kind: 'unknown',
      summary: `Could not match command "${rawInput}". Try "Turn on living room light", "Set AC to 22", or "شغل نور الصالة".`,
    };
  }

  const patch: Partial<SmartDevice> = {};

  if (target.type === 'ac') {
    if (typeof numberVal === 'number' && numberVal >= 16 && numberVal <= 30) {
      patch.isOn = true;
      patch.targetTemp = numberVal;
      patch.acMode = text.includes('heat') || text.includes('تدفئة') ? 'heat' : 'cool';
      patch.powerWatts = 920;
    } else if (isTurnOff) {
      patch.isOn = false;
      patch.powerWatts = 0;
    } else if (isTurnOn) {
      patch.isOn = true;
      patch.powerWatts = 940;
    } else if (text.includes('heat') || text.includes('تدفئة')) {
      patch.isOn = true;
      patch.acMode = 'heat';
    } else if (text.includes('fan') || text.includes('مروحة')) {
      patch.isOn = true;
      patch.acMode = 'fan';
    } else {
      patch.isOn = !target.isOn;
      patch.powerWatts = patch.isOn ? 940 : 0;
    }
  } else if (target.type === 'light') {
    if (
      (text.includes('dim') || text.includes('bright') || text.includes('%') || text.includes('سطوع') || text.includes('خفف')) &&
      typeof numberVal === 'number'
    ) {
      patch.isOn = numberVal > 0;
      patch.brightness = Math.min(100, Math.max(0, numberVal));
    } else if (isTurnOff) {
      patch.isOn = false;
    } else if (isTurnOn) {
      patch.isOn = true;
      if (typeof numberVal === 'number' && numberVal <= 100) {
        patch.brightness = numberVal;
      }
    } else {
      patch.isOn = !target.isOn;
    }
  } else if (target.type === 'switch') {
    if (isTurnOff) {
      patch.isOn = false;
      patch.powerWatts = 0;
    } else {
      patch.isOn = true;
      patch.powerWatts = target.id.includes('espresso') ? 1180 : 124;
    }
  }

  return {
    kind: 'device',
    deviceId: target.id,
    patch,
    summary: `Matched ${target.name} → ${JSON.stringify(patch)}`,
    alexaJson: buildAlexaDirective(target, patch),
    googleJson: buildGoogleExecutePayload(target, patch),
  };
}
