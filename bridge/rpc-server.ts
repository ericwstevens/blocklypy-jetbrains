// JetBrains port: the bridge's JSON-RPC server (docs/rpc-protocol.md).
//
// Transport-agnostic: startBridgeServer(input, output, …) works on process
// stdio (bridge/main.ts) or on in-memory streams (Jest). It maps IDE requests
// onto the upstream ConnectionManager / run pipeline, upstream events onto
// notifications, and the vscode shim's UI calls (bridge/ui.ts) onto requests
// to the IDE.

import * as fs from 'fs';
import * as path from 'path';
import type { Readable, Writable } from 'stream';
import { DeviceMetadata } from '../src/communication';
import { BaseLayer } from '../src/communication/layers/base-layer';
import { StartMode } from '../src/communication/clients/base-client';
import { BuiltinProgramId } from '../src/pybricks/ble-pybricks-service/protocol';
import { ConnectionManager } from '../src/communication/connection-manager';
import { runOptions, runPhase1Async, runPhase2Async } from '../src/logic/run';
import { hasState, onStateChange, StateProp } from '../src/logic/state';
import { plotManager } from '../src/plot/plot';
import { HUBOS_SPIKE_SLOTS } from '../src/spike';
import { createTemplate, runAutodetect } from './autodetect';
import { DebugController } from './debug';
import { debugInstrumentation } from '../src/debug-tunnel/compile-helper';
import { analyzeImports, convertLegoFile } from './convert';
import { plotClear, plotExport, PlotExportParams, plotSnapshot } from './datalog';
import {
    deviceNotificationFields,
    setDeviceNotificationFilter,
    updateDeviceNotifications,
} from './device-notifications';
import { bridgeEvents, log } from './log';
import { logDebug } from './overrides/debug-channel';
import { RpcConnection, RpcError } from './rpc-connection';
import {
    AnalyzeImportsParams,
    AutodetectCreateTemplateParams,
    AutodetectResult,
    CancelProgressParams,
    ClientMethods,
    ClientNotifications,
    CompileAndRunParams,
    CompileAndRunResult,
    DebugSetBreakpointsParams,
    DebugSetVariableParams,
    DebugStartParams,
    DebugStartResult,
    ConnectParams,
    ConnectResult,
    ConnectionStateValue,
    ConvertParams,
    DeviceInfo,
    DeviceNotificationsFieldsResult,
    DeviceNotificationsSetFilterParams,
    ErrorCodes,
    ForwardedCommands,
    FsReadResult,
    InitializeParams,
    InputWriteParams,
    InitializeResult,
    InputBoxResult,
    MessageResult,
    Methods,
    Notifications,
    PROTOCOL_VERSION,
    ProgramMode,
    ProgramStateValue,
    QuickPickResult,
    ScanParams,
    ScanResult,
    SettingsUpdateParams,
    SlotsClearParams,
    SlotsListResult,
    SlotsMoveParams,
    StartParams,
} from './rpc-protocol';
import { settings } from './settings';
import { supportsRepl, supportsStdin, writeHubInput } from './stdin';
import { registerBridgeStateSagas } from './state-sagas';
import { setTracebackProgram } from './traceback';
import { cancelProgress, setUiHandlers } from './ui';
import {
    __clearDocumentSession,
    __setActiveDocument,
    __setDocumentSession,
    __setWorkspaceRoots,
    DocumentProvider,
} from './vscode-shim';

export interface BridgeServerOptions {
    version: string;
    /** connection layers to run with (called once, on initialize) */
    layers: () => (typeof BaseLayer)[];
    /** called once the bridge is done: input closed (after hub cleanup) or after shutdown */
    onExit: (code: number) => void;
    /** force onExit this long after `shutdown` if the input stays open (default 3000 ms) */
    shutdownExitDelayMs?: number;
    /** deviceLost polling interval (default 3000 ms) */
    deviceLostPollMs?: number;
    /** fs.read request timeout (default 10000 ms) */
    fsReadTimeoutMs?: number;
}

/** Methods with a real implementation in this build (others answer NotImplemented). */
export const IMPLEMENTED_METHODS: string[] = [
    Methods.Initialize,
    Methods.Shutdown,
    Methods.Ping,
    Methods.Scan,
    Methods.Connect,
    Methods.Disconnect,
    Methods.CompileAndRun,
    Methods.Start,
    Methods.Stop,
    Methods.SlotsList,
    Methods.SlotsMove,
    Methods.SlotsClear,
    Methods.ReplOpen,
    Methods.ReplWrite,
    Methods.ReplClose,
    Methods.StdinWrite,
    Methods.SettingsUpdate,
    Methods.Convert,
    Methods.AnalyzeImports,
    Methods.Autodetect,
    Methods.AutodetectCreateTemplate,
    Methods.PlotGet,
    Methods.PlotClear,
    Methods.PlotExport,
    Methods.DeviceNotificationsFields,
    Methods.DeviceNotificationsSetFilter,
    Methods.DebugStart,
    Methods.DebugSetBreakpoints,
    Methods.DebugContinue,
    Methods.DebugStep,
    Methods.DebugPause,
    Methods.DebugSetVariable,
    Methods.DebugStop,
];

/** setting whose change re-arms device notifications (upstream HubOS client's Config.onChanged) */
const FEATURE_FLAGS_KEY = 'blocklypy-vscode.feature-flags';

const isPlainObject = (v: unknown): v is Record<string, unknown> =>
    typeof v === 'object' && v !== null && !Array.isArray(v);

