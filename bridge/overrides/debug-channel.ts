// JetBrains port: bridge stand-in for src/extension/debug-channel.ts.
// The debug terminal becomes 'log' / 'hubOutput' bridge events (RPC in Phase 1).
import { bridgeEvents, log } from '../log';

class BridgeDebugTerminal {
    show(_preserveFocus?: boolean) {}
    close() {}
    handleDataFromExtension(message: string) {
        logDebug(message);
    }
    handleDataFromHubOutput(message: string, isError = false, _linebreak = true) {
        bridgeEvents.emit('hubOutput', message, isError);
    }
}
const terminal = new BridgeDebugTerminal();

export function ensureDebugTerminal() {
    return terminal;
}

export function registerDebugTerminal() {}

export function clearDebugLog() {
    bridgeEvents.emit('log', '\x1bc');
}

export function logDebug(
    message: string,
    filepath?: string,
    line: number | undefined = undefined,
    _show: boolean = false,
) {
    log('info', `[debug] ${message}`);
    bridgeEvents.emit('log', message, filepath, line);
}

export function logDebugFromHub(
    message: string,
    _filepath?: string,
    _line?: number,
    _linebreak = true,
) {
    // program stdout also arrives via BaseClient.onStdout; this is the console view feed
    bridgeEvents.emit('hubOutput', message, /^Traceback|Error:/.test(message));
}
