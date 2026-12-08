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
import { ConnectionManager } from '../src/communication/connection-manager';
import { runOptions, runPhase1Async, runPhase2Async } from '../src/logic/run';
import { hasState, onStateChange, StateProp } from '../src/logic/state';
import { plotManager } from '../src/plot/plot';
import { bridgeEvents, log } from './log';
import { RpcConnection, RpcError } from './rpc-connection';
import {
    CancelProgressParams,
    ClientMethods,
    ClientNotifications,
    CompileAndRunParams,
    CompileAndRunResult,
    ConnectParams,
    ConnectResult,
    ConnectionStateValue,
    DeviceInfo,
    ErrorCodes,
    FsReadResult,
    InitializeParams,
    InitializeResult,
    InputBoxResult,
    MessageResult,
    Methods,
    Notifications,
    PROTOCOL_VERSION,
    ProgramStateValue,
    QuickPickResult,
    ScanParams,
    ScanResult,
    SettingsUpdateParams,
    StartParams,
} from './rpc-protocol';
import { settings } from './settings';
import { registerBridgeStateSagas } from './state-sagas';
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
    Methods.SettingsUpdate,
];

const DEVICE_FOUND_THROTTLE_MS = 2000;
const DISCONNECT_TIMEOUT_MS = 5000;
const LAYERS_READY_TIMEOUT_MS = 15000;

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
    private scanTimer: NodeJS.Timeout | undefined;
    private lostTimer: NodeJS.Timeout | undefined;
    private cleanupPromise: Promise<void> | undefined;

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
        on('diagnostic', (d?: { filename: string; line: number; message: string }) =>
            this.notify(Notifications.Diagnostic, {
                diagnostic: d ? { file: d.filename, line: d.line, message: d.message } : null,
            }),
        );
        on('status', (s: Record<string, unknown>) => this.notify(Notifications.Status, s));
        on('refresh', (r?: { doCheckForStaleDevices?: boolean; statusOnly?: boolean }) => {
            this.notify(Notifications.Refresh, {
                staleCheck: !!r?.doCheckForStaleDevices,
                statusOnly: !!r?.statusOnly,
            });
            this.checkLostDevices();
        });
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

    private programState(state: ProgramStateValue, extra: Record<string, unknown> = {}) {
        this.notify(Notifications.ProgramState, { state, ...extra });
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
                break;
            case StateProp.Compiling:
                if (value) this.programState('compiling');
                break;
            case StateProp.Uploading:
                if (value) this.programState('uploading');
                break;
            case StateProp.Running:
                if (value && !this.running) this.programState('running');
                if (!value && this.running) this.programState('finished');
                this.running = value;
                break;
            default:
                break;
        }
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
        handle(Methods.SettingsUpdate, (p: SettingsUpdateParams) => {
            this.applySettings(p.settings);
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
            settings.set(k, v === null ? (def === undefined ? undefined : structuredClone(def)) : v);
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

    private async scan(p: ScanParams): Promise<ScanResult> {
        await this.layersReady();
        clearTimeout(this.scanTimer);
        if (p.action === 'stop') {
            ConnectionManager.stopScanning();
        } else {
            if (p.action !== undefined && p.action !== 'start')
                throw new RpcError(ErrorCodes.InvalidParams, `bad scan action ${String(p.action)}`);
            await ConnectionManager.startScanning();
            if (p.timeoutMs !== undefined && p.timeoutMs > 0)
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

            const args: runOptions = { noDebug: true, slot: p.slot };
            try {
                await runPhase1Async(args);
            } catch (e) {
                this.failRun(file, e);
                throw new RpcError(ErrorCodes.CompileError, errMessage(e), { file });
            }
            try {
                await runPhase2Async(args);
            } catch (e) {
                this.failRun(file, e);
                throw new RpcError(ErrorCodes.RunError, errMessage(e), { file });
            }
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
}

export function startBridgeServer(input: Readable, output: Writable, opts: BridgeServerOptions) {
    return new BridgeServer(input, output, opts);
}