const DEVICE_FOUND_THROTTLE_MS = 2000;
const DISCONNECT_TIMEOUT_MS = 5000;
const LAYERS_READY_TIMEOUT_MS = 15000;
/** wait this long after the program stops for a traceback's diagnostic before finished/error */
const RUN_END_GRACE_MS = 150;
/** repl.open waits this long for the hub to report the REPL running */
const REPL_START_TIMEOUT_MS = 5000;

type HubDiagnostic = { filename: string; hubName?: string; line: number; message: string };

const sleep = (ms: number) => new Promise<void>((r) => setTimeout(r, ms));
/** Wait for p, but at most ms (the timer does not outlive the race). */
async function settleWithin(p: Promise<unknown>, ms: number) {
    let timer: NodeJS.Timeout | undefined;
    try {
        await Promise.race([p, new Promise<void>((r) => (timer = setTimeout(r, ms)))]);
    } finally {
        clearTimeout(timer);
    }
}
const errMessage = (e: unknown) => (e instanceof Error ? e.message : String(e));

function layerKindLabel(kind: string | undefined) {
    return (kind ?? 'unknown').replace(/-layer$/, '');
}

export function deviceInfo(m: DeviceMetadata, layer?: BaseLayer): DeviceInfo {
    const l = layer ?? ConnectionManager.getLayerForDevice(m);
    return {
        deviceId: m.id,
        name: m.name ?? '',
        deviceType: m.deviceType,
        os: m.deviceType.split('-')[0],
        rssi: m.rssi ?? null,
        layer: layerKindLabel(l?.descriptor.kind),
    };
}

export class BridgeServer {
    readonly conn: RpcConnection;
    private initialized = false;
    private shuttingDown = false;
    private exited = false;
    private stack: Promise<void> | undefined;
    private layerNames: string[] = [];
    private readonly known = new Map<string, { info: DeviceInfo; sentAt: number }>();
    private readonly cleanups: (() => void)[] = [];
    private stdoutSub: { dispose(): unknown } | undefined;
    private connection: { state: ConnectionStateValue; device: DeviceInfo | null } = {
        state: 'disconnected',
        device: null,
    };
    private running = false;
    private runBusy = false;
    private readonly debugger = new DebugController((method, params) => this.notify(method, params));
    /** what the current (or last) run is: set when it starts running */
    private runMode: ProgramMode = 'program';
    /** repl.open sent the start command; the next "running" is the REPL */
    private replPending = false;
    /** serialises stdin writes so chunks of concurrent requests do not interleave */
    private inputQueue: Promise<unknown> = Promise.resolve();
    /** last traceback diagnostic of the current run (→ programState "error") */
    private runError: HubDiagnostic | undefined;
    private pendingEnd: NodeJS.Timeout | undefined;
    /** per deviceId: what this bridge session knows about HubOS slots */
    private readonly slotTables = new Map<string, Map<number, { name: string; size: number }>>();
    private scanTimer: NodeJS.Timeout | undefined;
    private lostTimer: NodeJS.Timeout | undefined;
    private cleanupPromise: Promise<void> | undefined;
    /** forwarded commands raised in the current tick (coalesced into one notification each) */
    private readonly pendingCommands = new Set<string>();
    /** >0 while deviceNotifications.setFilter runs: its own re-arm must not re-prompt */
    private suppressCommands = 0;

    constructor(
        input: Readable,
        output: Writable,
        private readonly opts: BridgeServerOptions,
    ) {
        this.conn = new RpcConnection(input, output);
        this.installUi();
        this.registerMethods();
        this.conn.onNotification(ClientNotifications.CancelProgress, (p: CancelProgressParams) => {
            if (!cancelProgress(p.progressId)) log('debug', `cancelProgress: ${p.progressId} not running`);
        });
        this.conn.onClose((reason) => {
            log('info', `rpc: ${reason}; shutting down`);
            void this.cleanup().finally(() => this.exit(0));
        });
    }

    // ------------------------------------------------------------ outgoing

    private get deviceId(): string | null {
        return ConnectionManager.client?.id ?? this.connection.device?.deviceId ?? null;
    }

    private notify(method: string, params: Record<string, unknown>) {
        this.conn.notify(method, { deviceId: this.deviceId, ...params });
    }

    private installUi() {
        const ask = async <R>(method: string, params: unknown): Promise<R | undefined> => {
            try {
                return await this.conn.request<R>(method, params);
            } catch (e) {
                log('warn', `${method} failed:`, errMessage(e));
                return undefined;
            }
        };
        setUiHandlers({
            showMessage: async (level, message, items, modal) =>
                (await ask<MessageResult>(ClientMethods.Message, { level, message, modal, items }))
                    ?.choice ?? undefined,
            showQuickPick: async (items, options) => {
                const list = items.map((i) => {
                    if (typeof i === 'string') return { label: i };
                    const { label, description, detail } = i as {
                        label: string;
                        description?: string;
                        detail?: string;
                    };
                    return { label, description, detail };
                });
                const r = await ask<QuickPickResult>(ClientMethods.QuickPick, {
                    title: options?.title,
                    placeHolder: options?.placeHolder,
                    items: list,
                });
                const idx = r?.index;
                return typeof idx === 'number' && idx >= 0 && idx < list.length ? idx : undefined;
            },
            showInputBox: async (options) =>
                (await ask<InputBoxResult>(ClientMethods.InputBox, options))?.value ?? undefined,
            progress: (id, event, data) => {
                const kind = event === 'start' ? 'begin' : event;
                this.notify(Notifications.Progress, { progressId: id, kind, ...data });
            },
            saveAll: async () => {
                await ask(ClientMethods.SaveAll, {});
            },
        });
    }

