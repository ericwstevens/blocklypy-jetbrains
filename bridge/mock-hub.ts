// JetBrains port: a scriptable mock hub for the selftest, the RPC server's mock
// mode (--mock / BLOCKLYPY_BRIDGE_MOCK=1|hubos) and Jest. SelftestMockLayer
// "discovers" one hub when scanning starts; SelftestMockClient "runs" uploads by
// echoing what it received through the real stdout path, then ends the program.
// If a compiled user module contains `raise SomeError("…")`, the run ends with a
// Pybricks-style traceback instead (hub-side names, as the compiler embeds them).
// The HubOS variant (BLOCKLYPY_BRIDGE_MOCK=hubos) needs a slot and keeps
// 20 program slots in memory for move/clear.

import { ClientClassDescriptor, DeviceOSType } from '../src/communication/clients/base-client';
import { MockClient } from '../src/communication/clients/mock-client';
import { BaseLayer, DeviceChangeEvent, LayerDescriptor, LayerKind } from '../src/communication/layers/base-layer';
import { MockDeviceMetadata, MockLayer } from '../src/communication/layers/mock-layer';
import { compiledModules, MAIN_MODULE } from '../src/logic/compile';
import { setState, StateProp } from '../src/logic/state';
import { HUBOS_SPIKE_SLOTS } from '../src/spike';

export const MOCK_HUB_NAME = 'Mock SPIKE Prime';
export const MOCK_HUBOS_HUB_NAME = 'Mock HubOS SPIKE';

type Upload = { data: Uint8Array; slot: number; filename?: string; traceback?: string };

/** MockClient that "runs" uploads: echoes what it received through the real stdout path. */
export class SelftestMockClient extends MockClient {
    protected readonly _slots = new Map<number, Upload>();
    private _last: Upload | undefined;
    private _runTimer: NodeJS.Timeout | undefined;

    public override async action_upload(
        data: Uint8Array,
        slot: number,
        filename?: string,
        _progressCb?: (incrementPct: number) => void,
    ) {
        this._last = { data, slot, filename, traceback: mockTraceback() };
        this._slots.set(slot, this._last);
        return Promise.resolve();
    }

    public override async action_start(slot?: number) {
        const upload = typeof slot === 'number' && this._slots.has(slot) ? this._slots.get(slot) : this._last;
        if (this.classDescriptor.requiresSlot && (typeof slot !== 'number' || !this._slots.has(slot)))
            return Promise.resolve(); // HubOS: empty slot → heart screen, nothing runs
        setState(StateProp.Running, true);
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
                if (upload?.traceback) await this.handleWriteStdout(upload.traceback);
                else await this.handleWriteStdout('[mock hub] program finished\n');
                setState(StateProp.Running, false);
            })();
        }, 100);
        return Promise.resolve();
    }

    public override async action_stop() {
        clearTimeout(this._runTimer);
        setState(StateProp.Running, false);
        return Promise.resolve();
    }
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
