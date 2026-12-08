// JetBrains port: a scriptable mock hub for the selftest, the RPC server's mock
// mode (--mock / BLOCKLYPY_BRIDGE_MOCK=1) and Jest. SelftestMockLayer "discovers"
// one hub when scanning starts; SelftestMockClient "runs" uploads by echoing what
// it received through the real stdout path, then ends the program.

import { MockClient } from '../src/communication/clients/mock-client';
import { BaseLayer, DeviceChangeEvent, LayerDescriptor, LayerKind } from '../src/communication/layers/base-layer';
import { MockDeviceMetadata, MockLayer } from '../src/communication/layers/mock-layer';
import { setState, StateProp } from '../src/logic/state';

export const MOCK_HUB_NAME = 'Mock SPIKE Prime';

/** MockClient that "runs" uploads: echoes what it received through the real stdout path. */
export class SelftestMockClient extends MockClient {
    private _upload: { data: Uint8Array; slot: number; filename?: string } | undefined;
    private _runTimer: NodeJS.Timeout | undefined;

    public override async action_upload(
        data: Uint8Array,
        slot: number,
        filename?: string,
        _progressCb?: (incrementPct: number) => void,
    ) {
        this._upload = { data, slot, filename };
        return Promise.resolve();
    }

    public override async action_start(slot?: number) {
        const upload = this._upload;
        setState(StateProp.Running, true);
        this._runTimer = setTimeout(() => {
            void (async () => {
                await this.handleWriteStdout(
                    `[mock hub] slot ${slot ?? '-'}: ${upload?.filename} (${upload?.data.byteLength ?? 0} bytes)\n`,
                );
                for (const m of upload ? decodeMultiMpy(upload.data) : []) {
                    await this.handleWriteStdout(
                        `[mock hub]   module ${m.name}: ${m.size} bytes mpy v${m.version}\n`,
                    );
                }
                await this.handleWriteStdout('[mock hub] program finished\n');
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

/** Parse the multi-file blob built by compileWorkerAsync: [u32le len][name\0][mpy]... */
export function decodeMultiMpy(data: Uint8Array) {
    const out: { name: string; size: number; version: number }[] = [];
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

    public override async startScanning(): Promise<void> {
        setTimeout(() => {
            const metadata = new MockDeviceMetadata(MockClient.deviceType);
            metadata.mockid = MOCK_HUB_NAME;
            this._allDevices.set(metadata.id, metadata);
            this._deviceChange.fire({ metadata, layer: this } satisfies DeviceChangeEvent);
        }, 200);
        return Promise.resolve();
    }

    public override stopScanning(): void {}

    public override async connect(id: string, devtype: string): Promise<void> {
        const metadata = this._allDevices.get(id);
        if (!metadata) throw new Error(`Device ${id} not found.`);
        BaseLayer.activeClient = new SelftestMockClient(metadata, this);
        // skip MockLayer.connect (it would install a plain MockClient)
        await BaseLayer.prototype.connect.call(this, id, devtype);
    }
}

