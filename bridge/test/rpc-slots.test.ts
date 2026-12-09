// JetBrains port: slots.* against the mock HubOS hub (own file: ConnectionManager is a singleton).
import './jest-overrides'; // must stay first: module overrides

import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { MOCK_HUBOS_HUB_NAME, SelftestHubOSMockLayer } from '../mock-hub';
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

describe('BridgeServer with the mock HubOS hub (slots)', () => {
    const peer = new TestPeer();
    let dir: string;

    beforeAll(async () => {
        dir = fs.mkdtempSync(path.join(os.tmpdir(), 'rpc-hubos-'));
        fs.writeFileSync(path.join(dir, 'prog.py'), 'print("hubos")\n');
        peer.answers.set('editor.saveAll', () => ({}));
        peer.answers.set('ui.quickPick', (p) => ({ index: p.items.findIndex((i: { label: string }) => i.label === '3') }));
        startBridgeServer(peer.toBridge, peer.fromBridge, {
            version: 'test',
            layers: () => [SelftestHubOSMockLayer],
            onExit: () => undefined,
        });
        await peer.request('initialize', { protocolVersion: PROTOCOL_VERSION, workspaceRoots: [dir] });
        await peer.request('scan', { action: 'start' });
        const found = await peer.notification('deviceFound');
        expect(found.device).toMatchObject({ name: MOCK_HUBOS_HUB_NAME, os: 'hubos' });
        expect((await peer.request('connect', { deviceId: found.deviceId })).error).toBeUndefined();
    });
    afterAll(() => {
        peer.toBridge.end();
        fs.rmSync(dir, { recursive: true, force: true });
    });

    const used = async () =>
        ((await peer.request('slots.list', {})).result.slots as { slot: number; used: boolean }[])
            .filter((s) => s.used)
            .map((s) => s.slot);

    it('lists 20 empty slots before any upload', async () => {
        const r = await peer.request('slots.list', {});
        expect(r.result.slots).toHaveLength(20);
        expect(r.result.slots[0]).toEqual({ slot: 0, name: null, size: null, used: false });
    });

    it('compileAndRun asks for a slot and the upload shows in slots.list', async () => {
        const file = path.join(dir, 'prog.py');
        const r = await peer.request('compileAndRun', { file, documents: [] }, 15000);
        expect(r.result).toMatchObject({ slot: 3 });
        const s3 = (await peer.request('slots.list', {})).result.slots[3];
        expect(s3).toEqual({ slot: 3, name: 'prog.py', size: r.result.size, used: true });
        await peer.find((m) => m.method === 'programState' && m.params.state === 'finished');
    });

    it('moves and clears slots, validating params', async () => {
        expect((await peer.request('slots.move', { from: 3, to: 7 })).result).toEqual({});
        expect(await used()).toEqual([7]);
        expect((await peer.request('slots.move', { from: 1, to: 1 })).error?.code).toBe(ErrorCodes.InvalidParams);
        expect((await peer.request('slots.move', { from: 1, to: 20 })).error?.code).toBe(ErrorCodes.InvalidParams);
        expect((await peer.request('slots.move', { from: 1, to: 2 })).error?.code).toBe(ErrorCodes.RunError); // empty
        expect((await peer.request('slots.clear', {})).error?.code).toBe(ErrorCodes.InvalidParams);
        expect((await peer.request('slots.clear', { slot: 1, all: true })).error?.code).toBe(ErrorCodes.InvalidParams);
        expect((await peer.request('slots.clear', { slot: 7 })).result).toEqual({});
        expect(await used()).toEqual([]);
        await peer.request('compileAndRun', { file: path.join(dir, 'prog.py'), slot: 5, documents: [] }, 15000);
        expect(await used()).toEqual([5]);
        expect((await peer.request('slots.clear', { all: true })).result).toEqual({});
        expect(await used()).toEqual([]);
    });
});
