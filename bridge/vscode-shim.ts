// JetBrains port: runtime stand-in for the `vscode` module in the bridge build.
//
// webpack.bridge.js aliases `vscode` to this file. Upstream src/ still
// type-checks against @types/vscode; this only has to behave well enough at
// runtime. UI calls go through bridge/ui.ts handlers (RPC to the IDE in
// Phase 1); configuration is backed by bridge/settings.ts.
//
// Keep stdout clean: nothing here may write to stdout.

/* eslint-disable @typescript-eslint/no-explicit-any */
/* eslint-disable @typescript-eslint/no-unused-vars */

import { AsyncLocalStorage } from 'async_hooks';
import * as fs from 'fs';
import * as nodePath from 'path';
import { bridgeEvents, log } from './log';
import { ForwardedCommands } from './rpc-protocol';
import { settings } from './settings';
import { QuickPickItemLike, registerProgressCancel, ui } from './ui';

// ---------------------------------------------------------------- basics

export class Disposable {
    private _fn: (() => unknown) | undefined;
    constructor(callOnDispose: () => unknown) {
        this._fn = callOnDispose;
    }
    static from(...items: { dispose(): unknown }[]): Disposable {
        return new Disposable(() => items.forEach((i) => i?.dispose()));
    }
    dispose() {
        const fn = this._fn;
        this._fn = undefined;
        fn?.();
    }
}

export type Event<T> = (
    listener: (e: T) => unknown,
    thisArgs?: unknown,
    disposables?: Disposable[],
) => Disposable;

export class EventEmitter<T> {
    private _listeners = new Set<(e: T) => unknown>();
    private _disposed = false;

    public readonly event: Event<T> = (listener, thisArgs, disposables) => {
        const fn = thisArgs ? listener.bind(thisArgs) : listener;
        if (!this._disposed) this._listeners.add(fn);
        const d = new Disposable(() => this._listeners.delete(fn));
        disposables?.push(d);
        return d;
    };

    fire(data: T) {
        for (const l of Array.from(this._listeners)) {
            try {
                l(data);
            } catch (e) {
                log('error', 'event listener failed:', e);
            }
        }
    }

    dispose() {
        this._disposed = true;
        this._listeners.clear();
    }
}

export class CancellationTokenSource {
    private _emitter = new EventEmitter<void>();
    public readonly token = {
        isCancellationRequested: false,
        onCancellationRequested: this._emitter.event,
    };
    cancel() {
        if (this.token.isCancellationRequested) return;
        this.token.isCancellationRequested = true;
        this._emitter.fire();
    }
    dispose() {
        this._emitter.dispose();
    }
}

// ---------------------------------------------------------------- Uri

export class Uri {
    private constructor(
        public readonly scheme: string,
        public readonly authority: string,
        public readonly path: string,
        public readonly query: string,
        public readonly fragment: string,
    ) {}

    static file(fsPath: string): Uri {
        let p = fsPath.replace(/\\/g, '/');
        if (!p.startsWith('/')) p = '/' + p; // windows drive letters
        return new Uri('file', '', p, '', '');
    }

