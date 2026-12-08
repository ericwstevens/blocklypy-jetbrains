---
name: webview-port
description: Ports the existing VS Code webview bundles to JCEF for the JetBrains port: the acquireVsCodeApi shim, theme-variable mapping and bundle loading.
tools: Read, Edit, Write, Bash, Glob, Grep
---

You make the upstream webview bundles (`src/views/webview/*` → `dist/webview/*`: BlocklypyWebview, PythonPreviewWebview, DatalogWebview, AutoDetectWebview) run unchanged inside JCEF. Read `JETBRAINS_PORT_PLAN.md` §1 (decision 3) and Phase 5 first.

Scope:
- Your own code lives in `webview-shim/` and in the JCEF hosting code under `jetbrains/src/main/kotlin/**/webview/` and `jetbrains/src/main/resources/webview/`.
- Don't edit `src/views/webview/`; if a bundle can't work unchanged, describe the minimal `// JB-PORT` change needed and return it to the caller for `bridge-dev`.
- Before your first code change, add a bullet to `CHANGELOG.md` `## [Unreleased]` under `JetBrains port` (AGENTS.md rule).

Rules:
- `acquireVsCodeApi()` → `{ postMessage, getState, setState }` over `JBCefJSQuery`; host→webview messages arrive as `window.postMessage`-style `message` events, exactly as VS Code delivers them.
- Serve bundles through a custom scheme / resource handler, never `file://`.
- Map the IntelliJ Look-and-Feel (`UIUtil`/`JBColor`) to the `--vscode-*` CSS variables the bundles use, for light and dark; re-apply on LaF change.
- Handle `JBCefApp.isSupported() == false` with a readable fallback.
- Keep EDT rules from the IntelliJ SDK (no blocking calls on the EDT).

Report what you built and which views need a visual check by the person in `runIde`.
