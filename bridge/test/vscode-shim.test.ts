// JetBrains port: unit tests for the runtime vscode shim (bridge/vscode-shim.ts).
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { settings } from '../settings';
import { cancelProgress, setUiHandlers } from '../ui';
import {
    __clearDocumentSession,
    __runWithDocumentSession,
    __setActiveDocument,
    __setDocumentSession,
    __setWorkspaceRoots,
    commands,
    Disposable,
    EventEmitter,
    FileType,
    Uri,
    window,
    workspace,
} from '../vscode-shim';

describe('EventEmitter', () => {
    it('fires to listeners until their subscription is disposed', () => {
        const em = new EventEmitter<number>();
        const seen: number[] = [];
        const sub = em.event((n) => seen.push(n));
        em.fire(1);
        sub.dispose();
        em.fire(2);
        expect(seen).toEqual([1]);
    });

    it('binds thisArgs and collects disposables', () => {
        const em = new EventEmitter<string>();
        const target = { got: '' };
        const bag: Disposable[] = [];
        em.event(function (this: typeof target, s: string) {
            this.got = s;
        }, target, bag);
        em.fire('x');
        expect(target.got).toBe('x');
        expect(bag).toHaveLength(1);
        bag[0].dispose();
        em.fire('y');
        expect(target.got).toBe('x');
    });

    it('isolates a throwing listener and stops after dispose()', () => {
        const em = new EventEmitter<void>();
        const ok = jest.fn();
        em.event(() => {
            throw new Error('boom');
        });
        em.event(ok);
        jest.spyOn(process.stderr, 'write').mockImplementation(() => true);
        em.fire();
        expect(ok).toHaveBeenCalledTimes(1);
        em.dispose();
        em.fire();
        em.event(ok); // ignored after dispose
        em.fire();
        expect(ok).toHaveBeenCalledTimes(1);
        jest.restoreAllMocks();
    });

    it('Disposable.from disposes all and only once', () => {
        const a = jest.fn();
        const d = Disposable.from({ dispose: a }, { dispose: a });
        d.dispose();
        d.dispose();
        expect(a).toHaveBeenCalledTimes(2);
    });
});

describe('Uri', () => {
    it('file() / fsPath / toString round-trip', () => {
        const u = Uri.file('/tmp/a b/c.py');
        expect(u.scheme).toBe('file');
        expect(u.path).toBe('/tmp/a b/c.py');
        expect(u.fsPath).toBe(process.platform === 'win32' ? '\\tmp\\a b\\c.py' : '/tmp/a b/c.py');
        expect(u.toString()).toBe('file:///tmp/a%20b/c.py');
    });

    it('parse() splits scheme, authority, path, query and fragment', () => {
        const u = Uri.parse('https://example.com/x/y%20z?q=1#frag');
        expect([u.scheme, u.authority, u.path, u.query, u.fragment]).toEqual([
            'https',
            'example.com',
            '/x/y z',
            'q=1',
            'frag',
        ]);
    });

    it('joinPath() and with()', () => {
        const base = Uri.file('/root/dir');
        expect(Uri.joinPath(base, 'sub', '../f.py').path).toBe('/root/dir/f.py');
        expect(base.with({ scheme: 'untitled' }).toString()).toBe('untitled:/root/dir');
    });
});

