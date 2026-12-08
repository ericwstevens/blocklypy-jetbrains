// JetBrains port: hardware smoke test through the upstream connection stack.
//
//   --selftest scan [--timeout 15] [--mock] [--no-usb] [--no-ble]
//       Initialize the BLE (+ USB) layers via ConnectionManager and print one
//       line per hub found, plus a `hub-info name=… firmware=… hubType=…` line
//       once the hub type is advertised (firmware needs a connection: "unknown").
//       Exit 0 if any, else "hub not found — is it on?", exit 2.
//
//   --selftest run <file.py> [--name <hub>] [--timeout 60] [--scan-timeout 15]
//                  [--slot N] [--mock] [--no-usb] [--no-ble]
//       Connect to the named (or first) hub, compile + upload + start the file
//       with the upstream runAsync() path, print `hub-info …` (firmware, hub type,
//       Pybricks profile as software) after connecting, stream program stdout and
//       exit when the program ends (0) or on timeout (3).
//
// Exit codes: 0 ok, 1 error, 2 hub not found / not connected, 3 run timeout,
// 64 usage. Selftest results go to stdout; diagnostics go to stderr.

import * as fs from 'fs';
import * as path from 'path';
import { DeviceMetadata } from '../src/communication';
import { BaseClient } from '../src/communication/clients/base-client';
import { MockClient } from '../src/communication/clients/mock-client';
import { ConnectionManager } from '../src/communication/connection-manager';
import { BaseLayer, DeviceChangeEvent, LayerDescriptor, LayerKind } from '../src/communication/layers/base-layer';
import { MockDeviceMetadata, MockLayer } from '../src/communication/layers/mock-layer';
import { runAsync } from '../src/logic/run';
import { HubTypeDescriptors } from '../src/pybricks/autodetect/const';
import {
    decodePnpId,
    getHubTypeName,
    PnpId,
    pnpIdUUID,
} from '../src/pybricks/ble-device-info-service/protocol';
import { UUIDu } from '../src/communication/utils';
import { onStateChange, setState, StateProp } from '../src/logic/state';
import { log, writeStdout } from './log';
import { patchNobleUnsubscribe, patchPybricksBleClient } from './patches';
import { settings } from './settings';
import { registerBridgeStateSagas } from './state-sagas';
import { setUiHandlers } from './ui';
import { __setActiveDocument } from './vscode-shim';

const EXIT_OK = 0;
const EXIT_ERROR = 1;
const EXIT_NOT_FOUND = 2;
const EXIT_TIMEOUT = 3;
const EXIT_USAGE = 64;

type Args = {
    cmd: string | undefined;
    file: string | undefined;
    name: string | undefined;
    timeout: number | undefined;
    scanTimeout: number;
    slot: number;
    mock: boolean;
    usb: boolean;
    ble: boolean;
};

function parseArgs(argv: string[]): Args {
    const args: Args = {
        cmd: undefined,
        file: undefined,
        name: undefined,
        timeout: undefined,
        scanTimeout: 15,
        slot: 0,
        mock: false,
        usb: true,
        ble: true,
    };
    const num = (v: string | undefined, flag: string) => {
        const n = Number(v);
        if (!v || !Number.isFinite(n) || n < 0) throw new Error(`${flag} needs a number`);
        return n;
    };
    for (let i = 0; i < argv.length; i++) {
        const a = argv[i];
        switch (a) {
            case '--name':
                args.name = argv[++i];
                break;
            case '--timeout':
                args.timeout = num(argv[++i], a);
                break;
            case '--scan-timeout':
                args.scanTimeout = num(argv[++i], a);
                break;
            case '--slot':
                args.slot = num(argv[++i], a);
                break;
            case '--mock':
                args.mock = true;
                break;
            case '--no-usb':
                args.usb = false;
                break;
            case '--no-ble':
                args.ble = false;
                break;
            default:
                if (a.startsWith('--')) throw new Error(`unknown option ${a}`);
                if (!args.cmd) args.cmd = a;
                else if (!args.file) args.file = a;
                else throw new Error(`unexpected argument ${a}`);
        }
    }
    return args;
}

const USAGE = `usage:
  node dist/bridge.js --selftest scan [--timeout 15] [--mock] [--no-usb] [--no-ble]
  node dist/bridge.js --selftest run <file.py> [--name <hub>] [--timeout 60]
                      [--scan-timeout 15] [--slot 0] [--mock] [--no-usb] [--no-ble]
`;

// ---------------------------------------------------------------- mock hub