    private readonly fsRead: DocumentProvider = async (fsPath) => {
        const r = await this.conn.request<FsReadResult>(
            ClientMethods.FsRead,
            { path: fsPath },
            this.opts.fsReadTimeoutMs ?? 10000,
        );
        return typeof r?.text === 'string' ? r.text : undefined;
    };

    // ------------------------------------------------------------ upstream events → notifications

    private wireEvents() {
        const on = (event: string, fn: (...a: any[]) => void) => { // eslint-disable-line @typescript-eslint/no-explicit-any
            bridgeEvents.on(event, fn);
            this.cleanups.push(() => bridgeEvents.off(event, fn));
        };
        on('log', (message: string, file?: string, line?: number) =>
            this.notify(Notifications.Log, { message, file, line }),
        );
        on('diagnostic', (d?: HubDiagnostic) => {
            if (d && (this.running || this.pendingEnd)) this.runError = d;
            this.notify(Notifications.Diagnostic, {
                diagnostic: d ? { file: d.filename, line: d.line, message: d.message } : null,
            });
        });
        on('status', (s: Record<string, unknown>) => this.notify(Notifications.Status, s));
        on('refresh', (r?: { doCheckForStaleDevices?: boolean; statusOnly?: boolean }) => {
            this.notify(Notifications.Refresh, {
                staleCheck: !!r?.doCheckForStaleDevices,
                statusOnly: !!r?.statusOnly,
            });
            this.checkLostDevices();
        });
        on('command', (command: string) => this.forwardCommand(command));
        // 'hubOutput' duplicates client.onStdout and 'message' duplicates ui.message: not forwarded

        const subs = [
            onStateChange((e) => this.handleState(e.prop, e.value)),
            ConnectionManager.onDeviceChange((e) => this.handleDevice(e.metadata, e.layer)),
            plotManager.onPlotStarted.event(({ columns, rows }) =>
                this.notify(Notifications.Plot, { kind: 'start', columns, rows }),
            ),
            plotManager.onPlotData.event((row) => this.notify(Notifications.Plot, { kind: 'data', row })),
        ];
        this.cleanups.push(() => subs.forEach((s) => s.dispose()));

        this.lostTimer = setInterval(() => this.checkLostDevices(), this.opts.deviceLostPollMs ?? 3000);
        this.lostTimer.unref?.();
    }

    /**
     * Upstream vscode.commands.executeCommand(<forwarded id>) → `command` notification.
     * Upstream often raises the same command twice in one go (the device-notification
     * hook and the HubOS client both prompt), so repeats within a tick are merged.
     */
    private forwardCommand(command: string) {
        if (!Object.values(ForwardedCommands).includes(command)) return;
        if (this.suppressCommands > 0) {
            log('debug', `command ${command} suppressed (setFilter in progress)`);
            return;
        }
        if (this.pendingCommands.has(command)) return;
        this.pendingCommands.add(command);
        setImmediate(() => {
            this.pendingCommands.delete(command);
            if (!this.shuttingDown) this.notify(Notifications.Command, { command });
        });
    }

    private handleDevice(m: DeviceMetadata, layer: BaseLayer) {
        const info = deviceInfo(m, layer);
        const prev = this.known.get(info.deviceId);
        const now = Date.now();
        const changed =
            !prev ||
            prev.info.name !== info.name ||
            (prev.info.rssi !== info.rssi && now - prev.sentAt >= DEVICE_FOUND_THROTTLE_MS);
        if (!changed) return;
        this.known.set(info.deviceId, { info, sentAt: now });
        this.conn.notify(Notifications.DeviceFound, { deviceId: info.deviceId, device: info });
    }

    private checkLostDevices() {
        if (!this.stack || this.known.size === 0) return;
        const present = new Set(ConnectionManager.allDevices.map((d) => d.id));
        const connectedId = ConnectionManager.client?.connected ? ConnectionManager.client.id : undefined;
        for (const id of Array.from(this.known.keys())) {
            if (present.has(id) || id === connectedId) continue;
            this.known.delete(id);
            this.conn.notify(Notifications.DeviceLost, { deviceId: id });
        }
    }

    private setConnection(state: ConnectionStateValue) {
        const client = ConnectionManager.client;
        const device =
            client?.metadata && state !== 'disconnected'
                ? deviceInfo(client.metadata, client.parent)
                : this.connection.device;
        if (state === this.connection.state && device?.deviceId === this.connection.device?.deviceId) return;
        this.connection = { state, device };
        this.conn.notify(Notifications.ConnectionState, {
            deviceId: device?.deviceId ?? null,
            state,
            device,
        });
        if (state === 'connected' && client) {
            this.stdoutSub?.dispose();
            this.stdoutSub = client.onStdout((text) => this.notify(Notifications.Stdout, { text }));
        }
        if (state === 'disconnected') {
            this.stdoutSub?.dispose();
            this.stdoutSub = undefined;
        }
    }

    private programState(state: ProgramStateValue, extra: Record<string, unknown> = {}, mode: ProgramMode = 'program') {
        this.notify(Notifications.ProgramState, { state, mode, ...extra });
    }

