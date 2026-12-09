/*
 * JetBrains port: VS Code webview API shim for JCEF.
 *
 * The IDE (dev.jbport.robothub.webview.WebviewPanel) inlines this file as the first <script> of every
 * webview page, right after a one-line bootstrap that defines `window.__jbWebviewHost`:
 *
 *   window.__jbWebviewHost = {
 *     send: function (request) { ...JBCefJSQuery call... },  // request: JSON string, see below
 *     state: <last state saved by setState, or undefined>,
 *     theme: { kind: 'vscode-dark' | 'vscode-light', vars: { '--vscode-foreground': '#...' , ... } }
 *   };
 *
 * Page -> IDE requests are JSON strings `{"kind": "message" | "state" | "ready", "payload": ...}`.
 * IDE -> page calls (CefBrowser.executeJavaScript):
 *   window.__jbWebviewReceive(<message>)   dispatches a `message` event, like VS Code's webview.postMessage
 *   window.__jbWebviewTheme(<theme>)       re-applies --vscode-* variables and the body theme class
 *
 * The upstream bundles (src/views/webview/*) run unchanged on top of this. Plain ES2017, no build step.
 */
(function () {
    'use strict';

    var host = window.__jbWebviewHost;
    if (!host || typeof host.send !== 'function') {
        // Not running inside the IDE (e.g. opened in a normal browser): keep pages loadable.
        host = { send: function () {}, state: undefined, theme: undefined };
    }
    delete window.__jbWebviewHost;

    var send = host.send;
    var state = host.state === null ? undefined : host.state;

    function request(kind, payload) {
        send(JSON.stringify({ kind: kind, payload: payload === undefined ? null : payload }));
    }

    var api = Object.freeze({
        postMessage: function (message) {
            request('message', message);
            return true;
        },
        getState: function () {
            return state;
        },
        setState: function (newState) {
            state = newState;
            request('state', newState);
            return newState;
        },
    });

    // VS Code throws if a page acquires the API twice; returning the same object is more forgiving and
    // matters for the Blocklypy page, whose inline script acquires it to send `webviewReady`.
    Object.defineProperty(window, 'acquireVsCodeApi', {
        value: function acquireVsCodeApi() {
            return api;
        },
        writable: false,
        configurable: false,
    });

    Object.defineProperty(window, '__jbWebviewReceive', {
        value: function (data) {
            window.dispatchEvent(
                new MessageEvent('message', { data: data, origin: window.location.origin }),
            );
        },
        writable: false,
        configurable: false,
    });

    var THEME_CLASSES = ['vscode-light', 'vscode-dark', 'vscode-high-contrast', 'vscode-high-contrast-light'];
    var currentTheme = host.theme;

    function applyBodyClass() {
        if (!currentTheme || !document.body) return;
        var cl = document.body.classList;
        THEME_CLASSES.forEach(function (c) {
            if (c !== currentTheme.kind) cl.remove(c);
        });
        cl.add(currentTheme.kind);
        document.body.setAttribute('data-vscode-theme-kind', currentTheme.kind);
    }

    function applyTheme(theme) {
        if (!theme || !theme.kind) return;
        currentTheme = theme;
        // Set on <html> like VS Code does. CSSOM writes are not subject to the page's style-src CSP.
        var style = document.documentElement.style;
        var vars = theme.vars || {};
        Object.keys(vars).forEach(function (name) {
            style.setProperty(name, vars[name]);
        });
        applyBodyClass();
    }

    Object.defineProperty(window, '__jbWebviewTheme', {
        value: applyTheme,
        writable: false,
        configurable: false,
    });

    applyTheme(currentTheme);
    // <body> does not exist yet while this runs from <head>; set the class as soon as it does, before
    // the bundles' DOMContentLoaded handlers (Blocklypy picks the Monaco theme from it).
    if (!document.body) {
        var observer = new MutationObserver(function () {
            if (document.body) {
                observer.disconnect();
                applyBodyClass();
            }
        });
        observer.observe(document.documentElement, { childList: true });
    }

    // Tell the IDE it may flush queued host->page messages. The request travels to the IDE and back,
    // so the messages arrive after every DOMContentLoaded handler has run (Autodetect needs this).
    document.addEventListener('DOMContentLoaded', function () {
        applyBodyClass();
        request('ready', null);
    });
})();
