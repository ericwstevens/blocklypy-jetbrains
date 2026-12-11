// JetBrains port: debug.start on the mock HubOS hub is NotSupported (own file: ConnectionManager is a singleton).
import './jest-overrides'; // must stay first: module overrides

import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { MOCK_HUBOS_HUB_NAME, SelftestHubOSMockLayer } from '../mock-hub';
import { ErrorCodes, PROTOCOL_VERSION } from '../rpc-protocol';
import { startBridgeServer } from '../rpc-server';
import { settings } from '../settings';
import { TestPeer } from './test-peer';

beforeAll(() => {
    jest.spyOn(process.stderr, 'write').mockImplementation(() => true);
});
afterAll(async () => {
    await new Promise((r) => setTimeout(r, 1000));
    jest.restoreAllMocks();
});

it('debug.start answers NotSupported on a HubOS hub and leaves the feature flag alone', async () => {
    const peer = new TestPeer();
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'rpc-debug-hubos-'));
    const file = path.join(dir, 'prog.py');
    fs.writeFileSync(file, 'print("hubos")\n');
    startBridgeServer(peer.toBridge, peer.fromBridge, {
        version: 'test',
        layers: () => [SelftestHubOSMockLayer],
        onExit: () => undefined,
    });
    await peer.request('initialize', { protocolVersion: PROTOCOL_VERSION, workspaceRoots: [dir] });
    await peer.request('scan', { action: 'start' });
    const found = await peer.notification('deviceFound', (p) => p.device.name === MOCK_HUBOS_HUB_NAME);
    await peer.request('connect', { deviceId: found.deviceId });
    const before = JSON.stringify(settings.get('blocklypy-vscode.feature-flags'));
    const r = await peer.request('debug.start', { file, documents: [] });
    expect(r.error?.code).toBe(ErrorCodes.NotSupported);
    expect(JSON.stringify(settings.get('blocklypy-vscode.feature-flags'))).toBe(before);
    peer.toBridge.end();
    fs.rmSync(dir, { recursive: true, force: true });
});
