// JetBrains port: JSON-RPC 2.0 over newline-delimited JSON (docs/rpc-protocol.md).
// Transport-agnostic: give it any Readable/Writable pair (process stdio, or
// PassThrough streams in Jest). Both sides may send requests; this side's
// request ids are strings "b-1", "b-2", …

import type { Readable, Writable } from 'stream';
import { log } from './log';
import {
    BRIDGE_REQUEST_ID_PREFIX,
    ErrorCodes,
    RpcErrorObject,
    RpcId,
    RpcMessage,
    RpcRequest,
    RpcResponse,
} from './rpc-protocol';

export class RpcError extends Error {
    constructor(
        public readonly code: number,
        message: string,
        public readonly data?: unknown,
    ) {
        super(message);
        this.name = 'RpcError';
    }
    toJSON(): RpcErrorObject {
        return this.data === undefined
            ? { code: this.code, message: this.message }
            : { code: this.code, message: this.message, data: this.data };
    }
}

export type RequestHandler = (params: any, id: RpcId) => unknown; // eslint-disable-line @typescript-eslint/no-explicit-any
export type NotificationHandler = (params: any) => void; // eslint-disable-line @typescript-eslint/no-explicit-any

interface Pending {
    method: string;
    resolve(v: unknown): void;
    reject(e: unknown): void;
    timer?: NodeJS.Timeout;
}

const isObject = (v: unknown): v is Record<string, unknown> =>
    typeof v === 'object' && v !== null && !Array.isArray(v);

export class RpcConnection {
    private buffer = '';
    private seq = 0;
    private readonly pending = new Map<RpcId, Pending>();
    private readonly requestHandlers = new Map<string, RequestHandler>();
    private readonly notificationHandlers = new Map<string, NotificationHandler>();
    private readonly closeListeners: ((reason: string) => void)[] = [];
    private _closed = false;

    constructor(
        private readonly input: Readable,
        private readonly output: Writable,
    ) {
        input.setEncoding('utf8'); // StringDecoder: multi-byte chars split across chunks are safe
        input.on('data', (chunk: string) => this.feed(chunk));
        input.on('end', () => this.close('input ended'));
        input.on('close', () => this.close('input closed'));
        input.on('error', (e) => this.close(`input error: ${String(e)}`));
        output.on('error', (e) => this.close(`output error: ${String(e)}`));
    }

    get closed() {
        return this._closed;
    }

    onRequest(method: string, handler: RequestHandler) {
        this.requestHandlers.set(method, handler);
    }

    onNotification(method: string, handler: NotificationHandler) {
        this.notificationHandlers.set(method, handler);
    }

    /** Called once when the input closes (or errors); pending requests are rejected first. */
    onClose(listener: (reason: string) => void) {
        this.closeListeners.push(listener);
    }

    notify(method: string, params?: unknown) {
        this.send({ jsonrpc: '2.0', method, params });
    }

    /** Send a request to the peer; rejects with RpcError on an error response, close or timeout. */
    request<R = unknown>(method: string, params?: unknown, timeoutMs?: number): Promise<R> {
        if (this._closed) return Promise.reject(new RpcError(ErrorCodes.Cancelled, 'connection closed'));
        const id = `${BRIDGE_REQUEST_ID_PREFIX}${++this.seq}`;
        return new Promise<R>((resolve, reject) => {
            const entry: Pending = { method, resolve: resolve as (v: unknown) => void, reject };
            if (timeoutMs !== undefined) {
                entry.timer = setTimeout(() => {
                    this.pending.delete(id);
                    reject(new RpcError(ErrorCodes.Timeout, `${method}: no response in ${timeoutMs} ms`));
                }, timeoutMs);
            }
            this.pending.set(id, entry);
            this.send({ jsonrpc: '2.0', id, method, params });
        });
    }

