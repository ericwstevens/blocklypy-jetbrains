// JetBrains port: bridge stand-in for src/debug-tunnel/debugtunnel-appdata-helper.ts.
// The debugger is out of scope for the first pass; ignore AIPP debug messages.
import { log } from '../log';

export function handleIncomingAIPPDebug(_message: unknown): Promise<void> {
    log('debug', 'AIPP debug message ignored (debugger not ported)');
    return Promise.resolve();
}
