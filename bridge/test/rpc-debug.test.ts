// JetBrains port: debug.* against the mock hub playing a Pybricks hub
// (own file: ConnectionManager is a singleton). See bridge/mock-debug-hub.ts.
import { compiledSources } from './jest-overrides'; // must stay first: module overrides

import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { transformCodeForDebugTunnel, debugInstrumentation } from '../../src/debug-tunnel/compile-helper';
import { MOCK_HUB_NAME, SelftestMockLayer } from '../mock-hub';
import { ErrorCodes, PROTOCOL_VERSION } from '../rpc-protocol';
import { IMPLEMENTED_METHODS, startBridgeServer } from '../rpc-server';
import { settings } from '../settings';
import { TestPeer } from './test-peer';

beforeAll(() => {
    jest.spyOn(process.stderr, 'write').mockImplementation(() => true); // bridge logs
});
afterAll(async () => {
    await new Promise((r) => setTimeout(r, 1000));
    jest.restoreAllMocks();
});

const FLAGS = 'blocklypy-vscode.feature-flags';
const DEBUG_FLAG = 'pybricks-application-interface-for-pybricks-protocol';

const MAIN = ['x = 1', 'y = x + 2', 'print(y)', 'x = y * 2', 'print(x)', ''].join('\n');
const HELPER = ['def twice(v):', '    return v * 2', ''].join('\n');

describe('instrumenting every statement (compile-helper)', () => {
    it('adds traps to simple statements that start a line, not to compound/continuation lines', () => {
        const src = [
            'a = 1',
            'for i in range(3):',
            '    b = foo(1,',
            '        2)',
            'if a: print(a)',
            'try:',
            '    pass',
            'except E:',
            '    pass',
            'c = 2; d = 3',
        ].join('\n');
        const module = { content: src, path: 'm.py', filename: 'm.py' } as Parameters<typeof transformCodeForDebugTunnel>[0];
        debugInstrumentation.allLines = true;
        try {
            transformCodeForDebugTunnel(module);
        } finally {
            debugInstrumentation.allLines = false;
        }
        expect(module.breakpoints).toEqual([1, 3, 7, 9, 10]);
        const out = module.content.split('\n');
        expect(out[1]).toBe('for i in range(3):');
        expect(out[3]).toBe('        2)');
        expect(out[0]).toContain("dt_trap('m.py', 1");
    });

    it('never writes back a module-level name inside a function (would make it local)', () => {
        const src = [
            'from Setup import robot',
            'speed = 100',
            'def run():',
            '    robot.settings(straight_speed=600, turn_rate=400)',
            '    robot.straight(speed)',
            '    d = 5',
            '    d += 1',
            '    print(d)',
            '    q = [i for i in range(d)]',
            'run()',
            'print(speed)',
        ].join('\n');
        const module = { content: src, path: 'm.py', filename: 'm.py' } as Parameters<typeof transformCodeForDebugTunnel>[0];
        debugInstrumentation.allLines = true;
        try {
            transformCodeForDebugTunnel(module);
        } finally {
            debugInstrumentation.allLines = false;
        }
        const out = module.content.split('\n');
        const trapVars = (line: string) => /= dap_aipp_full\.dt_trap\('m\.py', \d+, (\[[^\]]*\])/.exec(line)?.[1] ?? '[]';
        expect(trapVars(out[3])).toBe('[]'); // keyword args are not assignments to robot
        expect(trapVars(out[4])).toBe('[]'); // robot / speed are module-level
        expect(trapVars(out[6])).toBe('[]'); // an update target counts as a definition (unchanged)
        expect(trapVars(out[7])).toBe("['d']"); // function-local
        expect(out[8]).not.toContain("'i'"); // comprehension variable
        expect(trapVars(out[10])).toBe("['speed']"); // module level, at module level
    });
});

