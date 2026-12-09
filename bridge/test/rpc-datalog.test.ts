// JetBrains port: plot.* / datalogFile and autodetect / autodetect.createTemplate
// against the mock hub (own file: ConnectionManager is a singleton).
import './jest-overrides'; // must stay first: module overrides

import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { ConnectionManager } from '../../src/communication/connection-manager';
import { plotManager } from '../../src/plot/plot';
import { parsePlotCommand } from '../../src/plot/stdout-plot-helper';
import { selectHubTemplate } from '../../src/pybricks/autodetect/template-creation';
import { MOCK_HUB_NAME, SelftestMockClient, SelftestMockLayer } from '../mock-hub';
import { ErrorCodes, PROTOCOL_VERSION } from '../rpc-protocol';
import { startBridgeServer } from '../rpc-server';
import { TestPeer } from './test-peer';

beforeAll(() => {
    jest.spyOn(process.stderr, 'write').mockImplementation(() => true); // bridge logs
});
afterAll(async () => {
    await new Promise((r) => setTimeout(r, 1000));
    jest.restoreAllMocks();
});

const PLOT_PROGRAM = [
    'print("plot: start temperature, humidity")',
    'print("plot: 22.5, 45")',
    "print('plot: temperature: 23.0')",
    'print("plot: 24, 47")',
    '',
].join('\n');

