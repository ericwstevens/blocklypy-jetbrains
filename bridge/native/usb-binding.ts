// JetBrains port: replaces node-gyp-build for usb (see resolve.ts).
import { loadNative } from './resolve';

export = function usbBinding(_dir?: string): unknown {
    return loadNative('usb');
};
