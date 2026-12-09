#!/usr/bin/env node
/**
 * Generates THIRD_PARTY_NOTICES.md for the JetBrains plugin from what it actually ships:
 *
 *   1. npm packages bundled into dist/bridge.js and dist/webview/*.js. The list comes from
 *      webpack's module graph: the bridge config (webpack.bridge.js, `bridge` entry only) and
 *      the webview config (webpack.config.js) are compiled into a temp dir, and every module
 *      resource under node_modules/ is mapped to its package. The bundles are minified, so
 *      parsing them for module markers would not work.
 *   2. Native addons in prebuilds/ (noble, bluetooth-hci-socket, usb, serialport bindings).
 *   3. Code that a package ships pre-bundled (EMBEDDED): blocklypy's dist embeds JSZip,
 *      fast-xml-parser, buffer and lodash with their dependencies; @hpcc-js/wasm-graphviz
 *      embeds Graphviz compiled to WASM.
 *
 * For each package: name, version, license (package.json), repository URL and the full license
 * text (LICENSE/LICENCE/COPYING files), plus NOTICE / ThirdPartyNotices files. Identical license
 * texts are printed once. Licenses outside ALLOWED_LICENSES go to a "Needs review" list.
 *
 * Packages that are optional/platform-specific installs (missing from node_modules on some
 * machines) are read from tools/third-party-licenses/<name>/ so the output is the same everywhere.
 *
 * Usage:
 *   node tools/third-party-notices.js            # write THIRD_PARTY_NOTICES.md
 *   node tools/third-party-notices.js --check    # exit 1 if THIRD_PARTY_NOTICES.md is stale
 *   Options: --out <file>
 *
 * Dependency-free (uses the repo's own webpack). The pure functions are exported for tests.
 */
'use strict';

const fs = require('fs');
const os = require('os');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');
const DEFAULT_OUT = path.join(ROOT, 'THIRD_PARTY_NOTICES.md');
const VENDORED_DIR = path.join(__dirname, 'third-party-licenses');
const PREBUILDS_DIR = path.join(ROOT, 'prebuilds');

/** SPDX ids accepted without review. */
const ALLOWED_LICENSES = new Set([
    'MIT',
    'ISC',
    'BSD-2-Clause',
    'BSD-3-Clause',
    'Apache-2.0',
    '0BSD',
    'CC0-1.0',
    'Python-2.0',
]);

/** Packages that embed other packages in a pre-built dist file (webpack sees only the outer one). */
const EMBEDDED = {
    // dist/index.min.js (Vite build) contains JSZip (+ pako, lie, readable-stream, setimmediate),
    // fast-xml-parser, buffer and lodash; it require()s only "util". canvas and commander are
    // used by blocklypy's CLI, not by the library bundle.
    blocklypy: { packages: ['jszip', 'fast-xml-parser', 'buffer', 'lodash'] },
    // dist/index.js inlines the Graphviz WASM binary. The npm package has no Graphviz license text.
    '@hpcc-js/wasm-graphviz': {
        components: [
            {
                name: 'Graphviz (compiled to WebAssembly)',
                license: 'EPL-1.0',
                url: 'https://graphviz.org/license/',
                note:
                    'The WASM binary is inlined in dist/index.js. The npm package carries no ' +
                    'Graphviz license text or version number; see https://graphviz.org/license/ ' +
                    'and https://github.com/hpcc-systems/hpcc-js-wasm.',
            },
        ],
    },
};

/** Native addon files in prebuilds/ without a "<scope>+<name>" prefix. */
const UNNAMED_PREBUILD_OWNER = {
    usb: 'usb', // prebuilds/usb/prebuilds/<platform>/node.napi*.node
    '': '@serialport/bindings-cpp', // prebuilds/<platform>/node.napi*.node (see src/utils/prebuild-resolver.ts)
};

const LICENSE_FILE_RE = /^(licen[cs]e|copying)([-._].*)?$/i;
const NOTICE_FILE_RE = /^(notice|third[-_]?party[-_]?notices?)(\..*)?$/i;

// ---------------------------------------------------------------- pure helpers

