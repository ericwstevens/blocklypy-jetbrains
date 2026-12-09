//@ts-check
// JetBrains port: builds the Node sidecar bridge (dist/bridge.js) and the
// scripted RPC session test (dist/rpc-e2e.js, see bridge/test/rpc.e2e.ts).
// Upstream src/ is bundled with `vscode` aliased to bridge/vscode-shim.ts and
// UI-only modules swapped for bridge/overrides/* stand-ins (see OVERRIDES).

'use strict';

const path = require('path');
const webpack = require('webpack');
const CopyWebpackPlugin = require('copy-webpack-plugin');

const isDevelopment = process.env.NODE_ENV?.trim() === 'development';
const ROOT = __dirname;
const SRC = path.join(ROOT, 'src');
const OVR = path.join(ROOT, 'bridge', 'overrides');

/**
 * Upstream modules (absolute path without extension) replaced in the bridge build.
 * Keep each stand-in's exports in sync with what src/ imports from the original.
 */
const OVERRIDES = {
    [path.join(SRC, 'extension')]: path.join(OVR, 'extension.ts'),
    [path.join(SRC, 'extension', 'commands')]: path.join(OVR, 'commands.ts'),
    [path.join(SRC, 'extension', 'debug-channel')]: path.join(OVR, 'debug-channel.ts'),
    [path.join(SRC, 'extension', 'diagnostics')]: path.join(OVR, 'diagnostics.ts'),
    [path.join(SRC, 'extension', 'statusbar')]: path.join(OVR, 'statusbar.ts'),
    [path.join(SRC, 'extension', 'tree-commands')]: path.join(OVR, 'tree-commands.ts'),
    [path.join(SRC, 'views', 'BlocklypyViewerProvider')]: path.join(
        OVR,
        'blocklypy-viewer-provider.ts',
    ),
    [path.join(SRC, 'views', 'DatalogView')]: path.join(OVR, 'datalog-view.ts'),
    [path.join(SRC, 'debug-tunnel', 'debugtunnel-appdata-helper')]: path.join(
        OVR,
        'debugtunnel-appdata-helper.ts',
    ),
};

/**
 * Package imports (bare module requests) from src/ replaced in the bridge build.
 * The stand-in itself imports the real package; its context is outside src/.
 */
const PACKAGE_OVERRIDES = {
    '@pybricks/mpy-cross-v6': path.join(OVR, 'mpy-cross.ts'),
};

/**
 * Native bindings: noble (mac/win) and usb call node-gyp-build(dir). On darwin the
 * repo-root prebuilds/darwin-x64+arm64 holds both noble and serialport binaries, so a
 * plain node-gyp-build(root) picks serialport's node.napi.node for noble. Route those
 * calls through src/utils/prebuild-resolver.ts instead (serialport keeps its own).
 */
const NATIVE_LOADERS = [
    {
        issuer: path.join(ROOT, 'node_modules', '@stoprocent', 'noble') + path.sep,
        loader: path.join(ROOT, 'bridge', 'native', 'noble-binding.ts'),
    },
    {
        issuer: path.join(ROOT, 'node_modules', 'usb') + path.sep,
        loader: path.join(ROOT, 'bridge', 'native', 'usb-binding.ts'),
    },
];

class BridgeOverridesPlugin {
    /** @param {import('webpack').Compiler} compiler */
    apply(compiler) {
        compiler.hooks.normalModuleFactory.tap('BridgeOverridesPlugin', (nmf) => {
            nmf.hooks.beforeResolve.tap('BridgeOverridesPlugin', (data) => {
                const request = data.request;
                if (!request) return;
                if (request === 'node-gyp-build') {
                    const hit = NATIVE_LOADERS.find((n) => data.context.startsWith(n.issuer));
                    if (hit) data.request = hit.loader;
                    return;
                }
                if (!data.context.startsWith(SRC)) return;
                if (Object.prototype.hasOwnProperty.call(PACKAGE_OVERRIDES, request)) {
                    data.request = PACKAGE_OVERRIDES[/** @type {keyof typeof PACKAGE_OVERRIDES} */ (request)];
                    return;
                }
                if (!request.startsWith('.')) return;
                const target = path.resolve(data.context, request).replace(/\.ts$/, '');
                const replacement = OVERRIDES[target];
                if (replacement) data.request = replacement;
            });
        });
    }
}

/** package.json contributes.configuration defaults → seed for the in-memory settings map */
function configDefaults() {
    const pkg = require('./package.json');
    const props = pkg.contributes?.configuration?.properties ?? {};
    /** @type {Record<string, unknown>} */
    const out = {};
    for (const [key, desc] of Object.entries(props)) {
        if (desc && Object.prototype.hasOwnProperty.call(desc, 'default'))
            out[key] = desc.default;
    }
    return { defaults: out, version: pkg.version };
}

const { defaults, version } = configDefaults();

/** @type {import('webpack').Configuration} */
module.exports = {
    target: 'node',
    mode: 'none',
    entry: { bridge: './bridge/main.ts', 'rpc-e2e': './bridge/test/rpc.e2e.ts' },
    output: {
        filename: '[name].js',
        path: path.resolve(ROOT, 'dist'),
        libraryTarget: 'commonjs2',
    },
    // nothing in the bridge requires ws; @stoprocent/bluetooth-hci-socket (Linux BLE, an
    // optional install) is aliased to a stand-in that loads its addon from prebuilds/,
    // so dist/bridge-pkg needs no node_modules (see bridge/package-bridge.js)
    externals: ['ws'],
    resolve: {
        extensions: ['.ts', '.js', '.json'],
        alias: {
            vscode: path.resolve(ROOT, 'bridge/vscode-shim.ts'),
            '@stoprocent/bluetooth-hci-socket': path.resolve(ROOT, 'bridge/native/hci-socket.ts'),
        },
    },
    module: {
        rules: [
            {
                test: /\.ts$/,
                exclude: [/node_modules/, path.resolve(ROOT, 'src/views/webview')],
                use: [
                    {
                        loader: 'ts-loader',
                        options: {
                            configFile: path.resolve(ROOT, 'bridge/tsconfig.json'),
                            // the extension build owns these output files
                            instance: 'bridge',
                        },
                    },
                ],
            },
        ],
    },
    devtool: isDevelopment ? 'source-map' : undefined,
    infrastructureLogging: { level: 'log' },
    plugins: [
        new BridgeOverridesPlugin(),
        new webpack.DefinePlugin({
            __BRIDGE_CONFIG_DEFAULTS__: JSON.stringify(defaults),
            __BRIDGE_VERSION__: JSON.stringify(version),
        }),
        // keep everything (incl. dynamic imports) in the single dist/bridge.js file
        new webpack.optimize.LimitChunkCountPlugin({ maxChunks: 1 }),
        new CopyWebpackPlugin({
            patterns: [
                {
                    from: path.resolve(
                        ROOT,
                        'node_modules/@pybricks/mpy-cross-v6/build/mpy-cross-v6.wasm',
                    ),
                    to: path.resolve(ROOT, 'dist'),
                },
            ],
        }),
    ],
    optimization: {
        // readable stack traces matter more than size for a local sidecar
        minimize: false,
        runtimeChunk: false,
        splitChunks: false,
    },
};
