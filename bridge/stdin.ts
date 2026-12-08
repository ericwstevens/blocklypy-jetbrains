// JetBrains port: text the IDE sends to the hub's stdin (repl.write / stdin.write).
// The IDE sends what the user typed plus "\n"; the hub's line editor (MicroPython
// readline, used by the REPL and input()) ends a line on "\r", like a terminal's
// Enter key. Writes are split so that every upstream sendTerminalUserInputAsync
// call fits in one Pybricks WriteStdin command (maxWriteSize minus the command byte).

import { BaseClient, DeviceOSType } from '../src/communication/clients/base-client';
import { HubCapabilityFlag } from '../src/pybricks/ble-pybricks-service/protocol';

/** Pybricks default when the hub did not report maxWriteSize (BLE minimum MTU payload). */
const DEFAULT_MAX_WRITE_SIZE = 20;

type PybricksLike = BaseClient & {
    capabilities?: { maxWriteSize?: number; flags?: number };
    hubType?: { capabilities?: { repl?: boolean } };
    supportsRepl?: boolean;
};

/** Line ending the hub's stdin expects. */
export function hubEol(client: BaseClient): '\r' | '\r\n' {
    const os = client.classDescriptor.os;
    return os === DeviceOSType.Pybricks || os === undefined /* mock */ ? '\r' : '\r\n';
}

/** Every "\r\n", "\n" or lone "\r" becomes `eol`. Control characters pass unchanged. */
export function normalizeLineEndings(text: string, eol: string): string {
    return text.replace(/\r\n|\r|\n/g, eol);
}

/** Split into strings of at most `maxBytes` UTF-8 bytes, never inside a character. */
export function chunkUtf8(text: string, maxBytes: number): string[] {
    const max = Math.max(1, maxBytes);
    const out: string[] = [];
    let cur = '';
    let size = 0;
    for (const ch of text) {
        const n = Buffer.byteLength(ch, 'utf8');
        if (size + n > max && cur) {
            out.push(cur);
            cur = '';
            size = 0;
        }
        cur += ch;
        size += n;
    }
    if (cur) out.push(cur);
    return out;
}

/** Payload bytes per stdin write: maxWriteSize minus the 1-byte WriteStdin command. */
export function stdinChunkSize(client: BaseClient): number {
    const max = (client as PybricksLike).capabilities?.maxWriteSize;
    return Math.max(1, (typeof max === 'number' && max > 1 ? max : DEFAULT_MAX_WRITE_SIZE) - 1);
}

/** Can the connected hub run the interactive REPL? */
export function supportsRepl(client: BaseClient): boolean {
    const c = client as PybricksLike;
    if (typeof c.supportsRepl === 'boolean') return c.supportsRepl; // mock hubs
    if (client.classDescriptor.os !== DeviceOSType.Pybricks) return false;
    if (c.hubType?.capabilities?.repl) return true;
    return ((c.capabilities?.flags ?? 0) & HubCapabilityFlag.HasRepl) !== 0;
}

/** Can the connected hub receive stdin (repl.write / stdin.write)? */
export function supportsStdin(client: BaseClient): boolean {
    return client.classDescriptor.os !== DeviceOSType.HubOS;
}

/** Normalise line endings, then send in write-size chunks through the upstream stdin path. */
export async function writeHubInput(client: BaseClient, text: string): Promise<void> {
    const data = normalizeLineEndings(text, hubEol(client));
    for (const chunk of chunkUtf8(data, stdinChunkSize(client))) await client.sendTerminalUserInputAsync(chunk);
}
