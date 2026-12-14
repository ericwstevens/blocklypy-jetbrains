// JetBrains port: scripted RPC session against a real bridge child process,
// speaking docs/rpc-protocol.md over stdio exactly like the IDE plugin will.
//
//   node dist/rpc-e2e.js --mock                       (mock hub)
//   tools/hw-tests/ble-host.sh dist/rpc-e2e.js --hub Ruby-v1   (hardware, macOS)
//
// Options: --hub <name>  --file <program.py> (default tools/hw-tests/hello.py)
//          --bridge <dist/bridge.js>  --cwd <dir> (bridge working dir, default repo root)
//          --scan-timeout <s> (15)  --run-timeout <s> (60)
//          --verbose (relay bridge stderr live)
//          --repl (also run the repl + stdin steps)  --no-multi (skip multiFile + traceback)
//          --plot (datalog step; always with --mock)  --autodetect (autodetect step; always with --mock)
//          --debug (debug + debugScope steps: Pybricks hub only; always with --mock)
// Steps: initialize → ping → unknownMethod → convert (tools/fixtures/lego/hello.llsp3)
// → analyzeImports (multi/main.py) → scan → connect → compileAndRun
// (stdout until programState "finished") → slots (NotSupported unless HubOS) →
// multiFile (tools/hw-tests/multi/main.py) → traceback (multi/fail.py: diagnostic
// + programState "error" with absolute paths) → [--repl: repl (open, `1+1` → 2,
// battery voltage, close) → stdin (tools/hw-tests/echo-input.py via stdin.write)]
// → [deviceNotifications: fields, feature-flags → `command` prompt, setFilter]
// → [plot: tools/hw-tests/plot.py (mock: literal plot lines) → plot notifications,
// plot.export CSV + datalogFile] → [autodetect: autodetect + autodetect.createTemplate
// into a temp folder; the detection program only reads port device ids]
// → disconnect → shutdown → exit 0.
// Prints PASS/FAIL per step and a summary; exit code 0 only if all passed.

import { ChildProcess, spawn } from 'child_process';
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import {
    ErrorCodes,
    PROTOCOL_VERSION,
    RpcErrorObject,
    RpcId,
} from '../rpc-protocol';

type Json = any; // eslint-disable-line @typescript-eslint/no-explicit-any

const ROOT = path.resolve(__dirname, '..');

interface Args {
    mock: boolean;
    hub?: string;
    file: string;
    bridge: string;
    cwd: string;
    scanTimeout: number;
    runTimeout: number;
    verbose: boolean;
    repl: boolean;
    multi: boolean;
    plot: boolean;
    autodetect: boolean;
    debug: boolean;
}

function parseArgs(argv: string[]): Args {
    const a: Args = {
        mock: false,
        file: path.join(ROOT, 'tools/hw-tests/hello.py'),
        bridge: path.join(ROOT, 'dist/bridge.js'),
        cwd: ROOT,
        scanTimeout: 15,
        runTimeout: 60,
        verbose: false,
        repl: false,
        multi: true,
        plot: false,
        autodetect: false,
        debug: false,
    };
    for (let i = 0; i < argv.length; i++) {
        const v = argv[i];
        if (v === '--mock') a.mock = true;
        else if (v === '--verbose') a.verbose = true;
        else if (v === '--repl') a.repl = true;
        else if (v === '--no-multi') a.multi = false;
        else if (v === '--plot') a.plot = true;
        else if (v === '--autodetect') a.autodetect = true;
        else if (v === '--debug') a.debug = true;
        else if (v === '--hub') a.hub = argv[++i];
        else if (v === '--file') a.file = path.resolve(argv[++i]);
        else if (v === '--bridge') a.bridge = path.resolve(argv[++i]);
        else if (v === '--cwd') a.cwd = path.resolve(argv[++i]);
        else if (v === '--scan-timeout') a.scanTimeout = Number(argv[++i]);
        else if (v === '--run-timeout') a.runTimeout = Number(argv[++i]);
        else throw new Error(`unknown option ${v}`);
    }
    return a;
}

class StepError extends Error {}

/** Minimal IDE-side JSON-RPC client over the child's stdio. */
class Client {
    private seq = 0;
    private buf = '';
    private pending = new Map<RpcId, { resolve(v: Json): void; reject(e: Json): void }>();
    readonly notifications: { method: string; params: Json; at: number }[] = [];
    readonly bridgeRequests: string[] = [];
    readonly protocolViolations: string[] = [];
    private waiters: { pred: (n: { method: string; params: Json }) => boolean; resolve(n: Json): void }[] = [];

    constructor(private readonly child: ChildProcess) {
        child.stdout!.setEncoding('utf8');
        child.stdout!.on('data', (chunk: string) => {
            this.buf += chunk;
            let nl: number;
            while ((nl = this.buf.indexOf('\n')) >= 0) {
                const line = this.buf.slice(0, nl);
                this.buf = this.buf.slice(nl + 1);
                if (line.trim()) this.onLine(line);
            }
        });
    }