    private handleState(prop: StateProp, value: boolean) {
        switch (prop) {
            case StateProp.Scanning:
                this.conn.notify(Notifications.ScanState, { deviceId: null, scanning: value });
                break;
            case StateProp.Connecting:
                if (value) this.setConnection('connecting');
                else if (!hasState(StateProp.Connected) && this.connection.state === 'connecting')
                    this.setConnection('disconnected');
                break;
            case StateProp.Connected:
                this.setConnection(value ? 'connected' : 'disconnected');
                if (!value) this.debugger.end('disconnected');
                break;
            case StateProp.Compiling:
                if (value) this.programState('compiling');
                break;
            case StateProp.Uploading:
                if (value) this.programState('uploading');
                break;
            case StateProp.Running:
                if (value && !this.running) {
                    this.flushRunEnd();
                    this.runError = undefined;
                    const repl = this.replPending || ConnectionManager.client?.slot === BuiltinProgramId.REPL;
                    this.replPending = false;
                    this.runMode = repl ? 'repl' : 'program';
                    this.programState('running', {}, this.runMode);
                    if (!repl) this.debugger.programStarted();
                }
                if (!value && this.running) {
                    // the traceback's diagnostic is emitted on a timer after its last line
                    clearTimeout(this.pendingEnd);
                    this.pendingEnd = setTimeout(() => this.flushRunEnd(), RUN_END_GRACE_MS);
                }
                this.running = value;
                break;
            default:
                break;
        }
    }

    /** running → not running: "error" if the run printed a traceback, else "finished". */
    private flushRunEnd() {
        if (!this.pendingEnd) return;
        clearTimeout(this.pendingEnd);
        this.pendingEnd = undefined;
        const e = this.runError;
        const mode = this.runMode;
        this.runError = undefined;
        this.runMode = 'program';
        // a traceback typed into the REPL does not end the REPL
        if (e && mode === 'program')
            this.programState('error', { file: e.filename, line: e.line, message: e.message }, mode);
        else this.programState('finished', {}, mode);
        if (mode === 'program') this.debugger.runEnded(!!e);
    }

    // ------------------------------------------------------------ lifecycle

    private startStack() {
        const layers = this.opts.layers();
        this.layerNames = layers.map((l) => layerKindLabel(l.descriptor.kind ?? l.descriptor.id));
        registerBridgeStateSagas();
        this.wireEvents();
        // start after the initialize response is written, so it is the IDE's first message
        this.stack = new Promise<void>((resolve) => setImmediate(resolve))
            .then(() => ConnectionManager.initialize(layers))
            .catch((e: unknown) => log('warn', 'ConnectionManager.initialize:', e));
    }

    /** Resolves once the layers have initialized (not waiting for upstream auto-connect). */
    private async layersReady() {
        if (!this.stack) throw new RpcError(ErrorCodes.NotInitialized, 'call initialize first');
        let settled = false;
        void this.stack.finally(() => (settled = true));
        const deadline = Date.now() + LAYERS_READY_TIMEOUT_MS;
        const count = () => ConnectionManager.getLayers(true).length + ConnectionManager.getLayers(false).length;
        while (!settled && count() === 0 && Date.now() < deadline) await sleep(50);
    }

    private cleanup(): Promise<void> {
        this.cleanupPromise ??= (async () => {
            clearTimeout(this.scanTimer);
            clearInterval(this.lostTimer);
            this.flushRunEnd();
            if (this.stack) {
                try {
                    ConnectionManager.stopScanning();
                } catch (e) {
                    log('debug', 'stopScanning:', e);
                }
                try {
                    await settleWithin(ConnectionManager.disconnect(), DISCONNECT_TIMEOUT_MS);
                } catch (e) {
                    log('debug', 'disconnect:', e);
                }
                try {
                    ConnectionManager.finalize();
                } catch (e) {
                    log('debug', 'finalize:', e);
                }
            }
            this.stdoutSub?.dispose();
            this.cleanups.splice(0).forEach((c) => c());
        })();
        return this.cleanupPromise;
    }

    /** Stop without a `shutdown` request (signal, parent gone): clean up, then onExit(0). Idempotent. */
    terminate(reason: string) {
        this.shuttingDown = true;
        log('info', `terminate: ${reason}`);
        void this.cleanup().finally(() => this.exit(0));
    }

    private exit(code: number) {
        if (this.exited) return;
        this.exited = true;
        this.opts.onExit(code);
    }

    // ------------------------------------------------------------ methods

