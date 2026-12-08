// JetBrains port: replaces node-gyp-build for @stoprocent/noble (see resolve.ts).
import { loadNative } from './resolve';

export = function nobleBinding(_dir?: string): unknown {
    return loadNative('@stoprocent/noble');
};
