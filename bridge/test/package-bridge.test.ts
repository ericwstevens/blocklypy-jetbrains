// JetBrains port: bridge/package-bridge.js (npm run package:bridge) file list and
// layout, plus the prebuilds it ships for every platform the resolvers can ask for.
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import {
    getNativePrebuildRelativePath,
    PrebuildResolveOptions,
} from '../../src/utils/prebuild-resolver';
import { loadDriver } from '../native/hci-socket';
import { hciSocketPrebuildPath } from '../native/resolve';

type Stats = Record<string, unknown>;
// eslint-disable-next-line @typescript-eslint/no-require-imports
const pkg = require('../package-bridge') as {
    collectEntryFiles(stats: Stats, entry?: string): string[];
    assemble(o: { files: string[]; outputPath: string; out: string; root?: string }): string[];
    STATIC_DIRS: string[];
};

const ROOT = path.resolve(__dirname, '..', '..');

describe('collectEntryFiles', () => {
    const stats: Stats = {
        entrypoints: { bridge: { chunks: [0] }, 'rpc-e2e': { chunks: [1] } },
        chunks: [
            { id: 0, files: ['bridge.js'], auxiliaryFiles: ['bridge.js.map'], children: [0, 2] },
            { id: 1, files: ['rpc-e2e.js'], auxiliaryFiles: [], children: [] },
            { id: 2, files: ['2.js'], auxiliaryFiles: ['abc.wasm'], children: [3] },
            { id: 3, files: ['3.js'], children: [] },
        ],
        assets: [
            { name: 'bridge.js', chunks: [0], auxiliaryChunks: [] },
            { name: 'rpc-e2e.js', chunks: [1], auxiliaryChunks: [] },
            { name: 'mpy-cross-v6.wasm', chunks: [], auxiliaryChunks: [] },
            { name: 'abc.wasm', chunks: [], auxiliaryChunks: [2] },
        ],
    };

    it('takes the entry, its async chunks and unattached assets, not other entries or maps', () => {
        expect(pkg.collectEntryFiles(stats, 'bridge')).toEqual([
            '2.js',
            '3.js',
            'abc.wasm',
            'bridge.js',
            'mpy-cross-v6.wasm',
        ]);
    });

    it('fails on an unknown entry', () => {
        expect(() => pkg.collectEntryFiles(stats, 'nope')).toThrow(/no entrypoint/);
    });
});

describe('assemble', () => {
    it('writes dist/, the static dirs and package.json with the repo-relative layout', () => {
        const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'bridge pkg '));
        try {
            const root = path.join(tmp, 'root');
            const outputPath = path.join(root, 'dist');
            fs.mkdirSync(outputPath, { recursive: true });
            fs.writeFileSync(path.join(outputPath, 'bridge.js'), '//');
            fs.writeFileSync(path.join(outputPath, 'extension.js'), '//');
            for (const d of pkg.STATIC_DIRS) {
                fs.mkdirSync(path.join(root, d), { recursive: true });
                fs.writeFileSync(path.join(root, d, 'x'), 'x');
            }
            fs.writeFileSync(path.join(root, 'package.json'), '{"version":"9.9.9"}');
            const out = path.join(tmp, 'out dir');
            expect(pkg.assemble({ files: ['bridge.js'], outputPath, out, root })).toEqual([
                'asset',
                'dist',
                'package.json',
                'prebuilds',
            ]);
            expect(fs.readdirSync(path.join(out, 'dist'))).toEqual(['bridge.js']);
            expect(fs.existsSync(path.join(out, 'asset', 'python-libs', 'x'))).toBe(true);
            const meta = JSON.parse(fs.readFileSync(path.join(out, 'package.json'), 'utf8'));
            expect(meta).toMatchObject({ version: '9.9.9', type: 'commonjs' });
            expect(() => pkg.assemble({ files: [], outputPath, out: outputPath, root })).toThrow(/refusing/);
        } finally {
            fs.rmSync(tmp, { recursive: true, force: true });
        }
    });
});

describe('shipped runtime data', () => {
    const targets: PrebuildResolveOptions[] = [
        { platform: 'darwin', arch: 'arm64' },
        { platform: 'darwin', arch: 'x64' },
        { platform: 'win32', arch: 'x64' },
        { platform: 'win32', arch: 'ia32' },
        { platform: 'linux', arch: 'x64', libc: 'glibc' },
        { platform: 'linux', arch: 'x64', libc: 'musl' },
        { platform: 'linux', arch: 'arm64' },
        { platform: 'linux', arch: 'arm', armVariant: 'armv6' },
        { platform: 'linux', arch: 'arm', armVariant: 'armv7' },
    ];

    it.each(targets)('prebuilds/ has noble and usb for %o', (t) => {
        expect(fs.existsSync(path.join(ROOT, getNativePrebuildRelativePath('noble', t)))).toBe(true);
        if (!(t.platform === 'win32' && t.arch === 'ia32')) {
            expect(fs.existsSync(path.join(ROOT, getNativePrebuildRelativePath('usb', t)))).toBe(true);
        }
    });

    it.each(targets.filter((t) => t.platform === 'linux'))('prebuilds/ has bluetooth-hci-socket for %o', (t) => {
        // bundled, __dirname is dist/ and its parent the root; here it is bridge/native/
        const saved = process.env.BLOCKLYPY_PREBUILDS_ROOT;
        process.env.BLOCKLYPY_PREBUILDS_ROOT = ROOT;
        let file: string;
        try {
            file = hciSocketPrebuildPath(t);
        } finally {
            if (saved === undefined) delete process.env.BLOCKLYPY_PREBUILDS_ROOT;
            else process.env.BLOCKLYPY_PREBUILDS_ROOT = saved;
        }
        expect(path.basename(file)).toMatch(/^@stoprocent\+bluetooth-hci-socket\./);
        expect(fs.existsSync(file)).toBe(true);
    });

    it('asset/python-libs holds the scripts the bridge reads at runtime', () => {
        expect(pkg.STATIC_DIRS).toContain(path.join('asset', 'python-libs'));
        for (const f of ['hub-autodetect.py', 'hubmonitor.min.py']) {
            expect(fs.existsSync(path.join(ROOT, 'asset', 'python-libs', f))).toBe(true);
        }
    });
});

describe('bluetooth-hci-socket stand-in', () => {
    it('is unsupported off Linux and refuses the unbundled usb/uart drivers', () => {
        const Unsupported = loadDriver('default', 'darwin');
        expect(() => new Unsupported()).toThrow('Unsupported platform');
        const Usb = loadDriver('default', 'win32');
        expect(() => new Usb()).toThrow(/'usb' driver is not bundled/);
        const Uart = loadDriver('uart');
        expect(() => new Uart()).toThrow(/'uart' driver is not bundled/);
    });
});