    private registerMethods() {
        const handle = (method: string, fn: (p: any) => unknown, needsInit = true) => { // eslint-disable-line @typescript-eslint/no-explicit-any
            this.conn.onRequest(method, async (params) => {
                if (this.shuttingDown && method !== Methods.Shutdown && method !== Methods.Ping)
                    throw new RpcError(ErrorCodes.InvalidRequest, 'bridge is shutting down');
                if (needsInit && !this.initialized)
                    throw new RpcError(ErrorCodes.NotInitialized, 'call initialize first');
                return fn(params);
            });
        };
        const notImplemented = (method: string) =>
            handle(method, () => {
                throw new RpcError(ErrorCodes.NotImplemented, `${method} is not implemented yet`);
            });

        handle(Methods.Initialize, (p: InitializeParams) => this.initialize(p), false);
        handle(Methods.Ping, () => ({ pong: true, time: Date.now() }), false);
        handle(Methods.Shutdown, () => this.shutdown(), false);
        handle(Methods.Scan, (p: ScanParams) => this.scan(p));
        handle(Methods.Connect, (p: ConnectParams) => this.connect(p));
        handle(Methods.Disconnect, () => this.disconnect());
        handle(Methods.CompileAndRun, (p: CompileAndRunParams) => this.compileAndRun(p));
        handle(Methods.Start, (p: StartParams) => this.start(p));
        handle(Methods.Stop, () => this.stop());
        handle(Methods.SlotsList, () => this.slotsList());
        handle(Methods.SlotsMove, (p: SlotsMoveParams) => this.slotsMove(p));
        handle(Methods.SlotsClear, (p: SlotsClearParams) => this.slotsClear(p));
        handle(Methods.ReplOpen, () => this.replOpen());
        handle(Methods.ReplWrite, (p: InputWriteParams) => this.writeInput(p, true));
        handle(Methods.ReplClose, () => this.replClose());
        handle(Methods.StdinWrite, (p: InputWriteParams) => this.writeInput(p, false));
        handle(Methods.Convert, (p: ConvertParams) => convertLegoFile(p));
        handle(Methods.AnalyzeImports, (p: AnalyzeImportsParams) => analyzeImports(p, this.fsRead));
        handle(Methods.Autodetect, () => this.autodetect());
        handle(Methods.AutodetectCreateTemplate, (p: AutodetectCreateTemplateParams) => this.createTemplate(p));
        handle(Methods.PlotGet, () => plotSnapshot());
        handle(Methods.PlotClear, async () => {
            await plotClear();
            return {};
        });
        handle(Methods.PlotExport, (p: PlotExportParams) => this.plotExport(p));
        handle(Methods.DeviceNotificationsFields, () => this.deviceNotificationsFields());
        handle(Methods.DeviceNotificationsSetFilter, (p: DeviceNotificationsSetFilterParams) =>
            this.deviceNotificationsSetFilter(p),
        );
        handle(Methods.DebugStart, (p: DebugStartParams) => this.debugStart(p));
        handle(Methods.DebugSetBreakpoints, (p: DebugSetBreakpointsParams) =>
            this.debugger.setBreakpoints(p?.file, p?.lines),
        );
        handle(Methods.DebugContinue, () => this.debugger.resume(false));
        handle(Methods.DebugStep, () => this.debugger.resume(true));
        handle(Methods.DebugPause, () => this.debugger.pause());
        handle(Methods.DebugSetVariable, (p: DebugSetVariableParams) => this.debugger.setVariable(p?.name, p?.value));
        handle(Methods.DebugStop, () => this.debugger.stop());
        handle(Methods.SettingsUpdate, async (p: SettingsUpdateParams) => {
            const flagsBefore = JSON.stringify(settings.get(FEATURE_FLAGS_KEY));
            this.applySettings(p?.settings);
            // upstream re-arms device notifications when the feature flags change
            // (HubOS client's Config.onChanged; Config.handleUpdate is not wired in the bridge)
            if (JSON.stringify(settings.get(FEATURE_FLAGS_KEY)) !== flagsBefore && ConnectionManager.client?.connected)
                await updateDeviceNotifications().catch((e: unknown) =>
                    log('warn', 'updateDeviceNotifications:', errMessage(e)),
                );
            return {};
        });
        for (const m of Object.values(Methods)) {
            if (!IMPLEMENTED_METHODS.includes(m)) notImplemented(m);
        }
    }

    private applySettings(values: Record<string, unknown> | undefined) {
        if (values === undefined) return;
        if (typeof values !== 'object' || values === null)
            throw new RpcError(ErrorCodes.InvalidParams, 'settings must be an object');
        for (const [k, v] of Object.entries(values)) {
            const def = settings.getDefault(k);
            // null resets to the package.json default
            if (v === null) settings.set(k, def === undefined ? undefined : structuredClone(def));
            // object settings (feature-flags) merge over their default, as VS Code's get() does
            else if (isPlainObject(v) && isPlainObject(def)) settings.set(k, { ...structuredClone(def), ...v });
            else settings.set(k, v);
        }
    }

    private initialize(p: InitializeParams): InitializeResult {
        if (this.initialized) throw new RpcError(ErrorCodes.InvalidRequest, 'already initialized');
        if (p?.protocolVersion !== PROTOCOL_VERSION)
            throw new RpcError(
                ErrorCodes.InvalidParams,
                `unsupported protocolVersion ${String(p?.protocolVersion)} (bridge speaks ${PROTOCOL_VERSION})`,
                { protocolVersion: PROTOCOL_VERSION },
            );
        __setWorkspaceRoots(p.workspaceRoots);
        this.applySettings(p.settings);
        log('info', `initialize from ${p.clientInfo?.name ?? 'client'} ${p.clientInfo?.version ?? ''}`);
        this.initialized = true;
        this.startStack();
        return {
            protocolVersion: PROTOCOL_VERSION,
            bridgeVersion: this.opts.version,
            capabilities: { methods: [...IMPLEMENTED_METHODS], layers: this.layerNames },
        };
    }

    private async shutdown() {
        this.shuttingDown = true;
        await this.cleanup();
        const t = setTimeout(() => this.exit(0), this.opts.shutdownExitDelayMs ?? 3000);
        this.conn.onClose(() => clearTimeout(t));
        return {};
    }

    private devices(): DeviceInfo[] {
        return ConnectionManager.allDevices.map((d) => deviceInfo(d.metadata));
    }

