// JetBrains port: runtime patches applied to upstream classes from bridge code
// (kept here instead of editing src/ so upstream merges stay cheap).
import { log } from './log';

/**
 * Pybricks profile event 3 = PBIO_PYBRICKS_EVENT_WRITE_TELEMETRY (pybricks-micropython
 * lib/pbio/include/pbio/protocol.h, "Since: Unreleased"): live port/sensor telemetry
 * that newer firmware streams while connected. Upstream's EventType enum stops at
 * WriteAppData = 2 and console.warn()s every unknown event, which floods the log.
 */
export const PYBRICKS_EVENT_WRITE_TELEMETRY = 3;

let pybricksBlePatched = false;

/** Make PybricksBleClient ignore telemetry events quietly (debug log once). */
export function patchPybricksBleClient() {
    if (pybricksBlePatched) return;
    pybricksBlePatched = true;

    const { PybricksBleClient } =
        require('../src/communication/clients/pybricks-ble-client') as typeof import('../src/communication/clients/pybricks-ble-client');
    type Handler = (this: unknown, data: Buffer) => Promise<void>;
    const proto = PybricksBleClient.prototype as unknown as { handleIncomingData: Handler };
    const upstream = proto.handleIncomingData;
    let telemetrySeen = false;

    proto.handleIncomingData = function (this: unknown, data: Buffer) {
        if (data.length > 0 && data[0] === PYBRICKS_EVENT_WRITE_TELEMETRY) {
            if (!telemetrySeen) {
                telemetrySeen = true;
                log('debug', 'hub sends Pybricks telemetry events (type 3); ignoring them');
            }
            return Promise.resolve();
        }
        return upstream.call(this, data);
    };
}

let nobleUnsubscribePatched = false;

/**
 * Root cause of the bridge dying at program end / disconnect (exit code 7):
 * PybricksBleClient's exit stack does `void characteristic.unsubscribeAsync()` and then
 * disconnects the peripheral. noble wraps unsubscribeAsync in _withDisconnectHandler,
 * which rejects the still-pending unsubscribe with the disconnect *reason* — `undefined`
 * for a normal local disconnect. Nobody handles that rejection; VS Code just logs it,
 * but in plain Node (with emscripten's rethrowing handlers) it kills the process.
 *
 * Mark every unsubscribeAsync() promise as handled (debug-log the failure). Callers
 * that await it still see the rejection; fire-and-forget callers no longer crash us.
 */
export function patchNobleUnsubscribe() {
    if (nobleUnsubscribePatched) return;
    nobleUnsubscribePatched = true;

    type Unsubscribe = (this: { uuid?: string }) => Promise<void>;
    const Characteristic = require('@stoprocent/noble/lib/characteristic') as {
        prototype: { unsubscribeAsync: Unsubscribe; uuid?: string };
    };
    const proto = Characteristic.prototype;
    const upstream = proto.unsubscribeAsync;
    proto.unsubscribeAsync = function (this: { uuid?: string }) {
        const pending = upstream.call(this);
        pending.catch((reason: unknown) =>
            log('debug', `unsubscribe ${this.uuid ?? '?'} ended by disconnect:`, reason),
        );
        return pending;
    };
}
