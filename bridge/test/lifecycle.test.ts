// JetBrains port: bridge exits when the IDE closes or dies (docs/rpc-protocol.md §2).
// Unit tests for bridge/lifecycle.ts plus spawned `dist/bridge.js --mock` children
// (skipped when the bridge is not built: npm run build:bridge).
import { ChildProcess, spawn } from 'child_process';
import * as fs from 'fs';
import * as path from 'path';
import { installShutdownGuard, ShutdownGuard } from '../lifecycle';

const ROOT = path.resolve(__dirname, '..', '..');
const BRIDGE = path.join(ROOT, 'dist', 'bridge.js');
const HELLO = path.join(ROOT, 'tools', 'hw-tests', 'hello.py');

describe('installShutdownGuard', () => {
    let guard: ShutdownGuard | undefined;
    beforeEach(() => {
        jest.useFakeTimers();
        jest.spyOn(process.stderr, 'write').mockImplementation(() => true);
    });
    afterEach(() => {
        guard?.dispose();
        guard = undefined;
        jest.useRealTimers();
        jest.restoreAllMocks();
    });

    it('runs shutdown once and force-exits at the deadline if cleanup hangs', () => {
        const shutdown = jest.fn();
        const exit = jest.fn();
        guard = installShutdownGuard({ shutdown, exit, deadlineMs: 5000, watchdogMs: 0 });
        guard.trigger('input ended');
        guard.trigger('input closed');
        expect(shutdown).toHaveBeenCalledTimes(1);
        jest.advanceTimersByTime(4999);
        expect(exit).not.toHaveBeenCalled();
        jest.advanceTimersByTime(1);
        expect(exit).toHaveBeenCalledWith(0);
    });

    it('triggers when the parent process changes', () => {
        let ppid = 4242;
        const shutdown = jest.fn();
        guard = installShutdownGuard({ shutdown, exit: jest.fn(), watchdogMs: 2000, getPpid: () => ppid });
        jest.advanceTimersByTime(4000);
        expect(shutdown).not.toHaveBeenCalled();
        ppid = 1;
        jest.advanceTimersByTime(2000);
        expect(shutdown).toHaveBeenCalledWith(expect.stringContaining('parent process 4242 gone'));
    });

    it('BLOCKLYPY_BRIDGE_NO_WATCHDOG=1 disables the watchdog', () => {
        process.env.BLOCKLYPY_BRIDGE_NO_WATCHDOG = '1';
        try {
            let ppid = 4242;
            const shutdown = jest.fn();
            guard = installShutdownGuard({ shutdown, exit: jest.fn(), getPpid: () => ppid });
            ppid = 1;
            jest.advanceTimersByTime(10000);
            expect(shutdown).not.toHaveBeenCalled();
        } finally {
            delete process.env.BLOCKLYPY_BRIDGE_NO_WATCHDOG;
        }
    });

    it('handles SIGTERM; a second signal exits immediately', () => {
        const shutdown = jest.fn();
        const exit = jest.fn();
        guard = installShutdownGuard({ shutdown, exit, watchdogMs: 0 });
        process.emit('SIGTERM', 'SIGTERM');
        expect(shutdown).toHaveBeenCalledWith('SIGTERM');
        expect(exit).not.toHaveBeenCalled();
        process.emit('SIGINT', 'SIGINT');
        expect(exit).toHaveBeenCalledWith(0);
    });
});

const built = fs.existsSync(BRIDGE);
(built ? describe : describe.skip)('dist/bridge.js --mock child process', () => {
    jest.setTimeout(30000);

    type Child = { proc: ChildProcess; request(method: string, params?: object): Promise<any> }; // eslint-disable-line @typescript-eslint/no-explicit-any

    function startBridge(): Child {
        const proc = spawn(process.execPath, [BRIDGE, '--mock', '--no-usb', '--no-ble'], {
            stdio: ['pipe', 'pipe', 'pipe'],
            env: { ...process.env, BLOCKLYPY_BRIDGE_MOCK: '' },
        });
        const waits = new Map<number, (m: unknown) => void>();
        let seq = 0;
        let buf = '';
        proc.stdout!.setEncoding('utf8');
        proc.stdout!.on('data', (d: string) => {
            buf += d;
            let nl: number;
            while ((nl = buf.indexOf('\n')) >= 0) {
                const m = JSON.parse(buf.slice(0, nl));
                buf = buf.slice(nl + 1);
                if (m.id !== undefined && !m.method) waits.get(m.id)?.(m);
                else if (m.method && m.id !== undefined)
                    proc.stdin!.write(JSON.stringify({ jsonrpc: '2.0', id: m.id, error: { code: -32601, message: 'n/a' } }) + '\n');
            }
        });
        proc.stderr!.resume();
        const request = (method: string, params: object = {}) =>
            new Promise((resolve) => {
                const id = ++seq;
                waits.set(id, resolve);
                proc.stdin!.write(JSON.stringify({ jsonrpc: '2.0', id, method, params }) + '\n');
            });
        return { proc, request };
    }

    /** initialize, connect to the mock hub and start a program (left in flight) */
    async function connectAndRun(c: Child) {
        await c.request('initialize', { protocolVersion: 1, workspaceRoots: [] });
        const r = await c.request('connect', { deviceId: 'mock:Mock SPIKE Prime' });
        expect(r.result?.device?.deviceId).toBe('mock:Mock SPIKE Prime');
        void c.request('compileAndRun', { file: HELLO, documents: [] });
        await new Promise((r) => setTimeout(r, 200));
    }

    function exitWithin(proc: ChildProcess, ms: number) {
        return new Promise<{ code: number | null; signal: string | null; ms: number }>((resolve, reject) => {
            const t0 = Date.now();
            const t = setTimeout(() => {
                proc.kill('SIGKILL');
                reject(new Error(`bridge still running after ${ms} ms`));
            }, ms);
            proc.once('exit', (code, signal) => {
                clearTimeout(t);
                resolve({ code, signal, ms: Date.now() - t0 });
            });
        });
    }

    it('exits 0 within 5 s when stdin closes while connected and running', async () => {
        const c = startBridge();
        await connectAndRun(c);
        const done = exitWithin(c.proc, 5000);
        c.proc.stdin!.end();
        expect(await done).toMatchObject({ code: 0, signal: null });
    });

    it('exits 0 within 5 s on SIGTERM', async () => {
        const c = startBridge();
        await connectAndRun(c);
        const done = exitWithin(c.proc, 5000);
        c.proc.kill('SIGTERM');
        expect(await done).toMatchObject({ code: 0, signal: null });
    });

    it('exits when stdin closes after the stderr reader is gone (EPIPE)', async () => {
        const c = startBridge();
        await connectAndRun(c);
        c.proc.stderr!.destroy(); // like a dead IDE: bridge log writes now hit EPIPE
        const done = exitWithin(c.proc, 5000);
        c.proc.stdin!.end();
        expect(await done).toMatchObject({ code: 0, signal: null });
    });
});
