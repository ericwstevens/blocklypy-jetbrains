# Webview pages and messages (JetBrains port)

Contract between the upstream webview bundles (`src/views/webview/*.ts` → `dist/webview/*.js`, built by the
`webviewConfig` in `webpack.config.js`; `npm run compile` or `npx webpack --config webpack.config.js`) and their
hosts. In VS Code the hosts are the providers in `src/views/`; in the JetBrains port they are Kotlin editors and
tool windows built on `dev.jbport.robothub.webview.WebviewPanel`.

## How the port hosts a page

| VS Code | JetBrains port |
|---|---|
| `webview.html = …` (provider builds the HTML) | `WebviewPanel(page, parentDisposable)` renders `jetbrains/src/main/resources/webview/templates/<Bundle>.html`, a copy of the provider HTML with `{{nonce}}`, `{{cspSource}}`, `{{uri:<path>}}` placeholders |
| `webview.asWebviewUri(extensionUri/<path>)` | `WebviewResources.asWebviewUri("<path>")` → `https://blocklypy.local/<path>`, served from plugin resources `/webview/<path>` (only `dist/webview/`, `dist/codicons/`, `asset/`) |
| `webview.cspSource` | `https://blocklypy.local` |
| `acquireVsCodeApi()` | `webview-shim/vscode-api-shim.js`, inlined first in `<head>` (with the page nonce); `postMessage`/`setState` go over `JBCefJSQuery` |
| `webview.postMessage(msg)` | `WebviewPanel.postMessage(JsonElement)` → `window` `message` event, `event.data = msg`; queued until the page's DOMContentLoaded |
| `webview.onDidReceiveMessage` | `WebviewPanel.onMessage { json -> }` (EDT) |
| `getState`/`setState` | `WebviewStateStore` keyed by `WebviewPanel.stateKey`; restored into the page on reload |
| theme variables + `vscode-light`/`vscode-dark` body class + default stylesheet | `ThemeBridge` (IntelliJ LaF and editor scheme → `--vscode-*`), `webview-shim/default-styles.css`; re-applied on LaF / color-scheme change |
| `retainContextWhenHidden: true` (all four) | JCEF keeps the page alive while the tab/tool window is hidden |

Messages are JSON (VS Code uses structured clone): `undefined` fields are dropped, which matters for Datalog's
`chartType` (see below).

None of the bundles call `getState`/`setState`; only the shim's support exists, for future use.

## 1. Blocklypy viewer (LEGO file editor)

