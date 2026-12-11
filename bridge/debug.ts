// JetBrains port: debug.* (docs/rpc-protocol.md "Debugging").
//
// Drives the upstream debug tunnel in-process (no DAP): PybricksTunnelDebugRuntime
// keeps the hub's variables, DebugTunnel talks to the hub over AppData and the
// upstream debugtunnel-appdata-helper decodes hub messages. What differs from the
// VS Code adapter lives here:
//  - BridgeRuntime decides on every trap whether to stop (breakpoint in ANY compiled
//    module, step, pause, entry), instead of upstream's main-file/basename matching.
//    The decision is the trap acknowledge: ack(false) makes the hub carry on at once.
//  - events become debug.* notifications (via the `emit` callback of DebugController).
//  - variable display text comes from PybricksTunnelDebugSession (upstream formatting).
// The server (rpc-server.ts) owns the run pipeline and calls begin / afterCompile /
// end / runEnded at the right moments.

import * as fs from 'fs';
import * as path from 'path';
import { BaseClient, DeviceOSType } from '../src/communication/clients/base-client';
import { debugInstrumentation } from '../src/debug-tunnel/compile-helper';
import { PybricksTunnelDebugSession } from '../src/debug-tunnel/debug-session';
import { DebugTunnel } from '../src/debug-tunnel/debug-tunnel';
import {
    FileAccessor,
    IRuntimeVariableType,
    PybricksTunnelDebugRuntime,
    RuntimeVariable,
} from '../src/debug-tunnel/runtime';
import { FeatureFlags } from '../src/extension/config';
import { compiledModules } from '../src/logic/compile';
import { log } from './log';
import { RpcError } from './rpc-connection';
import {
    DebugBreakpointState,
    DebugFileBreakpoints,
    DebugSetBreakpointsResult,
    DebugSetVariableResult,
    DebugStopReason,
    DebugTerminateReason,
    DebugVariable,
    ErrorCodes,
    Notifications,
} from './rpc-protocol';
import { settings } from './settings';

const SET_VARIABLE_TIMEOUT_MS = 3000;

const FEATURE_FLAGS_KEY = 'blocklypy-vscode.feature-flags';
const DEBUG_FLAG = FeatureFlags.PybricksUseApplicationInterfaceForPybricksProtocol;

/** Duck-typed switches of the mock hub (bridge/mock-hub.ts) so it can play a Pybricks hub. */
interface MockDebugSupport {
    supportsDebugTunnel?: boolean;
    pybricksDebug?: boolean;
}

const fileAccessor: FileAccessor = {
    isWindows: process.platform === 'win32',
    readFile: (p) => fs.promises.readFile(p),
    writeFile: (p, c) => fs.promises.writeFile(p, c),
};

interface RuntimeHost {
    resolveFile(filename: string, line: number): string;
    hasBreakpoint(file: string, line: number): boolean;
    stopped(reason: DebugStopReason, file: string, line: number): void;
}

/** Upstream runtime with the stop decision of the bridge (see file header). */
class BridgeRuntime extends PybricksTunnelDebugRuntime {
    mode: 'continue' | 'step' = 'continue';
    pauseRequested = false;
    entryPending: boolean;
    /** the hub is trapped and the IDE has been told (until continue/step) */
    stopped = false;
    private trapFile = '';
    private trapLine = 0;
    private reason: DebugStopReason = 'breakpoint';
    private emittedAt = '';

    constructor(private readonly host: RuntimeHost, stopOnEntry: boolean) {
        super(fileAccessor);
        this.entryPending = stopOnEntry;
    }

    /** upstream calls this per trap to decide the acknowledge: true = the hub waits for us */
    override canStopOnLocation(filename: string, line: number): boolean {
        const file = this.host.resolveFile(filename, line);
        if (this.stopped && file === this.trapFile && line === this.trapLine) return true; // hub repeats an unacknowledged trap
        this.trapFile = file;
        this.trapLine = line;
        if (this.entryPending) this.reason = 'entry';
        else if (this.pauseRequested) this.reason = 'pause';
        else if (this.mode === 'step') this.reason = 'step';
        else if (this.host.hasBreakpoint(file, line)) this.reason = 'breakpoint';
        else return false;
        return true;
    }

