# VS Code API inventory for the Node bridge

## Purpose

The JetBrains port (see `JETBRAINS_PORT_PLAN.md` §1) runs the upstream core (communication, logic, blocklypy, plot, pybricks, spike, utils, user-hooks and a handful of UI-adjacent modules) in a Node "bridge" process. Every `vscode.*` reference in those files must resolve to one of three things:

- **shim**: a pure-logic equivalent in `bridge/vscode-shim.ts` (EventEmitter, Disposable, Uri, FileType, workspace.fs, CancellationToken and similar).
- **RPC→IDE**: the bridge sends a request or notification to the JetBrains plugin (quick pick, message, progress, open editor, diagnostics, status bar, tree refresh, config read).
- **drop**: a no-op in the bridge (context keys, `executeCommand` for VS Code-only UI).

How to read the tables:

- `Files (call sites)` is `path ×N`, with paths relative to `src/`. Type-position uses are counted and marked "(type)".
- Occurrences inside comments are marked "(commented)" and need no work.
- Generated with `grep -o 'vscode\.[A-Za-z_.]*'` per file, plus a manual pass for multi-line calls (`vscode.window\n.show…`, `vscode.window?.show…`) and the named import in `plot/plot.ts`. Re-run after upstream merges.

Status after Phase 0: the bridge build replaces the UI-only modules wholesale (`bridge/overrides/`, see the last section) and routes UI calls through `bridge/ui.ts` handlers that log and return nothing. Phase 1 turns the **RPC→IDE** rows into real JSON-RPC requests.

Files in scope with no direct vscode use: `logic/stdin-helper.ts`, `logic/stdout-helper.ts`, `logic/stdout-python-error-helper.ts`, `plot/{ring-buffer,stdout-plot-helper,compile-helper,hubos-plot-helper}.ts`, `communication/{utils,index}.ts`, the BLE and USB clients and layers other than those listed, all of `spike/**`, `pybricks/**` except `autodetect/*`, and `utils/{async,backpressure-queue,graphviz-helper,index,prebuild-resolver}.ts`.

---

## 1. communication/**

| API | Files (call sites) | Disposition | Notes |
|---|---|---|---|
| `vscode.EventEmitter` | clients/base-client.ts ×1; connection-manager.ts ×1; layers/base-layer.ts ×2 | **shim** | Typed emitter with `.event`, `.fire`, `.dispose`. |
| `vscode.Event` (type) | clients/base-client.ts ×1 | **shim** | |
| `vscode.Disposable` | connection-manager.ts ×1; layers/base-layer.ts ×1 | **shim** | |
| `vscode.commands.executeCommand` | clients/hubos-base-client.ts ×1 | **RPC→IDE** | Runs `Commands.PromptDeviceNotificationPlotFilter`. Use a dedicated `ui.promptPlotFilter` request. |
| `vscode.window.showInformationMessage` | layers/mock-layer.ts ×1 (multi-line) | **RPC→IDE** | Mock layer only. |

## 2. logic/**

| API | Files (call sites) | Disposition | Notes |
|---|---|---|---|
| `vscode.EventEmitter` | state.ts ×1 | **shim** | |
| `vscode.Uri` (type), `Uri.file`, `Uri.joinPath` | compile.ts ×6, ×1, ×1 | **shim** | `joinPath` uses `extensionContext.extensionUri` (compile.ts:464): the shim needs an extension-root URI. |
| `vscode.workspace.fs.stat` / `.readFile`, `FileType.File` | compile.ts ×3, ×1 | **shim** | Node `fs.promises`. |
| `vscode.workspace.textDocuments` | compile.ts ×1 | **RPC→IDE** | Unsaved editor content. Returning `[]` silently compiles stale disk content: the IDE must send dirty buffers (`fs.read`). |
| `vscode.window.activeTextEditor` | compile.ts ×2 | **RPC→IDE** | Pass active-file info with the compile request. |
| `vscode.debug.breakpoints` + `SourceBreakpoint` | compile.ts ×1 (+1 `instanceof`) | **RPC→IDE** | Debugger is deferred; `[]` for now. |
| `executeCommand('workbench.action.files.save')` | compile.ts ×1 | **RPC→IDE** | Save-before-compile → IDE "save all". |
| `vscode.window.withProgress` + `ProgressLocation` | run.ts ×1 | **RPC→IDE** | Needs a `CancellationToken`; `progress.report` → `ui.progress`. |

