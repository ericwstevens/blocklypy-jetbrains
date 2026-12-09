// JetBrains port: a scriptable mock hub for the selftest, the RPC server's mock
// mode (--mock / BLOCKLYPY_BRIDGE_MOCK=1|hubos) and Jest. SelftestMockLayer
// "discovers" one hub when scanning starts; SelftestMockClient "runs" uploads by
// echoing what it received through the real stdout path, then ends the program.
// If a compiled user module contains `raise SomeError("…")`, the run ends with a
// Pybricks-style traceback instead (hub-side names, as the compiler embeds them).
// The HubOS variant (BLOCKLYPY_BRIDGE_MOCK=hubos) needs a slot and keeps
// 20 program slots in memory for move/clear.
// stdin: a program whose main module calls input("…") prints the prompt, reads
// one "\r"-terminated line and prints `[mock hub] input: <line>`. REPL
// (Pybricks mock only): echoes lines and evaluates arithmetic, print(…),
// `….battery.voltage()`; imports/assignments are accepted silently; Ctrl-C
// interrupts, Ctrl-D on an empty line leaves the REPL.
// Datalog: literal `print("plot: …")` lines of the compiled main module are
// printed in order (they reach upstream's plot parser like real hub output).
// Debugging: while a bridge debug session runs, the plain mock plays a Pybricks hub
// and executes the instrumented main module straight-line (see mock-debug-hub.ts).
// Autodetect: the REPL answers upstream's hub-autodetect.py with MOCK_AUTODETECT_PORTS.

import { ClientClassDescriptor, DeviceOSType, StartMode } from '../src/communication/clients/base-client';
import { MockClient } from '../src/communication/clients/mock-client';
import { BaseLayer, DeviceChangeEvent, LayerDescriptor, LayerKind } from '../src/communication/layers/base-layer';
import { MockDeviceMetadata, MockLayer } from '../src/communication/layers/mock-layer';
import { compiledModules, MAIN_MODULE } from '../src/logic/compile';
import { setState, StateProp } from '../src/logic/state';
import { HubTypeDescriptors } from '../src/pybricks/autodetect/const';
import { BuiltinProgramId } from '../src/pybricks/ble-pybricks-service/protocol';
import { HUBOS_SPIKE_SLOTS } from '../src/spike';
import { isInstrumented, MockDebugHub } from './mock-debug-hub';

export const MOCK_HUB_NAME = 'Mock SPIKE Prime';
export const MOCK_HUBOS_HUB_NAME = 'Mock HubOS SPIKE';

type Upload = {
    data: Uint8Array;
    slot: number;
    filename?: string;
    traceback?: string;
    inputPrompt?: string;
    plotLines?: string[];
};

/** What the mock reports for upstream's hub-autodetect.py: [port, PUP device id] (48 = SPIKE medium motor). */
export const MOCK_AUTODETECT_PORTS: [string, number][] = [
    ['A', 48],
    ['B', 48],
    ['C', 0],
    ['D', 61],
    ['E', 0],
    ['F', 62],
];

/** MockClient that "runs" uploads: echoes what it received through the real stdout path. */
export class SelftestMockClient extends MockClient {
    protected readonly _slots = new Map<number, Upload>();
    private _last: Upload | undefined;
    private _runTimer: NodeJS.Timeout | undefined;
    private _runId = 0;
    private _repl = false;
    private _line = '';
    private _lineWaiter: ((line: string | undefined) => void) | undefined;
    /** raw strings passed to sendTerminalUserInputAsync (tests check normalisation/chunking) */
    public readonly stdinWrites: string[] = [];
    /** like a Pybricks hub's capabilities characteristic (maxWriteSize incl. the command byte) */
    public readonly capabilities = { maxWriteSize: 20, flags: 1 };
    /**
     * Set by the bridge's autodetect only: report the Pybricks OS so upstream
     * autodetectPybricksHub accepts the mock (see bridge/autodetect.ts).
     */
    public autodetectAsPybricks = false;
    /** the REPL was started with a script (autodetect): stop reports "not running" a moment later, like a hub */
    private _replScripted = false;
    /** set by the bridge's debug controller for the length of a debug session (plain mock only) */
    public pybricksDebug = false;
    /** the plain mock can play a Pybricks hub for debug.* (the HubOS mock cannot) */
    public get supportsDebugTunnel(): boolean {
        return true;
    }
    private _debugHub = new MockDebugHub();
    /** the hub side of the current/last debug run (tests inspect its traps) */
    public get debugHub() {
        return this._debugHub;
    }

    public override get classDescriptor(): ClientClassDescriptor {
        const d = super.classDescriptor;
        return this.autodetectAsPybricks || this.pybricksDebug ? { ...d, os: DeviceOSType.Pybricks } : d;
    }

