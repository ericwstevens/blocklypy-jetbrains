// JetBrains port: deviceNotifications.fields / deviceNotifications.setFilter and
// the forwarded `command` notification (upstream device-notification plot filter
// prompt), against the mock hub (own file: ConnectionManager is a singleton).
import './jest-overrides'; // must stay first: module overrides

import * as fs from 'fs';
import * as path from 'path';

import { Commands } from '../../src/extension/commands'; // → bridge/overrides/commands
import Config, { ConfigKeys, FeatureFlags } from '../../src/extension/config';
import { plotManager } from '../../src/plot/plot';
import {
    DeviceNotificationMessageType,
    DeviceNotificationPayload,
    DeviceNotificationPort,
} from '../../src/spike/utils/device-notification-parser';
import { setLastDeviceNotificationPayloads } from '../../src/user-hooks/device-notification-hook';
import { MOCK_HUB_NAME, SelftestMockLayer } from '../mock-hub';
import { ErrorCodes, ForwardedCommands, PROTOCOL_VERSION } from '../rpc-protocol';
import { startBridgeServer } from '../rpc-server';
import { settings } from '../settings';
import { TestPeer } from './test-peer';

const FLAGS = 'blocklypy-vscode.feature-flags';
const FILTER = 'blocklypy-vscode.device-notification-plot-filter';
const PROMPT = 'promptDeviceNotificationPlotFilter';

const PAYLOADS: DeviceNotificationPayload[] = [
    { type: DeviceNotificationMessageType.Battery, batteryLevel: 87 },
    {
        type: DeviceNotificationMessageType.ImuValues,
        faceUp: 0, yawFace: 0, yaw: 12, pitch: 1, roll: 2,
        accX: 0, accY: 0, accZ: 980, gyroX: 0, gyroY: 0, gyroZ: 0,
    },
    { type: DeviceNotificationMessageType.MatrixDisplay5x5, pixels: [0, 0, 0] }, // no numeric field
    {
        type: DeviceNotificationMessageType.Motor,
        port: DeviceNotificationPort.A,
        deviceType: 48, absPos: 10, power: 0, speed: 0, position: 370,
    },
    { type: DeviceNotificationMessageType.ForceSensor, port: DeviceNotificationPort.C, value: 3, pressed: false },
];

beforeAll(() => {
    jest.spyOn(process.stderr, 'write').mockImplementation(() => true); // bridge logs
});
afterAll(async () => {
    await new Promise((r) => setTimeout(r, 1000));
    jest.restoreAllMocks();
});

describe('forwarded command ids', () => {
    it('match upstream Commands (source) and the bridge override', () => {
        const src = fs.readFileSync(path.join(__dirname, '../../src/extension/commands.ts'), 'utf8');
        for (const [id, name] of Object.entries(ForwardedCommands)) {
            const member = name.charAt(0).toUpperCase() + name.slice(1);
            const suffix = id.replace(/^blocklypy-vscode/, '');
            expect(src).toMatch(new RegExp(`${member}\\s*=\\s*EXTENSION_KEY\\s*\\+\\s*'${suffix.replace('.', '\\.')}'`));
            expect((Commands as unknown as Record<string, string>)[member]).toBe(id);
        }
    });
});

const tick = (ms = 50) => new Promise((r) => setTimeout(r, ms));