describe('BridgeServer debug.* with the mock hub', () => {
    const peer = new TestPeer();
    let dir: string;
    let main: string;
    const notes = (m: string) => peer.notifications(m);

    beforeAll(async () => {
        dir = fs.mkdtempSync(path.join(os.tmpdir(), 'rpc-debug-'));
        main = path.join(dir, 'main.py');
        fs.writeFileSync(main, MAIN);
        fs.writeFileSync(path.join(dir, 'helper.py'), HELPER);
        peer.answers.set('editor.saveAll', () => ({}));
        startBridgeServer(peer.toBridge, peer.fromBridge, {
            version: 'test',
            layers: () => [SelftestMockLayer],
            onExit: () => undefined,
        });
        const init = await peer.request('initialize', { protocolVersion: PROTOCOL_VERSION, workspaceRoots: [dir] });
        for (const m of ['debug.start', 'debug.setBreakpoints', 'debug.continue', 'debug.step', 'debug.pause', 'debug.setVariable', 'debug.stop'])
            expect(init.result.capabilities.methods).toContain(m);
        expect(IMPLEMENTED_METHODS).toContain('debug.start');
    });
    afterAll(() => {
        peer.toBridge.end();
        fs.rmSync(dir, { recursive: true, force: true });
    });

    it('answers NoDebugSession / NotConnected without a session, and checks params', async () => {
        for (const m of ['debug.continue', 'debug.step', 'debug.pause', 'debug.stop'])
            expect((await peer.request(m, {})).error?.code).toBe(ErrorCodes.NoDebugSession);
        expect((await peer.request('debug.setVariable', { name: 'x', value: '1' })).error?.code).toBe(ErrorCodes.NoDebugSession);
        expect((await peer.request('debug.start', { file: main })).error?.code).toBe(ErrorCodes.NotConnected);
        expect((await peer.request('debug.start', {})).error?.code).toBe(ErrorCodes.InvalidParams);
        expect((await peer.request('debug.setBreakpoints', { file: main, lines: ['a'] })).error?.code).toBe(ErrorCodes.InvalidParams);
        // allowed without a session; unverified until compiled
        expect((await peer.request('debug.setBreakpoints', { file: main, lines: [3] })).result).toEqual({
            breakpoints: [{ line: 3, verified: false }],
        });
        expect((await peer.request('debug.setBreakpoints', { file: main, lines: [] })).result).toEqual({ breakpoints: [] });
    });

    it('runs a session: breakpoint, variables, setVariable, step, continue, terminated', async () => {
        await peer.request('scan', { action: 'start' });
        const found = await peer.notification('deviceFound', (p) => p.device.name === MOCK_HUB_NAME);
        expect((await peer.request('connect', { deviceId: found.deviceId })).error).toBeUndefined();

        const flagsBefore = JSON.stringify(settings.get(FLAGS));
        const mark = peer.received.length;
        const started = await peer.request(
            'debug.start',
            { file: main, documents: [], breakpoints: [{ file: main, lines: [3] }] },
            15000,
        );
        expect(started.result).toEqual({ sessionId: 1 });
        // the debug feature flag is on for the session
        expect((settings.get(FLAGS) as Record<string, boolean>)[DEBUG_FLAG]).toBe(true);
        expect(compiledSources.at(-1)?.content ?? '').toBeDefined();

        // second start / compileAndRun while the session is active -> Busy
        expect((await peer.request('debug.start', { file: main })).error?.code).toBe(ErrorCodes.Busy);
        expect((await peer.request('compileAndRun', { file: main, documents: [] })).error?.code).toBe(ErrorCodes.Busy);

        const lines = await peer.notification('debug.breakpointLines', (p) => p.file === main);
        expect(lines.lines).toEqual([1, 2, 3, 4, 5]);
        const bps = await peer.notification('debug.breakpoints', (p) => p.file === main);
        expect(bps.breakpoints).toEqual([{ line: 3, verified: true }]);

        // breakpoint hit with the locals the hub reports
        const stopped = await peer.notification('debug.stopped', () => true, 8000);
        expect(stopped).toMatchObject({ sessionId: 1, reason: 'breakpoint', file: main, line: 3 });
        expect(stopped.variables).toEqual([
            { name: 'y', value: '3', type: 'int' },
        ]);
        const order = peer.received.slice(mark).map((m) => m.id ?? m.method);
        expect(order.indexOf(started.id!)).toBeLessThan(order.indexOf('debug.stopped')); // response first

        // edit a variable while stopped, then step
        const set = await peer.request('debug.setVariable', { name: 'y', value: '10' });
        expect(set.result.variable).toEqual({ name: 'y', value: '10', type: 'int' });
        expect((await peer.request('debug.setVariable', { name: 'nope', value: '1' })).error?.code).toBe(ErrorCodes.InvalidParams);

        const n = notes('debug.stopped').length;
        expect((await peer.request('debug.step', {})).result).toEqual({});
        const stepped = await peer.find((m) => m.method === 'debug.stopped' && notes('debug.stopped').length > n, 8000);
        expect(stepped.params).toMatchObject({ reason: 'step', file: main, line: 4 });
        expect(stepped.params.variables).toEqual(
            expect.arrayContaining([{ name: 'y', value: '10', type: 'int' }]),
        );

        // not stopped right after resuming -> NoDebugSession
        expect((await peer.request('debug.continue', {})).result).toEqual({});
        expect((await peer.request('debug.setVariable', { name: 'y', value: '1' })).error?.code).toBe(ErrorCodes.NoDebugSession);

        const term = await peer.notification('debug.terminated', () => true, 8000);
        expect(term).toMatchObject({ sessionId: 1, reason: 'finished' });
        await peer.notification('programState', (p) => p.state === 'finished');
        // the program saw the edited value: y = 10 -> print(y) -> 10
        expect(notes('stdout').map((p) => p.text).join('')).toContain('10\n');
        // flag restored, session gone
        expect(JSON.stringify(settings.get(FLAGS))).toBe(flagsBefore);
        expect((await peer.request('debug.continue', {})).error?.code).toBe(ErrorCodes.NoDebugSession);
    }, 30000);

    it('stopOnEntry, breakpoints in an imported module, debug.pause-free stop', async () => {
        // helper.py is not executed by the mock, but its lines are instrumented and reported
        fs.writeFileSync(main, ['import helper', 'z = 5', 'print(z)', ''].join('\n'));
        const r = await peer.request('debug.start', { file: main, documents: [], stopOnEntry: true }, 15000);
        const sessionId = r.result.sessionId;
        expect(sessionId).toBe(2);
        const helperLines = await peer.notification('debug.breakpointLines', (p) => p.file === path.join(dir, 'helper.py'));
        expect(helperLines.lines).toEqual([2]);
        const entry = await peer.find((m) => m.method === 'debug.stopped' && m.params.sessionId === sessionId, 8000);
        expect(entry.params).toMatchObject({ reason: 'entry', file: main, line: 2 });
        // setBreakpoints during the session: verified from the instrumented lines
        expect((await peer.request('debug.setBreakpoints', { file: main, lines: [3, 99] })).result.breakpoints).toEqual([
            { line: 3, verified: true },
            { line: 99, verified: false },
        ]);
        // debug.stop ends the session
        expect((await peer.request('debug.stop', {})).result).toEqual({});
        const term = await peer.find((m) => m.method === 'debug.terminated' && m.params.sessionId === sessionId, 8000);
        expect(term.params.reason).toBe('stopped');
        await peer.notification('programState', (p) => p.state === 'finished', 8000);
    }, 30000);

    it('ends the session when the hub disconnects', async () => {
        const r = await peer.request('debug.start', { file: main, documents: [], stopOnEntry: true }, 15000);
        const sessionId = r.result.sessionId;
        await peer.find((m) => m.method === 'debug.stopped' && m.params.sessionId === sessionId, 8000);
        expect((await peer.request('disconnect', {})).result).toEqual({});
        const term = await peer.find((m) => m.method === 'debug.terminated' && m.params.sessionId === sessionId, 8000);
        expect(term.params.reason).toBe('disconnected');
        expect((settings.get(FLAGS) as Record<string, boolean> | undefined)?.[DEBUG_FLAG]).not.toBe(true);
    }, 30000);
});
