// JetBrains port: JSON-RPC transport + bridge server tests (in-memory streams, mock hub).
import { compiledSources } from './jest-overrides'; // must stay first: module overrides

import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { PassThrough } from 'stream';
import { MOCK_HUB_NAME, SelftestMockLayer } from '../mock-hub';
import { RpcConnection, RpcError } from '../rpc-connection';
import { ErrorCodes, Methods, PROTOCOL_VERSION } from '../rpc-protocol';
import { IMPLEMENTED_METHODS, startBridgeServer } from '../rpc-server';
import { TestPeer } from './test-peer';

beforeAll(() => {
    jest.spyOn(process.stderr, 'write').mockImplementation(() => true); // bridge logs
});
afterAll(async () => {
    // upstream clients flush partial stdout lines on a 500 ms timer after disconnect
    await new Promise((r) => setTimeout(r, 1000));
    jest.restoreAllMocks();
});

function connectionPair() {
    const input = new PassThrough();
    const output = new PassThrough();
    const conn = new RpcConnection(input, output);
    const lines: any[] = []; // eslint-disable-line @typescript-eslint/no-explicit-any
    output.setEncoding('utf8');
    let buf = '';
    output.on('data', (c: string) => {
        buf += c;
        let nl: number;
        while ((nl = buf.indexOf('\n')) >= 0) {
            lines.push(JSON.parse(buf.slice(0, nl)));
            buf = buf.slice(nl + 1);
        }
    });
    const flush = () => new Promise((r) => setImmediate(r));
    return { input, output, conn, lines, flush };
}

describe('RpcConnection framing and correlation', () => {
    it('reassembles partial lines and splits several messages per chunk (CRLF too)', async () => {
        const { input, conn, lines, flush } = connectionPair();
        conn.onRequest('echo', (p) => p);
        input.write('{"jsonrpc":"2.0","id":1,"meth');
        input.write('od":"echo","params":{"a":"é"}}\n{"jsonrpc":"2.0","id":2,"method":"echo","params":{"b":2}}\r\n');
        const multi = Buffer.from('{"jsonrpc":"2.0","id":3,"method":"echo","params":{"c":"€"}}\n', 'utf8');
        input.write(multi.subarray(0, multi.length - 6)); // split inside the 3-byte "€"
        input.write(multi.subarray(multi.length - 6));
        await flush();
        await flush();
        expect(lines).toEqual([
            { jsonrpc: '2.0', id: 1, result: { a: 'é' } },
            { jsonrpc: '2.0', id: 2, result: { b: 2 } },
            { jsonrpc: '2.0', id: 3, result: { c: '€' } },
        ]);
    });

    it('answers parse errors, invalid requests, unknown methods and handler errors', async () => {
        const { input, conn, lines, flush } = connectionPair();
        conn.onRequest('fail', () => {
            throw new RpcError(ErrorCodes.HubNotFound, 'nope', { x: 1 });
        });
        conn.onRequest('crash', () => {
            throw new Error('kaboom');
        });
        input.write('not json\n');
        input.write('[{"jsonrpc":"2.0","id":9,"method":"x"}]\n');
        input.write('{"id":5,"method":"x"}\n');
        input.write('{"jsonrpc":"2.0","id":6,"method":"nope"}\n');
        input.write('{"jsonrpc":"2.0","id":7,"method":"fail"}\n');
        input.write('{"jsonrpc":"2.0","id":8,"method":"crash"}\n');
        await flush();
        await flush();
        expect(lines.map((l) => [l.id, l.error?.code])).toEqual([
            [null, ErrorCodes.ParseError],
            [null, ErrorCodes.InvalidRequest],
            [5, ErrorCodes.InvalidRequest],
            [6, ErrorCodes.MethodNotFound],
            [7, ErrorCodes.HubNotFound],
            [8, ErrorCodes.InternalError],
        ]);
        expect(lines[4].error).toEqual({ code: ErrorCodes.HubNotFound, message: 'nope', data: { x: 1 } });
        expect(lines[5].error.message).toBe('kaboom');
    });

    it('correlates its own requests by "b-" ids, out of order, and dispatches notifications', async () => {
        const { input, conn, lines, flush } = connectionPair();
        const note = jest.fn();
        conn.onNotification('hello', note);
        const p1 = conn.request('ui.quickPick', { items: [] });
        const p2 = conn.request('fs.read', { path: '/x' });
        await flush();
        expect(lines.map((l) => [l.id, l.method])).toEqual([
            ['b-1', 'ui.quickPick'],
            ['b-2', 'fs.read'],
        ]);
        input.write('{"jsonrpc":"2.0","id":"b-2","error":{"code":-32030,"message":"gone"}}\n');
        input.write('{"jsonrpc":"2.0","id":"b-1","result":{"index":0}}\n');
        input.write('{"jsonrpc":"2.0","method":"hello","params":{"n":1}}\n');
        await expect(p1).resolves.toEqual({ index: 0 });
        await expect(p2).rejects.toMatchObject({ code: -32030, message: 'gone' });
        expect(note).toHaveBeenCalledWith({ n: 1 });
    });

    it('times out requests and rejects pending ones when the input closes', async () => {
        const { input, conn } = connectionPair();
        await expect(conn.request('slow', {}, 10)).rejects.toMatchObject({ code: ErrorCodes.Timeout });
        const pending = conn.request('never');
        const closed = jest.fn();
        conn.onClose(closed);
        input.end();
        await expect(pending).rejects.toMatchObject({ code: ErrorCodes.Cancelled });
        expect(closed).toHaveBeenCalledTimes(1);
        expect(conn.closed).toBe(true);
    });
});