describe('workspace.fs', () => {
    let dir: string;
    beforeAll(() => {
        dir = fs.mkdtempSync(path.join(os.tmpdir(), 'shim-test-'));
    });
    afterAll(() => fs.rmSync(dir, { recursive: true, force: true }));
    afterEach(() => __clearDocumentSession());

    it('writes, reads, stats, lists and deletes', async () => {
        const f = Uri.file(path.join(dir, 'sub', 'a.txt'));
        await workspace.fs.writeFile(f, Buffer.from('hello'));
        expect(Buffer.from(await workspace.fs.readFile(f)).toString()).toBe('hello');
        const st = await workspace.fs.stat(f);
        expect(st.type).toBe(FileType.File);
        expect(st.size).toBe(5);
        expect(await workspace.fs.readDirectory(Uri.file(path.join(dir, 'sub')))).toEqual([
            ['a.txt', FileType.File],
        ]);
        await workspace.fs.delete(Uri.file(path.join(dir, 'sub')), { recursive: true });
        await expect(workspace.fs.stat(f)).rejects.toThrow();
    });

    it('serves unsaved buffers over disk and as textDocuments', async () => {
        const p = path.join(dir, 'main.py');
        fs.writeFileSync(p, 'print("disk")\n');
        const ghost = path.join(dir, 'never_saved.py');
        __setDocumentSession([
            { fsPath: p, content: 'print("buffer")\n' },
            { fsPath: ghost, content: 'X = 1\n' },
        ]);
        expect(Buffer.from(await workspace.fs.readFile(Uri.file(p))).toString()).toBe('print("buffer")\n');
        expect((await workspace.fs.stat(Uri.file(ghost))).type).toBe(FileType.File);
        expect(workspace.textDocuments.map((d) => d.uri.fsPath).sort()).toEqual([p, ghost].sort());
        expect(workspace.textDocuments.every((d) => d.isDirty)).toBe(true);

        __setActiveDocument({ fsPath: p, content: 'print("buffer")\n' });
        expect(window.activeTextEditor?.document).toBe(workspace.textDocuments.find((d) => d.fileName === p));

        __clearDocumentSession();
        expect(Buffer.from(await workspace.fs.readFile(Uri.file(p))).toString()).toBe('print("disk")\n');
        __setActiveDocument(undefined);
    });

    it('asks the provider for .py files only, once per session', async () => {
        const py = path.join(dir, 'mod.py');
        const txt = path.join(dir, 'notes.txt');
        fs.writeFileSync(py, 'disk');
        fs.writeFileSync(txt, 'disk');
        const provider = jest.fn((p: string) => Promise.resolve(p === py ? 'ide' : undefined));
        __setDocumentSession([], provider);
        expect(Buffer.from(await workspace.fs.readFile(Uri.file(py))).toString()).toBe('ide');
        expect(Buffer.from(await workspace.fs.readFile(Uri.file(py))).toString()).toBe('ide');
        expect(Buffer.from(await workspace.fs.readFile(Uri.file(txt))).toString()).toBe('disk');
        expect(provider).toHaveBeenCalledTimes(1);
    });

    it('scoped sessions shadow the global one only inside their callback', async () => {
        const p = path.join(dir, 'scoped.py');
        const bin = path.join(dir, 'unsaved.llsp3');
        fs.writeFileSync(p, 'disk');
        __setDocumentSession([{ fsPath: p, content: 'global' }]);
        const read = async (f: string) => Buffer.from(await workspace.fs.readFile(Uri.file(f))).toString();
        const inner = __runWithDocumentSession(
            { documents: [{ fsPath: p, content: 'scoped' }], binaries: [{ fsPath: bin, content: Buffer.from('PK') }] },
            async () => {
                await new Promise((r) => setTimeout(r, 10));
                const bytes = await workspace.fs.readFile(Uri.file(bin));
                expect(bytes.buffer.byteLength).toBe(2); // own ArrayBuffer, not a pool slice
                expect((await workspace.fs.stat(Uri.file(bin))).size).toBe(2);
                return [await read(p), Buffer.from(bytes).toString(), workspace.textDocuments.length];
            },
        );
        expect(await read(p)).toBe('global'); // concurrent caller outside the scope
        expect(await inner).toEqual(['scoped', 'PK', 1]);
        await expect(workspace.fs.readFile(Uri.file(bin))).rejects.toThrow();
    });

    it('workspaceFolders come from the IDE roots', () => {
        __setWorkspaceRoots(['/a/proj', '/b/other']);
        expect(workspace.workspaceFolders?.map((f) => [f.name, f.index])).toEqual([
            ['proj', 0],
            ['other', 1],
        ]);
        __setWorkspaceRoots(undefined);
    });
});

describe('workspace.getConfiguration', () => {
    const KEY = 'blocklypy-vscode.test-shim-key';
    afterEach(() => settings.set(KEY, undefined));

    it('get / default / has / inspect / update', async () => {
        const cfg = workspace.getConfiguration('blocklypy-vscode');
        expect(cfg.get('test-shim-key', 42)).toBe(42);
        expect(cfg.has('test-shim-key')).toBe(false);
        await cfg.update('test-shim-key', 7);
        expect(cfg.get('test-shim-key', 42)).toBe(7);
        expect(workspace.getConfiguration().get(KEY)).toBe(7);
        expect(cfg.inspect('test-shim-key')).toMatchObject({ key: KEY, globalValue: 7 });
    });

    it('onDidChangeConfiguration reports affected sections', async () => {
        const events: boolean[][] = [];
        const sub = workspace.onDidChangeConfiguration((e) =>
            events.push([
                e.affectsConfiguration('blocklypy-vscode'),
                e.affectsConfiguration(KEY),
                e.affectsConfiguration('blocklypy-vscode.other'),
                e.affectsConfiguration('blocklypy'),
            ]),
        );
        await workspace.getConfiguration('blocklypy-vscode').update('test-shim-key', true);
        settings.set(KEY, false);
        sub.dispose();
        settings.set(KEY, 1);
        expect(events).toEqual([
            [true, true, false, false],
            [true, true, false, false],
        ]);
    });
});

describe('window / commands → ui handlers', () => {
    afterEach(() => setUiHandlers({}));

    it('withProgress reports begin/report/end and honours cancelProgress', async () => {
        const events: [number, string, unknown][] = [];
        setUiHandlers({ progress: (id, ev, data) => events.push([id, ev, data]) });
        let cancelled = false;
        const result = await window.withProgress({ title: 'Uploading', cancellable: true }, async (progress, token) => {
            token.onCancellationRequested(() => (cancelled = true));
            progress.report({ increment: 50 });
            const id = events[0][0];
            expect(cancelProgress(id)).toBe(true);
            return token.isCancellationRequested;
        });
        expect(result).toBe(true);
        expect(cancelled).toBe(true);
        expect(events.map((e) => e[1])).toEqual(['start', 'report', 'end']);
        expect(events[0][2]).toEqual({ title: 'Uploading', cancellable: true });
        expect(cancelProgress(events[0][0])).toBe(false); // ended
    });

    it('showWarningMessage returns the picked item; showQuickPick maps the index', async () => {
        setUiHandlers({
            showMessage: (_l, _m, items) => Promise.resolve(items[1]),
            showQuickPick: () => Promise.resolve(2),
        });
        await expect(window.showWarningMessage('Connect?', { modal: true }, 'Yes', 'No')).resolves.toBe('No');
        await expect(window.showQuickPick(['a', 'b', { label: 'c' }])).resolves.toEqual({ label: 'c' });
    });

    it('save commands go to the IDE (saveAll), others are ignored', async () => {
        const saveAll = jest.fn(() => Promise.resolve());
        setUiHandlers({ saveAll });
        await commands.executeCommand('workbench.action.files.save');
        await commands.executeCommand('setContext', 'x', true);
        expect(saveAll).toHaveBeenCalledTimes(1);
    });
});