    public override get isPybricks() {
        return super.isPybricks || this.pybricksDebug;
    }

    public override async action_sendAppData(data: ArrayBuffer) {
        this._debugHub.receive(data);
        return Promise.resolve();
    }

    /** like PybricksBleClient.hubType (from the hub's PnP id) */
    public get hubType() {
        return this.supportsRepl ? HubTypeDescriptors.find((h) => h.hubType === 'PrimeHub') : undefined;
    }

    public get supportsRepl(): boolean {
        return true;
    }

    public override async action_upload(
        data: Uint8Array,
        slot: number,
        filename?: string,
        _progressCb?: (incrementPct: number) => void,
    ) {
        this._last = {
            data,
            slot,
            filename,
            traceback: mockTraceback(),
            inputPrompt: mockInputPrompt(),
            plotLines: mockPlotLines(),
        };
        this._slots.set(slot, this._last);
        return Promise.resolve();
    }

    public override async action_start(slot?: number | StartMode, replContent?: string) {
        if (slot === StartMode.REPL) return this.startRepl(replContent);
        const upload = typeof slot === 'number' && this._slots.has(slot) ? this._slots.get(slot) : this._last;
        if (this.classDescriptor.requiresSlot && (typeof slot !== 'number' || !this._slots.has(slot)))
            return Promise.resolve(); // HubOS: empty slot → heart screen, nothing runs
        setState(StateProp.Running, true);
        const runId = ++this._runId;
        const main = mainModuleSource();
        if (this.pybricksDebug && isInstrumented(main)) {
            this._debugHub = new MockDebugHub();
            const hub = this._debugHub;
            this._runTimer = setTimeout(() => {
                void hub
                    .run({
                        mainSource: () => main,
                        stdout: (t) => this.handleWriteStdout(t),
                        alive: () => runId === this._runId,
                    })
                    .then(() => runId === this._runId && setState(StateProp.Running, false));
            }, 50);
            return Promise.resolve();
        }
        this._runTimer = setTimeout(() => {
            void (async () => {
                await this.handleWriteStdout(
                    `[mock hub] slot ${slot ?? '-'}: ${upload?.filename} (${upload?.data.byteLength ?? 0} bytes)\n`,
                );
                const single = this.classDescriptor.supportsModularMpy === false;
                for (const m of upload ? decodeMultiMpy(upload.data, single) : []) {
                    await this.handleWriteStdout(
                        `[mock hub]   module ${m.name}: ${m.size} bytes mpy v${m.version}\n`,
                    );
                }
                if (upload?.inputPrompt !== undefined) {
                    await this.handleWriteStdout(upload.inputPrompt);
                    const line = await new Promise<string | undefined>((r) => (this._lineWaiter = r));
                    if (line === undefined || runId !== this._runId) return; // stopped / interrupted
                    await this.handleWriteStdout(`[mock hub] input: ${line}\n`);
                }
                for (const line of upload?.plotLines ?? []) {
                    if (runId !== this._runId) return;
                    await this.handleWriteStdout(`${line}\n`);
                    await new Promise((r) => setTimeout(r, 20));
                }
                if (upload?.traceback) await this.handleWriteStdout(upload.traceback);
                else await this.handleWriteStdout('[mock hub] program finished\n');
                setState(StateProp.Running, false);
            })();
        }, 100);
        return Promise.resolve();
    }

    public override async action_stop() {
        clearTimeout(this._runTimer);
        if (this._replScripted) {
            // upstream autodetect waits for Running → false *after* its stop command
            this._replScripted = false;
            const runId = this._runId;
            setTimeout(() => runId === this._runId && this.endRun(), 30);
        } else this.endRun();
        return Promise.resolve();
    }

    private endRun() {
        this._runId++;
        this._debugHub.abort();
        this._repl = false;
        this._line = '';
        this._slot = undefined;
        const w = this._lineWaiter;
        this._lineWaiter = undefined;
        w?.(undefined);
        setState(StateProp.Running, false);
    }

    private async startRepl(script?: string) {
        this._runId++;
        this._repl = true;
        this._line = '';
        this._slot = BuiltinProgramId.REPL;
        this._replScripted = !!script;
        setState(StateProp.Running, true);
        await this.handleWriteStdout('MicroPython (mock hub REPL)\r\nType "help()" for more information.\r\n>>> ');
        // upstream sends scripts in paste mode (Ctrl-E … Ctrl-D); the mock only knows hub-autodetect.py
        if (script && /\bAUTODETECT\b/.test(script) && /PUPDevice/.test(script)) {
            const ports = MOCK_AUTODETECT_PORTS.map(([p, id]) => `['${p}', ${id}]`).join(', ');
            await this.handleWriteStdout(`\r\nAUTODETECT [${ports}]\r\n>>> `);
        }
    }

