// JetBrains port: the pure computation behind upstream's two read-only custom
// editors, without their webview glue (docs/rpc-protocol.md, `convert` and
// `analyzeImports`).
//  - convert: src/views/BlocklypyViewerProvider.ts → upstream convertFileToPython
//    (blocklypy conversion + Graphviz SVG of the call graph), plus the list of
//    views the viewer can show.
//  - analyzeImports: src/views/PythonPreviewProvider.ts refreshWebviewAsync
//    (collectPythonModules → blocklypy dependency graph → Graphviz SVG).
// Graphviz (WASM, inlined in @hpcc-js/wasm-graphviz's JS) runs here, as it does in
// the VS Code extension host; the webviews only display the SVG.

import * as fs from 'fs';
import * as path from 'path';
import { convertProjectToPython } from 'blocklypy';
import { convertFileToPython } from '../src/blocklypy/blpy-convert';
import GraphvizLoader from '../src/utils/graphviz-helper';
import { collectPythonModules } from '../src/utils/python-module-collector';
import { RpcError } from './rpc-connection';
import {
    AnalyzeImportsParams,
    AnalyzeImportsResult,
    ConvertParams,
    ConvertResult,
    ErrorCodes,
    ViewerView,
} from './rpc-protocol';
import { __runWithDocumentSession, DocumentProvider, Uri } from './vscode-shim';

/** Upstream BlocklypyViewerProvider.nextView order. */
const VIEW_ORDER: ViewerView[] = ['preview', 'pseudo', 'pycode', 'graph'];

const errMessage = (e: unknown) => (e instanceof Error ? e.message : String(e));
const orNull = (s: string | undefined) => (s ? s : null);

async function isFile(p: string) {
    try {
        return (await fs.promises.stat(p)).isFile();
    } catch {
        return false;
    }
}

export async function convertLegoFile(p: ConvertParams): Promise<ConvertResult> {
    if (!p?.path || typeof p.path !== 'string')
        throw new RpcError(ErrorCodes.InvalidParams, 'path is required');
    if (p.contentBase64 !== undefined && typeof p.contentBase64 !== 'string')
        throw new RpcError(ErrorCodes.InvalidParams, 'contentBase64 must be a string');
    const file = path.resolve(p.path);
    const binaries =
        p.contentBase64 !== undefined
            ? [{ fsPath: file, content: new Uint8Array(Buffer.from(p.contentBase64, 'base64')) }]
            : [];
    if (!binaries.length && !(await isFile(file)))
        throw new RpcError(ErrorCodes.FileNotFound, `cannot read ${file}`);

    let content: Awaited<ReturnType<typeof convertFileToPython>>;
    try {
        content = await __runWithDocumentSession({ binaries }, () => convertFileToPython(Uri.file(file)));
    } catch (e) {
        throw new RpcError(ErrorCodes.ConvertError, errMessage(e), { file });
    }
    const result = {
        filename: content.filename,
        pycode: orNull(content.pycode),
        pseudo: orNull(content.pseudo),
        preview: orNull(content.preview),
        graph: orNull(content.graph),
    };
    return { ...result, views: VIEW_ORDER.filter((v) => !!result[v]) };
}

export async function analyzeImports(
    p: AnalyzeImportsParams,
    fsRead: DocumentProvider,
): Promise<AnalyzeImportsResult> {
    if (!p?.file || typeof p.file !== 'string')
        throw new RpcError(ErrorCodes.InvalidParams, 'file is required');
    if (p.documents !== undefined && !Array.isArray(p.documents))
        throw new RpcError(ErrorCodes.InvalidParams, 'documents must be an array');
    const file = path.resolve(p.file);
    const documents = (p.documents ?? []).map((d) => ({ fsPath: path.resolve(d.path), content: d.text }));
    // same rule as compileAndRun: `documents` given → no fs.read requests
    const provider = p.documents === undefined ? fsRead : undefined;

    return __runWithDocumentSession({ documents, provider }, async () => {
        let modules: Awaited<ReturnType<typeof collectPythonModules>>;
        try {
            modules = await collectPythonModules(Uri.file(file));
        } catch (e) {
            throw new RpcError(ErrorCodes.ConvertError, errMessage(e), { file });
        }
        if (!modules.length) {
            // upstream skips empty/unreadable files; only a missing entry file is an error
            if (!documents.some((d) => d.fsPath === file) && !(await isFile(file)))
                throw new RpcError(ErrorCodes.FileNotFound, `cannot read ${file}`);
            return { svg: '', dot: null, modules: [] };
        }

        const encoder = new TextEncoder();
        const files = modules.map((m) => ({
            name: path.basename(m.path), // upstream: filename only
            buffer: encoder.encode(m.content).buffer as ArrayBuffer,
        }));
        let dot: string | undefined;
        let svg = '';
        try {
            dot = (await convertProjectToPython(files, {})).dependencygraph;
            if (dot) svg = (await (await GraphvizLoader())?.dot(dot)) ?? '';
        } catch (e) {
            throw new RpcError(ErrorCodes.ConvertError, errMessage(e), { file });
        }
        return {
            svg,
            dot: dot ?? null,
            modules: modules.map((m) => ({ name: m.name, path: path.resolve(m.path) })),
        };
    });
}
