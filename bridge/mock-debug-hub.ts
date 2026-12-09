// JetBrains port: the hub side of the debug tunnel for the mock hub (bridge/mock-hub.ts).
//
// Plays a Pybricks hub that runs a program instrumented by the bridge (dap_aipp_full
// traps) so debug.* can be tested without hardware (Jest, `rpc-e2e --mock --debug`).
// It talks through the same code paths as a real hub: hub messages go into the upstream
// handleIncomingAIPPDebug, the bridge's AppData frames (client.action_sendAppData) are
// decoded here. The "program" is the compiled main module executed STRAIGHT-LINE: only
// `name = <arithmetic/literal>` and `print(...)` statements run, control flow lines are
// skipped and indented bodies run once. Enough for scripted sessions, not a Python VM.

import { handleIncomingAIPPDebug } from '../src/debug-tunnel/debugtunnel-appdata-helper';
import {
    DebugMessage,
    DebugSubCode,
    DebugVarType,
    DebugVarTypeEnum,
    MessageType,
} from '../src/pybricks/appdata-instrumentation-protocol';

/** What a mock client must offer to host a debug program. */
export interface MockDebugHost {
    /** source of the compiled main module, or undefined */
    mainSource(): string | undefined;
    stdout(text: string): Promise<void>;
    /** is this run still the current one? */
    alive(): boolean;
}

type HostMessage = DebugMessage;

const TRAP_RE = /dap_aipp_full\.dt_trap\('([^']*)', (\d+), \[([^\]]*)\], \[([^\]]*)\]\)/;

export function isInstrumented(source: string | undefined): boolean {
    return !!source && source.includes('dap_aipp_full.dt_trap(');
}

export class MockDebugHub {
    private readonly inbox: HostMessage[] = [];
    private waiter: (() => void) | undefined;
    private chunks: Buffer[] = [];
    private aborted = false;
    /** traps the program reached, for tests: [file, line] */
    readonly traps: [string, number][] = [];

    /** the bridge's action_sendAppData */
    receive(data: ArrayBuffer) {
        const b = Buffer.from(data);
        this.chunks.push(b.subarray(1, b.length - 1));
        if (b[b.length - 1] === 0xff) return; // continuation
        const buf = Buffer.concat(this.chunks);
        this.chunks = [];
        const msg = decodeHostMessage(buf);
        if (msg) {
            this.inbox.push(msg);
            this.waiter?.();
        }
    }

    abort() {
        this.aborted = true;
        this.waiter?.();
    }

    private async next(timeoutMs: number): Promise<HostMessage | undefined> {
        const deadline = Date.now() + timeoutMs;
        while (!this.aborted) {
            const m = this.inbox.shift();
            if (m) return m;
            const left = deadline - Date.now();
            if (left <= 0) return undefined;
            await new Promise<void>((resolve) => {
                const t = setTimeout(resolve, left);
                this.waiter = () => {
                    clearTimeout(t);
                    resolve();
                };
            });
            this.waiter = undefined;
        }
        return undefined;
    }

    /** Runs the program; resolves when it ended (or was aborted). */
    async run(host: MockDebugHost): Promise<void> {
        const source = host.mainSource() ?? '';
        const env: Record<string, DebugVarType> = {};
        await handleIncomingAIPPDebug({ Id: MessageType.DebugNotification, subcode: DebugSubCode.StartNotification });
        const startAck = await this.next(2000);
        const debugging =
            startAck?.subcode === DebugSubCode.StartAcknowledge && (startAck as { success: boolean }).success;
        for (const line of source.split('\n')) {
            if (this.aborted || !host.alive()) return;
            let code = line;
            const m = debugging ? TRAP_RE.exec(line) : null;
            if (m) {
                const names = splitList(m[3]).map((n) => n.replace(/^'|'$/g, ''));
                const values = splitList(m[4]).map((e) => evaluate(e, env));
                const out = await this.trap(m[1], Number(m[2]), names, values);
                if (out === undefined) return;
                names.forEach((n, i) => (env[n] = out[i]));
                code = line.slice(m.index + m[0].length).replace(/^;\s*/, '');
            } else if (/^\s*import dap_aipp_full;/.test(line)) {
                code = line.replace(/^\s*import dap_aipp_full;\s*/, '');
            }
            await this.exec(code.trim(), env, host);
        }
        await host.stdout('[mock hub] program finished\n');
    }