/** Package name for a file path inside node_modules (last node_modules segment), or null. */
function packageNameFromPath(file) {
    const parts = file.split(/[\\/]/);
    const i = parts.lastIndexOf('node_modules');
    if (i < 0 || i + 1 >= parts.length) return null;
    const first = parts[i + 1];
    if (first.startsWith('@')) return i + 2 < parts.length ? `${first}/${parts[i + 2]}` : null;
    return first;
}

/** Package root directory for a file path inside node_modules, or null. */
function packageDirFromPath(file) {
    const name = packageNameFromPath(file);
    if (!name) return null;
    const parts = file.split(/[\\/]/);
    const i = parts.lastIndexOf('node_modules');
    const depth = name.startsWith('@') ? 3 : 2;
    return parts.slice(0, i + depth).join(path.sep) || null;
}

/** Package name owning a file under prebuilds/ (path relative to prebuilds/, any separator). */
function prebuildOwner(relPath) {
    const parts = relPath.split(/[\\/]/);
    const base = parts[parts.length - 1];
    if (!base.endsWith('.node')) return null;
    const m = /^(@[^+]+)\+([^.]+)\./.exec(base); // "<scope>+<name>[.<tag>].node"
    if (m) return `${m[1]}/${m[2]}`;
    const top = parts.length > 2 ? parts[0] : '';
    return UNNAMED_PREBUILD_OWNER[top] ?? UNNAMED_PREBUILD_OWNER[''];
}

/** package.json `license` / legacy `licenses` → SPDX expression string. */
function licenseOf(pkg) {
    const l = pkg.license;
    if (typeof l === 'string' && l.trim()) return l.trim();
    if (l && typeof l === 'object' && l.type) return String(l.type);
    if (Array.isArray(pkg.licenses) && pkg.licenses.length) {
        const ids = pkg.licenses.map((x) => (typeof x === 'string' ? x : x && x.type)).filter(Boolean);
        if (ids.length) return ids.length === 1 ? ids[0] : `(${ids.join(' OR ')})`;
    }
    return 'UNKNOWN';
}

/**
 * Whether an SPDX expression is acceptable without review: every AND term must be allowed,
 * and at least one alternative of an OR. Parentheses are supported; WITH exceptions are not.
 */
function isAllowedLicense(expr, allowed = ALLOWED_LICENSES) {
    const tokens = String(expr)
        .replace(/\(/g, ' ( ')
        .replace(/\)/g, ' ) ')
        .split(/\s+/)
        .filter(Boolean);
    let pos = 0;
    const peek = () => tokens[pos];
    function primary() {
        const t = tokens[pos++];
        if (t === '(') {
            const v = orExpr();
            if (tokens[pos++] !== ')') throw new Error(`bad SPDX expression: ${expr}`);
            return v;
        }
        if (t === undefined || /^(AND|OR|WITH)$/i.test(t) || t === ')')
            throw new Error(`bad SPDX expression: ${expr}`);
        if (/^with$/i.test(peek() || '')) {
            pos += 2;
            return false;
        }
        return allowed.has(t.replace(/\+$/, ''));
    }
    function andExpr() {
        let v = primary();
        while (/^and$/i.test(peek() || '')) {
            pos++;
            v = primary() && v;
        }
        return v;
    }
    function orExpr() {
        let v = andExpr();
        while (/^or$/i.test(peek() || '')) {
            pos++;
            v = andExpr() || v;
        }
        return v;
    }
    try {
        const v = orExpr();
        return pos === tokens.length && v;
    } catch {
        return false;
    }
}

