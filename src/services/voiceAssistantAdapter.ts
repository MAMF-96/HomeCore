import type { SmartDevice } from '../types/smartHome';

export interface AlexaDirectiveResult {
  namespace: string;
  name: string;
  endpointId: string;
  patch: Partial<SmartDevice>;
  rawJson: string;
}

export interface GoogleExecuteResult {
  intent: 'action.devices.EXECUTE';
  deviceId: string;
  executionCommand: string;
  patch: Partial<SmartDevice>;
  rawJson: string;
}

export function buildAlexaDirective(
  device: SmartDevice,
  patch: Partial<SmartDevice>
): string {
  const msgId = `msg-${Date.now()}`;
  let namespace = 'Alexa.PowerController';
  let name = patch.isOn === false ? 'TurnOff' : 'TurnOn';
  let payload: Record<string, unknown> = {};

  if (typeof patch.brightness === 'number') {
    namespace = 'Alexa.BrightnessController';
    name = 'SetBrightness';
    payload = { brightness: patch.brightness };
  } else if (typeof patch.targetTemp === 'number') {
    namespace = 'Alexa.ThermostatController';
    name = 'SetTargetTemperature';
    payload = {
      targetSetpoint: {
        value: patch.targetTemp,
        scale: 'CELSIUS',
      },
    };
  } else if (patch.acMode) {
    namespace = 'Alexa.ThermostatController';
    name = 'SetThermostatMode';
    payload = {
      thermostatMode: {
        value: patch.acMode.toUpperCase(),
      },
    };
  } else if (typeof patch.colorTemp === 'number') {
    namespace = 'Alexa.ColorTemperatureController';
    name = 'SetColorTemperature';
    payload = { colorTemperatureInKelvin: patch.colorTemp };
  }

  return JSON.stringify(
    {
      directive: {
        header: {
          namespace,
          name,
          payloadVersion: '3',
          messageId: msgId,
          correlationToken: 'hc-corr-token',
        },
        endpoint: {
          endpointId: device.id,
          cookie: { room: device.room, protocol: device.protocol },
        },
        payload,
      },
    },
    null,
    2
  );
}

export function buildGoogleSyncPayload(devices: SmartDevice[]): string {
  return JSON.stringify(
    {
      requestId: `sync-${Date.now()}`,
      payload: {
        agentUserId: 'homecore-user-01',
        devices: devices.map((d) => ({
          id: d.id,
          type:
            d.type === 'light'
              ? 'action.devices.types.LIGHT'
              : d.type === 'ac'
              ? 'action.devices.types.AC_UNIT'
              : d.type === 'sensor'
              ? 'action.devices.types.SENSOR'
              : 'action.devices.types.OUTLET',
          traits:
            d.type === 'light'
              ? ['action.devices.traits.OnOff', 'action.devices.traits.Brightness', 'action.devices.traits.ColorSetting']
              : d.type === 'ac'
              ? ['action.devices.traits.OnOff', 'action.devices.traits.TemperatureSetting']
              : d.type === 'sensor'
              ? ['action.devices.traits.TemperatureControl', 'action.devices.traits.HumiditySetting']
              : ['action.devices.traits.OnOff'],
          name: {
            name: d.name,
            nicknames: [d.name, d.nameAr],
          },
          roomHint: d.room.replace('_', ' '),
          willReportState: true,
        })),
      },
    },
    null,
    2
  );
}

export function buildGoogleExecutePayload(
  device: SmartDevice,
  patch: Partial<SmartDevice>
): string {
  let command = 'action.devices.commands.OnOff';
  let params: Record<string, unknown> = { on: patch.isOn ?? device.isOn };

  if (typeof patch.brightness === 'number') {
    command = 'action.devices.commands.BrightnessAbsolute';
    params = { brightness: patch.brightness };
  } else if (typeof patch.targetTemp === 'number') {
    command = 'action.devices.commands.ThermostatTemperatureSetpoint';
    params = { thermostatTemperatureSetpoint: patch.targetTemp };
  } else if (patch.acMode) {
    command = 'action.devices.commands.ThermostatSetMode';
    params = { thermostatMode: patch.acMode };
  }

  return JSON.stringify(
    {
      requestId: `exec-${Date.now()}`,
      inputs: [
        {
          intent: 'action.devices.EXECUTE',
          payload: {
            commands: [
              {
                devices: [{ id: device.id }],
                execution: [{ command, params }],
              },
            ],
          },
        },
      ],
    },
    null,
    2
  );
}

export function buildSiriIntentPayload(
  entityName: string,
  actionType: 'ToggleDeviceIntent' | 'SetAcTempIntent' | 'ActivateSceneIntent',
  value?: string | number
): string {
  return JSON.stringify(
    {
      appIntent: actionType,
      platform: 'iOS AppIntents (Swift)',
      parameters: {
        target: entityName,
        ...(value !== undefined ? { value } : {}),
      },
      source: 'SiriShortcuts',
      timestamp: new Date().toISOString(),
    },
    null,
    2
  );
}

export function buildDeviceQueryResponse(device: SmartDevice): string {
  return JSON.stringify(
    {
      endpointId: device.id,
      protocol: device.protocol,
      online: device.isOnline,
      state: {
        on: device.isOn,
        ...(device.brightness !== undefined ? { brightness: device.brightness } : {}),
        ...(device.colorTemp !== undefined ? { colorTempKelvin: device.colorTemp } : {}),
        ...(device.targetTemp !== undefined ? { targetTempC: device.targetTemp } : {}),
        ...(device.acMode ? { thermostatMode: device.acMode } : {}),
        ...(device.powerWatts !== undefined ? { powerWatts: device.powerWatts } : {}),
        ...(device.temperature !== undefined ? { temperatureC: device.temperature } : {}),
        ...(device.humidity !== undefined ? { humidityPercent: device.humidity } : {}),
      },
    },
    null,
    2
  );
}