    /** Sends a trap and waits for the host's verdict; returns the (possibly edited) values, or undefined when aborted. */
    private async trap(file: string, line: number, names: string[], values: DebugVarType[]) {
        this.traps.push([file, line]);
        const variables = new Map<string, DebugVarType>(names.map((n, i) => [n, values[i]]));
        await handleIncomingAIPPDebug({
            Id: MessageType.DebugNotification,
            subcode: DebugSubCode.TrapNotification,
            filename: file,
            line,
            variables: variables.size ? variables : undefined,
        });
        const ack = await this.next(2000);
        if (!ack || ack.subcode !== DebugSubCode.TrapAcknowledge || !(ack as { success: boolean }).success)
            return this.aborted ? undefined : values; // nack (or no answer): carry on
        for (;;) {
            const msg = await this.next(10 * 60 * 1000);
            if (!msg) return undefined;
            if (msg.subcode === DebugSubCode.SetVariableRequest) {
                const r = msg as { varname: string; value: DebugVarType };
                const i = names.indexOf(r.varname);
                if (i >= 0) values[i] = r.value;
                await handleIncomingAIPPDebug({
                    Id: MessageType.DebugNotification,
                    subcode: DebugSubCode.SetVariableResponse,
                    success: i >= 0,
                });
            } else if (msg.subcode === DebugSubCode.ContinueRequest) {
                await handleIncomingAIPPDebug({
                    Id: MessageType.DebugNotification,
                    subcode: DebugSubCode.ContinueResponse,
                    step: (msg as { step: boolean }).step,
                });
                return values;
            }
        }
    }

    private async exec(code: string, env: Record<string, DebugVarType>, host: MockDebugHost) {
        let m = /^(\w+)\s*=\s*(.+)$/.exec(code);
        if (m && !/^(==)/.test(m[2])) {
            env[m[1]] = evaluate(m[2], env);
            return;
        }
        m = /^print\((.*)\)$/.exec(code);
        if (m) {
            const parts = splitList(m[1]).map((e) => {
                const v = evaluate(e, env);
                return v === null ? 'None' : typeof v === 'boolean' ? (v ? 'True' : 'False') : String(v);
            });
            await host.stdout(`${parts.join(' ')}\n`);
        }
    }
}

function splitList(s: string): string[] {
    const out: string[] = [];
    let depth = 0;
    let quote = '';
    let cur = '';
    for (const ch of s) {
        if (quote) {
            cur += ch;
            if (ch === quote) quote = '';
        } else if (ch === "'" || ch === '"') {
            quote = ch;
            cur += ch;
        } else if (ch === ',' && depth === 0) {
            out.push(cur.trim());
            cur = '';
        } else {
            if ('([{'.includes(ch)) depth++;
            if (')]}'.includes(ch)) depth--;
            cur += ch;
        }
    }
    if (cur.trim()) out.push(cur.trim());
    return out;
}

function evaluate(expr: string, env: Record<string, DebugVarType>): DebugVarType {
    const js = expr
        .trim()
        .replace(/\bTrue\b/g, 'true')
        .replace(/\bFalse\b/g, 'false')
        .replace(/\bNone\b/g, 'null');
    if (!/^[\w\s+\-*/%().'"<>=!]*$/.test(js) || js === '') return null;
    try {
        const v: unknown = Function(...Object.keys(env), `"use strict"; return (${js});`)(...Object.values(env));
        return typeof v === 'number' || typeof v === 'string' || typeof v === 'boolean' ? v : null;
    } catch {
        return null;
    }
}

/** AppData payload (framing already removed): [Id][subcode][fields…][packet id][zeros…][checksum]. */
function decodeHostMessage(buf: Buffer): HostMessage | undefined {
    if (buf[0] !== MessageType.DebugAcknowledge) return undefined;
    const sub = buf[1] as DebugSubCode;
    const zstring = (at: number): [string, number] => {
        const end = buf.indexOf(0, at);
        return [buf.subarray(at, end).toString('utf8'), end + 1];
    };
    switch (sub) {
        case DebugSubCode.StartAcknowledge:
        case DebugSubCode.TrapAcknowledge:
            return { Id: MessageType.DebugAcknowledge, subcode: sub, success: buf[2] !== 0 };
        case DebugSubCode.ContinueRequest:
            return { Id: MessageType.DebugAcknowledge, subcode: sub, step: buf[2] !== 0 };
        case DebugSubCode.SetVariableRequest: {
            const [varname, at] = zstring(2);
            let value: DebugVarType = null;
            switch (buf[at] as DebugVarTypeEnum) {
                case DebugVarTypeEnum.Int:
                    value = buf.readInt32LE(at + 1);
                    break;
                case DebugVarTypeEnum.Float:
                    value = buf.readFloatLE(at + 1);
                    break;
                case DebugVarTypeEnum.String:
                    value = zstring(at + 1)[0];
                    break;
                case DebugVarTypeEnum.Bool:
                    value = buf[at + 1] !== 0;
                    break;
                default:
                    break;
            }
            return { Id: MessageType.DebugAcknowledge, subcode: sub, varname, value };
        }
        case DebugSubCode.TerminateRequest:
            return { Id: MessageType.DebugAcknowledge, subcode: sub };
        default:
            return undefined;
    }
}
