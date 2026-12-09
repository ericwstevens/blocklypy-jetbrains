#!/usr/bin/env node
// JetBrains port: assembles a self-contained, relocatable bridge folder that the
// plugin copies verbatim to <plugin>/bridge/ and starts with
// `node <plugin>/bridge/dist/bridge.js` (any cwd; the path may contain spaces).
//
//   npm run package:bridge                  (builds webpack.bridge.js, then assembles)
//   node bridge/package-bridge.js [--out <dir>]
//
// Layout (same relative paths as the repo root, which is what dist/bridge.js
// resolves from its own __dirname):
//   dist/      bridge.js + every chunk/asset webpack emits for the `bridge` entry
//              (derived from the build stats: async chunks, mpy-cross-v6.wasm, ...)
//   prebuilds/ native addons (noble, usb, serialport, bluetooth-hci-socket) for
//              all platforms; bridge/native/resolve.ts + serialport's node-gyp-build
//              look them up as <dist>/../prebuilds
//   asset/python-libs/  hub-side scripts read at runtime (autodetect, imports)
//   package.json        pins CommonJS so a parent package.json can't change that
// No node_modules: the only externals are Node built-ins and `ws` (never required).

'use strict';

const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');
const DEFAULT_OUT = path.join(ROOT, 'dist', 'bridge-pkg');
const ENTRY = 'bridge';

/** Runtime data outside the webpack output, copied with the same relative layout. */
const STATIC_DIRS = ['prebuilds', path.join('asset', 'python-libs')];

/** Emitted files that are never needed at runtime. */
function isRuntimeFile(file) {
    return !/\.map$/.test(file);
}

/**
 * Files webpack emitted for `entry`: its entry chunks, every chunk reachable from
 * them (dynamic imports), their auxiliary files, and assets not tied to any chunk
 * (CopyWebpackPlugin output such as mpy-cross-v6.wasm). Paths are relative to
 * the output dir. Other entries' chunks (rpc-e2e) are left out.
 * @param {import('webpack').StatsCompilation} stats
 */
function collectEntryFiles(stats, entry = ENTRY) {
    const ep = stats.entrypoints && stats.entrypoints[entry];
    if (!ep) throw new Error(`webpack stats have no entrypoint '${entry}'`);
    const byId = new Map((stats.chunks || []).map((c) => [c.id, c]));
    const seen = new Set();
    const queue = [...(ep.chunks || [])];
    const files = new Set();
    while (queue.length) {
        const id = queue.shift();
        if (seen.has(id)) continue;
        seen.add(id);
        const chunk = byId.get(id);
        if (!chunk) throw new Error(`webpack stats have no chunk ${id}`);
        for (const f of [...(chunk.files || []), ...(chunk.auxiliaryFiles || [])]) files.add(f);
        queue.push(...(chunk.children || []));
    }
    for (const a of stats.assets || []) {
        const attached = (a.chunks || []).length + (a.auxiliaryChunks || []).length > 0;
        if (!attached) files.add(a.name);
    }
    return [...files].filter(isRuntimeFile).sort();
}

function build() {
    const webpack = require('webpack');
    const config = require(path.join(ROOT, 'webpack.bridge.js'));
    return new Promise((resolve, reject) => {
        webpack(config, (err, stats) => {
            if (err) return reject(err);
            if (!stats || stats.hasErrors()) {
                return reject(
                    new Error(stats ? stats.toString({ all: false, errors: true }) : 'no stats'),
                );
            }
            resolve(
                stats.toJson({
                    all: false,
                    ids: true,
                    entrypoints: true,
                    chunks: true,
                    chunkRelations: true,
                    assets: true,
                    cachedAssets: true,
                    outputPath: true,
                }),
            );
        });
    });
}

function copyTree(from, to) {
    fs.cpSync(from, to, {
        recursive: true,
        filter: (src) => path.basename(src) !== '.DS_Store',
    });
}

/**
 * @param {{ files: string[], outputPath: string, out: string, root?: string }} opts
 * @returns the top-level entries written
 */
function assemble({ files, outputPath, out, root = ROOT }) {
    const resolvedOut = path.resolve(out);
    if ([root, path.join(root, 'dist'), path.parse(resolvedOut).root].includes(resolvedOut)) {
        throw new Error(`refusing to replace ${resolvedOut}`);
    }
    fs.rmSync(resolvedOut, { recursive: true, force: true });
    const distOut = path.join(resolvedOut, 'dist');
    fs.mkdirSync(distOut, { recursive: true });
    for (const f of files) {
        const target = path.join(distOut, f);
        fs.mkdirSync(path.dirname(target), { recursive: true });
        fs.copyFileSync(path.join(outputPath, f), target);
    }
    for (const dir of STATIC_DIRS) copyTree(path.join(root, dir), path.join(resolvedOut, dir));
    const version = JSON.parse(fs.readFileSync(path.join(root, 'package.json'), 'utf8')).version;
    fs.writeFileSync(
        path.join(resolvedOut, 'package.json'),
        JSON.stringify(
            { name: 'blocklypy-bridge', version, private: true, type: 'commonjs', main: 'dist/bridge.js' },
            null,
            2,
        ) + '\n',
    );
    return fs.readdirSync(resolvedOut).sort();
}

function sizeOf(p) {
    const st = fs.statSync(p);
    if (!st.isDirectory()) return st.size;
    return fs.readdirSync(p).reduce((sum, e) => sum + sizeOf(path.join(p, e)), 0);
}

function fmt(bytes) {
    return bytes >= 1024 * 1024
        ? `${(bytes / 1024 / 1024).toFixed(2)} MB`
        : `${(bytes / 1024).toFixed(1)} KB`;
}

function report(out, files) {
    const lines = [`bridge package: ${out}  (${fmt(sizeOf(out))})`];
    for (const e of fs.readdirSync(out).sort()) {
        lines.push(`  ${fmt(sizeOf(path.join(out, e))).padStart(10)}  ${e}`);
        if (e === 'dist') {
            for (const f of files) lines.push(`  ${fmt(sizeOf(path.join(out, 'dist', f))).padStart(14)}    ${f}`);
        }
        if (e === 'prebuilds' || e === 'asset') {
            for (const s of fs.readdirSync(path.join(out, e)).sort())
                lines.push(`  ${fmt(sizeOf(path.join(out, e, s))).padStart(14)}    ${s}`);
        }
    }
    return lines.join('\n');
}

async function main(argv) {
    let out = DEFAULT_OUT;
    for (let i = 0; i < argv.length; i++) {
        if (argv[i] === '--out') out = path.resolve(argv[++i]);
        else throw new Error(`unknown argument: ${argv[i]}`);
    }
    const stats = await build();
    const files = collectEntryFiles(stats, ENTRY);
    if (!files.includes('bridge.js')) throw new Error('bridge.js missing from the build output');
    assemble({ files, outputPath: stats.outputPath, out });
    console.log(report(out, files));
}

if (require.main === module) {
    main(process.argv.slice(2)).catch((e) => {
        console.error(e instanceof Error ? e.message : e);
        process.exit(1);
    });
}

module.exports = { collectEntryFiles, assemble, STATIC_DIRS, DEFAULT_OUT, ENTRY };