/** Normalizes a package.json `repository` to a browsable https URL ('' if none). */
function repositoryUrl(repo) {
    let url = typeof repo === 'string' ? repo : repo && repo.url;
    if (!url) return '';
    url = url.trim();
    const short = /^(github:|gitlab:|bitbucket:)?([\w.-]+\/[\w.-]+)$/.exec(url);
    if (short) {
        const host = { 'gitlab:': 'gitlab.com', 'bitbucket:': 'bitbucket.org' }[short[1]] || 'github.com';
        url = `https://${host}/${short[2]}`;
    }
    url = url
        .replace(/^git\+/, '')
        .replace(/^git:\/\//, 'https://')
        .replace(/^ssh:\/\/git@/, 'https://')
        .replace(/^git@([^:]+):/, 'https://$1/')
        .replace(/\.git$/, '')
        .replace(/\/$/, '');
    if (repo && typeof repo === 'object' && repo.directory)
        url += `/tree/HEAD/${String(repo.directory).replace(/^\/+/, '')}`;
    return url;
}

/** Text normalization so identical licenses compare equal across platforms. */
function normalizeText(text) {
    return text
        .replace(/^﻿/, '')
        .replace(/\r\n?/g, '\n')
        .split('\n')
        .map((l) => l.replace(/[ \t]+$/, ''))
        .join('\n')
        .replace(/^\n+|\n+$/g, '');
}

/** A backtick fence longer than any run of backticks in the text. */
function fenceFor(text) {
    const runs = text.match(/`+/g) || [];
    const longest = runs.reduce((n, r) => Math.max(n, r.length), 0);
    return '`'.repeat(Math.max(3, longest + 1));
}

function compareStr(a, b) {
    return a < b ? -1 : a > b ? 1 : 0;
}

/** Sort key for packages: name, then version. */
function comparePackages(a, b) {
    return compareStr(a.name, b.name) || compareStr(a.version, b.version);
}

const id = (p) => `${p.name}@${p.version}`;

/**
 * Groups packages by identical license text. Returns [{ text, license, packages }] sorted by
 * license id then first package; packages without text are left out.
 */
function groupByLicenseText(packages) {
    const groups = new Map();
    for (const p of packages) {
        if (!p.licenseText) continue;
        let g = groups.get(p.licenseText);
        if (!g) groups.set(p.licenseText, (g = { text: p.licenseText, licenses: new Set(), packages: [] }));
        g.licenses.add(p.license);
        g.packages.push(p);
    }
    return [...groups.values()]
        .map((g) => ({
            text: g.text,
            license: [...g.licenses].sort().join(', '),
            packages: g.packages.slice().sort(comparePackages),
        }))
        .sort((a, b) => compareStr(a.license, b.license) || comparePackages(a.packages[0], b.packages[0]));
}

/** Count of packages per license expression, sorted by count desc then id. */
function licenseCounts(packages) {
    const counts = new Map();
    for (const p of packages) counts.set(p.license, (counts.get(p.license) || 0) + 1);
    return [...counts.entries()].sort((a, b) => b[1] - a[1] || compareStr(a[0], b[0]));
}

/** Items for the "Needs review" list. */
function reviewItems(packages, components) {
    const items = [];
    for (const p of packages) {
        if (!isAllowedLicense(p.license)) items.push(`\`${id(p)}\`: license \`${p.license}\` (${p.shippedIn.join('; ')})`);
        else if (!p.licenseText) items.push(`\`${id(p)}\`: no license file in the package (license \`${p.license}\`)`);
    }
    for (const c of components) {
        if (!isAllowedLicense(c.license))
            items.push(`${c.name}: license \`${c.license}\`, embedded in \`${c.embeddedIn}\`. ${c.note}`);
    }
    return items;
}

function mdCell(s) {
    return String(s).replace(/\|/g, '\\|');
}

/** Renders the Markdown document. Pure: same input → same output. */
function render({ packages, components }) {
    const pkgs = packages.slice().sort(comparePackages);
    const comps = components.slice().sort((a, b) => compareStr(a.name, b.name));
    const out = [];
    out.push('# Third-party notices');
    out.push('');
    out.push(
        'The JetBrains plugin built from this repository ships the third-party software listed below: ' +
            'npm packages bundled into the Node bridge (`dist/bridge.js`) and the webviews (`dist/webview/`), ' +
            'the native addons in `prebuilds/`, and code that those packages embed.',
    );
    out.push('');
    out.push(
        'BlocklyPy Commander by Attila Farago (<https://github.com/afarago/blocklypy-vscode>), the VS Code ' +
            'extension this plugin is ported from, is licensed under the MIT License; see [LICENSE](LICENSE).',
    );
    out.push('');
    out.push(
        '<!-- Generated by `node tools/third-party-notices.js`. Do not edit by hand; ' +
            'CI runs it with --check. -->',
    );
    out.push('');

    const review = reviewItems(pkgs, comps);
    out.push('## Needs review');
    out.push('');
    out.push(
        `Licenses outside ${[...ALLOWED_LICENSES].join(', ')}, and packages without a license file:`,
    );
    out.push('');
    if (review.length) for (const r of review) out.push(`- ${r}`);
    else out.push('- None.');
    out.push('');

    out.push('## Summary');
    out.push('');
    out.push(`${pkgs.length} packages, ${comps.length} embedded component${comps.length === 1 ? '' : 's'}.`);
    out.push('');
    out.push('| License | Packages |');
    out.push('| --- | ---: |');
    for (const [lic, n] of licenseCounts(pkgs)) out.push(`| ${mdCell(lic)} | ${n} |`);
    out.push('');

    out.push('## Packages');
    out.push('');
    out.push('| Package | Version | License | Shipped in | Repository |');
    out.push('| --- | --- | --- | --- | --- |');
    for (const p of pkgs)
        out.push(
            `| ${mdCell(p.name)} | ${mdCell(p.version)} | ${mdCell(p.license)} | ${mdCell(p.shippedIn.join('; '))} | ${p.repository ? `<${p.repository}>` : ''} |`,
        );
    out.push('');

    if (comps.length) {
        out.push('## Embedded components');
        out.push('');
        for (const c of comps) {
            out.push(`### ${c.name}`);
            out.push('');
            out.push(`- License: \`${c.license}\` (<${c.url}>)`);
            out.push(`- Embedded in: \`${c.embeddedIn}\``);
            out.push(`- ${c.note}`);
            out.push('');
        }
    }

    out.push('## License texts');
    out.push('');
    for (const g of groupByLicenseText(pkgs)) {
        out.push(`### ${g.license}: ${g.packages.map((p) => `\`${id(p)}\``).join(', ')}`);
        out.push('');
        const fence = fenceFor(g.text);
        out.push(fence + 'text');
        out.push(g.text);
        out.push(fence);
        out.push('');
    }

    const notices = pkgs.filter((p) => p.noticeText);
    if (notices.length) {
        out.push('## Additional notices');
        out.push('');
        out.push('NOTICE and third-party notice files that these packages ship, reproduced as is.');
        out.push('');
        for (const p of notices) {
            out.push(`### \`${id(p)}\``);
            out.push('');
            const fence = fenceFor(p.noticeText);
            out.push(fence + 'text');
            out.push(p.noticeText);
            out.push(fence);
            out.push('');
        }
    }
    return out.join('\n').replace(/\n+$/, '\n');
}

