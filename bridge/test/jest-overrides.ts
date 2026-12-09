// JetBrains port: Jest equivalent of webpack.bridge.js module replacement.
// Import this FIRST in bridge tests: `vscode` → the shim, UI-only upstream
// modules → bridge/overrides/*, and mpy-cross → a fast fake that records what
// it compiled (so tests can check which text — disk or unsaved buffer — was used).
import * as path from 'path';

process.env.BLOCKLYPY_BRIDGE_ROOT ??= path.resolve(__dirname, '..', '..');

jest.mock('vscode', () => jest.requireActual('../vscode-shim'), { virtual: true });
jest.mock('../../src/extension', () => jest.requireActual('../overrides/extension'));
jest.mock('../../src/extension/commands', () => jest.requireActual('../overrides/commands'));
jest.mock('../../src/extension/debug-channel', () => jest.requireActual('../overrides/debug-channel'));
jest.mock('../../src/extension/diagnostics', () => jest.requireActual('../overrides/diagnostics'));
jest.mock('../../src/extension/statusbar', () => jest.requireActual('../overrides/statusbar'));
jest.mock('../../src/extension/tree-commands', () => jest.requireActual('../overrides/tree-commands'));
jest.mock('../../src/views/BlocklypyViewerProvider', () =>
    jest.requireActual('../overrides/blocklypy-viewer-provider'),
);
jest.mock('../../src/views/DatalogView', () => jest.requireActual('../overrides/datalog-view'));
jest.mock('../../src/debug-tunnel/debugtunnel-appdata-helper', () =>
    jest.requireActual('../overrides/debugtunnel-appdata-helper'),
);

/** Sources passed to the fake mpy-cross, in order. */
export const compiledSources: { path: string; content: string }[] = [];

jest.mock('@pybricks/mpy-cross-v6', () => ({
    compile: (file: string, content: string) => {
        compiledSources.push({ path: file, content });
        if (/SYNTAX ERROR/.test(content)) return Promise.resolve({ status: 1, mpy: undefined, err: ['SyntaxError'] });
        // 'M', version 6, then the source text (enough for the mock hub's decoder)
        const mpy = new Uint8Array([0x4d, 6, 0, 0, ...Buffer.from(content, 'utf8')]);
        return Promise.resolve({ status: 0, mpy });
    },
}));

// Test hygiene only: upstream withTimeout() leaves its timer running after the
// promise settles (15 s per connect), which keeps the Jest worker alive.
jest.mock('../../src/utils/async', () => {
    const actual = jest.requireActual('../../src/utils/async');
    return {
        ...actual,
        withTimeout: <T>(promise: Promise<T>, timeout: number) => {
            let timer: NodeJS.Timeout | undefined;
            return Promise.race([
                promise,
                new Promise<undefined>((_, rej) => {
                    timer = setTimeout(() => rej(new Error('Operation timed out')), timeout);
                }),
            ]).finally(() => clearTimeout(timer));
        },
    };
});
