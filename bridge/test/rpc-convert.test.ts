// JetBrains port: convert / analyzeImports with the real blocklypy and Graphviz
// against tools/fixtures/lego/* and a small multi-module Python project.
import './jest-overrides'; // must stay first: module overrides

import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { SelftestMockLayer } from '../mock-hub';
import { ErrorCodes, PROTOCOL_VERSION } from '../rpc-protocol';
import { startBridgeServer } from '../rpc-server';
import { TestPeer } from './test-peer';

// jest.config maps blocklypy to a stub and cannot load ESM packages; Node 22's
// own require() loads both ESM bundles (blocklypy, @hpcc-js/wasm-graphviz).
// (jest.mock factories run before this file's body: a hoisted function declaration.)
function mockNodeRequire(id: string) {
    // getBuiltinModule bypasses Jest's module registry (its `module` wraps require)
    const { createRequire } = process.getBuiltinModule('node:module') as typeof import('module');
    return createRequire(__filename)(id);
}
jest.mock('blocklypy', () => mockNodeRequire('blocklypy'));
jest.mock('../../src/utils/graphviz-helper', () => {
    let instance: Promise<unknown> | undefined;
    return {
        __esModule: true,
        default: () => (instance ??= mockNodeRequire('@hpcc-js/wasm-graphviz').Graphviz.load()),
    };
});

const FIXTURES = path.resolve(__dirname, '..', '..', 'tools', 'fixtures', 'lego');

beforeAll(() => {
    jest.spyOn(process.stderr, 'write').mockImplementation(() => true); // bridge logs
});
afterAll(() => jest.restoreAllMocks());