    private async scan(p: ScanParams | undefined): Promise<ScanResult> {
        const action = p?.action;
        if (action !== undefined && action !== 'start' && action !== 'stop')
            throw new RpcError(ErrorCodes.InvalidParams, `bad scan action ${String(action)}`);
        await this.layersReady();
        // no action: snapshot only, scanning is left as it is
        if (action === 'stop') {
            clearTimeout(this.scanTimer);
            ConnectionManager.stopScanning();
        } else if (action === 'start') {
            clearTimeout(this.scanTimer);
            await ConnectionManager.startScanning();
            if (p?.timeoutMs !== undefined && p.timeoutMs > 0)
                this.scanTimer = setTimeout(() => ConnectionManager.stopScanning(), p.timeoutMs);
        }
        return { scanning: hasState(StateProp.Scanning), devices: this.devices() };
    }

    private async findDevice(deviceId: string, timeoutMs: number): Promise<DeviceMetadata | undefined> {
        const now = ConnectionManager.allDevices.find((d) => d.id === deviceId);
        if (now) return now.metadata;
        return new Promise((resolve) => {
            const timer = setTimeout(() => {
                sub.dispose();
                resolve(undefined);
            }, timeoutMs);
            const sub = ConnectionManager.onDeviceChange((e) => {
                if (e.metadata.id !== deviceId) return;
                clearTimeout(timer);
                sub.dispose();
                resolve(e.metadata);
            });
        });
    }

    private connectResult(): ConnectResult {
        const client = ConnectionManager.client!;
        return {
            device: deviceInfo(client.metadata!, client.parent),
            info: client.descriptionKVP,
        };
    }

    private async connect(p: ConnectParams): Promise<ConnectResult> {
        if (!p?.deviceId) throw new RpcError(ErrorCodes.InvalidParams, 'deviceId is required');
        await this.layersReady();
        const current = ConnectionManager.client;
        if (current?.connected && current.id === p.deviceId) return this.connectResult();

        const meta = await this.findDevice(p.deviceId, p.timeoutMs ?? 10000);
        if (!meta) throw new RpcError(ErrorCodes.HubNotFound, `hub not found: ${p.deviceId}`);
        if (current?.connected) await this.disconnect();

        // ConnectionManager.connect reports failures through showWarning, not by throwing
        const warnings: string[] = [];
        const onMessage = (m: { level: string; message: string }) => {
            if (m.level !== 'info') warnings.push(m.message);
        };
        bridgeEvents.on('message', onMessage);
        try {
            await ConnectionManager.connect(meta.id, meta.deviceType);
        } catch (e) {
            if (/busy/i.test(errMessage(e))) throw new RpcError(ErrorCodes.Busy, errMessage(e));
            throw new RpcError(ErrorCodes.ConnectFailed, errMessage(e));
        } finally {
            bridgeEvents.off('message', onMessage);
        }
        const client = ConnectionManager.client;
        if (!client?.connected || client.id !== meta.id)
            throw new RpcError(
                ErrorCodes.ConnectFailed,
                warnings.at(-1) ?? `could not connect to ${meta.id}`,
            );
        return this.connectResult();
    }

    private async disconnect() {
        await this.layersReady();
        try {
            await ConnectionManager.disconnect();
        } catch (e) {
            throw new RpcError(ErrorCodes.Busy, errMessage(e));
        }
        return {};
    }

    private requireClient() {
        const client = ConnectionManager.client;
        if (!client?.connected || !hasState(StateProp.Connected))
            throw new RpcError(ErrorCodes.NotConnected, 'no hub connected');
        return client;
    }

    private async compileAndRun(p: CompileAndRunParams): Promise<CompileAndRunResult> {
        if (this.debugger.active) throw new RpcError(ErrorCodes.Busy, 'a debug session is active');
        return this.runProgram(p);
    }

    /** debug.start: the compileAndRun pipeline with the debug tunnel (docs/rpc-protocol.md). */
    private async debugStart(p: DebugStartParams): Promise<DebugStartResult> {
        if (!p?.file || typeof p.file !== 'string')
            throw new RpcError(ErrorCodes.InvalidParams, 'file is required');
        if (p.breakpoints !== undefined && !Array.isArray(p.breakpoints))
            throw new RpcError(ErrorCodes.InvalidParams, 'breakpoints must be an array');
        const client = this.requireClient();
        if (this.debugger.active || this.runBusy || this.replPending)
            throw new RpcError(ErrorCodes.Busy, 'a run or debug session is already in progress');
        const sessionId = this.debugger.begin(client, path.resolve(p.file), p);
        try {
            await this.runProgram(p, true);
        } catch (e) {
            this.debugger.abort();
            throw e;
        }
        // the response is written before the held debug.* notifications are released
        setImmediate(() => this.debugger.release());
        return { sessionId };
    }