    /** Feed raw text (exposed for tests); complete lines are dispatched, the rest is buffered. */
    feed(chunk: string) {
        this.buffer += chunk;
        let nl: number;
        while ((nl = this.buffer.indexOf('\n')) >= 0) {
            const line = this.buffer.slice(0, nl).replace(/\r$/, '');
            this.buffer = this.buffer.slice(nl + 1);
            if (line.trim()) this.handleLine(line);
        }
    }

    close(reason: string) {
        if (this._closed) return;
        this._closed = true;
        for (const [, p] of this.pending) {
            clearTimeout(p.timer);
            p.reject(new RpcError(ErrorCodes.Cancelled, `${p.method}: connection closed`));
        }
        this.pending.clear();
        for (const l of this.closeListeners.splice(0)) {
            try {
                l(reason);
            } catch (e) {
                log('error', 'rpc close listener failed:', e);
            }
        }
    }

    private send(msg: RpcMessage) {
        if (this._closed) return;
        // JSON.stringify escapes control characters, so a message is always one line
        this.output.write(JSON.stringify(msg) + '\n');
    }

    private sendError(id: RpcId | null, code: number, message: string, data?: unknown) {
        this.send({ jsonrpc: '2.0', id, error: new RpcError(code, message, data).toJSON() });
    }

    private handleLine(line: string) {
        let msg: unknown;
        try {
            msg = JSON.parse(line);
        } catch {
            this.sendError(null, ErrorCodes.ParseError, 'Parse error');
            return;
        }
        if (!isObject(msg) || msg.jsonrpc !== '2.0') {
            const id = isObject(msg) && (typeof msg.id === 'string' || typeof msg.id === 'number') ? msg.id : null;
            this.sendError(id, ErrorCodes.InvalidRequest, 'Invalid Request (batches are not supported)');
            return;
        }
        if (typeof msg.method === 'string') {
            if ('id' in msg && msg.id !== undefined) {
                if (typeof msg.id !== 'string' && typeof msg.id !== 'number') {
                    this.sendError(null, ErrorCodes.InvalidRequest, 'Invalid Request: bad id');
                    return;
                }
                void this.dispatchRequest(msg as unknown as RpcRequest);
            } else {
                this.dispatchNotification(msg.method, msg.params);
            }
            return;
        }
        if ('id' in msg && ('result' in msg || 'error' in msg)) {
            this.dispatchResponse(msg as unknown as RpcResponse);
            return;
        }
        this.sendError(null, ErrorCodes.InvalidRequest, 'Invalid Request');
    }

    private async dispatchRequest(req: RpcRequest) {
        const handler = this.requestHandlers.get(req.method);
        if (!handler) {
            this.sendError(req.id, ErrorCodes.MethodNotFound, `Method not found: ${req.method}`);
            return;
        }
        try {
            const result = await handler(req.params ?? {}, req.id);
            this.send({ jsonrpc: '2.0', id: req.id, result: result ?? {} });
        } catch (e) {
            if (e instanceof RpcError) this.sendError(req.id, e.code, e.message, e.data);
            else {
                log('error', `${req.method} failed:`, e);
                this.sendError(req.id, ErrorCodes.InternalError, e instanceof Error ? e.message : String(e));
            }
        }
    }

    private dispatchNotification(method: string, params: unknown) {
        const handler = this.notificationHandlers.get(method);
        if (!handler) {
            log('debug', `rpc: ignoring notification ${method}`);
            return;
        }
        try {
            handler(params ?? {});
        } catch (e) {
            log('error', `notification ${method} failed:`, e);
        }
    }

    private dispatchResponse(res: RpcResponse) {
        const p = res.id === null ? undefined : this.pending.get(res.id);
        if (!p || res.id === null) {
            log('warn', `rpc: response for unknown id ${JSON.stringify(res.id)}`);
            return;
        }
        this.pending.delete(res.id);
        clearTimeout(p.timer);
        if ('error' in res) {
            const err = res.error ?? { code: ErrorCodes.InternalError, message: 'unknown error' };
            p.reject(new RpcError(err.code, err.message, err.data));
        } else p.resolve(res.result);
    }
}
