// JetBrains port: upstream device autodetect + Pybricks template creation
// (src/pybricks/autodetect/{detection-logic,template-creation}.ts) without UI.
//
// - `autodetect`: upstream autodetectPybricksHub() (runs asset/python-libs/
//   hub-autodetect.py in the hub's REPL: it only reads PUPDevice(port).info()
//   per port and never moves a motor), then upstream detectMotorPair() with the
//   robot-sizing panel replaced by a hook that records what upstream would post
//   to the AutoDetectWebview (`initialize`) and answers "cancel" (defaults).
// - `autodetect.createTemplate`: upstream detectMotorPair() again, this time
//   answered with the sizes the webview submitted, then the template text. The
//   IDE asks for the hub type (when not detected) and the target folder.
//
// Upstream's template header helpers are private (template-creation.ts
// getTemplateContext / generateFileHeader / enhanceTemplate), so they are
// mirrored below; bridge/test/rpc-autodetect.test.ts compares the result with
// upstream selectHubTemplate() so drift is caught.

import * as fs from 'fs';
import * as path from 'path';
import * as vscode from 'vscode';
import { BaseClient } from '../src/communication/clients/base-client';
import { PybricksBleClient } from '../src/communication/clients/pybricks-ble-client';
import { ConnectionManager } from '../src/communication/connection-manager';
import { HubTypeDescriptors, HubTypeDescriptorType } from '../src/pybricks/autodetect/const';
import {
    autodetectPybricksHub,
    detectMotorPair,
    DeviceObjectType,
} from '../src/pybricks/autodetect/detection-logic';
import { generateDeviceInitCode } from '../src/pybricks/autodetect/template-creation';
import { resolveGitAuthor } from '../src/utils/git-detection';
import { AutodetectPanel } from '../src/views/autodetect-panel';
import { SelftestMockClient } from './mock-hub';

/** upstream AUTODETECT_DEFAULT_* (detection-logic.ts), used when the sizing panel is cancelled */
export const DEFAULT_WHEEL_DIAMETER = 56;
export const DEFAULT_AXLE_TRACK = 104;
export const DEFAULT_TEMPLATE_FILENAME = 'main.py';

type SizingOptions = Parameters<typeof AutodetectPanel.show>[1];
type SizingAnswer = { wheel_diameter: number; axle_track: number } | undefined;

/** AutoDetectWebview `initialize` payload (without `command`), exactly as upstream builds it. */
export interface AutodetectSizing {
    hubType: string;
    wheelDiameter: number;
    axleTrack: number;
    wheelPorts: string;
    devices: { port?: string; description?: string }[];
}

export interface HubTypeInfo {
    hubType: string;
    label: string;
}

export interface AutodetectResult {
    /** connected hub's name, null without a hub */
    hubName: string | null;
    /** detected hub type; null → the IDE asks (pick from `hubTypes`) */
    hubType: HubTypeInfo | null;
    /** detected devices, upstream DeviceObjectType (port order), without the DriveBase */
    devices: DeviceObjectType[];
    /** robot sizing page data (2+ motors found), else null (no page) */
    sizing: AutodetectSizing | null;
    /** every hub type the template supports (upstream quick-pick list) */
    hubTypes: HubTypeInfo[];
}

export interface CreateTemplateParams {
    /** hub type id, e.g. "PrimeHub" (default: the last autodetect's) */
    hubType?: string;
    /** autodetect result `devices` (default: the last autodetect's, else none) */
    devices?: DeviceObjectType[];
    /** what the sizing page submits (mm); absent = upstream defaults (cancel) */
    wheelDiameter?: number;
    axleTrack?: number;
    /** folder to write the file to; absent = only return the code */
    targetDir?: string;
    /** file name (default main.py); a free name is chosen if it exists */
    filename?: string;
}

export interface CreateTemplateResult {
    path: string | null;
    code: string;
}

// ------------------------------------------------------------ sizing panel hook

let sizingHandler: (o: SizingOptions) => SizingAnswer = () => undefined;
let panelHooked = false;