    public override async sendTerminalUserInputAsync(text: string) {
        if (!this.connected) throw new Error('Not connected to a device');
        this.stdinWrites.push(text);
        for (const ch of text) {
            if (ch === '\x03') {
                // Ctrl-C: KeyboardInterrupt
                this._line = '';
                if (this._repl) await this.handleWriteStdout('\r\nKeyboardInterrupt\r\n>>> ');
                else if (this._lineWaiter) {
                    await this.handleWriteStdout('\r\nTraceback (most recent call last):\r\nKeyboardInterrupt\r\n');
                    this.endRun();
                }
            } else if (ch === '\x04') {
                // Ctrl-D on an empty REPL line leaves the REPL
                if (this._repl && this._line === '') {
                    await this.handleWriteStdout('\r\n');
                    this.endRun();
                }
            } else if (ch === '\r') {
                const line = this._line;
                this._line = '';
                await this.handleWriteStdout(`${line}\r\n`); // readline echo
                if (this._repl) await this.handleWriteStdout(`${mockReplEval(line)}>>> `);
                else {
                    const w = this._lineWaiter;
                    this._lineWaiter = undefined;
                    w?.(line);
                }
            } else if (ch !== '\n') {
                this._line += ch; // "\n" is ignored, like MicroPython's readline
            }
        }
    }
}

function mainModuleSource(): string | undefined {
    return Array.from(compiledModules.values()).find((m) => m.usercode && m.name === MAIN_MODULE)?.content;
}

