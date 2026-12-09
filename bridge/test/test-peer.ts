// JetBrains port: in-memory IDE peer for bridge RPC tests (PassThrough streams).
import { PassThrough } from 'stream';

type Json = any; // eslint-disable-line @typescript-eslint/no-explicit-any

export interface Msg {
    jsonrpc: '2.0';
    id?: number | string | null;
    method?: string;
    params?: Json;
    result?: Json;
    error?: { code: number; message: string; data?: Json };
}

/** Plays the IDE: writes to `toBridge`, parses lines from `fromBridge`. */
export class TestPeer {
    readonly toBridge = new PassThrough();
    readonly fromBridge = new PassThrough();
    readonly received: Msg[] = [];
    readonly rawLines: string[] = [];
    /** answers for bridge → IDE requests; default: MethodNotFound */
    readonly answers = new Map<string, (params: Json) => Json>();
    private seq = 0;
    private buf = '';
    private listeners: ((m: Msg) => void)[] = [];

    constructor() {
        this.fromBridge.setEncoding('utf8');
        this.fromBridge.on('data', (chunk: string) => {
            this.buf += chunk;
            let nl: number;
            while ((nl = this.buf.indexOf('\n')) >= 0) {
                const line = this.buf.slice(0, nl);
                this.buf = this.buf.slice(nl + 1);
                this.rawLines.push(line);
                const msg = JSON.parse(line) as Msg;
                this.received.push(msg);
                if (msg.method && msg.id !== undefined) this.answer(msg);
                this.listeners.forEach((l) => l(msg));
            }
        });
    }

    private answer(msg: Msg) {
        const fn = this.answers.get(msg.method!);
        if (!fn) {
            this.write({ jsonrpc: '2.0', id: msg.id, error: { code: -32601, message: 'no answer' } });
            return;
        }
        this.write({ jsonrpc: '2.0', id: msg.id, result: fn(msg.params) });
    }

    write(msg: Json) {
        this.toBridge.write(JSON.stringify(msg) + '\n');
    }

    writeRaw(text: string) {
        this.toBridge.write(text);
    }

    /** Next message (from now) matching pred. */
    next(pred: (m: Msg) => boolean, timeoutMs = 5000): Promise<Msg> {
        return new Promise((resolve, reject) => {
            const timer = setTimeout(() => {
                this.listeners = this.listeners.filter((l) => l !== l2);
                reject(new Error(`timeout waiting for message (${timeoutMs} ms)`));
            }, timeoutMs);
            const l2 = (m: Msg) => {
                if (!pred(m)) return;
                clearTimeout(timer);
                this.listeners = this.listeners.filter((l) => l !== l2);
                resolve(m);
            };
            this.listeners.push(l2);
        });
    }

    /** First already-received or future message matching pred. */
    find(pred: (m: Msg) => boolean, timeoutMs = 5000, fromIndex = 0): Promise<Msg> {
        const seen = this.received.slice(fromIndex).find(pred);
        return seen ? Promise.resolve(seen) : this.next(pred, timeoutMs);
    }

    /** params of the first already-received or future notification `method` matching pred. */
    notification(method: string, pred: (p: Json) => boolean = () => true, timeoutMs = 5000): Promise<Json> {
        return this.find((m) => m.method === method && m.id === undefined && pred(m.params), timeoutMs).then(
            (m) => m.params,
        );
    }

    /** Send a request; resolves with the full response message (result or error). */
    request(method: string, params?: Json, timeoutMs = 10000): Promise<Msg> {
        const id = ++this.seq;
        const p = this.next((m) => m.id === id && m.method === undefined, timeoutMs);
        this.write({ jsonrpc: '2.0', id, method, params });
        return p;
    }

    notifications(method: string): Json[] {
        return this.received.filter((m) => m.method === method && m.id === undefined).map((m) => m.params);
    }
}