/** Replace upstream's webview panel: no UI in the bridge. */
function hookSizingPanel() {
    if (panelHooked) return;
    panelHooked = true;
    AutodetectPanel.show = (_context, options) => Promise.resolve(sizingHandler(options));
}

let sizingQueue: Promise<unknown> = Promise.resolve();

/** Run fn with `handler` answering the sizing panel; calls are serialised (one handler at a time). */
function withSizing<T>(handler: (o: SizingOptions) => SizingAnswer, fn: () => Promise<T>): Promise<T> {
    hookSizingPanel();
    const run = sizingQueue.then(async () => {
        sizingHandler = handler;
        try {
            return await fn();
        } finally {
            sizingHandler = () => undefined;
        }
    });
    sizingQueue = run.catch(() => undefined);
    return run;
}

/** What AutodetectPanel posts as `initialize` (autodetect-panel.ts constructor). */
function sizingPayload(o: SizingOptions): AutodetectSizing {
    return {
        hubType: o.hubType,
        wheelDiameter: o.wheelDiameter,
        axleTrack: o.axleTrack,
        wheelPorts: o.wheelPorts,
        devices: o.devices.map((d) => ({ port: d.port, description: d.description })),
    };
}

// ------------------------------------------------------------ mock support

let instanceofPatched = false;

/**
 * Upstream accepts only `instanceof PybricksBleClient` with the Pybricks OS. Let a
 * mock hub that is flagged `autodetectAsPybricks` pass too (mock mode / Jest only:
 * real clients are unaffected).
 */
function patchPybricksInstanceofForMock() {
    if (instanceofPatched) return;
    instanceofPatched = true;
    const base = Function.prototype[Symbol.hasInstance];
    Object.defineProperty(PybricksBleClient, Symbol.hasInstance, {
        configurable: true,
        value(this: unknown, o: unknown) {
            if (base.call(this as () => void, o)) return true;
            return this === PybricksBleClient && o instanceof SelftestMockClient && o.autodetectAsPybricks;
        },
    });
}

// ------------------------------------------------------------ autodetect

let last: { hubType: HubTypeDescriptorType | undefined; devices: DeviceObjectType[] } | undefined;

const hubTypeInfo = (h: HubTypeDescriptorType): HubTypeInfo => ({ hubType: h.hubType, label: h.label });

/** Upstream detection for the connected hub (empty result for non-Pybricks / no hub, like upstream). */
export async function runAutodetect(): Promise<AutodetectResult> {
    const client: BaseClient | undefined = ConnectionManager.client;
    const mock = client instanceof SelftestMockClient && client.supportsRepl ? client : undefined;
    if (mock) {
        patchPybricksInstanceofForMock();
        mock.autodetectAsPybricks = true;
    }
    let detected: Awaited<ReturnType<typeof autodetectPybricksHub>>;
    try {
        detected = await autodetectPybricksHub(() => Promise.resolve(''));
    } finally {
        if (mock) mock.autodetectAsPybricks = false;
    }
    const { hubType } = detected;
    const devices = Object.values(detected.devices);
    last = { hubType, devices: structuredClone(devices) };

    let sizing: AutodetectSizing | null = null;
    if (hubType) {
        // upstream asks for the sizing inside detectMotorPair (only with 2+ motors)
        const rec = toRecord(devices);
        await withSizing(
            (o) => {
                sizing = sizingPayload(o);
                return undefined;
            },
            () => detectMotorPair(rec, hubType),
        );
    }
    return {
        hubName: client?.connected ? (client.name ?? null) : null,
        hubType: hubType ? hubTypeInfo(hubType) : null,
        devices,
        sizing,
        hubTypes: HubTypeDescriptors.map(hubTypeInfo),
    };
}

function toRecord(devices: DeviceObjectType[]): Record<string, DeviceObjectType> {
    const rec: Record<string, DeviceObjectType> = {};
    devices.forEach((d, i) => (rec[d.variable ?? `device_${i}`] = structuredClone(d)));
    return rec;
}

// ------------------------------------------------------------ template