    /** upstream calls this (after onHubUpdateVariables) once the hub waits for us */
    override onHubTrapped(line?: number): void {
        if (typeof line !== 'number') return;
        const key = `${this.trapFile}:${line}`;
        if (this.stopped && this.emittedAt === key) return;
        this.stopped = true;
        this.emittedAt = key;
        this.entryPending = false;
        this.pauseRequested = false;
        this.host.stopped(this.reason, this.trapFile, line);
    }

    override async continue() {
        this.mode = 'continue';
        this.stopped = false;
        this.emittedAt = '';
        await super.continue();
    }

    override async step() {
        this.mode = 'step';
        this.stopped = false;
        this.emittedAt = '';
        await super.step();
    }
}

interface Session {
    id: number;
    runtime: BridgeRuntime;
    mainFile: string;
    /** the hub reported the program running (after the debug.start request began) */
    started: boolean;
    /** notifications wait until the debug.start response is out */
    holding: boolean;
    queue: [string, Record<string, unknown>][];
    stopRequested: boolean;
    flagBefore: boolean | undefined;
    hadFlags: boolean;
    mock?: MockDebugSupport;
}

export class DebugController {
    private nextId = 1;
    private session: Session | undefined;
    /** requested breakpoints per absolute file (IDE state; survives sessions) */
    private readonly breakpoints = new Map<string, Set<number>>();
    /** per file: lines the compiled program can stop on (current/last session) */
    private eligible = new Map<string, Set<number>>();
    private formatter: PybricksTunnelDebugSession | undefined;

    /** `emit` sends a notification (the server adds deviceId) */
    constructor(private readonly emit: (method: string, params: Record<string, unknown>) => void) {}

    get active(): boolean {
        return this.session !== undefined;
    }

    // ------------------------------------------------------------ requests

    setBreakpoints(file: unknown, lines: unknown): DebugSetBreakpointsResult {
        if (typeof file !== 'string' || !file) throw new RpcError(ErrorCodes.InvalidParams, 'file is required');
        const set = DebugController.checkLines(lines);
        const abs = path.resolve(file);
        if (set.size > 0) this.breakpoints.set(abs, set);
        else this.breakpoints.delete(abs);
        return { breakpoints: Array.from(set).map((line) => this.state(abs, line)) };
    }

    private static checkLines(lines: unknown): Set<number> {
        if (!Array.isArray(lines) || !lines.every((l) => Number.isInteger(l) && (l as number) >= 1))
            throw new RpcError(ErrorCodes.InvalidParams, 'lines must be an array of 1-based line numbers');
        return new Set(lines as number[]);
    }

    private state(file: string, line: number): DebugBreakpointState {
        return { line, verified: this.eligible.get(file)?.has(line) ?? false };
    }

    async resume(step: boolean) {
        const s = this.requireStopped();
        if (step) await s.runtime.step();
        else await s.runtime.continue();
        return {};
    }

    pause() {
        const s = this.requireSession();
        if (!s.runtime.stopped) s.runtime.pauseRequested = true;
        return {};
    }

    async setVariable(name: unknown, value: unknown): Promise<DebugSetVariableResult> {
        if (typeof name !== 'string' || typeof value !== 'string')
            throw new RpcError(ErrorCodes.InvalidParams, 'name and value must be strings');
        const s = this.requireStopped();
        const rv = s.runtime.getLocalVariable(name);
        if (!rv) throw new RpcError(ErrorCodes.InvalidParams, `no variable named ${name}`);
        // The hub has one receive slot: wait for its set-variable response so a following
        // step/continue does not overwrite the request before the hub has read it.
        let timer: NodeJS.Timeout | undefined;
        const confirmed = new Promise<boolean>((resolve) => {
            DebugTunnel.onSetVariableResponse = () => resolve(true);
            timer = setTimeout(() => resolve(false), SET_VARIABLE_TIMEOUT_MS);
        });
        try {
            // RuntimeVariable's setter sends the new value to the hub (DebugTunnel.performSetVariable)
            // eslint-disable-next-line @typescript-eslint/dot-notation
            rv.value = this.fmt()['convertToRuntime'](value);
            if (!(await confirmed)) log('warn', `debug.setVariable ${name}: no response from the hub`);
        } finally {
            clearTimeout(timer);
            DebugTunnel.onSetVariableResponse = undefined;
        }
        return { variable: this.variable(rv) };
    }