## 3. blocklypy/**

| API | Files (call sites) | Disposition | Notes |
|---|---|---|---|
| `vscode.Uri` (type), `Uri.file` | blpy-convert.ts ×1; collectfiles.ts ×2 | **shim** | |
| `vscode.workspace.fs` | blpy-convert.ts ×1; collectfiles.ts ×1 | **shim** | |

## 4. plot/**

| API | Files (call sites) | Disposition | Notes |
|---|---|---|---|
| `EventEmitter` (named import) | plot.ts ×1 | **shim** | `import { EventEmitter } from 'vscode'`, invisible to a `vscode.` grep. |
| `vscode.Disposable`, `vscode.Uri` (type) | plot.ts ×2, ×1 | **shim** | |
| `vscode.window.showTextDocument` | plot.ts ×1 | **RPC→IDE** | Opens the exported plot CSV (plot.ts:382). |

## 5. pybricks/**

| API | Files (call sites) | Disposition | Notes |
|---|---|---|---|
| `vscode.Disposable` | autodetect/detection-logic.ts ×1 | **shim** | |
| `vscode.window.showQuickPick` | autodetect/template-creation.ts ×1 | **RPC→IDE** | Hub type picker. |
| `vscode.window.withProgress` | autodetect/template-creation.ts ×1 | **RPC→IDE** | |
| `vscode.workspace.workspaceFolders` | autodetect/template-creation.ts ×1 | **RPC→IDE** | Seeded by the IDE at bridge start. |

## 6. spike/**

No `vscode.*` usage.

## 7. utils/**

| API | Files (call sites) | Disposition | Notes |
|---|---|---|---|
| `vscode.Uri` (type), `Uri.file` | files.ts ×3; python-module-collector.ts ×4 | **shim** | |
| `vscode.workspace.fs`, `FileType.File` | python-module-collector.ts ×2, ×1 | **shim** | |
| `vscode.workspace.textDocuments` | python-module-collector.ts ×1 | **RPC→IDE** | Dirty-buffer overlay, same as compile.ts. |
| `vscode.workspace.workspaceFolders` | files.ts ×1; git-detection.ts ×1 | **RPC→IDE** | Seeded at bridge start. |
| `vscode.window.activeTextEditor` | files.ts ×1 | **RPC→IDE** | `getActiveFileFolder()`. |
| `vscode.extensions.getExtension('vscode.git')` | git-detection.ts (commented) | **drop** | |

## 8. user-hooks/**

| API | Files (call sites) | Disposition | Notes |
|---|---|---|---|
| `vscode.commands.executeCommand` | device-notification-hook.ts ×1 (+2 commented) | **RPC→IDE** | Same plot-filter prompt as hubos-base-client.ts. |
| `vscode.window.showInputBox` | tunnel-notification-hook.ts ×1 | **RPC→IDE** | Answer to a hub request. |
| `vscode.window.withProgress` | tunnel-notification-hook.ts ×1 | **RPC→IDE** | |

## 9. UI modules the core imports (replaced wholesale in the bridge build)