describe('BridgeServer lifecycle (no hub stack)', () => {
    function server() {
        const peer = new TestPeer();
        const onExit = jest.fn();
        startBridgeServer(peer.toBridge, peer.fromBridge, {
            version: 'test',
            layers: () => [SelftestMockLayer],
            onExit,
            shutdownExitDelayMs: 20,
        });
        return { peer, onExit };
    }

    it('requires initialize, checks protocolVersion, answers ping', async () => {
        const { peer } = server();
        expect((await peer.request('scan')).error?.code).toBe(ErrorCodes.NotInitialized);
        expect((await peer.request('ping')).result).toMatchObject({ pong: true });
        const bad = await peer.request('initialize', { protocolVersion: 99 });
        expect(bad.error).toMatchObject({ code: ErrorCodes.InvalidParams, data: { protocolVersion: PROTOCOL_VERSION } });
        expect((await peer.request('no.such.method')).error?.code).toBe(ErrorCodes.MethodNotFound);
    });

    it('shutdown exits even if the input stays open', async () => {
        const { peer, onExit } = server();
        expect((await peer.request('shutdown')).result).toEqual({});
        expect((await peer.request('scan')).error?.code).toBe(ErrorCodes.InvalidRequest);
        await new Promise((r) => setTimeout(r, 50));
        expect(onExit).toHaveBeenCalledWith(0);
    });

    it('exits when the input closes without shutdown', async () => {
        const { peer, onExit } = server();
        peer.toBridge.end();
        await new Promise((r) => setTimeout(r, 20));
        expect(onExit).toHaveBeenCalledTimes(1);
        expect(onExit).toHaveBeenCalledWith(0);
    });
});

