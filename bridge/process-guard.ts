// JetBrains port: keep the bridge process alive on stray errors.
//
// The bridge is a long-running sidecar, so an unhandled rejection or uncaught
// exception is logged to stderr instead of killing it. Third-party code that
// installs rethrowing process handlers (emscripten's mpy-cross runtime does
// `process.on('unhandledRejection', r => { throw r })` on every compile) is
// neutralised via withoutForeignProcessHandlers().
//
// BLOCKLYPY_BRIDGE_TRACE_PROMISES=1 records each promise's creation stack so an
// unhandled rejection (even one rejected with `undefined`) can be located.

import { createHook } from 'async_hooks';
import { log } from './log';

type ProcessEvent = 'uncaughtException' | 'unhandledRejection';
const EVENTS: ProcessEvent[] = ['uncaughtException', 'unhandledRejection'];

const ourHandlers = new Set<(...a: never[]) => void>();
const promiseOrigins = new WeakMap<object, string>();

function originOf(promise: unknown): string {
    if (!promise || typeof promise !== 'object') return '';
    const stack = promiseOrigins.get(promise);
    return stack ? `\n  promise created at:${stack.replace(/^Error\n?/, '\n')}` : '';
}

function onUnhandledRejection(reason: unknown, promise: Promise<unknown>) {
    log('error', 'unhandled rejection (ignored):', reason, originOf(promise));
}

function onUncaughtException(err: unknown) {
    log('error', 'uncaught exception (ignored):', err);
}

let installed = false;

/** Install the bridge's own log-and-continue process handlers (idempotent). */
export function installProcessGuard() {
    if (installed) return;
    installed = true;
    process.on('unhandledRejection', onUnhandledRejection);
    process.on('uncaughtException', onUncaughtException);
    ourHandlers.add(onUnhandledRejection);
    ourHandlers.add(onUncaughtException);

    if (process.env.BLOCKLYPY_BRIDGE_TRACE_PROMISES) {
        Error.stackTraceLimit = 30;
        createHook({
            init(_id, type, _trigger, resource) {
                if (type === 'PROMISE') promiseOrigins.set(resource, new Error().stack ?? '');
            },
        }).enable();
        log('info', 'promise creation tracing enabled');
    }
}

type Listener = (...a: unknown[]) => void;
/** process typed as a plain emitter (its listeners() overloads only take literal event names) */
const emitter = process as unknown as NodeJS.EventEmitter;

type Snapshot = Map<ProcessEvent, Set<Listener>>;

function snapshot(): Snapshot {
    return new Map(
        EVENTS.map((ev) => [ev, new Set(emitter.listeners(ev) as Listener[])]),
    );
}

/** Remove process error handlers added since `before` (other than the bridge's own). */
function dropForeignHandlers(before: Snapshot) {
    for (const ev of EVENTS) {
        for (const fn of emitter.listeners(ev) as Listener[]) {
            if (before.get(ev)?.has(fn) || ourHandlers.has(fn as never)) continue;
            emitter.removeListener(ev, fn);
            log('debug', `removed foreign '${ev}' handler`);
        }
    }
}

/**
 * Run `fn` and strip any 'uncaughtException'/'unhandledRejection' listeners it
 * installs, both right after the synchronous call and once its promise settles.
 */
export async function withoutForeignProcessHandlers<T>(fn: () => Promise<T>): Promise<T> {
    const before = snapshot();
    let pending: Promise<T>;
    try {
        pending = fn();
    } finally {
        dropForeignHandlers(before);
    }
    try {
        return await pending;
    } finally {
        dropForeignHandlers(before);
    }
}