/** `input("prompt")` in the compiled main module → its prompt ("" without one). */
function mockInputPrompt(): string | undefined {
    const main = Array.from(compiledModules.values()).find((m) => m.usercode && m.name === MAIN_MODULE);
    for (const line of main?.content.split(/\r?\n/) ?? []) {
        if (/^\s*#/.test(line)) continue;
        const m = /\binput\(\s*(?:(['"])(.*?)\1)?\s*\)/.exec(line);
        if (m) return m[2] ?? '';
    }
    return undefined;
}

/** Literal `print("plot: …")` / `print('plot: …')` lines of the compiled main module, in order. */
function mockPlotLines(): string[] {
    const main = Array.from(compiledModules.values()).find((m) => m.usercode && m.name === MAIN_MODULE);
    const out: string[] = [];
    for (const line of main?.content.split(/\r?\n/) ?? []) {
        const m = /^\s*print\(\s*(['"])(plot:[^'"]*)\1\s*\)\s*(#.*)?$/.exec(line);
        if (m) out.push(m[2]);
    }
    return out;
}

/** Tiny REPL evaluator: one result line per expression statement (incl. "\r\n"). */
export function mockReplEval(line: string): string {
    let out = '';
    for (const stmt of line.split(';').map((x) => x.trim()).filter(Boolean)) {
        if (/^(from|import)\s/.test(stmt) || /^[\w.]+\s*=(?!=)/.test(stmt)) continue;
        const expr = /^print\((.*)\)$/.exec(stmt)?.[1] ?? stmt;
        let value: string | undefined;
        if (/\.battery\.voltage\(\)$/.test(expr)) value = '8123';
        else if (/^[\d\s+\-*/%().]+$/.test(expr)) {
            try {
                const v: unknown = Function(`"use strict"; return (${expr});`)();
                if (typeof v === 'number' && Number.isFinite(v)) value = String(v);
            } catch {
                // fall through to the error below
            }
        }
        if (value === undefined)
            return `${out}Traceback (most recent call last):\r\n  File "<stdin>", line 1, in <module>\r\nSyntaxError: mock REPL cannot evaluate this\r\n`;
        out += `${value}\r\n`;
    }
    return out;
}

/** HubOS flavour: requires a slot, single-file programs, in-memory slot table. */
export class SelftestHubOSMockClient extends SelftestMockClient {
    public static override readonly classDescriptor: ClientClassDescriptor = {
        os: DeviceOSType.HubOS,
        layer: LayerKind.MOCK,
        deviceType: 'hubos-mock',
        description: 'Mock HubOS hub',
        supportsModularMpy: false,
        requiresSlot: true,
    };

    public override get supportsRepl(): boolean {
        return false;
    }

    public override get supportsDebugTunnel(): boolean {
        return false;
    }

    public override get descriptionKVP(): [string, string][] {
        return [['firmware', 'mock']];
    }

    public override async action_move_slot(from: number, to: number) {
        if (from === to) return false;
        const a = this._slots.get(from);
        const b = this._slots.get(to);
        if (!a) return false;
        this._slots.set(to, { ...a, slot: to });
        if (b) this._slots.set(from, { ...b, slot: from });
        else this._slots.delete(from);
        return Promise.resolve(true);
    }

    public override async action_clear_slot(slot: number) {
        this._slots.delete(slot);
        return Promise.resolve(true);
    }

    public override async action_clear_all_slots() {
        this._slots.clear();
        return Promise.resolve({ completed: Array.from({ length: HUBOS_SPIKE_SLOTS }, (_, i) => i), failed: [] });
    }
}

/**
 * Traceback for the program just compiled, if a user module contains
 * `raise X("msg")`: the main module's line that mentions the raising function,
 * then the raise line. Names are the hub-side module paths.
 */
function mockTraceback(): string | undefined {
    const mods = Array.from(compiledModules.values()).filter((m) => m.usercode);
    const main = mods.find((m) => m.name === MAIN_MODULE);
    for (const m of mods) {
        const lines = m.content.split(/\r?\n/);
        const at = lines.findIndex((l) => /^\s*raise\s+\w+/.test(l));
        if (at < 0) continue;
        const [, exc, msg] = /^\s*raise\s+(\w+)(?:\((?:['"](.*)['"])?\))?/.exec(lines[at])!;
        let fn: string | undefined;
        for (let j = at; j >= 0 && !fn; j--) fn = /^\s*def\s+(\w+)/.exec(lines[j])?.[1];
        const frames: string[] = [];
        if (fn && main) {
            const call = main.content
                .split(/\r?\n/)
                .findIndex((l) => new RegExp(`\\b${fn}\\b`).test(l) && !/^\s*(def\s|#)/.test(l));
            if (call >= 0) frames.push(`  File "${main.path}", line ${call + 1}, in <module>`);
        }
        frames.push(`  File "${m.path}", line ${at + 1}, in ${fn ?? '<module>'}`);
        return `Traceback (most recent call last):\n${frames.join('\n')}\n${exc}:${msg ? ` ${msg}` : ''}\n`;
    }
    return undefined;
}

/** Parse the multi-file blob built by compileWorkerAsync: [u32le len][name\0][mpy]... */
export function decodeMultiMpy(data: Uint8Array, single = false) {
    const out: { name: string; size: number; version: number }[] = [];
    if (single) return [{ name: MAIN_MODULE, size: data.byteLength, version: data[1] }]; // plain .mpy (HubOS)
    const view = new DataView(data.buffer, data.byteOffset, data.byteLength);
    let off = 0;
    while (off + 4 <= data.byteLength) {
        const len = view.getUint32(off, true);
        off += 4;
        const end = data.indexOf(0, off);
        if (end < 0) break;
        const name = Buffer.from(data.subarray(off, end)).toString('utf8');
        off = end + 1;
        out.push({ name, size: len, version: data[off + 1] ?? 0 }); // mpy header: 'M', version
        off += len;
    }
    return out;
}

/** MockLayer that "discovers" one mock hub when scanning starts. */
export class SelftestMockLayer extends MockLayer {
    public static override readonly descriptor: LayerDescriptor = {
        id: 'selftest-mock',
        name: 'Mock',
        kind: LayerKind.MOCK,
        canScan: true,
    } as const;

    protected clientClass: typeof SelftestMockClient = SelftestMockClient;
    protected hubName = MOCK_HUB_NAME;

    public override supportsDevtype(devtype: string) {
        return devtype === this.clientClass.deviceType;
    }

    public override async startScanning(): Promise<void> {
        setTimeout(() => {
            const metadata = new MockDeviceMetadata(this.clientClass.deviceType);
            metadata.mockid = this.hubName;
            this._allDevices.set(metadata.id, metadata);
            this._deviceChange.fire({ metadata, layer: this } satisfies DeviceChangeEvent);
        }, 200);
        return Promise.resolve();
    }

    public override stopScanning(): void {}

    public override async connect(id: string, devtype: string): Promise<void> {
        const metadata = this._allDevices.get(id);
        if (!metadata) throw new Error(`Device ${id} not found.`);
        BaseLayer.activeClient = new this.clientClass(metadata, this);
        // skip MockLayer.connect (it would install a plain MockClient)
        await BaseLayer.prototype.connect.call(this, id, devtype);
    }
}

/** Mock layer whose hub is a HubOS hub (slots). */
export class SelftestHubOSMockLayer extends SelftestMockLayer {
    protected override clientClass: typeof SelftestMockClient = SelftestHubOSMockClient;
    protected override hubName = MOCK_HUBOS_HUB_NAME;
}