describe('BridgeServer datalog and autodetect with the mock hub', () => {
    const peer = new TestPeer();
    let dir: string;
    const notes = (method: string, since: number) =>
        peer.received.slice(since).filter((m) => m.method === method && m.id === undefined).map((m) => m.params);
    const ended = (since: number) =>
        peer.find((m) => m.method === 'programState' && ['finished', 'error'].includes(m.params.state), 5000, since);

    beforeAll(async () => {
        dir = fs.mkdtempSync(path.join(os.tmpdir(), 'rpc-datalog-'));
        fs.writeFileSync(path.join(dir, 'plot.py'), PLOT_PROGRAM);
        peer.answers.set('editor.saveAll', () => ({}));
        startBridgeServer(peer.toBridge, peer.fromBridge, {
            version: 'test',
            layers: () => [SelftestMockLayer],
            onExit: () => undefined,
        });
        const init = await peer.request('initialize', {
            protocolVersion: PROTOCOL_VERSION,
            workspaceRoots: [dir],
            // package.json default (Jest has no build-time defaults)
            settings: { 'blocklypy-vscode.feature-flags': { 'plot-data-from-stdout': true } },
        });
        expect(init.result.capabilities.methods).toEqual(
            expect.arrayContaining(['autodetect', 'autodetect.createTemplate', 'plot.get', 'plot.clear', 'plot.export']),
        );
    });
    afterAll(() => {
        peer.toBridge.end();
        fs.rmSync(dir, { recursive: true, force: true });
    });

    it('without a hub: autodetect is empty (IDE asks for the hub type), createTemplate needs a hubType', async () => {
        const r = (await peer.request('autodetect', {})).result;
        expect(r).toMatchObject({ hubName: null, hubType: null, devices: [], sizing: null });
        expect(r.hubTypes).toContainEqual({ hubType: 'PrimeHub', label: 'SPIKE Prime Hub' });
        const err = (await peer.request('autodetect.createTemplate', {})).error;
        expect(err?.code).toBe(ErrorCodes.InvalidParams);
        const t = (await peer.request('autodetect.createTemplate', { hubType: 'CityHub' })).result;
        expect(t.path).toBeNull();
        expect(t.code).toMatch(/^"""\nmain\.py\n/);
        expect(t.code).toContain('from pybricks.hubs import CityHub');
        expect(t.code).toContain('hub = CityHub()');
        expect(t.code).not.toContain('Hub: '); // no connected hub
    });

    it('plot.export without data → path null; plot.get is empty', async () => {
        expect((await peer.request('plot.export', { folder: dir })).result).toEqual({ path: null });
        expect((await peer.request('plot.get', {})).result.rows).toEqual([]);
    });

    it('connects to the mock hub', async () => {
        await peer.request('scan', { action: 'start' });
        const found = await peer.notification('deviceFound');
        expect(found.device).toMatchObject({ name: MOCK_HUB_NAME });
        expect((await peer.request('connect', { deviceId: found.deviceId })).error).toBeUndefined();
    });

    it('a program printing plot: lines → plot start/data notifications (null = missing value)', async () => {
        const since = peer.received.length;
        const r = await peer.request('compileAndRun', { file: path.join(dir, 'plot.py'), documents: [] });
        expect(r.error).toBeUndefined();
        await ended(since);
        await new Promise((res) => setTimeout(res, 100));
        const plots = notes('plot', since);
        // reset at program start, then the program's header
        expect(plots[0]).toMatchObject({ kind: 'start', columns: ['timestamp'], rows: [] });
        expect(plots[1]).toMatchObject({ kind: 'start', columns: ['timestamp', 'temperature', 'humidity'], rows: [] });
        const rows = plots.filter((p) => p.kind === 'data').map((p) => p.row as (number | null)[]);
        expect(rows.map((row) => row.slice(1))).toEqual([
            [22.5, 45],
            [23, null], // partial row flushed by the next overlapping value
            [24, 47],
        ]);
        expect(rows.every((row) => typeof row[0] === 'number')).toBe(true);
        expect(plots.every((p) => p.deviceId === `mock:${MOCK_HUB_NAME}`)).toBe(true);

        const g = (await peer.request('plot.get', {})).result;
        expect(g.columns).toEqual(['timestamp', 'temperature', 'humidity']);
        expect(g.rows).toEqual(rows);
    });

    it('plot.export writes the CSV, streams new rows, closes on plot.clear (datalogFile each time)', async () => {
        const since = peer.received.length;
        const r = (await peer.request('plot.export', { folder: dir })).result;
        expect(r.path).toMatch(new RegExp(`^${dir.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}/datalog-\\d{8}-\\d{6}\\.csv$`));
        expect(notes('datalogFile', since)).toEqual([
            expect.objectContaining({ path: r.path, streaming: true, rows: 3 }),
        ]);
        let lines = fs.readFileSync(r.path, 'utf8').split('\n');
        expect(lines[0]).toBe('timestamp,temperature,humidity');
        expect(lines.slice(1, 4).map((l) => l.split(',').slice(1).join(','))).toEqual(['22.5,45', '23,', '24,47']);
        expect(lines[4]).toBe('');

        // a new row while the plot runs is appended (upstream openDataFile streaming)
        await parsePlotCommand('plot: 25, 48', plotManager);
        await new Promise((res) => setTimeout(res, 50));
        const t = peer.received.length;
        expect((await peer.request('plot.clear', {})).result).toEqual({});
        await peer.find((m) => m.method === 'datalogFile' && m.params.streaming === false, 3000, t);
        expect(notes('datalogFile', t)).toEqual([expect.objectContaining({ path: r.path, streaming: false, rows: 4 })]);
        expect(notes('plot', t)).toEqual([expect.objectContaining({ kind: 'start', columns: ['timestamp'], rows: [] })]);
        lines = fs.readFileSync(r.path, 'utf8').split('\n');
        expect(lines.slice(1, 5).map((l) => l.split(',').slice(1).join(','))).toEqual([
            '22.5,45',
            '23,',
            '24,47',
            '25,48',
        ]);
        expect((await peer.request('plot.export', { folder: dir })).result).toEqual({ path: null });
        expect((await peer.request('plot.export', { path: 5 })).error?.code).toBe(ErrorCodes.InvalidParams);
    });

    it('autodetect runs upstream detection in the REPL and returns the sizing page data', async () => {
        const since = peer.received.length;
        const r = (await peer.request('autodetect', {}, 15000)).result;
        expect(r.hubName).toBe(MOCK_HUB_NAME);
        expect(r.hubType).toEqual({ hubType: 'PrimeHub', label: 'SPIKE Prime Hub' });
        expect(r.devices.map((d: { variable: string; init: string }) => `${d.variable} = ${d.init}`)).toEqual([
            'motor_a = Motor(Port.A)',
            'motor_b = Motor(Port.B)',
            'color_d = ColorSensor(Port.D)',
            'usensor_f = UltrasonicSensor(Port.F)',
        ]);
        expect(r.devices[0]).toMatchObject({ port: 'A', portType: 48, isMotor: true });
        expect(r.sizing).toEqual({
            hubType: 'SPIKE Prime Hub',
            wheelDiameter: 56,
            axleTrack: 104,
            wheelPorts: 'AB',
            devices: r.devices.map((d: { port: string; description: string }) => ({
                port: d.port,
                description: d.description,
            })),
        });
        // the detection ran as a REPL session
        await ended(since);
        const states = notes('programState', since).map((p) => `${p.state}/${p.mode}`);
        expect(states).toEqual(['running/repl', 'finished/repl']);
        expect((ConnectionManager.client as SelftestMockClient).autodetectAsPybricks).toBe(false);
    });

    it('createTemplate writes the submitted sizing into a new file (never overwrites)', async () => {
        const r = (
            await peer.request('autodetect.createTemplate', { wheelDiameter: 62.4, axleTrack: 120, targetDir: dir })
        ).result;
        expect(r.path).toBe(path.join(dir, 'main.py'));
        expect(fs.readFileSync(r.path, 'utf8')).toBe(r.code);
        expect(r.code).toContain('from pybricks.hubs import PrimeHub');
        expect(r.code).toContain(`Hub: ${MOCK_HUB_NAME}, SPIKE Prime Hub`);
        expect(r.code).toMatch(/^motor_a = Motor\(Port\.A, positive_direction=Direction\.COUNTERCLOCKWISE\)/m);
        expect(r.code).toMatch(/^robot = DriveBase\(motor_a, motor_b, wheel_diameter=62\.4, axle_track=120\)/m);

        const r2 = (await peer.request('autodetect.createTemplate', { targetDir: dir })).result;
        expect(r2.path).toBe(path.join(dir, 'main_2.py'));
        expect(r2.code).toMatch(/^"""\nmain_2\.py\n/);
        expect(r2.code).toMatch(/wheel_diameter=56, axle_track=104\)/); // cancelled page → upstream defaults

        for (const bad of [{ hubType: 'Nope' }, { wheelDiameter: -1 }, { targetDir: 'rel' }, { filename: '../x.py' }])
            expect((await peer.request('autodetect.createTemplate', bad)).error?.code).toBe(ErrorCodes.InvalidParams);
    });

    it('createTemplate matches upstream selectHubTemplate (same detection, defaults)', async () => {
        // upstream flow end to end: detection in the REPL, then the (hooked) sizing panel → defaults
        const mock = ConnectionManager.client as SelftestMockClient;
        mock.autodetectAsPybricks = true;
        let upstream: string | undefined;
        try {
            upstream = await selectHubTemplate('main.py');
        } finally {
            mock.autodetectAsPybricks = false;
        }
        await ended(peer.received.length - 1).catch(() => undefined);
        const ours = (await peer.request('autodetect.createTemplate', { filename: 'main.py' })).result;
        expect(ours.path).toBeNull();
        expect(ours.code).toBe(upstream);
    });
});