    private send(msg: Json) {
        this.child.stdin!.write(JSON.stringify({ jsonrpc: '2.0', ...msg }) + '\n');
    }

    private onLine(line: string) {
        let msg: Json;
        try {
            msg = JSON.parse(line);
        } catch {
            this.protocolViolations.push(`non-JSON stdout line: ${line.slice(0, 120)}`);
            return;
        }
        if (msg.jsonrpc !== '2.0') this.protocolViolations.push(`missing jsonrpc: ${line.slice(0, 120)}`);
        if (typeof msg.method === 'string' && msg.id !== undefined) return this.answer(msg);
        if (typeof msg.method === 'string') {
            if (!msg.params || !('deviceId' in msg.params))
                this.protocolViolations.push(`notification without deviceId: ${msg.method}`);
            const n = { method: msg.method, params: msg.params, at: Date.now() };
            this.notifications.push(n);
            this.waiters = this.waiters.filter((w) => {
                if (!w.pred(n)) return true;
                w.resolve(n);
                return false;
            });
            return;
        }
        const p = this.pending.get(msg.id);
        if (!p) return void this.protocolViolations.push(`response for unknown id ${msg.id}`);
        this.pending.delete(msg.id);
        if (msg.error) p.reject(msg.error);
        else p.resolve(msg.result);
    }

    /** Answer bridge → IDE requests automatically (non-interactive IDE). */
    private answer(msg: Json) {
        this.bridgeRequests.push(msg.method);
        if (typeof msg.id !== 'string' || !msg.id.startsWith('b-'))
            this.protocolViolations.push(`bridge request id without "b-" prefix: ${msg.id}`);
        let result: Json;
        switch (msg.method) {
            case 'ui.message':
                log(`  ui.message [${msg.params.level}] ${msg.params.message}`);
                result = { choice: msg.params.items?.[0] ?? null };
                break;
            case 'ui.quickPick':
                result = { index: msg.params.items?.length ? 0 : null };
                break;
            case 'ui.inputBox':
                result = { value: null };
                break;
            case 'fs.read':
                result = { text: null };
                break;
            case 'editor.saveAll':
                result = {};
                break;
            default:
                this.send({ id: msg.id, error: { code: ErrorCodes.MethodNotFound, message: msg.method } });
                return;
        }
        this.send({ id: msg.id, result });
    }

    request(method: string, params: Json = {}, timeoutMs = 30000): Promise<Json> {
        const id = ++this.seq;
        return new Promise((resolve, reject) => {
            const timer = setTimeout(() => {
                this.pending.delete(id);
                reject(new StepError(`${method}: no response in ${timeoutMs} ms`));
            }, timeoutMs);
            this.pending.set(id, {
                resolve: (v) => (clearTimeout(timer), resolve(v)),
                reject: (e) => (clearTimeout(timer), reject(e)),
            });
            this.send({ id, method, params });
        });
    }

    /** Resolve with the first notification (already received after `since`, or future) matching pred. */
    waitFor(pred: (n: { method: string; params: Json }) => boolean, timeoutMs: number, since = 0): Promise<Json | undefined> {
        const seen = this.notifications.find((n) => n.at >= since && pred(n));
        if (seen) return Promise.resolve(seen);
        return new Promise((resolve) => {
            const w = { pred, resolve: (n: Json) => (clearTimeout(timer), resolve(n)) };
            const timer = setTimeout(() => {
                this.waiters = this.waiters.filter((x) => x !== w);
                resolve(undefined);
            }, timeoutMs);
            this.waiters.push(w);
        });
    }
}

function log(s: string) {
    process.stdout.write(s + '\n');
}

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

