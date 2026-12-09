// JetBrains port: repl.* and stdin.write against the mock hub (own file: ConnectionManager is a singleton).
import './jest-overrides'; // must stay first: module overrides

import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { ConnectionManager } from '../../src/communication/connection-manager';
import { MOCK_HUB_NAME, mockReplEval, SelftestMockClient, SelftestMockLayer } from '../mock-hub';
import { ErrorCodes, PROTOCOL_VERSION } from '../rpc-protocol';
import { startBridgeServer } from '../rpc-server';
import { chunkUtf8, normalizeLineEndings } from '../stdin';
import { TestPeer } from './test-peer';

beforeAll(() => {
    jest.spyOn(process.stderr, 'write').mockImplementation(() => true); // bridge logs
});
afterAll(async () => {
    await new Promise((r) => setTimeout(r, 1000));
    jest.restoreAllMocks();
});

describe('stdin helpers', () => {
    it('normalises every line ending to the hub EOL and keeps control characters', () => {
        expect(normalizeLineEndings('a\nb\r\nc\rd\u0003\u0004', '\r')).toBe('a\rb\rc\rd\u0003\u0004');
        expect(normalizeLineEndings('a\nb\r\n', '\r\n')).toBe('a\r\nb\r\n');
    });

    it('chunks by UTF-8 bytes without splitting characters', () => {
        expect(chunkUtf8('abcdef', 4)).toEqual(['abcd', 'ef']);
        expect(chunkUtf8('ab€c', 4)).toEqual(['ab', '€c']); // € is 3 bytes
        expect(chunkUtf8('', 4)).toEqual([]);
    });

    it('mock REPL evaluates arithmetic, print and battery voltage', () => {
        expect(mockReplEval('1+1')).toBe('2\r\n');
        expect(mockReplEval('from pybricks.hubs import PrimeHub; hub = PrimeHub(); print(hub.battery.voltage())')).toBe(
            '8123\r\n',
        );
        expect(mockReplEval('foo()')).toContain('Traceback');
    });
});