describe('BridgeServer with the mock hub', () => {
    const peer = new TestPeer();
    const onExit = jest.fn();
    let dir: string;
    let deviceId: string;

    beforeAll(() => {
        dir = fs.mkdtempSync(path.join(os.tmpdir(), 'rpc-test-'));
        fs.writeFileSync(path.join(dir, 'main.py'), 'import helper\nprint("disk main")\n');
        fs.writeFileSync(path.join(dir, 'helper.py'), 'X = "disk helper"\n');
        peer.answers.set('editor.saveAll', () => ({}));
        peer.answers.set('ui.message', (p) => ({ choice: p.items[0] ?? null }));
        startBridgeServer(peer.toBridge, peer.fromBridge, {
            version: 'test',
            layers: () => [SelftestMockLayer],
            onExit,
            deviceLostPollMs: 100,
        });
    });
    afterAll(() => fs.rmSync(dir, { recursive: true, force: true }));

    it('initialize reports version and capabilities', async () => {
        const r = await peer.request('initialize', {
            protocolVersion: PROTOCOL_VERSION,
            workspaceRoots: [dir],
            settings: { 'blocklypy-vscode.autoconnect-last-device': false },
            clientInfo: { name: 'jest' },
        });
        expect(r.result).toEqual({
            protocolVersion: PROTOCOL_VERSION,
            bridgeVersion: 'test',
            capabilities: { methods: IMPLEMENTED_METHODS, layers: ['mock'] },
        });
        expect((await peer.request('initialize', { protocolVersion: 1 })).error?.code).toBe(
            ErrorCodes.InvalidRequest,
        );
    });

    it.each([
        Methods.ReplOpen,
        Methods.ReplWrite,
        Methods.ReplClose,
        Methods.Convert,
        Methods.AnalyzeImports,
        Methods.Autodetect,
    ])('%s answers NotImplemented', async (method) => {
        expect((await peer.request(method)).error?.code).toBe(ErrorCodes.NotImplemented);
    });

    it('compileAndRun and slots.* before connect are NotConnected', async () => {
        const r = await peer.request('compileAndRun', { file: path.join(dir, 'main.py') });
        expect(r.error?.code).toBe(ErrorCodes.NotConnected);
        expect((await peer.request('slots.list', {})).error?.code).toBe(ErrorCodes.NotConnected);
    });

    it('scan without action returns a snapshot and leaves scanning as it is', async () => {
        expect((await peer.request('scan', { action: 'stop' })).result.scanning).toBe(false);
        const since = peer.received.length;
        const r = await peer.request('scan', {});
        expect(r.result.scanning).toBe(false);
        expect(Array.isArray(r.result.devices)).toBe(true);
        expect((await peer.request('scan')).result.scanning).toBe(false);
        await new Promise((res) => setTimeout(res, 50));
        expect(peer.received.slice(since).some((m) => m.method === 'scanState')).toBe(false);
        expect((await peer.request('scan', { action: 'bogus' })).error?.code).toBe(ErrorCodes.InvalidParams);
    });

    it('scan finds the mock hub (deviceFound)', async () => {
        const r = await peer.request('scan', { action: 'start' });
        expect(r.result.scanning).toBe(true);
        const found = await peer.notification('deviceFound');
        expect(found.device).toMatchObject({ name: MOCK_HUB_NAME, layer: 'mock' });
        expect(found.deviceId).toBe(found.device.deviceId);
        deviceId = found.deviceId;
        expect(await peer.notification('scanState', (p) => p.scanning === true)).toMatchObject({ deviceId: null });
    });

    it('connect to an unknown id is HubNotFound', async () => {
        const r = await peer.request('connect', { deviceId: 'nope:nope', timeoutMs: 50 });
        expect(r.error?.code).toBe(ErrorCodes.HubNotFound);
    });

    it('connect sends connectionState and returns the device', async () => {
        const r = await peer.request('connect', { deviceId });
        expect(r.result.device.deviceId).toBe(deviceId);
        expect(await peer.notification('connectionState', (p) => p.state === 'connected')).toMatchObject({
            deviceId,
            device: { name: MOCK_HUB_NAME },
        });
    });

    it('compileAndRun uses unsaved documents and streams stdout until finished', async () => {
        compiledSources.length = 0;
        const main = path.join(dir, 'main.py');
        const helper = path.join(dir, 'helper.py');
        const since = peer.received.length;
        const r = await peer.request(
            'compileAndRun',
            {
                file: main,
                documents: [
                    { path: main, text: 'import helper\nprint("buffer main")\n' },
                    { path: helper, text: 'X = "buffer helper"\n' },
                ],
            },
            15000,
        );
        expect(r.error).toBeUndefined();
        expect(r.result).toMatchObject({ deviceId, file: main });
        expect(r.result.size).toBeGreaterThan(0);
        await peer.find((m) => m.method === 'programState' && m.params.state === 'finished', 5000, since);
        const after = peer.received.slice(since);
        const states = after.filter((m) => m.method === 'programState').map((m) => m.params.state);
        expect(states).toEqual(['compiling', 'running', 'finished']);
        const out = after.filter((m) => m.method === 'stdout').map((m) => m.params.text).join('');
        expect(out).toContain('[mock hub] program finished');
        expect(after.filter((m) => m.method === 'stdout').every((m) => m.params.deviceId === deviceId)).toBe(true);
        expect(compiledSources.map((s) => s.content).join('|')).toContain('buffer main');
        expect(compiledSources.map((s) => s.content).join('|')).toContain('buffer helper');
        expect(compiledSources.map((s) => s.content).join('|')).not.toContain('disk');
        expect(after.some((m) => m.method === 'editor.saveAll')).toBe(true);
    });

    it('compileAndRun without documents asks the IDE via fs.read', async () => {
        compiledSources.length = 0;
        const main = path.join(dir, 'main.py');
        const asked: string[] = [];
        peer.answers.set('fs.read', (p) => {
            asked.push(p.path);
            return { text: p.path === main ? 'import helper\nprint("fs.read main")\n' : null };
        });
        const since = peer.received.length;
        const r = await peer.request('compileAndRun', { file: main }, 15000);
        expect(r.error).toBeUndefined();
        expect(asked).toContain(main);
        const all = compiledSources.map((s) => s.content).join('|');
        expect(all).toContain('fs.read main');
        expect(all).toContain('disk helper'); // fs.read → null: disk
        await peer.find((m) => m.method === 'programState' && m.params.state === 'finished', 5000, since);
    });

    it('a hub traceback maps to the local module: diagnostic + programState "error"', async () => {
        const main = path.join(dir, 'main.py');
        const helper = path.join(dir, 'helper.py');
        const since = peer.received.length;
        const r = await peer.request(
            'compileAndRun',
            {
                file: main,
                documents: [
                    { path: main, text: 'import helper\nprint("x")\nhelper.boom()\n' },
                    { path: helper, text: 'def boom():\n    raise ValueError("test traceback")\n' },
                ],
            },
            15000,
        );
        expect(r.error).toBeUndefined();
        const end = await peer.find(
            (m) => m.method === 'programState' && ['finished', 'error'].includes(m.params.state),
            5000,
            since,
        );
        expect(end.params).toMatchObject({ state: 'error', file: helper, line: 2, message: 'ValueError: test traceback' });
        const after = peer.received.slice(since);
        const out = after.filter((m) => m.method === 'stdout').map((m) => m.params.text).join('');
        expect(out).toContain('  File "main.py", line 3, in <module>\n  File "helper.py", line 2, in boom\n');
        const diags = after.filter((m) => m.method === 'diagnostic' && m.params.diagnostic);
        expect(diags.map((m) => m.params.diagnostic)).toEqual([
            { file: helper, line: 2, message: 'ValueError: test traceback' },
        ]);
    });

    it('slots.* on a hub without slots is NotSupported', async () => {
        for (const [m, p] of [
            ['slots.list', {}],
            ['slots.move', { from: 0, to: 1 }],
            ['slots.clear', { all: true }],
        ] as const)
            expect((await peer.request(m, p)).error?.code).toBe(ErrorCodes.NotSupported);
    });

    it('a compile failure is CompileError plus stderr and programState "error"', async () => {
        const main = path.join(dir, 'main.py');
        const since = peer.received.length;
        const r = await peer.request('compileAndRun', {
            file: main,
            documents: [{ path: main, text: 'SYNTAX ERROR here\n' }],
        });
        expect(r.error?.code).toBe(ErrorCodes.CompileError);
        const after = peer.received.slice(since);
        expect(after.some((m) => m.method === 'stderr' && m.params.text.length > 0)).toBe(true);
        expect(after.some((m) => m.method === 'programState' && m.params.state === 'error')).toBe(true);
    });

    it('every notification carries deviceId', () => {
        const notes = peer.received.filter((m) => m.method && m.id === undefined);
        expect(notes.length).toBeGreaterThan(5);
        for (const n of notes) expect(n.params).toHaveProperty('deviceId');
    });

    it('disconnect, then input close cleans up and exits', async () => {
        const r = await peer.request('disconnect');
        expect(r.result).toEqual({});
        await peer.notification('connectionState', (p) => p.state === 'disconnected');
        peer.toBridge.end();
        for (let i = 0; i < 50 && !onExit.mock.calls.length; i++) await new Promise((res) => setTimeout(res, 20));
        expect(onExit).toHaveBeenCalledWith(0);
    });
});