// ---------------------------------------------------------------- filesystem

/** Finds a package directory by walking up node_modules from `fromDir` (like Node's resolver). */
function findPackageDir(name, fromDir) {
    const vendored = path.join(VENDORED_DIR, name);
    if (fs.existsSync(path.join(vendored, 'package.json'))) return vendored;
    let dir = path.resolve(fromDir);
    for (;;) {
        const cand = path.join(dir, 'node_modules', name);
        if (fs.existsSync(path.join(cand, 'package.json'))) return cand;
        const parent = path.dirname(dir);
        if (parent === dir) return null;
        dir = parent;
    }
}

function readFiles(dir, re) {
    return fs
        .readdirSync(dir)
        .filter((f) => re.test(f) && fs.statSync(path.join(dir, f)).isFile())
        .sort()
        .map((f) => normalizeText(fs.readFileSync(path.join(dir, f), 'utf8')))
        .filter(Boolean);
}

/** Reads name, version, license, repository and texts from a package directory. */
function readPackage(dir) {
    const pkg = JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8'));
    const licenseTexts = readFiles(dir, LICENSE_FILE_RE);
    const noticeTexts = readFiles(dir, NOTICE_FILE_RE);
    return {
        name: pkg.name,
        version: pkg.version,
        license: licenseOf(pkg),
        repository: repositoryUrl(pkg.repository) || (pkg.homepage ? String(pkg.homepage) : ''),
        licenseText: licenseTexts.join('\n\n---\n\n'),
        noticeText: noticeTexts.join('\n\n---\n\n'),
        dependencies: Object.keys(pkg.dependencies || {}).sort(),
        dir,
    };
}