describe('BridgeServer device-notification filter with the mock hub', () => {
    const peer = new TestPeer();
    const commands = (since: number) =>
        peer.received.slice(since).filter((m) => m.method === 'command' && m.id === undefined).map((m) => m.params);

    beforeAll(async () => {
        startBridgeServer(peer.toBridge, peer.fromBridge, {
            version: 'test',
            layers: () => [SelftestMockLayer],
            onExit: () => undefined,
        });
        const init = await peer.request('initialize', { protocolVersion: PROTOCOL_VERSION });
        expect(init.result.capabilities.methods).toEqual(
            expect.arrayContaining(['deviceNotifications.fields', 'deviceNotifications.setFilter']),
        );
    });
    afterAll(() => peer.toBridge.end());

    it('fields without a hub → NotConnected', async () => {
        const r = await peer.request('deviceNotifications.fields', {});
        expect(r.error?.code).toBe(ErrorCodes.NotConnected);
    });

    it('connects to the mock hub', async () => {
        await peer.request('scan', { action: 'start' });
        const found = await peer.notification('deviceFound');
        expect(found.device).toMatchObject({ name: MOCK_HUB_NAME });
        expect((await peer.request('connect', { deviceId: found.deviceId })).error).toBeUndefined();
    });

    it('fields before any device notification → empty list, not an error', async () => {
        const r = await peer.request('deviceNotifications.fields', {});
        expect(r.result).toEqual({ filter: '', fields: [] });
    });

    it('fields mirror upstream QuickPick items (numeric keys, no type/port, grouped)', async () => {
        setLastDeviceNotificationPayloads(PAYLOADS);
        settings.set(FILTER, 'Battery.batteryLevel, Motor[A].position');
        const r = (await peer.request('deviceNotifications.fields', {})).result;
        expect(r.filter).toBe('Battery.batteryLevel, Motor[A].position');
        expect(r.fields).toEqual([
            { group: 'Battery', key: 'batteryLevel', label: 'Battery.batteryLevel', checked: true },
            ...['faceUp', 'yawFace', 'yaw', 'pitch', 'roll', 'accX', 'accY', 'accZ', 'gyroX', 'gyroY', 'gyroZ'].map(
                (key) => ({ group: 'ImuValues', key, label: `ImuValues.${key}`, checked: false }),
            ),
            ...['deviceType', 'absPos', 'power', 'speed', 'position'].map((key) => ({
                group: 'Motor[A]',
                key,
                label: `Motor[A].${key}`,
                checked: key === 'position',
            })),
            { group: 'ForceSensor[C]', key: 'value', label: 'ForceSensor[C].value', checked: false },
        ]);
        settings.set(FILTER, '');
    });

    it('settings.update feature-flags (object, merged over defaults) → plot flag on → one `command` prompt', async () => {
        const since = peer.received.length;
        const r = await peer.request('settings.update', {
            settings: {
                [FLAGS]: {
                    'log-device-notification': true,
                    'plot-device-notification': true,
                    'log-tunnel-notification': false,
                },
            },
        });
        expect(r.error).toBeUndefined();
        expect(Config.FeatureFlag.get(FeatureFlags.PlotDeviceNotification)).toBe(true);
        expect(Config.FeatureFlag.get(FeatureFlags.LogDeviceNotification)).toBe(true);
        expect(Config.FeatureFlag.get(FeatureFlags.LogTunnelNotification)).toBe(false);
        const cmd = await peer.notification('command', (p) => p.command === PROMPT);
        expect(cmd).toEqual({ deviceId: `mock:${MOCK_HUB_NAME}`, command: PROMPT });
        await tick();
        expect(commands(since)).toHaveLength(1);

        // same flags again: no change → no re-prompt
        const since2 = peer.received.length;
        await peer.request('settings.update', { settings: { [FLAGS]: settings.get(FLAGS) } });
        await tick();
        expect(commands(since2)).toEqual([]);
    });

    it('setFilter stores the filter, resets the plot and does not prompt', async () => {
        const reset = jest.spyOn(plotManager, 'resetPlotParser');
        const since = peer.received.length;
        const r = await peer.request('deviceNotifications.setFilter', { filter: 'ImuValues.yaw, Motor[A].speed' });
        expect(r.result).toEqual({});
        expect(settings.get(FILTER)).toBe('ImuValues.yaw, Motor[A].speed');
        expect(Config.get<string>(ConfigKeys.DeviceNotificationPlotFilter)).toBe('ImuValues.yaw, Motor[A].speed');
        expect(reset).toHaveBeenCalledTimes(1);
        await tick();
        expect(commands(since)).toEqual([]);
        const f = (await peer.request('deviceNotifications.fields', {})).result;
        expect(f.fields.filter((x: { checked: boolean }) => x.checked).map((x: { label: string }) => x.label)).toEqual([
            'ImuValues.yaw',
            'Motor[A].speed',
        ]);

        // unchanged filter: nothing to do (upstream)
        await peer.request('deviceNotifications.setFilter', { filter: 'ImuValues.yaw, Motor[A].speed' });
        expect(reset).toHaveBeenCalledTimes(1);
        reset.mockRestore();
    });

    it('setFilter "" (user cleared the picks) does not loop back into the prompt', async () => {
        const since = peer.received.length;
        expect((await peer.request('deviceNotifications.setFilter', { filter: '' })).result).toEqual({});
        expect(settings.get(FILTER)).toBe('');
        await tick();
        expect(commands(since)).toEqual([]);
    });

    it('settings.update of the filter is what fields/setFilter see', async () => {
        await peer.request('settings.update', { settings: { [FILTER]: 'Battery.batteryLevel' } });
        expect((await peer.request('deviceNotifications.fields', {})).result.filter).toBe('Battery.batteryLevel');
    });

    it('flags off → no prompt; bad params → InvalidParams', async () => {
        await peer.request('settings.update', { settings: { [FILTER]: '' } });
        const since = peer.received.length;
        await peer.request('settings.update', {
            settings: { [FLAGS]: { 'log-device-notification': false, 'plot-device-notification': false } },
        });
        expect(Config.FeatureFlag.get(FeatureFlags.PlotDeviceNotification)).toBe(false);
        await tick();
        expect(commands(since)).toEqual([]);
        const r = await peer.request('deviceNotifications.setFilter', { filter: 3 });
        expect(r.error?.code).toBe(ErrorCodes.InvalidParams);
    });
});