    private async runProgram(p: CompileAndRunParams, debug = false): Promise<CompileAndRunResult> {
        if (!p?.file || typeof p.file !== 'string')
            throw new RpcError(ErrorCodes.InvalidParams, 'file is required');
        if (p.documents !== undefined && !Array.isArray(p.documents))
            throw new RpcError(ErrorCodes.InvalidParams, 'documents must be an array');
        const client = this.requireClient();
        if (this.runBusy) throw new RpcError(ErrorCodes.Busy, 'a compileAndRun is already in progress');
        this.runBusy = true;

        const file = path.resolve(p.file);
        const documents = (p.documents ?? []).map((d) => ({ fsPath: path.resolve(d.path), content: d.text }));
        // `documents` given → the IDE sent every unsaved buffer; otherwise ask per file (fs.read)
        const provider = p.documents === undefined ? this.fsRead : undefined;
        __setDocumentSession(documents, provider);
        try {
            let content = documents.find((d) => d.fsPath === file)?.content;
            if (content === undefined && provider) content = await provider(file).catch(() => undefined);
            if (content === undefined) {
                try {
                    content = await fs.promises.readFile(file, 'utf8');
                } catch (e) {
                    throw new RpcError(ErrorCodes.FileNotFound, `cannot read ${file}: ${errMessage(e)}`);
                }
            }
            __setActiveDocument({ fsPath: file, content, languageId: 'python' });
            setTracebackProgram(file);

            const args: runOptions = { noDebug: !debug, slot: p.slot };
            try {
                await runPhase1Async(args);
            } catch (e) {
                this.failRun(file, e);
                throw new RpcError(ErrorCodes.CompileError, errMessage(e), { file });
            } finally {
                debugInstrumentation.allLines = false;
            }
            if (debug) this.debugger.afterCompile();
            try {
                await runPhase2Async(args);
            } catch (e) {
                this.failRun(file, e);
                throw new RpcError(ErrorCodes.RunError, errMessage(e), { file });
            }
            if (client.isHubOS && args.slot !== undefined && client.id)
                this.slotTable(client.id).set(args.slot, {
                    name: path.basename(file),
                    size: args.data?.byteLength ?? 0,
                });
            return {
                deviceId: client.id ?? '',
                file,
                filename: args.filename ?? path.basename(file),
                slot: args.slot ?? null,
                size: args.data?.byteLength ?? 0,
            };
        } finally {
            __clearDocumentSession();
            this.runBusy = false;
        }
    }

    private failRun(file: string, e: unknown) {
        const message = errMessage(e);
        this.notify(Notifications.Stderr, { text: `${message}\n` });
        this.programState('error', { file, message });
    }

    private async start(p: StartParams) {
        await this.requireClient().action_start(p?.slot);
        return {};
    }

    private async stop() {
        await this.requireClient().action_stop();
        return {};
    }

    // ------------------------------------------------------------ REPL and stdin
    // Upstream Commands.StartREPL (src/extension/commands.ts) and stdin-helper.ts
    // (onTerminalUserInput → client.sendTerminalUserInputAsync), minus the VS Code
    // terminal. Output arrives through the normal stdout notifications.

    private async replOpen() {
        const client = this.requireClient();
        if (!supportsRepl(client))
            throw new RpcError(ErrorCodes.NotSupported, `${client.deviceType} hub does not support the REPL`);
        if (this.running || this.runBusy || this.replPending)
            throw new RpcError(ErrorCodes.Busy, `a ${this.running ? this.runMode : 'program'} is already running`);
        this.replPending = true;
        try {
            await client.action_start(StartMode.REPL);
            const deadline = Date.now() + REPL_START_TIMEOUT_MS;
            while (!this.running && Date.now() < deadline && client.connected) await sleep(20);
            if (!this.running) throw new Error('hub did not start the REPL');
        } catch (e) {
            this.replPending = false;
            if (!client.connected) throw new RpcError(ErrorCodes.NotConnected, 'no hub connected');
            throw new RpcError(ErrorCodes.RunError, errMessage(e));
        }
        return {};
    }

    private async replClose() {
        const client = this.requireClient();
        // idempotent: nothing to do unless the REPL is running (never stops a user program)
        if (this.running && this.runMode === 'repl') await client.action_stop();
        return {};
    }

    private async writeInput(p: InputWriteParams | undefined, repl: boolean) {
        if (typeof p?.text !== 'string') throw new RpcError(ErrorCodes.InvalidParams, 'text must be a string');
        const client = this.requireClient();
        if (!supportsStdin(client))
            throw new RpcError(ErrorCodes.NotSupported, `${client.deviceType} hubs have no stdin`);
        if (!this.running || (repl && this.runMode !== 'repl'))
            throw new RpcError(ErrorCodes.NotRunning, repl ? 'the REPL is not running' : 'no program is running');
        const text = p.text;
        const write = this.inputQueue.then(() => writeHubInput(client, text));
        this.inputQueue = write.catch(() => undefined);
        try {
            await write;
        } catch (e) {
            if (!client.connected) throw new RpcError(ErrorCodes.NotConnected, 'no hub connected');
            throw new RpcError(ErrorCodes.RunError, errMessage(e));
        }
        return {};
    }

    // ------------------------------------------------------------ device notifications
    // Upstream PromptDeviceNotificationPlotFilter without its multi-select QuickPick:
    // the IDE asks (on `command` promptDeviceNotificationPlotFilter or a user action).

    private deviceNotificationsFields(): DeviceNotificationsFieldsResult {
        this.requireClient();
        return deviceNotificationFields();
    }

    private async deviceNotificationsSetFilter(p: DeviceNotificationsSetFilterParams | undefined) {
        if (typeof p?.filter !== 'string') throw new RpcError(ErrorCodes.InvalidParams, 'filter must be a string');
        this.suppressCommands++;
        try {
            await setDeviceNotificationFilter(p.filter);
        } finally {
            this.suppressCommands--;
        }
        return {};
    }

    // ------------------------------------------------------------ datalog and autodetect

    private async plotExport(p: PlotExportParams | undefined) {
        if (p?.path !== undefined && typeof p.path !== 'string')
            throw new RpcError(ErrorCodes.InvalidParams, 'path must be a string');
        if (p?.folder !== undefined && typeof p.folder !== 'string')
            throw new RpcError(ErrorCodes.InvalidParams, 'folder must be a string');
        try {
            return await plotExport(p, (e) => this.notify(Notifications.DatalogFile, { ...e }));
        } catch (e) {
            throw new RpcError(ErrorCodes.InternalError, `cannot write datalog CSV: ${errMessage(e)}`);
        }
    }