async function main(): Promise<number> {
    let args: Args;
    try {
        args = parseArgs(process.argv.slice(2));
    } catch (e) {
        process.stderr.write(`${String(e)}\n`);
        return 64;
    }
    if (!fs.existsSync(args.bridge)) {
        log(`FAIL bridge not built: ${args.bridge} (run npm run build:bridge)`);
        return 1;
    }

    const env = { ...process.env };
    if (args.mock) env.BLOCKLYPY_BRIDGE_MOCK = '1';
    const child = spawn(process.execPath, [args.bridge], { cwd: args.cwd, env, stdio: ['pipe', 'pipe', 'pipe'] });
    const stderrTail: string[] = [];
    child.stderr!.setEncoding('utf8');
    child.stderr!.on('data', (chunk: string) => {
        for (const line of chunk.split('\n').filter(Boolean)) {
            stderrTail.push(line);
            if (stderrTail.length > 60) stderrTail.shift();
            if (args.verbose) process.stderr.write(`  bridge| ${line}\n`);
        }
    });
    const exited = new Promise<number | null>((resolve) => child.on('exit', (code) => resolve(code)));
    const client = new Client(child);

    const results: { step: string; ok: boolean; detail: string }[] = [];
    const step = async (name: string, fn: () => Promise<string>) => {
        try {
            const detail = await fn();
            results.push({ step: name, ok: true, detail });
            log(`PASS ${name}${detail ? ` — ${detail}` : ''}`);
            return true;
        } catch (e) {
            const detail = e instanceof Error ? e.message : JSON.stringify(e);
            results.push({ step: name, ok: false, detail });
            log(`FAIL ${name} — ${detail}`);
            return false;
        }
    };
    const expect = (cond: unknown, msg: string) => {
        if (!cond) throw new StepError(msg);
    };

    log(`rpc e2e: ${args.mock ? 'mock hub' : `hub ${args.hub ?? '(first found)'}`}, program ${path.relative(ROOT, args.file)}`);

    let deviceId: string | undefined;
    let deviceOs: string | undefined;

    /** compileAndRun `file` from disk; resolves with the end state, stdout and diagnostics. */
    const runFile = async (file: string) => {
        const since = Date.now();
        const r = await client.request('compileAndRun', { file, documents: [] }, 120000);
        const end = await client.waitFor(
            (n) => n.method === 'programState' && ['finished', 'error'].includes(n.params.state),
            args.runTimeout * 1000,
            since,
        );
        expect(end, `program did not finish in ${args.runTimeout}s`);
        await sleep(1000); // trailing stdout lines
        const recent = client.notifications.filter((n) => n.at >= since);
        const out = recent.filter((n) => n.method === 'stdout').map((n) => n.params.text as string).join('');
        for (const line of out.split('\n').filter(Boolean)) log(`  stdout| ${line}`);
        const diags = recent.filter((n) => n.method === 'diagnostic' && n.params.diagnostic).map((n) => n.params.diagnostic);
        return { r, end: end.params, out, diags };
    };
    const MULTI = path.join(ROOT, 'tools/hw-tests/multi');
    let ok =
        (await step('initialize', async () => {
            const r = await client.request('initialize', {
                protocolVersion: PROTOCOL_VERSION,
                workspaceRoots: [ROOT],
                settings: { 'blocklypy-vscode.autoconnect-last-device': false },
                clientInfo: { name: 'rpc-e2e', version: '1' },
            });
            expect(r.protocolVersion === PROTOCOL_VERSION, `protocolVersion ${r.protocolVersion}`);
            expect(r.capabilities?.methods?.includes('compileAndRun'), 'compileAndRun not in capabilities');
            return `bridge ${r.bridgeVersion}, layers ${r.capabilities.layers.join(',')}`;
        })) &&
        (await step('ping', async () => {
            const r = await client.request('ping');
            expect(r.pong === true, 'no pong');
            return '';
        })) &&
        (await step('unknownMethod', async () => {
            const err: RpcErrorObject = await client.request('no.such.method').then(
                () => ({ code: 0, message: 'resolved' }),
                (e: RpcErrorObject) => e,
            );
            expect(err.code === ErrorCodes.MethodNotFound, `no.such.method → ${err.code} ${err.message}`);
            return `no.such.method → ${err.code}`;
        })) &&
        // no hub needed: blocklypy + Graphviz WASM from the bundle
        (await step('convert', async () => {
            const r = await client.request('convert', { path: path.join(ROOT, 'tools/fixtures/lego/hello.llsp3') });
            expect(r.views?.join(',') === 'preview,pseudo,pycode,graph', `views ${r.views}`);
            expect(String(r.graph).includes('<svg'), 'graph is not SVG');
            return `hello.llsp3 → ${r.views.join(',')} (py ${r.pycode.length} chars)`;
        })) &&
        (await step('analyzeImports', async () => {
            const file = path.join(ROOT, 'tools/hw-tests/multi/main.py');
            const r = await client.request('analyzeImports', { file, documents: [] });
            const names = (r.modules as Json[]).map((m) => m.name).join(',');
            expect(names === '__main__,helper', `modules ${names}`);
            expect(String(r.svg).includes('<svg'), 'no SVG');
            return `modules ${names}, svg ${r.svg.length} chars`;
        }));

    ok =
        ok &&
        (await step('scan', async () => {
            const since = Date.now();
            const match = (d: Json) => !args.hub || d?.name === args.hub;
            const r = await client.request('scan', { action: 'start', timeoutMs: args.scanTimeout * 1000 });
            const already = (r.devices as Json[]).find(match);
            const found: Json =
                already ??
                (await client.waitFor((n) => n.method === 'deviceFound' && match(n.params.device), args.scanTimeout * 1000, since))
                    ?.params.device;
            if (!found) throw new StepError('hub not found — is it on?');
            deviceId = found.deviceId;
            deviceOs = found.os;
            return `${found.name} (${found.deviceId}, ${found.layer}, rssi ${found.rssi})`;
        }));

    ok =
        ok &&
        (await step('connect', async () => {
            const since = Date.now();
            const r = await client.request('connect', { deviceId }, 60000);
            expect(r.device?.deviceId === deviceId, `connected to ${r.device?.deviceId}`);
            const cs = await client.waitFor(
                (n) => n.method === 'connectionState' && n.params.state === 'connected',
                5000,
                since,
            );
            expect(cs, 'no connectionState "connected" notification');
            const info = Object.fromEntries(r.info as [string, string][]);
            return Object.entries(info).map(([k, v]) => `${k}=${v}`).join(' ');
        }));

    ok =
        ok &&
        (await step('compileAndRun', async () => {
            const since = Date.now();
            // send the program as an unsaved buffer (the IDE always sends its dirty documents)
            const text = fs.readFileSync(args.file, 'utf8') + '\n# rpc-e2e unsaved buffer\n';
            const r = await client.request(
                'compileAndRun',
                { file: args.file, documents: [{ path: args.file, text }] },
                120000,
            );
            expect(r.size > 0, `compiled size ${r.size}`);
            const fin = await client.waitFor(
                (n) => n.method === 'programState' && ['finished', 'error'].includes(n.params.state),
                args.runTimeout * 1000,
                since,
            );
            expect(fin, `program did not finish in ${args.runTimeout}s`);
            expect(fin.params.state === 'finished', `programState ${fin.params.state}: ${fin.params.message}`);
            await sleep(1000); // trailing stdout lines
            const out = client.notifications
                .filter((n) => n.at >= since && n.method === 'stdout')
                .map((n) => n.params.text as string)
                .join('');
            for (const line of out.split('\n').filter(Boolean)) log(`  stdout| ${line}`);
            const states = client.notifications
                .filter((n) => n.at >= since && n.method === 'programState')
                .map((n) => n.params.state);
            expect(out.length > 0, 'no stdout notifications');
            if (args.mock) expect(out.includes('[mock hub] program finished'), 'mock output missing');
            else expect(/hello 1/.test(out) && /\bdone\b/.test(out), 'expected "hello 1" … "done" in stdout');
            return `${r.filename} ${r.size} bytes, states ${states.join('→')}`;
        }));

    ok =
        ok &&
        (await step('slots', async () => {
            const res: Json = await client.request('slots.list').then(
                (v: Json) => v,
                (e: RpcErrorObject) => e,
            );
            if (deviceOs === 'hubos') {
                expect(res.slots?.length === 20, `slots.list → ${JSON.stringify(res).slice(0, 120)}`);
                return `${res.slots.filter((x: Json) => x.used).length} used (known)`;
            }
            expect(res.code === ErrorCodes.NotSupported, `slots.list on ${deviceOs} → ${JSON.stringify(res)}`);
            return `slots.list → ${res.code} NotSupported (${deviceOs})`;
        }));

    if (args.multi)
    ok =
        ok &&
        (await step('multiFile', async () => {
            const { r, end, out } = await runFile(path.join(MULTI, 'main.py'));
            expect(end.state === 'finished', `programState ${end.state}: ${end.message}`);
            if (args.mock) expect(/module helper:/.test(out), 'helper module not uploaded');
            else expect(/helper: hello, main/.test(out) && /main: done/.test(out), 'expected helper + "main: done" output');
            return `${r.size} bytes`;
        }));

    if (args.multi)
    ok =
        ok &&
        (await step('traceback', async () => {
            const fail = path.join(MULTI, 'fail.py');
            const { end, out, diags } = await runFile(fail);
            const want = { file: fail, line: 9, message: 'ValueError: test traceback' };
            const same = (d: Json) => d && d.file === want.file && d.line === want.line && d.message === want.message;
            expect(end.state === 'error' && same(end), `programState ${JSON.stringify(end)}`);
            expect(diags.some(same), `diagnostics ${JSON.stringify(diags)}`);
            expect(/File "fail\.py", line 9/.test(out), 'no `File "fail.py", line 9` in stdout');
            if (!args.mock) expect(/File "helper\.py", line \d+/.test(out), 'no helper.py frame in stdout');
            return `${path.relative(ROOT, end.file)}:${end.line} ${end.message}`;
        }));

    /** stdout text received since `since` */
    const stdoutSince = (since: number) =>
        client.notifications
            .filter((n) => n.at >= since && n.method === 'stdout')
            .map((n) => n.params.text as string)
            .join('');
    /** wait until stdout since `since` matches re */
    const waitStdout = async (re: RegExp, since: number, timeoutMs: number) => {
        const deadline = Date.now() + timeoutMs;
        while (!re.test(stdoutSince(since)) && Date.now() < deadline) await sleep(50);
        return re.test(stdoutSince(since));
    };
    const errorOf = (p: Promise<Json>) =>
        p.then(
            () => ({ code: 0, message: 'resolved' }) as RpcErrorObject,
            (e: RpcErrorObject) => e,
        );

    if (args.repl) {
        ok =
            ok &&
            (await step('repl', async () => {
                const notRunning = await errorOf(
                    client.request('repl.write', { text: '1\n' }),
                );
                expect(
                    notRunning.code === ErrorCodes.NotRunning,
                    `repl.write before open → ${notRunning.code}`,
                );
                const since = Date.now();
                await client.request('repl.open', {}, 20000);
                const run = await client.waitFor(
                    (n) => n.method === 'programState' && n.params.state === 'running',
                    5000,
                    since,
                );
                expect(
                    run?.params.mode === 'repl',
                    `programState running mode ${run?.params.mode}`,
                );
                expect(await waitStdout(/>>> /, since, 5000), 'no ">>> " prompt');
                const busy = await errorOf(client.request('repl.open'));
                expect(
                    busy.code === ErrorCodes.Busy,
                    `second repl.open → ${busy.code}`,
                );

                const t1 = Date.now();
                await client.request('repl.write', { text: '1+1\n' });
                expect(await waitStdout(/^2\r?$/m, t1, 5000), '`1+1` did not print 2');
                const t2 = Date.now();
                await client.request('repl.write', {
                    text: 'from pybricks.hubs import PrimeHub; hub = PrimeHub(); print(hub.battery.voltage())\n',
                });
                expect(
                    await waitStdout(/^\d{3,5}\r?$/m, t2, 8000),
                    'battery voltage did not print a number',
                );
                const mv = /^(\d{3,5})\r?$/m.exec(stdoutSince(t2))![1];
                await sleep(700); // trailing ">>> " prompt (partial lines flush after 500 ms)

                const t3 = Date.now();
                await client.request('repl.close', {}, 10000);
                const fin = await client.waitFor(
                    (n) =>
                        n.method === 'programState' &&
                        ['finished', 'error'].includes(n.params.state),
                    10000,
                    t3,
                );
                expect(
                    fin?.params.state === 'finished' && fin.params.mode === 'repl',
                    `end ${JSON.stringify(fin?.params)}`,
                );
                for (const line of stdoutSince(since).split('\n').filter(Boolean))
                    log(`  repl| ${JSON.stringify(line)}`);
                const after = await errorOf(
                    client.request('repl.write', { text: '1\n' }),
                );
                expect(
                    after.code === ErrorCodes.NotRunning,
                    `repl.write after close → ${after.code}`,
                );
                return `1+1 → 2, battery ${mv} mV, finished (mode repl)`;
            }));

        ok =
            ok &&
            (await step('stdin', async () => {
                const notRunning = await errorOf(
                    client.request('stdin.write', { text: 'x\n' }),
                );
                expect(
                    notRunning.code === ErrorCodes.NotRunning,
                    `stdin.write while idle → ${notRunning.code}`,
                );
                const file = path.join(ROOT, 'tools/hw-tests/echo-input.py');
                const since = Date.now();
                await client.request('compileAndRun', { file, documents: [] }, 120000);
                expect(await waitStdout(/name\? /, since, 15000), 'no "name? " prompt');
                const replWrite = await errorOf(
                    client.request('repl.write', { text: 'x\n' }),
                );
                expect(
                    replWrite.code === ErrorCodes.NotRunning,
                    `repl.write during a program → ${replWrite.code}`,
                );
                await client.request('stdin.write', { text: 'Ruby\n' });
                const end = await client.waitFor(
                    (n) =>
                        n.method === 'programState' &&
                        ['finished', 'error'].includes(n.params.state),
                    args.runTimeout * 1000,
                    since,
                );
                expect(end, 'program did not finish');
                await sleep(1000);
                const out = stdoutSince(since);
                for (const line of out.split('\n').filter(Boolean))
                    log(`  stdout| ${JSON.stringify(line)}`);
                expect(
                    end.params.state === 'finished' && end.params.mode === 'program',
                    `end ${JSON.stringify(end.params)}`,
                );
                expect(
                    args.mock ? /input: Ruby/.test(out) : /hello Ruby/.test(out),
                    'echo of "Ruby" missing',
                );
                return 'input() got "Ruby"';
            }));
    }

    if (args.plot || args.mock) {
        const FLAGS = 'blocklypy-vscode.feature-flags';
        // the IDE sends partial feature-flags objects: they merge over the package.json
        // default, so the plot step below still sees plot-data-from-stdout = true
        ok =
            ok &&
            (await step('deviceNotifications', async () => {
                const f = await client.request('deviceNotifications.fields', {});
                expect(typeof f.filter === 'string' && Array.isArray(f.fields), `fields ${JSON.stringify(f)}`);
                await client.request('deviceNotifications.setFilter', { filter: '' });
                const since = Date.now();
                await client.request('settings.update', {
                    settings: {
                        [FLAGS]: {
                            'log-device-notification': true,
                            'plot-device-notification': true,
                            'log-tunnel-notification': false,
                        },
                    },
                });
                const cmd = await client.waitFor((n) => n.method === 'command', 5000, since);
                expect(cmd?.params.command === 'promptDeviceNotificationPlotFilter', `command ${JSON.stringify(cmd?.params)}`);
                const since2 = Date.now();
                await client.request('deviceNotifications.setFilter', { filter: 'Battery.batteryLevel' });
                const reset = await client.waitFor((n) => n.method === 'plot' && n.params.kind === 'start', 5000, since2);
                expect(reset, 'setFilter did not reset the plot');
                await sleep(100);
                // `n !== cmd`: the first prompt can share since2's millisecond
                const again = client.notifications.filter((n) => n.at >= since2 && n.method === 'command' && n !== cmd);
                expect(again.length === 0, 'setFilter re-prompted');
                await client.request('settings.update', {
                    settings: {
                        [FLAGS]: { 'log-device-notification': false, 'plot-device-notification': false },
                        'blocklypy-vscode.device-notification-plot-filter': null,
                    },
                });
                return `${f.fields.length} fields; command ${cmd.params.command}; setFilter reset the plot`;
            })) &&
            (await step('plot', async () => {
                const file = path.join(ROOT, 'tools/hw-tests/plot.py');
                // the mock hub cannot evaluate Python: it prints literal plot lines instead
                const mockText =
                    ['start voltage, sine, cosine', '8.3, 0, 1', '8.3, 0.5, 0.866', '8.29, 0.866, 0.5', 'end']
                        .map((l) => `print("plot: ${l}")`)
                        .join('\n') + '\n';
                const since = Date.now();
                const runTimeout = args.runTimeout * 1000;
                await client.request(
                    'compileAndRun',
                    { file, documents: args.mock ? [{ path: file, text: mockText }] : [] },
                    120000,
                );
                const header = await client.waitFor(
                    (n) => n.method === 'plot' && n.params.kind === 'start' && n.params.columns.length > 1,
                    runTimeout,
                    since,
                );
                expect(header, 'no plot "start" notification with columns');
                const cols = (header.params.columns as string[]).join(',');
                expect(cols === 'timestamp,voltage,sine,cosine', `columns ${cols}`);
                // export while the program runs: the CSV keeps growing until `plot: end`
                const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'rpc-e2e-plot-'));
                let exported: Json = { path: null };
                for (let i = 0; i < 50 && !exported.path; i++) {
                    exported = await client.request('plot.export', { folder: dir });
                    if (!exported.path) await sleep(100);
                }
                expect(exported.path, 'plot.export returned no path');
                const end = await client.waitFor(
                    (n) => n.method === 'programState' && ['finished', 'error'].includes(n.params.state),
                    runTimeout,
                    since,
                );
                expect(end?.params.state === 'finished', `programState ${JSON.stringify(end?.params)}`);
                const closed = await client.waitFor(
                    (n) => n.method === 'datalogFile' && n.params.path === exported.path && !n.params.streaming,
                    5000,
                    since,
                );
                const files = client.notifications.filter((n) => n.at >= since && n.method === 'datalogFile');
                expect(files.length > 0, 'no datalogFile notification');
                const data = client.notifications.filter(
                    (n) => n.at >= since && n.method === 'plot' && n.params.kind === 'data',
                );
                const want = args.mock ? 3 : 30;
                expect(data.length === want, `${data.length} plot data rows, want ${want}`);
                const csv = fs.readFileSync(exported.path, 'utf8').trimEnd().split('\n');
                expect(csv[0] === 'timestamp,voltage,sine,cosine', `CSV header ${csv[0]}`);
                expect(csv.length - 1 === want, `CSV has ${csv.length - 1} rows, want ${want}`);
                expect(csv.slice(1).every((l) => l.split(',').length === 4), 'CSV row with wrong column count');
                log(`  csv| ${csv[1]} … ${csv[csv.length - 1]}`);
                fs.rmSync(dir, { recursive: true, force: true });
                return `${data.length} rows, CSV ${path.basename(exported.path)} (${closed ? 'closed' : 'still streaming'})`;
            }));
    }

    if (args.autodetect || args.mock) {
        ok =
            ok &&
            (await step('autodetect', async () => {
                const since = Date.now();
                const r = await client.request('autodetect', {}, 30000);
                expect(r.hubType?.hubType, `no hub type detected: ${JSON.stringify(r)}`);
                const devs = (r.devices as Json[]).map((d) => `${d.port}:${d.variable}`).join(' ') || 'none';
                log(`  autodetect| ${r.hubType.label}: ${devs}; sizing ${r.sizing ? JSON.stringify(r.sizing) : 'none'}`);
                const end = await client.waitFor(
                    (n) => n.method === 'programState' && n.params.mode === 'repl' && n.params.state === 'finished',
                    10000,
                    since,
                );
                expect(end, 'detection REPL did not finish');
                const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'rpc-e2e-template-'));
                const t = await client.request('autodetect.createTemplate', {
                    targetDir: dir,
                    ...(r.sizing ? { wheelDiameter: 62.4, axleTrack: 120 } : {}),
                });
                expect(t.path && fs.readFileSync(t.path, 'utf8') === t.code, 'template file not written');
                expect(t.code.includes(`from pybricks.hubs import ${r.hubType.hubType}`), 'template hub import missing');
                if (r.sizing) expect(/wheel_diameter=62\.4, axle_track=120\)/.test(t.code), 'DriveBase sizing missing');
                for (const line of (t.code as string).split('\n').filter((l) => / = /.test(l))) log(`  template| ${line}`);
                fs.rmSync(dir, { recursive: true, force: true });
                return `${r.hubType.hubType}, ${r.devices.length} devices, template ${path.basename(t.path)}`;
            }));
    }

    if (args.debug || args.mock) {
        ok =
            ok &&
            (await step('debug', async () => {
                // a temp program (hardware and mock hub run the same text); line 3 gets the breakpoint
                const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'rpc-e2e-debug-'));
                const file = path.join(dir, 'dbg.py');
                fs.writeFileSync(
                    file,
                    ['a = 1', 'b = a + 2', 'print("sum", b)', 'a = b * 2', 'print("done", a)', ''].join('\n'),
                );
                const runTimeout = args.runTimeout * 1000;
                const since = Date.now();
                try {
                    const started = await client.request(
                        'debug.start',
                        { file, documents: [], breakpoints: [{ file, lines: [3] }] },
                        120000,
                    );
                    expect(Number.isInteger(started.sessionId), `debug.start ${JSON.stringify(started)}`);
                    const lines = await client.waitFor(
                        (n) => n.method === 'debug.breakpointLines' && n.params.file === file,
                        5000,
                        since,
                    );
                    expect(lines?.params.lines.includes(3), `breakpointLines ${JSON.stringify(lines?.params)}`);
                    const hit = await client.waitFor(
                        (n) => n.method === 'debug.stopped' && n.params.sessionId === started.sessionId,
                        runTimeout,
                        since,
                    );
                    expect(
                        hit,
                        `no debug.stopped at the breakpoint; got ${JSON.stringify(
                            client.notifications
                                .filter((n) => n.at >= since && /^(debug\.|programState|diagnostic|stdout|stderr)/.test(n.method))
                                .map((n) => [n.method, n.params]),
                        )}`,
                    );
                    expect(
                        hit.params.reason === 'breakpoint' && hit.params.file === file && hit.params.line === 3,
                        `stopped ${JSON.stringify(hit.params)}`,
                    );
                    const b = (hit.params.variables as Json[]).find((v) => v.name === 'b');
                    expect(b?.value === '3' && b.type === 'int', `variables ${JSON.stringify(hit.params.variables)}`);
                    const set = await client.request('debug.setVariable', { name: 'b', value: '10' });
                    expect(set.variable.name === 'b' && set.variable.value === '10', `setVariable ${JSON.stringify(set)}`);
                    const since2 = Date.now();
                    await client.request('debug.step', {});
                    const stepped = await client.waitFor(
                        (n) => n.method === 'debug.stopped' && n.params.reason === 'step',
                        runTimeout,
                        since2,
                    );
                    expect(stepped?.params.line === 4, `step stopped ${JSON.stringify(stepped?.params)}`);
                    const since3 = Date.now();
                    await client.request('debug.continue', {});
                    const term = await client.waitFor((n) => n.method === 'debug.terminated', runTimeout, since3);
                    expect(term?.params.reason === 'finished', `terminated ${JSON.stringify(term?.params)}`);
                    const end = await client.waitFor(
                        (n) => n.method === 'programState' && ['finished', 'error'].includes(n.params.state),
                        runTimeout,
                        since3,
                    );
                    expect(end?.params.state === 'finished', `programState ${JSON.stringify(end?.params)}`);
                    const out = client.notifications
                        .filter((n) => n.at >= since && n.method === 'stdout')
                        .map((n) => n.params.text)
                        .join('');
                    expect(/sum 10/.test(out) && /done 20/.test(out), `stdout lacks the edited value: ${JSON.stringify(out)}`);
                    const after = await client.request('debug.continue', {}).then(
                        () => 'ok',
                        (e: { code?: number }) => e.code,
                    );
                    expect(after === ErrorCodes.NoDebugSession, `debug.continue after the session: ${String(after)}`);
                    return `breakpoint line 3 (b=3), setVariable b=10, step → line 4, continue → finished; stdout "sum 10"`;
                } finally {
                    // don't leave a hub program waiting at a trap (it stops advertising)
                    await client.request('debug.stop', {}, 10000).catch(() => undefined);
                    await client.request('stop', {}, 10000).catch(() => undefined);
                    fs.rmSync(dir, { recursive: true, force: true });
                }
            }));
        // a function using an imported module-level object after a keyword-argument call
        // (`bot.settings(straight_speed=…)`) once failed under the debugger with
        // "NameError: local variable referenced before assignment"; motor-safe
        ok =
            ok &&
            (await step('debugScope', async () => {
                const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'rpc-e2e-debugscope-'));
                const file = path.join(dir, 'dbg_scope.py');
                fs.writeFileSync(
                    path.join(dir, 'setup_dbg.py'),
                    [
                        'class Bot:',
                        '    def settings(self, straight_speed=0, turn_rate=0):',
                        '        self.s = straight_speed',
                        '    def straight(self, d):',
                        '        print("straight", d, self.s)',
                        'bot = Bot()',
                        '',
                    ].join('\n'),
                );
                fs.writeFileSync(
                    file,
                    [
                        'from setup_dbg import bot',
                        '',
                        'def run_mission():',
                        '    bot.settings(straight_speed=600, turn_rate=400)',
                        '    bot.straight(500)',
                        '',
                        'run_mission()',
                        'print("mission done")',
                        '',
                    ].join('\n'),
                );
                const runTimeout = args.runTimeout * 1000;
                const since = Date.now();
                try {
                    const started = await client.request('debug.start', { file, documents: [], breakpoints: [] }, 120000);
                    expect(Number.isInteger(started.sessionId), `debug.start ${JSON.stringify(started)}`);
                    const end = await client.waitFor(
                        (n) => n.method === 'programState' && ['finished', 'error'].includes(n.params.state),
                        runTimeout,
                        since,
                    );
                    const out = client.notifications
                        .filter((n) => n.at >= since && /^(stdout|stderr|diagnostic)$/.test(n.method))
                        .map((n) => (n.method === 'diagnostic' ? JSON.stringify(n.params) : n.params.text))
                        .join('');
                    expect(end?.params.state === 'finished', `programState ${JSON.stringify(end?.params)}; output ${JSON.stringify(out)}`);
                    // the mock hub only echoes top-level print lines
                    expect((args.mock || /straight 500 600/.test(out)) && /mission done/.test(out), `stdout ${JSON.stringify(out)}`);
                    return 'run_mission() with an imported bot ran to the end under the debugger';
                } finally {
                    await client.request('debug.stop', {}, 10000).catch(() => undefined);
                    await client.request('stop', {}, 10000).catch(() => undefined);
                    fs.rmSync(dir, { recursive: true, force: true });
                }
            }));
    }

    const connected = results.some((r) => r.step === 'connect' && r.ok);
    if (connected)
        await step('disconnect', async () => {
            const since = Date.now();
            await client.request('disconnect', {}, 20000);
            const cs = await client.waitFor(
                (n) => n.method === 'connectionState' && n.params.state === 'disconnected',
                10000,
                since,
            );
            expect(cs, 'no connectionState "disconnected" notification');
            return '';
        });

    await step('shutdown', async () => {
        await client.request('shutdown', {}, 20000);
        child.stdin!.end();
        const code = await Promise.race([exited, sleep(10000).then(() => 'timeout' as const)]);
        expect(code !== 'timeout', 'bridge did not exit within 10 s of stdin close');
        expect(code === 0, `bridge exit code ${code}`);
        return `exit ${code}`;
    });

    await step('protocol', async () => {
        expect(client.protocolViolations.length === 0, client.protocolViolations.slice(0, 5).join('; '));
        const counts = new Map<string, number>();
        for (const n of client.notifications) counts.set(n.method, (counts.get(n.method) ?? 0) + 1);
        const reqs = Array.from(new Set(client.bridgeRequests)).join(',') || 'none';
        return `notifications ${Array.from(counts, ([k, v]) => `${k}×${v}`).join(' ')}; bridge requests ${reqs}`;
    });

    if (child.exitCode === null) child.kill();
    const failed = results.filter((r) => !r.ok);
    if (failed.length) {
        log('--- bridge stderr (tail) ---');
        stderrTail.forEach((l) => log(`  ${l}`));
    }
    log(`SUMMARY: ${failed.length ? 'FAIL' : 'PASS'} (${results.length - failed.length}/${results.length} steps passed${ok ? '' : ', stopped early'})`);
    return failed.length ? 1 : 0;
}

main().then(
    (code) => process.exit(code),
    (e: unknown) => {
        process.stderr.write(`rpc e2e crashed: ${String(e)}\n`);
        process.exit(1);
    },
);
