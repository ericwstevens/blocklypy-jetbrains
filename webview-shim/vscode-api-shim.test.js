// Run with: node --test webview-shim/vscode-api-shim.test.js
// Loads vscode-api-shim.js into a minimal fake window and checks the VS Code API contract.
'use strict';

const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const SHIM = fs.readFileSync(path.join(__dirname, 'vscode-api-shim.js'), 'utf8');

function makeWindow(host) {
    const listeners = {};
    const docListeners = {};
    const sent = [];
    const rootStyle = {};
    const classes = new Set();
    const body = {
        classList: {
            add: (c) => classes.add(c),
            remove: (c) => classes.delete(c),
        },
        attrs: {},
        setAttribute(k, v) {
            this.attrs[k] = v;
        },
    };
    const window = {
        location: { origin: 'https://blocklypy.local' },
        __jbWebviewHost: host && { ...host, send: (s) => sent.push(JSON.parse(s)) },
        addEventListener: (t, f) => (listeners[t] = listeners[t] || []).push(f),
        dispatchEvent: (e) => (listeners[e.type] || []).forEach((f) => f(e)),
        document: {
            body,
            documentElement: { style: { setProperty: (k, v) => (rootStyle[k] = v) } },
            addEventListener: (t, f) => (docListeners[t] = docListeners[t] || []).push(f),
        },
    };
    class MessageEvent {
        constructor(type, init) {
            this.type = type;
            this.data = init.data;
            this.origin = init.origin;
        }
    }
    const ctx = vm.createContext({ window, document: window.document, MessageEvent, JSON, Object });
    vm.runInContext(SHIM, ctx);
    return { window, sent, rootStyle, classes, body, fire: (t) => (docListeners[t] || []).forEach((f) => f()) };
}

test('acquireVsCodeApi posts messages and keeps state', () => {
    const w = makeWindow({ state: { n: 1 } });
    const api = w.window.acquireVsCodeApi();
    assert.strictEqual(api, w.window.acquireVsCodeApi());
    assert.deepStrictEqual(api.getState(), { n: 1 });
    api.postMessage({ command: 'webviewReady' });
    api.setState({ n: 2 });
    assert.deepStrictEqual(api.getState(), { n: 2 });
    assert.deepStrictEqual(w.sent, [
        { kind: 'message', payload: { command: 'webviewReady' } },
        { kind: 'state', payload: { n: 2 } },
    ]);
    assert.strictEqual(w.window.__jbWebviewHost, undefined);
});

test('host messages arrive as window message events', () => {
    const w = makeWindow({ state: null });
    assert.strictEqual(w.window.acquireVsCodeApi().getState(), undefined);
    const got = [];
    w.window.addEventListener('message', (e) => got.push(e));
    w.window.__jbWebviewReceive({ command: 'addData', row: [1, 2] });
    assert.deepStrictEqual(got[0].data, { command: 'addData', row: [1, 2] });
    assert.strictEqual(got[0].origin, 'https://blocklypy.local');
});

test('theme variables and body class, ready on DOMContentLoaded', () => {
    const w = makeWindow({ theme: { kind: 'vscode-dark', vars: { '--vscode-foreground': '#ccc' } } });
    assert.strictEqual(w.rootStyle['--vscode-foreground'], '#ccc');
    assert.ok(w.classes.has('vscode-dark'));
    w.window.__jbWebviewTheme({ kind: 'vscode-light', vars: { '--vscode-foreground': '#333' } });
    assert.ok(w.classes.has('vscode-light') && !w.classes.has('vscode-dark'));
    assert.strictEqual(w.body.attrs['data-vscode-theme-kind'], 'vscode-light');
    w.fire('DOMContentLoaded');
    assert.deepStrictEqual(w.sent, [{ kind: 'ready', payload: null }]);
});

test('loads outside the IDE without a host', () => {
    const w = makeWindow(undefined);
    w.window.acquireVsCodeApi().postMessage({ x: 1 });
    assert.deepStrictEqual(w.sent, []);
});