/** Files under a directory, relative, '/'-separated, sorted. */
function listFiles(dir, base = dir) {
    if (!fs.existsSync(dir)) return [];
    const out = [];
    for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
        const full = path.join(dir, e.name);
        if (e.isDirectory()) out.push(...listFiles(full, base));
        else out.push(path.relative(base, full).split(path.sep).join('/'));
    }
    return out.sort();
}

/** Compiles the bridge and webview webpack configs into a temp dir; returns resource paths per bundle. */
function collectBundledResources() {
    const webpack = require(path.join(ROOT, 'node_modules', 'webpack'));
    const bridgeConfig = require(path.join(ROOT, 'webpack.bridge.js'));
    const mainConfigs = [].concat(require(path.join(ROOT, 'webpack.config.js')));
    const webviewConfig = mainConfigs.find(
        (c) => c.output && path.resolve(c.output.path) === path.join(ROOT, 'dist', 'webview'),
    );
    if (!webviewConfig) throw new Error('webview config (output dist/webview) not found in webpack.config.js');
    const bridgeEntry = bridgeConfig.entry && bridgeConfig.entry.bridge;
    if (!bridgeEntry) throw new Error('`bridge` entry not found in webpack.bridge.js');

    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'third-party-notices-'));
    const prep = (c, name, entry) => ({
        ...c,
        ...(entry ? { entry } : {}),
        name,
        output: { ...c.output, path: path.join(tmp, name) },
        devtool: false,
        optimization: { ...c.optimization, minimize: false },
        infrastructureLogging: { level: 'error' },
        // module graph only: skip type checking and asset copies into the real dist/
        plugins: (c.plugins || []).filter((p) => p.constructor.name !== 'CopyWebpackPlugin'),
        module: {
            ...c.module,
            rules: (c.module.rules || []).map((r) => ({
                ...r,
                use: Array.isArray(r.use)
                    ? r.use.map((u) =>
                          u && typeof u === 'object' && /ts-loader/.test(u.loader)
                              ? { ...u, options: { ...u.options, transpileOnly: true } }
                              : u,
                      )
                    : r.use,
            })),
        },
    });
    const configs = [
        prep(bridgeConfig, 'bridge', { bridge: bridgeEntry }),
        prep(webviewConfig, 'webview'),
    ];
    return new Promise((resolve, reject) => {
        webpack(configs, (err, multi) => {
            try {
                if (err) return reject(err);
                const result = {};
                for (const s of multi.stats) {
                    if (s.hasErrors()) return reject(new Error(s.toString('errors-only')));
                    const files = new Set();
                    const add = (m) => {
                        if (m.resource) files.add(m.resource.split('?')[0]);
                        if (m.modules) for (const x of m.modules) add(x); // concatenated modules
                    };
                    for (const m of s.compilation.modules) add(m);
                    for (const child of s.compilation.children || [])
                        for (const m of child.modules || []) add(m);
                    result[s.compilation.name] = [...files].sort();
                }
                resolve(result);
            } catch (e) {
                reject(e);
            } finally {
                fs.rmSync(tmp, { recursive: true, force: true });
            }
        });
    });
}

