// JetBrains port: load native addons from <root>/prebuilds via the same resolver
// the extension uses (src/utils/prebuild-resolver.ts). webpack.bridge.js routes
// noble's and usb's `require('node-gyp-build')(dir)` here; `dir` is ignored.
import * as path from 'path';
import {
    getNativePrebuildPath,
    NativeModuleName,
    PrebuildResolveOptions,
} from '../../src/utils/prebuild-resolver';

declare const __non_webpack_require__: NodeJS.Require;

/** dist/bridge.js → its parent holds prebuilds/ (repo root, or plugin resources). */
export function prebuildsRoot(): string {
    return process.env.BLOCKLYPY_PREBUILDS_ROOT ?? path.resolve(__dirname, '..');
}

export function loadNative(moduleName: NativeModuleName): unknown {
    const file = getNativePrebuildPath(moduleName, { rootDir: prebuildsRoot() });
    return __non_webpack_require__(file);
}

/**
 * @stoprocent/bluetooth-hci-socket's addon (Linux BLE) sits next to noble's in
 * prebuilds/<platform>/ with the same tag suffix (glibc/musl/armv6/armv7/armv8).
 */
export function hciSocketPrebuildPath(options: Omit<PrebuildResolveOptions, 'rootDir'> = {}): string {
    const noble = getNativePrebuildPath('noble', { ...options, rootDir: prebuildsRoot() });
    const file = path
        .basename(noble)
        .replace('@stoprocent+noble', '@stoprocent+bluetooth-hci-socket');
    return path.join(path.dirname(noble), file);
}

export function loadHciSocketNative(): unknown {
    return __non_webpack_require__(hciSocketPrebuildPath());
}