    async stop() {
        const s = this.requireSession();
        s.stopRequested = true;
        try {
            await DebugTunnel.stopSession(); // ends the runtime session, action_stop if the hub runs
        } finally {
            this.end('stopped');
        }
        return {};
    }

    private requireSession(): Session {
        if (!this.session) throw new RpcError(ErrorCodes.NoDebugSession, 'no debug session');
        return this.session;
    }

    private requireStopped(): Session {
        const s = this.requireSession();
        if (!s.runtime.stopped) throw new RpcError(ErrorCodes.NoDebugSession, 'the program is not stopped');
        return s;
    }

    // ------------------------------------------------------------ lifecycle (called by the server)

    /** Before compiling: turns on what the debug tunnel needs. Throws Busy/NotSupported. */
    begin(
        client: BaseClient,
        mainFile: string,
        opts: { breakpoints?: DebugFileBreakpoints[]; stopOnEntry?: boolean },
    ): number {
        if (this.session) throw new RpcError(ErrorCodes.Busy, 'a debug session is already active');
        const mock = client as BaseClient & MockDebugSupport;
        const real = client.classDescriptor.os === DeviceOSType.Pybricks;
        if (!real && !(mock.supportsDebugTunnel && client.classDescriptor.os === undefined))
            throw new RpcError(ErrorCodes.NotSupported, `${client.deviceType} hubs cannot be debugged (Pybricks only)`);
        for (const b of opts.breakpoints ?? []) {
            if (typeof b?.file !== 'string' || !b.file)
                throw new RpcError(ErrorCodes.InvalidParams, 'breakpoints[].file is required');
            const lines = DebugController.checkLines(b.lines);
            if (lines.size > 0) this.breakpoints.set(path.resolve(b.file), lines);
            else this.breakpoints.delete(path.resolve(b.file));
        }
        const host: RuntimeHost = {
            resolveFile: (f, l) => this.resolveFile(f, l),
            hasBreakpoint: (f, l) => this.breakpoints.get(f)?.has(l) ?? false,
            stopped: (reason, file, line) => this.onStopped(reason, file, line),
        };
        const flags = (settings.get(FEATURE_FLAGS_KEY) ?? {}) as Record<string, boolean>;
        const session: Session = {
            id: this.nextId++,
            runtime: new BridgeRuntime(host, opts.stopOnEntry === true),
            mainFile,
            started: false,
            holding: true,
            queue: [],
            stopRequested: false,
            flagBefore: flags[DEBUG_FLAG],
            hadFlags: settings.get(FEATURE_FLAGS_KEY) !== undefined,
        };
        settings.set(FEATURE_FLAGS_KEY, { ...flags, [DEBUG_FLAG]: true });
        if (!real) {
            mock.pybricksDebug = true; // the mock plays a Pybricks hub for the session
            session.mock = mock;
        }
        debugInstrumentation.allLines = true;
        this.eligible = new Map();
        this.session = session;
        return session.id;
    }

    /** After compiling, before upload/start: register the runtime, report what can stop. */
    afterCompile() {
        const s = this.session;
        debugInstrumentation.allLines = false;
        if (!s) return;
        DebugTunnel.registerRuntime(s.runtime);
        DebugTunnel._state_isTrapped = false;
        const files = new Set<string>(this.breakpoints.keys());
        for (const m of compiledModules.values()) {
            if (!m.usercode || !m.breakpoints) continue;
            const file = path.resolve(m.uri.fsPath);
            this.eligible.set(file, new Set(m.breakpoints));
            files.add(file);
            this.send(Notifications.DebugBreakpointLines, { file, lines: [...m.breakpoints] });
        }
        for (const file of files) {
            const lines = this.breakpoints.get(file);
            if (lines?.size)
                this.send(Notifications.DebugBreakpoints, {
                    file,
                    breakpoints: Array.from(lines).map((line) => this.state(file, line)),
                });
        }
    }

    /** The debug.start request is answered: release held notifications. */
    release() {
        const s = this.session;
        if (!s) return;
        s.holding = false;
        const queued = s.queue.splice(0);
        queued.forEach(([m, p]) => this.emit(m, p));
    }