/** Builds the package and component lists. */
async function collect() {
    /** dir → { info, shippedIn:Set } */
    const byDir = new Map();
    const add = (dir, where) => {
        let e = byDir.get(dir);
        if (!e) byDir.set(dir, (e = { info: readPackage(dir), shippedIn: new Set() }));
        e.shippedIn.add(where);
        return e;
    };

    const resources = await collectBundledResources();
    const label = { bridge: 'bridge', webview: 'webview' };
    for (const [bundle, files] of Object.entries(resources)) {
        for (const f of files) {
            const dir = packageDirFromPath(f);
            if (dir) add(dir, label[bundle] || bundle);
        }
    }

    for (const rel of listFiles(PREBUILDS_DIR)) {
        const owner = prebuildOwner(rel);
        if (!owner) continue;
        const dir = findPackageDir(owner, ROOT);
        if (!dir) throw new Error(`prebuilds/${rel}: package ${owner} not found (add it to tools/third-party-licenses/)`);
        add(dir, 'native addon');
    }

    const components = [];
    for (const [outerName, spec] of Object.entries(EMBEDDED)) {
        const outer = [...byDir.values()].find((e) => e.info.name === outerName);
        if (!outer) continue; // not shipped any more
        const outerId = id(outer.info);
        const seen = new Set();
        const queue = (spec.packages || []).map((n) => [n, outer.info.dir]);
        while (queue.length) {
            const [name, from] = queue.shift();
            const dir = findPackageDir(name, from);
            if (!dir) throw new Error(`${name} (embedded in ${outerId}) not found in node_modules`);
            if (seen.has(dir)) continue;
            seen.add(dir);
            const e = add(dir, `embedded in ${outerName}`);
            for (const dep of e.info.dependencies) queue.push([dep, dir]);
        }
        for (const c of spec.components || []) components.push({ ...c, embeddedIn: outerId });
    }

    // Vendored copies must match what is installed (when it is installed).
    for (const e of byDir.values()) {
        if (!e.info.dir.startsWith(VENDORED_DIR + path.sep)) continue;
        const installed = path.join(ROOT, 'node_modules', e.info.name, 'package.json');
        if (fs.existsSync(installed)) {
            const v = JSON.parse(fs.readFileSync(installed, 'utf8')).version;
            if (v !== e.info.version)
                throw new Error(
                    `tools/third-party-licenses/${e.info.name} is ${e.info.version} but node_modules has ${v}; update the vendored copy`,
                );
        }
    }

    const packages = [...byDir.values()].map(({ info, shippedIn }) => ({
        name: info.name,
        version: info.version,
        license: info.license,
        repository: info.repository,
        licenseText: info.licenseText,
        noticeText: info.noticeText,
        shippedIn: [...shippedIn].sort(),
    }));
    // The same name@version reached through two directories counts once.
    const unique = new Map();
    for (const p of packages) {
        const prev = unique.get(id(p));
        if (prev) prev.shippedIn = [...new Set([...prev.shippedIn, ...p.shippedIn])].sort();
        else unique.set(id(p), p);
    }
    return { packages: [...unique.values()], components };
}

async function main(argv = process.argv.slice(2)) {
    let check = false;
    let out = DEFAULT_OUT;
    for (let i = 0; i < argv.length; i++) {
        const a = argv[i];
        if (a === '--check') check = true;
        else if (a === '--out') out = path.resolve(argv[++i]);
        else {
            console.error(`Unknown argument: ${a}`);
            return 2;
        }
    }
    const data = await collect();
    const md = render(data);
    const rel = path.relative(ROOT, out);
    if (check) {
        const current = fs.existsSync(out) ? fs.readFileSync(out, 'utf8') : '';
        if (current !== md) {
            console.error(`${rel} is stale. Run: node tools/third-party-notices.js`);
            return 1;
        }
        console.log(`${rel} is up to date (${data.packages.length} packages).`);
        return 0;
    }
    fs.writeFileSync(out, md);
    const review = reviewItems(data.packages, data.components);
    console.log(`Wrote ${rel}: ${data.packages.length} packages, ${review.length} need review.`);
    return 0;
}

module.exports = {
    ALLOWED_LICENSES,
    packageNameFromPath,
    packageDirFromPath,
    prebuildOwner,
    licenseOf,
    isAllowedLicense,
    repositoryUrl,
    normalizeText,
    fenceFor,
    groupByLicenseText,
    licenseCounts,
    reviewItems,
    render,
};

if (require.main === module) {
    main().then(
        (code) => {
            process.exitCode = code;
        },
        (err) => {
            console.error(err && err.stack ? err.stack : err);
            process.exitCode = 1;
        },
    );
}