    static parse(value: string): Uri {
        const m = /^([a-zA-Z][\w+.-]*):(?:\/\/([^/?#]*))?([^?#]*)(?:\?([^#]*))?(?:#(.*))?$/.exec(
            value,
        );
        if (!m) return Uri.file(value);
        return new Uri(
            m[1],
            m[2] ?? '',
            decodeURIComponent(m[3] ?? ''),
            m[4] ?? '',
            m[5] ?? '',
        );
    }

    static from(c: {
        scheme: string;
        authority?: string;
        path?: string;
        query?: string;
        fragment?: string;
    }): Uri {
        return new Uri(c.scheme, c.authority ?? '', c.path ?? '', c.query ?? '', c.fragment ?? '');
    }

    static joinPath(base: Uri, ...segments: string[]): Uri {
        return base.with({ path: nodePath.posix.join(base.path, ...segments) });
    }

    get fsPath(): string {
        let p = this.path;
        if (process.platform === 'win32') {
            if (/^\/[a-zA-Z]:/.test(p)) p = p.slice(1);
            p = p.replace(/\//g, '\\');
        }
        return p;
    }

    with(change: {
        scheme?: string;
        authority?: string;
        path?: string;
        query?: string;
        fragment?: string;
    }): Uri {
        return new Uri(
            change.scheme ?? this.scheme,
            change.authority ?? this.authority,
            change.path ?? this.path,
            change.query ?? this.query,
            change.fragment ?? this.fragment,
        );
    }

    toString(): string {
        const auth = this.scheme === 'file' || this.authority ? `//${this.authority}` : '';
        const q = this.query ? `?${this.query}` : '';
        const f = this.fragment ? `#${this.fragment}` : '';
        return `${this.scheme}:${auth}${encodeURI(this.path)}${q}${f}`;
    }

    toJSON() {
        return { scheme: this.scheme, path: this.path, fsPath: this.fsPath };
    }
}

// ---------------------------------------------------------------- enums & value types

export enum FileType {
    Unknown = 0,
    File = 1,
    Directory = 2,
    SymbolicLink = 64,
}
export enum ConfigurationTarget {
    Global = 1,
    Workspace = 2,
    WorkspaceFolder = 3,
}
export enum ProgressLocation {
    SourceControl = 1,
    Window = 10,
    Notification = 15,
}
export enum DiagnosticSeverity {
    Error = 0,
    Warning = 1,
    Information = 2,
    Hint = 3,
}
export enum StatusBarAlignment {
    Left = 1,
    Right = 2,
}
export enum TextEditorRevealType {
    Default = 0,
    InCenter = 1,
    InCenterIfOutsideViewport = 2,
    AtTop = 3,
}
export enum TreeItemCollapsibleState {
    None = 0,
    Collapsed = 1,
    Expanded = 2,
}
export enum ViewColumn {
    Active = -1,
    Beside = -2,
    One = 1,
}

export class Position {
    constructor(
        public readonly line: number,
        public readonly character: number,
    ) {}
}
export class Range {
    public readonly start: Position;
    public readonly end: Position;
    constructor(a: number | Position, b: number | Position, c?: number, d?: number) {
        if (typeof a === 'number') {
            this.start = new Position(a, b as number);
            this.end = new Position(c ?? a, d ?? (b as number));
        } else {
            this.start = a;
            this.end = b as Position;
        }
    }
}
export class Selection extends Range {}
export class Location {
    constructor(
        public readonly uri: Uri,
        public readonly range: Range,
    ) {}
}
export class Diagnostic {
    public source?: string;
    constructor(
        public range: Range,
        public message: string,
        public severity: DiagnosticSeverity = DiagnosticSeverity.Error,
    ) {}
}
export class Breakpoint {}
export class SourceBreakpoint extends Breakpoint {
    constructor(public readonly location: Location) {
        super();
    }
}
export class ThemeIcon {
    constructor(
        public readonly id: string,
        public readonly color?: unknown,
    ) {}
}
export class ThemeColor {
    constructor(public readonly id: string) {}
}
export class MarkdownString {
    constructor(public value = '') {}
    appendMarkdown(v: string) {
        this.value += v;
        return this;
    }
    appendText(v: string) {
        this.value += v;
        return this;
    }
}
export class TreeItem {
    constructor(
        public label: string,
        public collapsibleState?: TreeItemCollapsibleState,
    ) {}
}

// ---------------------------------------------------------------- active document

/** Minimal TextDocument; the bridge sets the "active editor" explicitly. */
export class BridgeTextDocument {
    public readonly uri: Uri;
    public isDirty = false;
    constructor(
        fsPath: string,
        private _text: string,
        public readonly languageId: string = 'python',
    ) {
        this.uri = Uri.file(nodePath.resolve(fsPath));
    }
    get fileName() {
        return this.uri.fsPath;
    }
    getText() {
        return this._text;
    }
    setText(text: string) {
        this._text = text;
    }
    get lineCount() {
        return this._text.split('\n').length;
    }
    /**
     * Upstream saves dirty imports and then reads them from disk. The bridge never
     * writes user files; workspace.fs.readFile serves this buffer instead (overlay).
     */
    save() {
        this.isDirty = false;
        return Promise.resolve(true);
    }
}

let activeDocument: BridgeTextDocument | undefined;

/** Asks the IDE for an unsaved buffer (`fs.read`); undefined → read disk. */
export type DocumentProvider = (fsPath: string) => Promise<string | undefined>;

/** Unsaved IDE buffers (`documents` params) and binary overlays, keyed by resolved fs path. */
interface DocumentSession {
    docs: Map<string, BridgeTextDocument>;
    provider?: DocumentProvider;
    providerCache: Map<string, Promise<string | undefined>>;
    /** bytes served by workspace.fs.readFile instead of disk (convert `contentBase64`) */
    binaries: Map<string, Uint8Array>;
}

const docKey = (p: string) => nodePath.resolve(p);

function newSession(
    documents: { fsPath: string; content: string }[],
    provider?: DocumentProvider,
    binaries?: { fsPath: string; content: Uint8Array }[],
): DocumentSession {
    const docs = new Map<string, BridgeTextDocument>();
    for (const d of documents) {
        const doc = new BridgeTextDocument(d.fsPath, d.content);
        doc.isDirty = true;
        docs.set(docKey(d.fsPath), doc);
    }
    return {
        docs,
        provider,
        providerCache: new Map(),
        binaries: new Map((binaries ?? []).map((b) => [docKey(b.fsPath), b.content])),
    };
}

/** compileAndRun's session (__setDocumentSession); scoped sessions shadow it. */
let globalSession = newSession([]);
const scopedSession = new AsyncLocalStorage<DocumentSession>();
const session = () => scopedSession.getStore() ?? globalSession;

/**
 * Bridge API (not part of vscode): set the document that upstream code sees as
 * window.activeTextEditor (reuses the open-document entry for the same path).
 */
export function __setActiveDocument(
    doc: { fsPath: string; content: string; languageId?: string } | undefined,
) {
    if (!doc) {
        activeDocument = undefined;
        return;
    }
    const open = session().docs.get(docKey(doc.fsPath));
    if (open && open.getText() === doc.content) activeDocument = open;
    else activeDocument = new BridgeTextDocument(doc.fsPath, doc.content, doc.languageId ?? 'python');
}

/**
 * Bridge API: start a document session. `documents` are unsaved buffers that
 * shadow disk content (workspace.textDocuments + workspace.fs.readFile/stat);
 * `provider` is asked for other .py files (results cached for the session).
 */
export function __setDocumentSession(
    documents: { fsPath: string; content: string }[],
    provider?: DocumentProvider,
) {
    globalSession = newSession(documents, provider);
}

/** Bridge API: end the document session (disk is the only source again). */
export function __clearDocumentSession() {
    __setDocumentSession([], undefined);
}

/**
 * Bridge API: run `fn` with its own document session (same meaning as
 * __setDocumentSession, plus `binaries` for workspace.fs.readFile). Only code
 * running inside `fn` (incl. its async continuations) sees it, so concurrent
 * requests (analyzeImports, convert, compileAndRun) do not see each other's buffers.
 */
export function __runWithDocumentSession<T>(
    opts: {
        documents?: { fsPath: string; content: string }[];
        provider?: DocumentProvider;
        binaries?: { fsPath: string; content: Uint8Array }[];
    },
    fn: () => Promise<T>,
): Promise<T> {
    return scopedSession.run(newSession(opts.documents ?? [], opts.provider, opts.binaries), fn);
}

/** Unsaved text for a path, if the IDE has one (session documents, then provider). */
async function overlayText(fsPath: string): Promise<string | undefined> {
    const s = session();
    const key = docKey(fsPath);
    const open = s.docs.get(key);
    if (open) return open.getText();
    if (!s.provider || !/\.py$/i.test(key)) return undefined;
    let pending = s.providerCache.get(key);
    if (!pending) {
        pending = s.provider(key).catch((e: unknown) => {
            log('warn', `[shim] document provider failed for ${key}:`, e);
            return undefined;
        });
        s.providerCache.set(key, pending);
    }
    return pending;
}

let workspaceRoots: string[] | undefined;

/** Bridge API: project roots from the IDE (`initialize.workspaceRoots`). */
export function __setWorkspaceRoots(roots: string[] | undefined) {
    workspaceRoots = roots?.length ? roots.map((r) => nodePath.resolve(r)) : undefined;
}

// ---------------------------------------------------------------- workspace

function toUint8(buf: Buffer) {
    return new Uint8Array(buf.buffer, buf.byteOffset, buf.byteLength);
}

const fileSystem = {
    async stat(uri: Uri) {
        let st: fs.Stats;
        try {
            st = await fs.promises.stat(uri.fsPath);
        } catch (e) {
            // an unsaved buffer that was never written to disk still counts as a file
            const s = session();
            const open = s.docs.get(docKey(uri.fsPath));
            const bin = s.binaries.get(docKey(uri.fsPath));
            if (!open && !bin) throw e;
            const now = Date.now();
            const size = open ? open.getText().length : bin!.byteLength;
            return { type: FileType.File, ctime: now, mtime: now, size };
        }
        return {
            type: st.isDirectory()
                ? FileType.Directory
                : st.isFile()
                  ? FileType.File
                  : FileType.Unknown,
            ctime: st.ctimeMs,
            mtime: st.mtimeMs,
            size: st.size,
        };
    },
    async readFile(uri: Uri): Promise<Uint8Array> {
        const bin = session().binaries.get(docKey(uri.fsPath));
        if (bin) return new Uint8Array(bin); // a copy with its own ArrayBuffer: upstream passes `.buffer` on
        const text = await overlayText(uri.fsPath);
        if (text !== undefined) return toUint8(Buffer.from(text, 'utf8'));
        return toUint8(await fs.promises.readFile(uri.fsPath));
    },
    async writeFile(uri: Uri, content: Uint8Array) {
        await fs.promises.mkdir(nodePath.dirname(uri.fsPath), { recursive: true });
        await fs.promises.writeFile(uri.fsPath, content);
    },
    async readDirectory(uri: Uri): Promise<[string, FileType][]> {
        const entries = await fs.promises.readdir(uri.fsPath, { withFileTypes: true });
        return entries.map((e) => [
            e.name,
            e.isDirectory() ? FileType.Directory : e.isFile() ? FileType.File : FileType.Unknown,
        ]);
    },
    async createDirectory(uri: Uri) {
        await fs.promises.mkdir(uri.fsPath, { recursive: true });
    },
    async delete(uri: Uri, options?: { recursive?: boolean }) {
        await fs.promises.rm(uri.fsPath, { recursive: !!options?.recursive, force: true });
    },
    async rename(source: Uri, target: Uri) {
        await fs.promises.rename(source.fsPath, target.fsPath);
    },
    async copy(source: Uri, target: Uri) {
        await fs.promises.copyFile(source.fsPath, target.fsPath);
    },
};

const configurationChanged = new EventEmitter<{
    affectsConfiguration(section: string): boolean;
}>();
settings.onChange((fullKey) =>
    configurationChanged.fire({
        affectsConfiguration: (section: string) =>
            fullKey === section || fullKey.startsWith(section + '.'),
    }),
);

function getConfiguration(section?: string) {
    const full = (key: string) => (section ? `${section}.${key}` : key);
    return {
        get<T>(key: string, defaultValue?: T): T | undefined {
            const v = settings.get(full(key)) as T | undefined;
            return v === undefined ? defaultValue : v;
        },
        has(key: string) {
            return settings.has(full(key));
        },
        inspect(key: string) {
            return {
                key: full(key),
                defaultValue: settings.getDefault(full(key)),
                globalValue: settings.get(full(key)),
            };
        },
        update(key: string, value: unknown, _target?: unknown) {
            settings.set(full(key), value);
            return Promise.resolve();
        },
    };
}

export const workspace = {
    fs: fileSystem,
    getConfiguration,
    onDidChangeConfiguration: configurationChanged.event,
    get workspaceFolders(): { uri: Uri; name: string; index: number }[] | undefined {
        // project roots come from the IDE (initialize); env var for CLI use
        const env = process.env.BLOCKLYPY_WORKSPACE_ROOT;
        const roots = workspaceRoots ?? (env ? [env] : undefined);
        return roots?.map((r, index) => ({ uri: Uri.file(r), name: nodePath.basename(r), index }));
    },
    get textDocuments(): BridgeTextDocument[] {
        const docs = Array.from(session().docs.values());
        if (activeDocument && !docs.includes(activeDocument)) docs.unshift(activeDocument);
        return docs;
    },
    async openTextDocument(arg: Uri | string | { content?: string; language?: string }) {
        if (arg instanceof Uri || typeof arg === 'string') {
            const p = typeof arg === 'string' ? arg : arg.fsPath;
            return new BridgeTextDocument(p, await fs.promises.readFile(p, 'utf8'));
        }
        return new BridgeTextDocument('untitled', arg.content ?? '', arg.language);
    },
    onDidSaveTextDocument: new EventEmitter<unknown>().event,
    onDidChangeTextDocument: new EventEmitter<unknown>().event,
    onDidOpenTextDocument: new EventEmitter<unknown>().event,
    onDidCloseTextDocument: new EventEmitter<unknown>().event,
    registerTextDocumentContentProvider: () => new Disposable(() => {}),
    asRelativePath(p: Uri | string) {
        return typeof p === 'string' ? p : p.fsPath;
    },
};

// ---------------------------------------------------------------- window

let progressSeq = 0;

function itemLabel(i: unknown): string {
    if (typeof i === 'string') return i;
    if (i && typeof i === 'object' && 'title' in i) return String((i as any).title);
    return String(i);
}

function makeShowMessage(level: 'info' | 'warn' | 'error') {
    return async (message: string, ...rest: unknown[]): Promise<any> => {
        let modal = false;
        if (rest.length && rest[0] && typeof rest[0] === 'object' && 'modal' in (rest[0] as object)) {
            modal = !!(rest.shift() as { modal?: boolean }).modal;
        }
        const items = rest.filter((r) => r !== undefined);
        bridgeEvents.emit('message', { level, message });
        const picked = await ui().showMessage(level, message, items.map(itemLabel), modal);
        return picked === undefined ? undefined : items.find((i) => itemLabel(i) === picked);
    };
}

const statusBarItem = () => ({
    text: '',
    tooltip: undefined as unknown,
    command: undefined as unknown,
    show() {},
    hide() {},
    dispose() {},
});

export const window = {
    get activeTextEditor() {
        if (!activeDocument) return undefined;
        const document = activeDocument;
        return {
            document,
            selection: new Selection(0, 0, 0, 0),
            revealRange() {},
        };
    },
    get visibleTextEditors() {
        const ed = window.activeTextEditor;
        return ed ? [ed] : [];
    },
    showInformationMessage: makeShowMessage('info'),
    showWarningMessage: makeShowMessage('warn'),
    showErrorMessage: makeShowMessage('error'),
    async showQuickPick(items: QuickPickItemLike[] | Promise<QuickPickItemLike[]>, options?: any) {
        const list = await items;
        const idx = await ui().showQuickPick(list, options);
        return idx === undefined ? undefined : list[idx];
    },
    showInputBox(options?: any) {
        return ui().showInputBox(options ?? {});
    },
    async withProgress<R>(
        options: { title?: string; location?: unknown; cancellable?: boolean },
        task: (
            progress: { report(v: { message?: string; increment?: number }): void },
            token: CancellationTokenSource['token'],
        ) => Thenable<R> | Promise<R>,
    ): Promise<R> {
        const id = ++progressSeq;
        const cts = new CancellationTokenSource();
        const unregister = registerProgressCancel(id, () => cts.cancel());
        ui().progress(id, 'start', { title: options?.title, cancellable: !!options?.cancellable });
        try {
            return await task(
                { report: (v) => ui().progress(id, 'report', v ?? {}) },
                cts.token,
            );
        } finally {
            unregister();
            ui().progress(id, 'end', {});
            cts.dispose();
        }
    },
    createStatusBarItem: (..._args: unknown[]) => statusBarItem(),
    setStatusBarMessage(message: string, _timeout?: number) {
        bridgeEvents.emit('status', { message });
        return new Disposable(() => {});
    },
    createOutputChannel(name: string) {
        const write = (s: string) => log('info', `[${name}] ${s}`);
        return {
            name,
            append: write,
            appendLine: write,
            clear() {},
            show() {},
            hide() {},
            dispose() {},
            info: write,
            warn: write,
            error: write,
            debug: write,
            trace: write,
        };
    },
    createTerminal() {
        return { show() {}, hide() {}, dispose() {}, sendText() {} };
    },
    showTextDocument: async (doc: unknown) => ({ document: doc }),
    registerTreeDataProvider: () => new Disposable(() => {}),
    createTreeView: () => ({ dispose() {}, reveal: async () => {} }),
    registerWebviewViewProvider: () => new Disposable(() => {}),
    registerCustomEditorProvider: () => new Disposable(() => {}),
    registerUriHandler: () => new Disposable(() => {}),
    onDidChangeActiveTextEditor: new EventEmitter<unknown>().event,
    onDidChangeWindowState: new EventEmitter<unknown>().event,
    state: { focused: true },
    terminals: [] as unknown[],
};

// ---------------------------------------------------------------- commands, languages, debug, misc

/** Save commands upstream runs before compiling → IDE `editor.saveAll`. */
const SAVE_COMMANDS = new Set(['workbench.action.files.save', 'workbench.action.files.saveAll']);

export const commands = {
    executeCommand(command: string, ..._args: unknown[]): Promise<any> {
        if (SAVE_COMMANDS.has(command)) return ui().saveAll();
        // commands the IDE implements → bridgeEvents 'command' → `command` notification
        // (fire-and-forget: upstream only `void`s these)
        const forwarded = ForwardedCommands[command];
        if (forwarded) {
            bridgeEvents.emit('command', forwarded);
            return Promise.resolve(undefined);
        }
        log('debug', `[shim] executeCommand(${command}) ignored`);
        return Promise.resolve(undefined);
    },
    registerCommand: (_id: string, _fn: unknown) => new Disposable(() => {}),
    getCommands: () => Promise.resolve([] as string[]),
};

export const languages = {
    createDiagnosticCollection(_name?: string) {
        return {
            set() {},
            delete() {},
            clear() {},
            dispose() {},
            forEach() {},
            get: () => undefined,
            has: () => false,
        };
    },
};

export const debug = {
    breakpoints: [] as Breakpoint[],
    activeDebugSession: undefined,
    onDidChangeBreakpoints: new EventEmitter<unknown>().event,
    registerDebugAdapterDescriptorFactory: () => new Disposable(() => {}),
    registerDebugConfigurationProvider: () => new Disposable(() => {}),
    startDebugging: () => Promise.resolve(false),
};

export const extensions = {
    getExtension: (_id: string) => undefined,
    all: [] as unknown[],
};

export const env = {
    appName: 'BlocklyPy Bridge',
    language: 'en',
    machineId: 'bridge',
    sessionId: String(process.pid),
    uriScheme: 'blocklypy-bridge',
    clipboard: {
        readText: () => Promise.resolve(''),
        writeText: (_t: string) => Promise.resolve(),
    },
    openExternal: (uri: Uri) => {
        log('info', `[shim] openExternal ${uri.toString()}`);
        return Promise.resolve(false);
    },
};

export const version = '1.0.0-bridge';
