// JetBrains port: bounded shutdown for the RPC server (docs/rpc-protocol.md §2).
//
// Triggers: stdin closed (wired by main.ts), SIGTERM/SIGINT/SIGHUP, and a
// parent-death watchdog (ppid changed, e.g. reparented to launchd after the IDE
// died). Each trigger starts the graceful cleanup and a plain (not unref'd)
// timer that force-exits after `deadlineMs` however the cleanup is doing.
// RPC mode only: the selftest (tools/hw-tests/ble-host.sh) does not install it.

import { log } from './log';

export interface ShutdownGuardOptions {
    /** graceful cleanup; process exit is up to the caller (or the deadline) */
    shutdown: (reason: string) => void;
    /** force process.exit(exitCode) this long after the first trigger (default 5000 ms) */
    deadlineMs?: number;
    /** parent-death poll interval (default 2000 ms); 0 disables the watchdog */
    watchdogMs?: number;
    exitCode?: number;
    /** injectable for tests */
    exit?: (code: number) => void;
    getPpid?: () => number;
}

const SIGNALS: NodeJS.Signals[] = ['SIGTERM', 'SIGINT', 'SIGHUP'];

export interface ShutdownGuard {
    trigger(reason: string): void;
    readonly triggered: boolean;
    dispose(): void;
}

export function installShutdownGuard(opts: ShutdownGuardOptions): ShutdownGuard {
    const exit = opts.exit ?? ((code: number) => process.exit(code));
    const getPpid = opts.getPpid ?? (() => process.ppid);
    const exitCode = opts.exitCode ?? 0;
    let triggered = false;
    let deadline: NodeJS.Timeout | undefined;
    let watchdog: NodeJS.Timeout | undefined;

    const trigger = (reason: string) => {
        if (triggered) return;
        triggered = true;
        log('info', `shutdown: ${reason}`);
        // deliberately not unref'd: this timer must fire even if cleanup hangs
        deadline = setTimeout(() => {
            log('warn', `shutdown: cleanup did not finish in ${opts.deadlineMs ?? 5000} ms, forcing exit`);
            exit(exitCode);
        }, opts.deadlineMs ?? 5000);
        try {
            opts.shutdown(reason);
        } catch (e) {
            log('error', 'shutdown failed:', e);
            exit(exitCode);
        }
    };

    const onSignal = (sig: NodeJS.Signals) => {
        if (triggered) {
            log('warn', `${sig} during shutdown, exiting now`);
            exit(exitCode);
            return;
        }
        trigger(sig);
    };
    SIGNALS.forEach((s) => process.on(s, onSignal));

    const startPpid = getPpid();
    const watchdogMs = process.env.BLOCKLYPY_BRIDGE_NO_WATCHDOG === '1' ? 0 : (opts.watchdogMs ?? 2000);
    // ppid 1 at startup: launched by launchd/init directly, nothing to watch
    if (watchdogMs > 0 && startPpid !== 1) {
        watchdog = setInterval(() => {
            const now = getPpid();
            if (now !== startPpid) trigger(`parent process ${startPpid} gone (ppid now ${now})`);
        }, watchdogMs);
        watchdog.unref(); // the watchdog alone must not keep the bridge alive
    }

    return {
        trigger,
        get triggered() {
            return triggered;
        },
        dispose() {
            clearTimeout(deadline);
            clearInterval(watchdog);
            SIGNALS.forEach((s) => process.off(s, onSignal));
        },
    };
}