    /** Upstream detection program in the REPL (read-only: PUPDevice(port).info() per port). */
    private async autodetect(): Promise<AutodetectResult> {
        await this.layersReady();
        const client = ConnectionManager.client;
        if (client?.connected && (this.running || this.runBusy || this.replPending))
            throw new RpcError(ErrorCodes.Busy, `a ${this.running ? this.runMode : 'program'} is running`);
        this.runBusy = true;
        try {
            return await runAutodetect();
        } finally {
            this.runBusy = false;
        }
    }

    private async createTemplate(p: AutodetectCreateTemplateParams | undefined) {
        try {
            return await createTemplate(p ?? {});
        } catch (e) {
            if (e instanceof TypeError) throw new RpcError(ErrorCodes.InvalidParams, e.message);
            const code = (e as NodeJS.ErrnoException)?.code;
            throw new RpcError(ErrorCodes.InternalError, `cannot write template${code ? ` (${code})` : ''}: ${errMessage(e)}`);
        }
    }

    // ------------------------------------------------------------ HubOS slots
    // Upstream src/commands/{clear-slots,move-slot}.ts minus their prompts (the
    // IDE asks and confirms). HubOS has no slot-listing message, so slots.list
    // reports what this bridge uploaded/moved/cleared in this session.

    private requireHubOS() {
        const client = this.requireClient();
        if (!client.isHubOS)
            throw new RpcError(ErrorCodes.NotSupported, `${client.deviceType} hubs have no program slots`);
        if (this.runBusy) throw new RpcError(ErrorCodes.Busy, 'a compileAndRun is in progress');
        return client;
    }

    private slotTable(deviceId: string) {
        let t = this.slotTables.get(deviceId);
        if (!t) this.slotTables.set(deviceId, (t = new Map()));
        return t;
    }

    private static checkSlot(v: unknown, name: string): number {
        if (typeof v !== 'number' || !Number.isInteger(v) || v < 0 || v >= HUBOS_SPIKE_SLOTS)
            throw new RpcError(ErrorCodes.InvalidParams, `${name} must be an integer 0..${HUBOS_SPIKE_SLOTS - 1}`);
        return v;
    }

    private slotsList(): SlotsListResult {
        const client = this.requireClient();
        if (!client.isHubOS)
            throw new RpcError(ErrorCodes.NotSupported, `${client.deviceType} hubs have no program slots`);
        const t = this.slotTable(client.id ?? '');
        return {
            slots: Array.from({ length: HUBOS_SPIKE_SLOTS }, (_, slot) => {
                const e = t.get(slot);
                return { slot, name: e?.name ?? null, size: e?.size ?? null, used: !!e };
            }),
        };
    }

    private async slotsMove(p: SlotsMoveParams | undefined) {
        const client = this.requireHubOS();
        const from = BridgeServer.checkSlot(p?.from, 'from');
        const to = BridgeServer.checkSlot(p?.to, 'to');
        if (from === to) throw new RpcError(ErrorCodes.InvalidParams, 'from and to must differ');
        let ok: boolean;
        try {
            ok = await client.action_move_slot(from, to);
        } catch (e) {
            throw new RpcError(ErrorCodes.RunError, errMessage(e));
        }
        if (!ok) throw new RpcError(ErrorCodes.RunError, `hub did not move slot ${from} to ${to}`);
        logDebug(`Moved program from slot ${from} to ${to}.`);
        const t = this.slotTable(client.id ?? '');
        const [a, b] = [t.get(from), t.get(to)];
        t.delete(from);
        t.delete(to);
        if (a) t.set(to, a);
        if (b) t.set(from, b); // assume a swap if the target held a program
        // upstream then starts `from` to reset the hub screen; skipped: if the hub
        // swapped programs that would run one unasked
        return {};
    }

    private async slotsClear(p: SlotsClearParams | undefined) {
        const hasSlot = p?.slot !== undefined && p?.slot !== null;
        const all = p?.all === true;
        if (hasSlot === all) throw new RpcError(ErrorCodes.InvalidParams, 'give exactly one of slot or all: true');
        const slot = hasSlot ? BridgeServer.checkSlot(p?.slot, 'slot') : undefined;
        const client = this.requireHubOS();
        const t = this.slotTable(client.id ?? '');
        let resetSlot: number | undefined;
        try {
            if (slot === undefined) {
                const { completed, failed } = await client.action_clear_all_slots();
                completed.forEach((s) => t.delete(s));
                logDebug(`Cleared slots: ${completed.join(', ')} | Not cleared slots: ${failed.join(', ')}.`);
                if (completed.includes(0)) resetSlot = 0;
            } else if (await client.action_clear_slot(slot)) {
                t.delete(slot);
                logDebug(`Cleared slot ${slot}.`);
                resetSlot = slot;
            } else {
                // upstream: not an error (the hub also refuses empty slots)
                logDebug(`Failed to clear slot ${slot}. It may be empty or an error occurred.`);
            }
        } catch (e) {
            if (e instanceof RpcError) throw e;
            throw new RpcError(ErrorCodes.RunError, errMessage(e));
        }
        // upstream workaround: start the (now empty) slot to reset the hub screen to the heart
        if (resetSlot !== undefined)
            await client.action_start(resetSlot).catch((e: unknown) => log('debug', 'slot reset start:', e));
        return {};
    }
}

export function startBridgeServer(input: Readable, output: Writable, opts: BridgeServerOptions) {
    return new BridgeServer(input, output, opts);
}