/** MockClient that "runs" uploads: echoes what it received through the real stdout path. */
class SelftestMockClient extends MockClient {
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
function decodeMultiMpy(data: Uint8Array) {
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
class SelftestMockLayer extends MockLayer {
    public static override readonly descriptor: LayerDescriptor = {
        id: 'selftest-mock',
        name: 'Mock',
        kind: LayerKind.MOCK,
        canScan: true,
    } as const;

    public override async startScanning(): Promise<void> {
        setTimeout(() => {
            const metadata = new MockDeviceMetadata(MockClient.deviceType);
            metadata.mockid = 'Mock SPIKE Prime';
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

// ---------------------------------------------------------------- helpers

function loadLayers(args: Args): (typeof BaseLayer)[] {
    if (args.mock) return [SelftestMockLayer];
    const layers: (typeof BaseLayer)[] = [];
    if (args.ble) {
        // lazy require (not import()): noble loads only when BLE is wanted, same chunk
        const { BLELayer } =
            require('../src/communication/layers/ble-layer') as typeof import('../src/communication/layers/ble-layer');
        layers.push(BLELayer);
        patchPybricksBleClient();
        patchNobleUnsubscribe();
    }
    if (args.usb) {
        try {
            const { USBLayer } =
                require('../src/communication/layers/usb-layer') as typeof import('../src/communication/layers/usb-layer');
            layers.push(USBLayer);
        } catch (e) {
            log('warn', 'USB layer unavailable, continuing with BLE only:', e);
        }
    }
    return layers;
}

function osOf(deviceType: string) {
    return deviceType.split('-')[0]; // pybricks-ble → pybricks, hubos-usb → hubos
}

function describeDevice(e: DeviceChangeEvent) {
    const m = e.metadata;
    const rssi = m.rssi === undefined ? '-' : String(m.rssi);
    return (
        `hub name=${JSON.stringify(m.name ?? '')} type=${osOf(m.deviceType)}` +
        ` devtype=${m.deviceType} id=${JSON.stringify(m.id)} rssi=${rssi}` +
        ` layer=${e.layer.descriptor.kind ?? e.layer.descriptor.id}`
    );
}

function hubTypeLabel(pnp: PnpId | undefined): string | undefined {
    if (!pnp) return undefined;
    const known = HubTypeDescriptors.find(
        (h) =>
            h.productId === pnp.productId &&
            (h.productVersion === undefined || h.productVersion === pnp.productVersion),
    );
    return known?.label ?? getHubTypeName(pnp);
}

/** Pybricks hubs advertise their PnP ID as service data (UUID 0x2A50) in the scan response. */
function advertisedPnpId(m: DeviceMetadata): PnpId | undefined {
    const adv = (m as { peripheral?: { advertisement?: { serviceData?: { uuid: string; data: Buffer }[] } } })
        .peripheral?.advertisement;
    const sd = adv?.serviceData?.find((d) => d?.uuid && UUIDu.equalUuids(d.uuid, pnpIdUUID));
    if (!sd?.data || sd.data.length < 7) return undefined;
    return decodePnpId(new DataView(sd.data.buffer, sd.data.byteOffset, sd.data.byteLength));
}

const q = (v: string | undefined) => JSON.stringify(v ?? '');

/** `hub-info` line from advertisement data (firmware is only readable once connected). */
function describeAdvertisedHub(m: DeviceMetadata): string | undefined {
    const hubType = hubTypeLabel(advertisedPnpId(m));
    if (!hubType) return undefined;
    return `hub-info name=${q(m.name)} firmware=${q('unknown')} hubType=${q(hubType)} source=advertisement`;
}

/** `hub-info` line from a connected client (device-info service / HubOS info response). */
function describeConnectedHub(client: BaseClient, m: DeviceMetadata): string {
    const kvp = new Map(client.descriptionKVP);
    const pnp = (client as { pnpId?: PnpId }).pnpId ?? advertisedPnpId(m);
    const hubType = kvp.get('hub') ?? hubTypeLabel(pnp);
    const extra = kvp.has('software') ? ` software=${q(kvp.get('software'))}` : '';
    return (
        `hub-info name=${q(client.name ?? m.name)} firmware=${q(kvp.get('firmware') ?? 'unknown')}` +
        ` hubType=${q(hubType)}${extra} devtype=${m.deviceType} source=connection`
    );
}

function sleep(ms: number) {
    return new Promise((r) => setTimeout(r, ms));
}

/** Start layers + scanning in the background; returns a stop function. */
function startStack(layers: (typeof BaseLayer)[]) {
    ConnectionManager.initialize(layers).catch((e: unknown) =>
        log('warn', 'ConnectionManager.initialize:', e),
    );
}

async function shutdown() {
    try {
        await Promise.race([ConnectionManager.disconnect(), sleep(5000)]);
    } catch (e) {
        log('debug', 'disconnect:', e);
    }
    try {
        ConnectionManager.finalize();
    } catch (e) {
        log('debug', 'finalize:', e);
    }
}

function installSelftestUi(args: Args) {
    setUiHandlers({
        // non-interactive: accept the first choice (e.g. the mock "connect?" prompt)
        showMessage: (level, message, items, modal) => {
            log(level === 'info' ? 'info' : level, `[ui${modal ? ':modal' : ''}] ${message}`);
            if (items.length) log('info', `[ui] auto-answer: ${items[0]}`);
            return Promise.resolve(items[0]);
        },
        // slot picker (HubOS) gets --slot, anything else the first item
        showQuickPick: (items, options) => {
            const labels = items.map((i) => (typeof i === 'string' ? i : i.label));
            const slotIdx = labels.indexOf(String(args.slot));
            const idx = /slot/i.test(options?.placeHolder ?? '') && slotIdx >= 0 ? slotIdx : 0;
            log('info', `[ui] quickPick "${options?.placeHolder ?? ''}" → ${labels[idx]}`);
            return Promise.resolve(items.length ? idx : undefined);
        },
    });
}

// ---------------------------------------------------------------- commands

async function scan(args: Args): Promise<number> {
    const timeoutSec = args.timeout ?? args.scanTimeout;
    const seen = new Set<string>();
    const infoShown = new Set<string>();
    ConnectionManager.onDeviceChange((e) => {
        const id = e.metadata.id;
        if (!seen.has(id)) {
            seen.add(id);
            writeStdout(describeDevice(e) + '\n');
        }
        // the PnP ID arrives with the scan response, possibly after the first advertisement
        if (!infoShown.has(id)) {
            const info = describeAdvertisedHub(e.metadata);
            if (info) {
                infoShown.add(id);
                writeStdout(info + '\n');
            }
        }
    });

    startStack(loadLayers(args));
    log('info', `scanning for ${timeoutSec}s...`);
    await sleep(timeoutSec * 1000);
    await shutdown();

    if (seen.size === 0) {
        writeStdout('hub not found — is it on?\n');
        return EXIT_NOT_FOUND;
    }
    return EXIT_OK;
}

async function run(args: Args): Promise<number> {
    if (!args.file) {
        process.stderr.write(USAGE);
        return EXIT_USAGE;
    }
    const file = path.resolve(args.file);
    const content = fs.readFileSync(file, 'utf8');
    const timeoutSec = args.timeout ?? 60;

    // 1. discover the named (or first) hub
    const found = new Promise<DeviceChangeEvent>((resolve) => {
        const d = ConnectionManager.onDeviceChange((e) => {
            if (args.name && e.metadata.name !== args.name) return;
            d.dispose();
            resolve(e);
        });
    });
    startStack(loadLayers(args));
    log('info', `looking for ${args.name ? `"${args.name}"` : 'any hub'} (${args.scanTimeout}s)...`);
    const hit = await Promise.race([found, sleep(args.scanTimeout * 1000).then(() => undefined)]);
    if (!hit) {
        writeStdout('hub not found — is it on?\n');
        await shutdown();
        return EXIT_NOT_FOUND;
    }
    log('info', describeDevice(hit));

    // 2. connect (ConnectionManager.connect reports errors via showWarning, not throw)
    const meta: DeviceMetadata = hit.metadata;
    await ConnectionManager.connect(meta.id, meta.deviceType);
    const client = ConnectionManager.client;
    if (!client?.connected) {
        log('error', `could not connect to ${meta.id}`);
        await shutdown();
        return EXIT_NOT_FOUND;
    }
    log('info', `connected: ${client.description}`);
    writeStdout(describeConnectedHub(client, meta) + '\n');
    client.onStdout((text) => writeStdout(text));

    // 3. watch program state, then compile + upload + start via upstream runAsync
    let sawRunning = false;
    const ended = new Promise<void>((resolve) => {
        const d = onStateChange((e) => {
            if (e.prop !== StateProp.Running) return;
            if (e.value) sawRunning = true;
            else if (sawRunning) {
                d.dispose();
                resolve();
            }
        });
    });

    __setActiveDocument({ fsPath: file, content, languageId: 'python' });
    let code = EXIT_OK;
    try {
        await runAsync({ noDebug: true });
        log('info', `started ${path.basename(file)}; waiting up to ${timeoutSec}s for it to end`);
        const result = await Promise.race([
            ended.then(() => 'ended' as const),
            sleep(timeoutSec * 1000).then(() => 'timeout' as const),
        ]);
        if (result === 'timeout') {
            log('warn', `timeout after ${timeoutSec}s, stopping program`);
            await client.action_stop().catch((e: unknown) => log('warn', 'stop:', e));
            code = EXIT_TIMEOUT;
        }
        await sleep(700); // BaseClient flushes partial stdout lines after 500 ms
    } catch (e) {
        log('error', 'run failed:', e);
        code = EXIT_ERROR;
    }
    await shutdown();
    return code;
}

export async function runSelftest(argv: string[]): Promise<number> {
    let args: Args;
    try {
        args = parseArgs(argv);
    } catch (e) {
        process.stderr.write(`${String(e)}\n${USAGE}`);
        return EXIT_USAGE;
    }
    installSelftestUi(args);
    registerBridgeStateSagas();
    // selftest never auto-connects to a remembered device
    settings.set('blocklypy-vscode.autoconnect-last-device', false);

    switch (args.cmd) {
        case 'scan':
            return scan(args);
        case 'run':
            return run(args);
        default:
            process.stderr.write(USAGE);
            return EXIT_USAGE;
    }
}