| Module | APIs used | Disposition | Notes |
|---|---|---|---|
| `extension/config.ts` | `getConfiguration().get/update`, `onDidChangeConfiguration`, `ConfigurationTarget`, `EventEmitter`, types | **RPC→IDE** (+shim for types/enums) | Kept as-is in the bundle; the shim serves reads from an in-memory settings map. Phase 1: IDE pushes `settings.update`. |
| `extension/debug-channel.ts` | `createTerminal` + Pseudoterminal types, `onDidCloseTerminal`, `executeCommand('workbench.action.debug.selectDebugConsole')` | **RPC→IDE** / drop | Replaced: `logDebug`/`clearDebugLog` → `log` notifications. |
| `extension/diagnostics.ts` | `show{Information,Warning,Error}Message` ×6 (`vscode.window?.…`), `createDiagnosticCollection`, `Diagnostic`, `Range`, `tabGroups`, `visibleTextEditors`, `openTextDocument`, `showTextDocument`, `Selection`, `TextEditorRevealType` | **RPC→IDE** | Replaced: messages → `ui.message`; Python errors → `diagnostic` notification `{file, line, col, message}`. |
| `extension/statusbar.ts` | `createStatusBarItem` (at import time), `setStatusBarMessage` ×2 | **RPC→IDE** | Replaced: → `status` notification. |
| `extension/tree-commands.ts` | `createTreeView`, `TreeItemCollapsibleState`, `executeCommand(elem.command)` | drop / RPC→IDE | Replaced: `RefreshTree` → `refresh` notification; the IDE owns its tree. |
| `extension/context-utils.ts` | `executeCommand('setContext')` ×6, `workbench.view.*`, `onDidChangeActiveTextEditor` | drop / RPC→IDE | |
| `extension/utils.ts` | `showTextDocument` ×2, `tabGroups`, `Uri`, `ThemeIcon` ×4, `MarkdownString` (commented) | RPC→IDE / drop | |
| `commands/connect-device.ts` | `showQuickPick` ×2, `withProgress` | **RPC→IDE** | Bundled unchanged; UI via `bridge/ui.ts`. |
| `commands/utils.ts` | `showQuickPick` (slot picker) | **RPC→IDE** | Bundled unchanged. |
| `commands/compile-and-run.ts` | `withProgress`, `debug.startDebugging` | RPC→IDE / drop | Debugging deferred. |

## Summary by disposition

- **shim**: EventEmitter, Event, Disposable, Uri (file, joinPath, parse), FileType, workspace.fs (stat, readFile), ConfigurationTarget, TreeItemCollapsibleState, CancellationToken, and type-only references.
- **RPC→IDE**: showQuickPick, showInputBox, show*Message, withProgress, showTextDocument, status bar, diagnostics, configuration read/update/change, workspaceFolders, textDocuments, activeTextEditor, tab/editor lookups, debug.breakpoints, save-before-compile, the plot-filter prompt and tree-item commands.
- **drop**: setContext, workbench.view.*, selectDebugConsole, tree view registration, ThemeIcon, MarkdownString, ViewColumn, terminal lifecycle, and all commented-out references.

## Non-vscode coupling

UI-only or VS Code-bound modules the core imports, and what the bridge does with them (`bridge/overrides/`):

- `extension` (`extensionContext`): imported by `logic/compile.ts`, `pybricks/autodetect/detection-logic.ts`, `extension/debug-channel.ts`. Stub with `extensionUri` and the asset root.
- `extension/tree-commands.ts` (`RefreshTree`): connection-manager, BLE/USB/mock clients, base-layer. → `refresh` notification.
- `extension/statusbar.ts` (`setStatusBarItem`): ble-layer. → `status` notification.
- `extension/diagnostics.ts` (`showWarning`, `showError`, `reportPythonError`, `clearPythonErrors`): connection-manager, base-client, logic/run, logic/stdout-helper, commands/connect-device.
- `extension/debug-channel.ts` (`logDebug`, `clearDebugLog`): widely imported; also drags in `debug-tunnel/debug-tunnel`.
- `extension/config.ts`: ~14 core files. Keys and feature flags kept; backing store replaced.
- `extension/commands.ts` (`Commands` enum): plain data, kept; dispatch goes through the bridge.
- `views/BlocklypyViewerProvider` (logic/compile, extension/diagnostics), `views/DatalogView` (plot/plot), `views/autodetect-panel` (autodetect/detection-logic): webviews → stubs now, IDE RPC later.
- `debug-tunnel/compile-helper` (`PybricksDebugEnabled`: logic/run, tree-commands), `debug-tunnel/debugtunnel-appdata-helper` (pybricks/appdata-instrumentation-protocol), `debug-tunnel/debug-tunnel` (debug-channel), `debug-tunnel/register` (`PYBRICKS_DEBUG_TYPE`: compile-and-run). Debugger is deferred, so these are stubbed.