describe('BridgeServer REPL and stdin with the mock hub', () => {
    const peer = new TestPeer();
    let dir: string;
    const client = () => ConnectionManager.client as SelftestMockClient;
    const out = (since: number) =>
        peer.received
            .slice(since)
            .filter((m) => m.method === 'stdout')
            .map((m) => m.params.text as string)
            .join('');
    const waitOut = async (re: RegExp, since: number, ms = 3000) => {
        for (let t = 0; t < ms && !re.test(out(since)); t += 20) await new Promise((r) => setTimeout(r, 20));
        expect(out(since)).toMatch(re);
    };
    const ended = (since: number) =>
        peer.find((m) => m.method === 'programState' && ['finished', 'error'].includes(m.params.state), 5000, since);

    beforeAll(async () => {
        dir = fs.mkdtempSync(path.join(os.tmpdir(), 'rpc-repl-'));
        fs.writeFileSync(path.join(dir, 'ask.py'), 'x = input("name? ")\nprint("hello", x)\n');
        peer.answers.set('editor.saveAll', () => ({}));
        startBridgeServer(peer.toBridge, peer.fromBridge, {
            version: 'test',
            layers: () => [SelftestMockLayer],
            onExit: () => undefined,
        });
        const init = await peer.request('initialize', { protocolVersion: PROTOCOL_VERSION, workspaceRoots: [dir] });
        expect(init.result.capabilities.methods).toEqual(
            expect.arrayContaining(['repl.open', 'repl.write', 'repl.close', 'stdin.write']),
        );
    });
    afterAll(() => {
        peer.toBridge.end();
        fs.rmSync(dir, { recursive: true, force: true });
    });

    it('everything is NotConnected before connect', async () => {
        for (const [m, p] of [
            ['repl.open', {}],
            ['repl.write', { text: '1\n' }],
            ['repl.close', {}],
            ['stdin.write', { text: '1\n' }],
        ] as const)
            expect((await peer.request(m, p)).error?.code).toBe(ErrorCodes.NotConnected);
    });

    it('connects to the mock hub', async () => {
        await peer.request('scan', { action: 'start' });
        const found = await peer.notification('deviceFound');
        expect(found.device).toMatchObject({ name: MOCK_HUB_NAME });
        expect((await peer.request('connect', { deviceId: found.deviceId })).error).toBeUndefined();
    });

    it('writes while nothing runs are NotRunning; bad params are InvalidParams; close is a no-op', async () => {
        expect((await peer.request('repl.write', { text: '1\n' })).error?.code).toBe(ErrorCodes.NotRunning);
        expect((await peer.request('stdin.write', { text: '1\n' })).error?.code).toBe(ErrorCodes.NotRunning);
        expect((await peer.request('stdin.write', { text: 5 })).error?.code).toBe(ErrorCodes.InvalidParams);
        expect((await peer.request('repl.close', {})).result).toEqual({});
    });

    it('repl.open → running (mode repl), 1+1 → 2, Busy, normalised + chunked writes, close → finished', async () => {
        const since = peer.received.length;
        expect((await peer.request('repl.open', {})).result).toEqual({});
        // running is reported before the repl.open response
        const run = peer.received.slice(since).find((m) => m.method === 'programState');
        expect(run?.params).toMatchObject({ state: 'running', mode: 'repl' });
        await waitOut(/>>> /, since);
        expect((await peer.request('repl.open', {})).error?.code).toBe(ErrorCodes.Busy);

        const t1 = peer.received.length;
        client().stdinWrites.length = 0;
        expect((await peer.request('repl.write', { text: '1+1\n' })).result).toEqual({});
        await waitOut(/^1\+1\r\n2\r\n/m, t1);
        expect(client().stdinWrites).toEqual(['1+1\r']);

        // CRLF and lone CR become "\r"; long input is chunked to maxWriteSize - 1 = 19 bytes
        client().stdinWrites.length = 0;
        const long = 'print(1+2+3+4+5+6+7+8+9+10)\r\n';
        await peer.request('repl.write', { text: long });
        expect(client().stdinWrites.join('')).toBe('print(1+2+3+4+5+6+7+8+9+10)\r');
        expect(client().stdinWrites.every((c) => Buffer.byteLength(c) <= 19)).toBe(true);
        expect(client().stdinWrites.length).toBe(2);
        await waitOut(/^55\r$/m, t1);

        // Ctrl-C passes through unchanged
        const t2 = peer.received.length;
        await peer.request('repl.write', { text: '\u0003' });
        await waitOut(/KeyboardInterrupt/, t2);

        const t3 = peer.received.length;
        expect((await peer.request('repl.close', {})).result).toEqual({});
        expect((await ended(t3)).params).toMatchObject({ state: 'finished', mode: 'repl' });
        expect((await peer.request('repl.write', { text: '1\n' })).error?.code).toBe(ErrorCodes.NotRunning);
    });

    it('Ctrl-D on an empty REPL line ends the REPL (finished, mode repl)', async () => {
        await peer.request('repl.open', {});
        const since = peer.received.length;
        await peer.request('repl.write', { text: '\u0004' });
        expect((await ended(since)).params).toMatchObject({ state: 'finished', mode: 'repl' });
    });

    it('stdin.write feeds input() of a running program; repl.write is NotRunning then', async () => {
        const file = path.join(dir, 'ask.py');
        const since = peer.received.length;
        const r = await peer.request('compileAndRun', { file, documents: [] }, 15000);
        expect(r.error).toBeUndefined();
        await waitOut(/name\? /, since);
        expect((await peer.request('repl.open', {})).error?.code).toBe(ErrorCodes.Busy);
        expect((await peer.request('repl.write', { text: 'x\n' })).error?.code).toBe(ErrorCodes.NotRunning);
        client().stdinWrites.length = 0;
        expect((await peer.request('stdin.write', { text: 'Ruby\n' })).result).toEqual({});
        expect(client().stdinWrites).toEqual(['Ruby\r']);
        expect((await ended(since)).params).toMatchObject({ state: 'finished', mode: 'program' });
        await waitOut(/Ruby\r\n\[mock hub\] input: Ruby\n/, since);
        const states = peer.received
            .slice(since)
            .filter((m) => m.method === 'programState')
            .map((m) => `${m.params.state}/${m.params.mode}`);
        expect(states).toEqual(['compiling/program', 'running/program', 'finished/program']);
    });
});
