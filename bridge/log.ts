// JetBrains port: bridge logging and the event hub that Phase 1 maps to RPC.
//
// stdout is reserved for the RPC channel (and selftest output), so everything
// here writes to stderr.

import { EventEmitter } from 'events';
import { format } from 'util';

export type LogLevel = 'debug' | 'info' | 'warn' | 'error';

const verbose = !!process.env.BLOCKLYPY_BRIDGE_DEBUG;
let stderrBroken = false;

/**
 * Stop logging once stderr's reader is gone (EPIPE after the IDE died). Without
 * this, the unhandled stderr 'error' reached the process guard, which logged it
 * to stderr again: a busy error loop that starved the event loop, so stdin EOF
 * was never processed and the bridge never exited.
 */
export function guardStderr() {
    process.stderr.on('error', () => {
        stderrBroken = true;
    });
}

export function log(level: LogLevel, ...args: unknown[]) {
    if (level === 'debug' && !verbose) return;
    if (stderrBroken || process.stderr.destroyed) return;
    process.stderr.write(`[bridge:${level}] ${format(...args)}\n`);
}

/**
 * Bridge-side events raised by the overrides/shim in place of VS Code UI.
 * bridge/rpc-server.ts turns these into JSON-RPC notifications to the IDE.
 *
 * - 'log'        (message: string, filepath?: string, line?: number)      debug channel
 * - 'hubOutput'  (text: string, isError: boolean)                         program stdout
 * - 'diagnostic' ({ filename, hubName, line, message } | undefined)      python errors
 *                (filename absolute, line 1-based; undefined clears)
 * - 'status'     ({ show, text?, tooltip? } | { message })               status bar
 * - 'refresh'    ()                                                       tree refresh
 * - 'message'    ({ level, message })                                     notifications
 * - 'command'    (command: string)                                        forwarded upstream command
 *                (a ForwardedCommands value, see bridge/rpc-protocol.ts)
 */
export const bridgeEvents = new EventEmitter();
bridgeEvents.setMaxListeners(50);

/** Route console.* to stderr so upstream console.log/debug never hit stdout. */
export function redirectConsoleToStderr() {
    console.log = (...a: unknown[]) => log('info', ...a);
    console.info = (...a: unknown[]) => log('info', ...a);
    console.debug = (...a: unknown[]) => log('debug', ...a);
    console.warn = (...a: unknown[]) => log('warn', ...a);
    console.error = (...a: unknown[]) => log('error', ...a);
}

/** The one place allowed to write to stdout. */
export function writeStdout(text: string) {
    process.stdout.write(text);
}
