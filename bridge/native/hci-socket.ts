// JetBrains port: stand-in for '@stoprocent/bluetooth-hci-socket' (MIT, Sandeep
// Mistry / Marek Serafin), the driver noble's HCI binding (Linux BLE) loads.
// The package is an optional, Linux-only install and the extension build leaves it
// external, so a packaged bridge would have nothing to require. webpack.bridge.js
// aliases it here instead: the 'native' driver mirrors the package's lib/native.js
// (v2.2.3) but loads the addon from <root>/prebuilds via resolve.ts, like noble and
// usb. The 'usb'/'uart' drivers (HCI dongles over libusb or a serial port) are not
// bundled; noble only asks for them on Windows < 10 1703 / FreeBSD or by env var.
import { EventEmitter } from 'events';
import { loadHciSocketNative } from './resolve';

type DriverType = 'default' | 'native' | 'usb' | 'uart' | string;
type HciSocketCtor = new (...args: unknown[]) => EventEmitter & {
    start(): unknown;
    stop(): unknown;
    write(data: Buffer): void;
};

const HCI_COMMAND_PKT = 0x01;
const OGF_HOST_CTL = 0x03;
const OCF_RESET = 0x0003;

let nativeDriver: HciSocketCtor | undefined;

function createNativeDriver(): HciSocketCtor {
    const { BluetoothHciSocket } = loadHciSocketNative() as { BluetoothHciSocket: HciSocketCtor };
    // extend prototype (upstream `inherits`): the addon class gets EventEmitter's methods
    for (const k in EventEmitter.prototype) {
        (BluetoothHciSocket.prototype as unknown as Record<string, unknown>)[k] = (
            EventEmitter.prototype as unknown as Record<string, unknown>
        )[k];
    }

    class BluetoothHciSocketWrapped extends BluetoothHciSocket {
        private _timer?: NodeJS.Timeout;

        override start(): unknown {
            if (this._timer) clearInterval(this._timer);
            // every minute perform a cleanup of connecting devices
            this._timer = setInterval(() => {
                (this as unknown as { cleanup(): void }).cleanup();
            }, 60 * 1000);
            this._timer.unref();
            return super.start();
        }

        override stop(): unknown {
            clearInterval(this._timer);
            return super.stop();
        }

        reset(): void {
            const cmd = Buffer.alloc(4);
            cmd.writeUInt8(HCI_COMMAND_PKT, 0);
            cmd.writeUInt16LE(OCF_RESET | (OGF_HOST_CTL << 10), 1);
            cmd.writeUInt8(0x00, 3);
            this.write(cmd);
        }
    }
    return BluetoothHciSocketWrapped;
}

function notBundled(driver: string): HciSocketCtor {
    return function NotBundledBluetoothHciSocket() {
        throw new Error(`Bluetooth HCI '${driver}' driver is not bundled with the bridge`);
    } as unknown as HciSocketCtor;
}

function unsupported(): HciSocketCtor {
    return function UnsupportedPlatformBluetoothHciSocket() {
        throw new Error('Unsupported platform');
    } as unknown as HciSocketCtor;
}

export function loadDriver(driverType: DriverType, platform: NodeJS.Platform = process.platform): HciSocketCtor {
    switch (driverType) {
        case 'uart':
        case 'usb':
            return notBundled(driverType);
        case 'native':
            return (nativeDriver ??= createNativeDriver());
        case 'default':
            if (process.env.BLUETOOTH_HCI_SOCKET_UART_PORT || process.env.BLUETOOTH_HCI_SOCKET_FORCE_UART)
                return loadDriver('uart', platform);
            if (process.env.BLUETOOTH_HCI_SOCKET_FORCE_USB || platform === 'win32' || platform === 'freebsd')
                return loadDriver('usb', platform);
            if (platform === 'linux' || platform === 'android') return loadDriver('native', platform);
            return unsupported();
        default:
            return unsupported();
    }
}