/** Mirror of upstream PYBRICKS_BASE_TEMPLATE (template-creation.ts). */
const baseTemplate = (hubType: string) => `from pybricks.hubs import ${hubType}
from pybricks.pupdevices import Motor, ColorSensor, UltrasonicSensor, ForceSensor
from pybricks.parameters import Button, Color, Direction, Port, Side, Stop
from pybricks.robotics import DriveBase
from pybricks.tools import wait, StopWatch

`;

/** Mirror of upstream getTemplateContext + generateFileHeader (template-creation.ts). */
async function fileHeader(filename: string, hubType: HubTypeDescriptorType): Promise<string> {
    const date = new Date().toISOString().split('T')[0];
    const workspaceName = vscode.workspace.workspaceFolders?.[0]?.name;
    let author: string | undefined;
    try {
        author = (await resolveGitAuthor()).name;
    } catch {
        author = undefined;
    }
    const client = ConnectionManager.client;
    const connectedDevice = client ? `${client.name}, ${hubType.label}` : undefined;

    const lines: string[] = ['"""', filename];
    lines.push('');
    if (author) lines.push(`Author: ${author}`);
    lines.push(`Date: ${date}`);
    if (workspaceName) lines.push(`Project: ${workspaceName}`);
    if (connectedDevice) lines.push(`Hub: ${connectedDevice}`);
    lines.push('"""', '');
    return lines.join('\n');
}

const positive = (v: unknown, name: string) => {
    if (v === undefined || v === null) return undefined;
    if (typeof v !== 'number' || !Number.isFinite(v) || v <= 0) throw new TypeError(`${name} must be a positive number`);
    return v;
};

/** Build (and optionally write) the template; throws TypeError on bad params. */
export async function createTemplate(p: CreateTemplateParams): Promise<CreateTemplateResult> {
    const id = p.hubType ?? last?.hubType?.hubType;
    const hubType = HubTypeDescriptors.find((h) => h.hubType === id);
    if (!hubType)
        throw new TypeError(
            `hubType must be one of ${HubTypeDescriptors.map((h) => h.hubType).join(', ')} (got ${String(id)})`,
        );
    if (p.devices !== undefined && !Array.isArray(p.devices)) throw new TypeError('devices must be an array');
    const filename = p.filename ?? DEFAULT_TEMPLATE_FILENAME;
    if (typeof filename !== 'string' || !filename || filename !== path.basename(filename))
        throw new TypeError('filename must be a plain file name');
    if (p.targetDir !== undefined && (typeof p.targetDir !== 'string' || !path.isAbsolute(p.targetDir)))
        throw new TypeError('targetDir must be an absolute path');
    const wd = positive(p.wheelDiameter, 'wheelDiameter');
    const at = positive(p.axleTrack, 'axleTrack');

    const rec = toRecord(p.devices ?? last?.devices ?? []);
    await withSizing(
        () =>
            wd === undefined && at === undefined
                ? undefined // upstream: cancelled → defaults
                : { wheel_diameter: wd ?? DEFAULT_WHEEL_DIAMETER, axle_track: at ?? DEFAULT_AXLE_TRACK },
        () => detectMotorPair(rec, hubType),
    );

    let target: string | null = null;
    let name = filename;
    if (p.targetDir) {
        target = freePath(p.targetDir, filename);
        name = path.basename(target);
    }
    const code =
        (await fileHeader(name, hubType)) +
        baseTemplate(hubType.hubType) +
        generateDeviceInitCode(hubType, Object.values(rec), false);
    if (target) {
        await fs.promises.mkdir(path.dirname(target), { recursive: true });
        await fs.promises.writeFile(target, code, { encoding: 'utf8', flag: 'wx' });
    }
    return { path: target, code };
}

/** dir/name, or dir/stem_2.ext, stem_3.ext, … if taken. */
function freePath(dir: string, name: string) {
    const ext = path.extname(name);
    const stem = name.slice(0, name.length - ext.length);
    let candidate = path.join(dir, name);
    for (let i = 2; fs.existsSync(candidate); i++) candidate = path.join(dir, `${stem}_${i}${ext}`);
    return candidate;
}

/** test hook */
export function __resetAutodetect() {
    last = undefined;
}
