// JetBrains port: picks the upstream connection layers the bridge runs with.
import { BaseLayer } from '../src/communication/layers/base-layer';
import { log } from './log';
import { SelftestHubOSMockLayer, SelftestMockLayer } from './mock-hub';
import { patchNobleUnsubscribe, patchPybricksBleClient } from './patches';

export interface LayerOptions {
    /** true: mock hub (no OS); 'hubos': mock HubOS hub with slots */
    mock: boolean | 'hubos';
    ble: boolean;
    usb: boolean;
}

export function loadBridgeLayers(opts: LayerOptions): (typeof BaseLayer)[] {
    if (opts.mock === 'hubos') return [SelftestHubOSMockLayer];
    if (opts.mock) return [SelftestMockLayer];
    const layers: (typeof BaseLayer)[] = [];
    if (opts.ble) {
        // lazy require (not import()): noble loads only when BLE is wanted, same chunk
        const { BLELayer } =
            require('../src/communication/layers/ble-layer') as typeof import('../src/communication/layers/ble-layer');
        layers.push(BLELayer);
        patchPybricksBleClient();
        patchNobleUnsubscribe();
    }
    if (opts.usb) {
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