    /** The server saw the program start running. */
    programStarted() {
        if (this.session) this.session.started = true;
    }

    /** The run ended (after the traceback grace period): `error` if it printed a traceback. */
    runEnded(error: boolean) {
        if (this.session?.started) this.end(error ? 'error' : 'finished');
    }

    /** debug.start failed before the program ran: clean up without notifications. */
    abort() {
        const s = this.session;
        if (!s) return;
        this.end('stopped', true);
    }

    /** Ends the session (first reason wins); sends debug.terminated. */
    end(reason: DebugTerminateReason, silent = false) {
        const s = this.session;
        if (!s) return;
        this.session = undefined;
        debugInstrumentation.allLines = false;
        if (DebugTunnel._runtime === s.runtime) DebugTunnel._runtime = undefined;
        DebugTunnel._state_isTrapped = false;
        s.runtime.endSession();
        const flags = { ...((settings.get(FEATURE_FLAGS_KEY) ?? {}) as Record<string, boolean>) };
        if (s.flagBefore === undefined) delete flags[DEBUG_FLAG];
        else flags[DEBUG_FLAG] = s.flagBefore;
        settings.set(FEATURE_FLAGS_KEY, !s.hadFlags && Object.keys(flags).length === 0 ? undefined : flags);
        if (s.mock) s.mock.pybricksDebug = false;
        this.eligible = new Map();
        if (silent) {
            s.queue.length = 0;
            return;
        }
        this.sendFor(s, Notifications.DebugTerminated, { sessionId: s.id, reason });
        if (s.holding) this.releaseQueued(s); // ended before the start response: nothing else will release
    }

    // ------------------------------------------------------------ internals

    private releaseQueued(s: Session) {
        s.holding = false;
        s.queue.splice(0).forEach(([m, p]) => this.emit(m, p));
    }

    private send(method: string, params: Record<string, unknown>) {
        if (this.session) this.sendFor(this.session, method, params);
    }

    private sendFor(s: Session, method: string, params: Record<string, unknown>) {
        if (s.holding) s.queue.push([method, params]);
        else this.emit(method, params);
    }

    private resolveFile(filename: string, line: number): string {
        const s = this.session;
        const mods = Array.from(compiledModules.values()).filter((m) => m.usercode && m.filename === filename);
        // the hub reports base names only: prefer the module that has this line instrumented / requested
        const pick =
            mods.find((m) => m.breakpoints?.includes(line) && this.breakpoints.get(path.resolve(m.uri.fsPath))?.has(line)) ??
            mods.find((m) => m.breakpoints?.includes(line)) ??
            mods[0];
        if (pick) return path.resolve(pick.uri.fsPath);
        return s ? path.join(path.dirname(s.mainFile), filename) : filename;
    }

    private onStopped(reason: DebugStopReason, file: string, line: number) {
        const s = this.session;
        if (!s) return;
        if (reason === 'breakpoint' && !this.eligible.get(file)?.has(line)) {
            // cannot happen with all-lines instrumentation; keep the IDE's marker honest anyway
            log('debug', `debug: stopped at non-eligible ${file}:${line}`);
        }
        const variables = s.runtime.getLocalVariables().map((v) => this.variable(v));
        this.sendFor(s, Notifications.DebugStopped, { sessionId: s.id, reason, file, line, variables });
    }

    private fmt(): PybricksTunnelDebugSession {
        return (this.formatter ??= new PybricksTunnelDebugSession(fileAccessor));
    }

    /** Display text from upstream's convertFromRuntime, `type` from the value. */
    private variable(v: RuntimeVariable): DebugVariable {
        const value: IRuntimeVariableType = v.value;
        if (Array.isArray(value))
            return { name: v.name, value: 'Object', type: 'object', children: value.map((c) => this.variable(c)) };
        // eslint-disable-next-line @typescript-eslint/dot-notation
        const dap = this.fmt()['convertFromRuntime'](v);
        const type =
            value === null
                ? 'NoneType'
                : typeof value === 'number'
                ? Number.isInteger(value)
                    ? 'int'
                    : 'float'
                : typeof value === 'boolean'
                ? 'bool'
                : 'str';
        return { name: v.name, value: dap.value, type };
    }
}