describe('BridgeServer convert / analyzeImports', () => {
    const peer = new TestPeer();
    let dir: string;
    const fsReads: string[] = [];

    beforeAll(async () => {
        dir = fs.mkdtempSync(path.join(os.tmpdir(), 'rpc-convert-'));
        fs.mkdirSync(path.join(dir, 'pkg'));
        fs.writeFileSync(path.join(dir, 'main.py'), 'import helper\nfrom pkg.util import X\nhelper.run(X)\n');
        fs.writeFileSync(path.join(dir, 'helper.py'), 'def run(x):\n    print(x)\n');
        fs.writeFileSync(path.join(dir, 'pkg', 'util.py'), 'X = 1\n');
        peer.answers.set('fs.read', (p: { path: string }) => {
            fsReads.push(p.path);
            return { text: null };
        });
        startBridgeServer(peer.toBridge, peer.fromBridge, {
            version: 'test',
            layers: () => [SelftestMockLayer],
            onExit: () => undefined,
        });
        await peer.request('initialize', { protocolVersion: PROTOCOL_VERSION, workspaceRoots: [dir] });
    });
    afterAll(() => {
        peer.toBridge.end();
        fs.rmSync(dir, { recursive: true, force: true });
    });

    it('lists both methods in capabilities', async () => {
        const init = peer.received.find((m) => m.id === 1);
        expect(init?.result.capabilities.methods).toEqual(expect.arrayContaining(['convert', 'analyzeImports']));
    });

    it('converts a SPIKE .llsp3 project into all four views', async () => {
        const r = await peer.request('convert', { path: path.join(FIXTURES, 'hello.llsp3') }, 30000);
        expect(r.error).toBeUndefined();
        const c = r.result;
        expect(c.views).toEqual(['preview', 'pseudo', 'pycode', 'graph']);
        expect(c.filename).toBe('hello.llsp3');
        expect(c.pycode).toContain('hub.display.text("Hi")');
        expect(c.pycode).toContain('from pybricks.hubs import PrimeHub');
        expect(c.pseudo).toContain('flipperlight_lightDisplayText(text: "Hi")');
        expect(c.preview).toMatch(/^<svg[\s\S]*when started/);
        expect(c.graph).toContain('<svg');
        expect(c.graph).toContain('stack1_flipperevents_whenProgramStarts()');
    }, 30000);

    it('converts an EV3-G .ev3 project (no block preview)', async () => {
        const r = await peer.request('convert', { path: path.join(FIXTURES, 'hello.ev3') }, 30000);
        expect(r.error).toBeUndefined();
        expect(r.result.views).toEqual(['pseudo', 'pycode', 'graph']);
        expect(r.result.preview).toBeNull();
        expect(r.result.pseudo).toContain('Display.String');
        expect(r.result.pycode).toContain('hub.speaker.play_notes(["C4/4"]');
    }, 30000);

    it('converts bytes from contentBase64 without reading path', async () => {
        const bytes = fs.readFileSync(path.join(FIXTURES, 'hello.llsp3'));
        const r = await peer.request(
            'convert',
            { path: path.join(dir, 'unsaved.llsp3'), contentBase64: bytes.toString('base64') },
            30000,
        );
        expect(r.error).toBeUndefined();
        expect(r.result.filename).toBe('unsaved.llsp3');
        expect(r.result.pycode).toContain('hub.display.text("Hi")');
    }, 30000);

    it('fails with FileNotFound, ConvertError and InvalidParams', async () => {
        expect((await peer.request('convert', { path: path.join(dir, 'missing.llsp3') })).error?.code).toBe(
            ErrorCodes.FileNotFound,
        );
        const bad = await peer.request('convert', { path: path.join(dir, 'x.llsp3'), contentBase64: 'AAAA' });
        expect(bad.error?.code).toBe(ErrorCodes.ConvertError);
        expect(bad.error?.data).toEqual({ file: path.join(dir, 'x.llsp3') });
        expect((await peer.request('convert', {})).error?.code).toBe(ErrorCodes.InvalidParams);
        expect((await peer.request('analyzeImports', {})).error?.code).toBe(ErrorCodes.InvalidParams);
        expect((await peer.request('analyzeImports', { file: path.join(dir, 'nope.py') })).error?.code).toBe(
            ErrorCodes.FileNotFound,
        );
    });

    it('analyzeImports follows imports from disk (fs.read per module) and renders SVG', async () => {
        fsReads.length = 0;
        const r = await peer.request('analyzeImports', { file: path.join(dir, 'main.py') }, 30000);
        expect(r.error).toBeUndefined();
        expect(r.result.modules).toEqual([
            { name: '__main__', path: path.join(dir, 'main.py') },
            { name: 'helper', path: path.join(dir, 'helper.py') },
            { name: 'pkg.util', path: path.join(dir, 'pkg', 'util.py') },
        ]);
        expect(r.result.dot).toMatch(/^digraph/);
        expect(r.result.svg).toContain('<svg');
        expect(r.result.svg).toContain('helper.py');
        expect(fsReads.sort()).toEqual(
            [path.join(dir, 'helper.py'), path.join(dir, 'main.py'), path.join(dir, 'pkg', 'util.py')].sort(),
        );
    }, 30000);

    it('analyzeImports uses unsaved buffers and sends no fs.read', async () => {
        fsReads.length = 0;
        const main = path.join(dir, 'main.py');
        const r = await peer.request(
            'analyzeImports',
            { file: main, documents: [{ path: main, text: 'import extra\n' }, { path: path.join(dir, 'extra.py'), text: 'Y = 2\n' }] },
            30000,
        );
        expect(r.error).toBeUndefined();
        expect(r.result.modules.map((m: { name: string }) => m.name)).toEqual(['__main__', 'extra']);
        expect(r.result.svg).toContain('extra.py');
        expect(fsReads).toEqual([]);
    }, 30000);

    it('analyzeImports of a file without imports still answers', async () => {
        fs.writeFileSync(path.join(dir, 'empty.py'), '');
        const r = await peer.request('analyzeImports', { file: path.join(dir, 'empty.py'), documents: [] }, 30000);
        expect(r.error).toBeUndefined();
        expect(typeof r.result.svg).toBe('string');
    }, 30000);
});