- **Bundle:** `BlocklypyWebview.js` (deferred), after `monaco-vendor.js` (sets `window.monaco`; Python and Less
  languages; loads chunk `6.js` and the codicon font `f6283f7ccaed1249d9eb.ttf` from `dist/webview/` via
  webpack's automatic public path).
- **Host:** `src/views/BlocklypyViewerProvider.ts` (`getHtmlForWebview`, custom readonly editor, one panel per file).
- **HTML:** CSP `default-src 'none'; img-src <csp> blob: data:; script-src 'nonce-…'; style-src <csp> 'unsafe-inline'`.
  Preloads and shows `asset/icons/logo-small-spin.svg` (`#loading`); divs `#editor` (Monaco), `#preview`, `#graph`.
  Inline nonce script: `acquireVsCodeApi().postMessage({command:'webviewReady'})` and
  `window.workerUrls = {editorWorkerService, default}`.
  - JB-PORT difference: upstream's worker URLs (`dist/editor.worker.js`, `dist/monaco.worker.js`) don't exist;
    the template uses `dist/webview/monaco-vendor.worker.js`. The CSP blocks workers anyway (no `worker-src`,
    `script-src` is nonce-only), so Monaco runs its worker code on the main thread in both IDEs.
- **Theme:** Monaco theme `vs-dark`/`vs-light` is chosen once from the `vscode-dark` body class when Monaco is
  created (`DOMContentLoaded`); later theme changes don't restyle Monaco (same as VS Code).

| Direction | Message | Sent / handled by |
|---|---|---|
| page → host | `{command: 'webviewReady'}` | inline script; `CustomEditorProviderBase.resolveCustomEditor` resolves `webviewReady` |
| host → page | `{command: 'showView', view: 'preview'\|'pseudo'\|'pycode'\|'graph'\|'loading', content?: string}` | `showViewAsync` (after convert, on the `Commands.DisplayPycode/DisplayPseudo/DisplayPreview/DisplayGraph/DisplayNextView/DisplayPreviousView` commands in `src/extension/commands.ts`). `pycode`/`pseudo` → Monaco (`python`/`less`); `preview`/`graph` → SVG (`<svg`/`<?xml`, with svg-pan-zoom), `data:image…` → `<img>`, else sanitized text. Ignored for `pycode`/`pseudo` until Monaco exists |
| host → page | `{command: 'setErrorLine', line: number /*0-based*/, message: string}` | `BlocklypyViewerState.setErrorLineAsync` (diagnostics change; first switches to `pycode`). Red whole-line decoration + hover |

Content comes from `convertFileToPython` (bridge `convert` in the port): `{filename, pycode, pseudo, preview, graph}`;
the host picks the first view with content (preview → pseudo → pycode → graph).

## 2. Python preview (import graph tab)

- **Bundle:** `PythonPreviewWebview.js` (deferred).
- **Host:** `src/views/PythonPreviewProvider.ts`.
- **HTML:** no CSP. `#graph-container`. Inline script posts `{command:'webviewReady'}`.

| Direction | Message | Sent / handled by |
|---|---|---|
| page → host | `{command: 'webviewReady'}` | inline script; base provider |
| host → page | `{command: 'setContent', content: string /* SVG, may be '' */}` | `setContentAsync` from `refreshWebviewAsync` (on open and on change of any imported module). Graphviz SVG of `convertProjectToPython(...).dependencygraph` (bridge `analyzeImports` in the port); replaces the SVG, re-inits pan/zoom |

## 3. Datalog (plot tool window)

- **Bundle:** `DatalogWebview.js` (uPlot; its CSS is injected by style-loader as `<style>`).
- **Host:** `src/views/DatalogView.ts` (a `WebviewView` in the panel area; data from `src/plot/plot.ts` `plotManager`).
- **HTML:** CSP `default-src 'none'; style-src 'self' 'unsafe-inline'; script-src * 'unsafe-inline' 'nonce-…' 'unsafe-eval'; img-src <csp> data:`.
  `#welcome-view` (static help text, still naming VS Code commands) and `#chart-container`. No `webviewReady`:
  upstream sends the first `setHeaders` 100 ms after resolve (in the port: on `WebviewPanel.onPageReady`).
- **Background:** panel color (`WebviewBackground.PANEL`). Chart colors are hard-coded (`#7779` axes, fixed series
  palette), so they don't follow the theme in either IDE.

| Direction | Message | Sent / handled by |
|---|---|---|
| host → page | `{command: 'setHeaders', cols: string[], rows: number[][], chartType?: 'line'\|'bar'\|null}` | `DatalogView.setHeaders` (on resolve with current data; from `plotManager` when columns change; `setChartType` for the toggle command). `chartType` **absent** keeps the mode, **`null` toggles** line/bar, a value sets it. Column specs: `name [axis:<id>\|axis:x[time]] [range:min..max]`; column 0 is the timestamp. Shows the chart only when `rows` is non-empty |
| host → page | `{command: 'addData', row: number[]}` | `DatalogView.addData` per new plot row (same length as `cols`); keeps the last 200 points |

The page never posts to the host. CSV autosave is host-side (`plotManager`), not part of the webview.

## 4. Autodetect: robot sizing

- **Bundle:** `AutoDetectWebview.js` (calls `acquireVsCodeApi()` at load).
- **Host:** `src/views/autodetect-panel.ts` (`AutodetectPanel.show`, opened beside the editor by
  `src/pybricks/autodetect/detection-logic.ts`, resolves a promise with the result).
- **HTML:** CSP `default-src 'none'; font-src <csp>; style-src <csp> 'unsafe-inline'; script-src 'nonce-…'; img-src <csp> data:`.
  Links `dist/codicons/codicon.css` (+ `codicon.ttf`); image `asset/template-robot-sizing.jpg`; inline `<style>`
  with most of the `--vscode-*` variables the port maps (inputs, buttons, validation, keybinding labels, list hover).
  - JB-PORT difference: upstream requests `AutodetectWebview.js` (wrong case; only works on case-insensitive file
    systems); the template uses `AutoDetectWebview.js`.
  - Upstream quirk: `dist/codicons/codicon.css` has no glyph rules, so `codicon-info`/`codicon-warning` render
    empty in both IDEs.

| Direction | Message | Sent / handled by |
|---|---|---|
| host → page | `{command: 'initialize', hubType: string, wheelDiameter: number, axleTrack: number, wheelPorts: string /* e.g. 'AB' */, devices: [{port: string, description: string}]}` | constructor, 100 ms after creating the panel. Needs the DOM ready (the port queues it until DOMContentLoaded) |
| page → host | `{command: 'submit', wheelDiameter: number, axleTrack: number}` (mm) | OK button / Enter; host resolves `{wheel_diameter, axle_track}` and closes the panel |
| page → host | `{command: 'cancel'}` | Cancel / Esc; host resolves `undefined` and closes |

## `--vscode-*` variables provided

`ThemeBridge.cssVariables` sets every variable found in `src/views/**/*.ts` and in the default stylesheet
(`ThemeBridgeTest` fails if upstream starts using a new one): fonts (`font-family/size/weight`,
`editor-font-*`, `--monaco-monospace-font`), `foreground`, `descriptionForeground`, `disabledForeground`,
`errorForeground`, `focusBorder`, `editor-background/foreground`, `panel-background`, `sideBar-background`,
`panel-border`, `widget-border`, `settings-headerForeground`, `input-*`, `inputValidation-error*`, `button-*`
(incl. hover and secondary), `keybindingLabel-*`, `list-hoverBackground`, `textLink-*`, `textPreformat-*`,
`textBlockQuote-*`, `textCodeBlock-background`, `scrollbarSlider-*`, plus `--jb-webview-background`
(editor vs. panel background behind the page).
