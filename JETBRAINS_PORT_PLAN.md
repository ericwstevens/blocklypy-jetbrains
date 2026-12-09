# JetBrains Port Plan

Plan for porting **BlocklyPy Commander** (upstream: [afarago/blocklypy-vscode](https://github.com/afarago/blocklypy-vscode), v0.8.4, MIT) to the IntelliJ Platform, targeting **PyCharm 2026.x** first. IntelliJ IDEA with the Python plugin should work as well.

- **Fork:** `ericwstevens/blocklypy-jetbrains`, branch `master`
- **First pass scope:** every feature except the debugger (see [Scope](#scope))
- **Estimated effort:** 2–3 weeks of calendar time. Agents write most of the code, and a person does UI checks on real hardware.

---

## 1. Architecture

A JetBrains plugin runs on the JVM, but the extension's value is in Node code: Bluetooth (`@stoprocent/noble`), USB (`serialport`, `usb`), the Pybricks and HubOS protocols, `mpy-cross` (WASM) and `blocklypy` conversion. Rewriting all of that in Kotlin would be expensive, and the result would drift from upstream. Instead the port reuses the TypeScript code in a **Node sidecar process**:

```
┌───────────────────────── PyCharm (JVM) ─────────────────────────┐
│  Kotlin plugin  (jetbrains/)                                    │
│   • Actions, tool window, status bar, settings, run configs     │
│   • JCEF panels hosting the existing webview bundles            │
│   • BridgeClient: spawns + supervises the sidecar               │
└──────────────┬──────────────────────────────────────────────────┘
               │ JSON-RPC 2.0 over stdio (newline-delimited)
┌──────────────▼──────────────────────────────────────────────────┐
│  Node bridge  (bridge/ → dist/bridge.js)                        │
│   • Upstream src/ compiled with `vscode` aliased to a shim      │
│   • ConnectionManager, BLE/USB layers, Pybricks/HubOS clients   │
│   • compile (mpy-cross), blocklypy convert, plot parsing        │
└──────────────┬──────────────────────────────────────────────────┘
               │ BLE (noble) / USB (serialport, usb)
          LEGO hub (Pybricks or HubOS v3)
```

### Key decisions

1. **Keep upstream `src/` almost untouched.** The webpack bridge build aliases `import * as vscode from 'vscode'` to `bridge/vscode-shim.ts`. 49 files import `vscode`. The core ones (`communication/`, `logic/`, `blocklypy/`, `plot/`) mostly use `EventEmitter`, `Disposable`, `Uri`, `workspace.fs` and `window.withProgress`, which are easy to shim. Where the shim would need UI (`showQuickPick`, `withProgress`, `showErrorMessage`), it sends an RPC *request to the IDE* and the Kotlin side answers it. This keeps `git merge upstream/master` cheap.
2. **Files outside `src/` that are UI-only don't go into the bridge.** `extension/`, `commands/`, `views/*Provider.ts`, `notebook/` and `debug-tunnel/` are rewritten natively in Kotlin. Commands that are mostly logic (compile-and-run, slots) are exposed as bridge RPC methods instead.
3. **Reuse the webviews in JCEF.** The webview bundles (`BlocklypyWebview`, `PythonPreviewWebview`, `DatalogWebview`, `AutoDetectWebview`) talk to their host through `acquireVsCodeApi().postMessage`. A ~50-line JS shim injected into JCEF implements `acquireVsCodeApi` over `JBCefJSQuery`, so the bundles load unchanged.
4. **Node runtime:** for the first pass, use the user's Node ≥ 22, auto-detected with a path setting to override it. Bundling a Node binary per platform is a Phase 7 decision.
5. **Native modules:** ship the existing `prebuilds/` (noble, usb, serialport) inside the plugin's resources and point the existing `prebuild-resolver.ts` at them.

### Repository layout

```
src/                  upstream TypeScript (minimal edits; tag any edit with // JB-PORT)
bridge/               NEW: main.ts (RPC server), vscode-shim.ts, rpc-protocol.ts, selftest.ts
webview-shim/         NEW: acquireVsCodeApi → JBCefJSQuery shim
webpack.bridge.js     NEW: builds dist/bridge.js with the vscode alias
jetbrains/            NEW: Gradle project (IntelliJ Platform Gradle Plugin 2.x, Kotlin, JDK 21)
  src/main/kotlin/…   plugin code
  src/main/resources/ plugin.xml, icons, bridge bundle + prebuilds + webviews (copied by Gradle task)
docs/rpc-protocol.md  NEW: method/notification reference (source of truth for both sides)
```

The upstream `AGENTS.md` asks for a `CHANGELOG.md` `[Unreleased]` entry with every code change. Keep doing that, under a `JetBrains port` heading.

---

## 2. Scope

### In the first pass

| Feature (VS Code) | JetBrains equivalent |
|---|---|
| Connect / disconnect / auto-connect via BLE and USB, scan timeout, idle disconnect | `LEGO Hub` tool window: device list (Tree) + connect actions; status-bar widget showing connection state |
| Compile and Run (F5), Start / Stop program | Custom **Run Configuration type "LEGO Hub"**, so the green Run button and ⌃R just work, plus a Stop action wired to the hub |
| `# LEGO autostart` / `# LEGO slot:N autostart` on save | `FileDocumentManagerListener` → bridge `compileAndRun` |
| HubOS v3 slot management (move, clear, clear all) | Tool window context actions |
| Program output, Python traceback parsing | Run console with a `Filter` that turns tracebacks into clickable file:line links |
| Python REPL on the hub | Console tab in the tool window with an input line |
| LEGO file custom editors (`.llsp3`, `.llsp`, `.lms`, `.lmsp`, `.ev3`, `.ev3m`, `.rbf`, `.proj`): Preview, Pseudocode, Python, Dependency Graph | `FileType`s + `FileEditorProvider` hosting `BlocklypyWebview` in JCEF; "Convert to Python" action |
| Python Preview / dependency graph | JCEF editor tab (`PythonPreviewWebview`) |
| Datalog: `plot:` lines → live chart, CSV autosave | JCEF tool-window tab (`DatalogWebview`) |
| Hub autodetect panel + template creation | JCEF dialog/tab (`AutoDetectWebview`) + `template-creation.ts` via bridge |
| Templates and snippets (SPIKE Prime/Essential, Robot Inventor, City, Technic) | File Templates + Live Templates converted from `snippets/` |
| `pybricks` pip install / upgrade helper | Action using the project's Python SDK (`PythonSdkUtil` / `PyPackageManager`) |
| Settings | `Configurable` + `PersistentStateComponent`; settings keys mirror `package.json` `contributes.configuration` |
| Help portal, notifications, user hooks | Actions, `NotificationGroup`, bridge pass-through |

### Deferred (second pass or later)

- **Debugger** (`debug-tunnel/`, `pybricks-tunnel` debug type) → XDebugger port
- **MicroPython notebook kernel** (`notebook/`): JetBrains Jupyter support is PyCharm Pro only and doesn't take third-party kernels in the same way, so this needs its own investigation
- **URI handler** (`vscode://` links), firmware update messages, marketplace auto-update

---

## 3. Phases

Each phase lists a **done when** check, its **sub-agents** (see §5) and whether it needs the robot. Phases 2–6 can overlap once Phase 1's RPC protocol is fixed.

### Phase 0: Spikes and scaffolding (1–2 days)

Prove the riskiest assumptions before building anything on top of them.

- [x] **BLE permission spike (highest risk).** On macOS a Bluetooth app needs a TCC grant, and a Node child of PyCharm is attributed to PyCharm. Confirm that a Node process spawned from a sandbox PyCharm (`runIde`) can scan for and see the robot. If it can't, fall back to launching the bridge as a separate helper app with its own `Info.plist` (`NSBluetoothAlwaysUsageDescription`).
- [x] Scaffold `jetbrains/` with the IntelliJ Platform Gradle Plugin 2.x, targeting PyCharm 2026.3 (`pythonCommunity` / `com.intellij.modules.python` dependency). `./gradlew runIde` opens a sandbox with an empty `LEGO Hub` tool window.
- [x] Write `vscode-shim.ts` with just enough surface for `src/communication/**` to compile. `webpack.bridge.js` produces `dist/bridge.js`.
- [x] Write `bridge/selftest.ts`: `node dist/bridge.js --selftest scan` lists hubs; `--selftest run file.py` uploads, runs and prints output. This becomes the hardware smoke test the agents use throughout.
- [x] Inventory every `vscode.*` call in the files the bridge pulls in, and mark each one shim / RPC-to-IDE / drop (`docs/vscode-api-inventory.md`).

**Done when:** the selftest finds the robot from a terminal **and** from a process spawned by the sandbox IDE.

**Phase 0 findings (2026-12-08):**

- macOS TCC attributes Bluetooth use to the *responsible* app, not to `node`. A Node process started from a shell inside an app whose `Info.plist` lacks `NSBluetoothAlwaysUsageDescription` (Claude Code's `claude.app`) is killed with SIGABRT (`namespace TCC`, "PRIVACY_VIOLATION"). So Bluetooth from a bare terminal depends on the terminal app.
- `PyCharm.app` declares `NSBluetoothAlwaysUsageDescription`. A Node child of PyCharm 2026.3 launched through LaunchServices (`open -a PyCharm`) got Bluetooth (`poweredOn`) after the one-time "PyCharm would like to use Bluetooth" approval. **No helper app is needed for the plugin.**
- `./gradlew runIde` starts the IDE as a child of Gradle, so the responsible app is whatever launched Gradle (a terminal or Claude Code), not PyCharm. BLE inside `runIde` therefore only works if *that* app has the Bluetooth key. To test BLE in a sandbox IDE, launch the real app with a sandbox profile instead: `open -n -a PyCharm --env PYCHARM_PROPERTIES=<sandbox idea.properties>` with `idea.plugins.path` pointing at the built plugin.
- For agents and terminal tests, `tools/hw-tests/ble-host.sh <script.js> [args]` wraps Node in a tiny app bundle (`build/ble-host/BlocklyPyBleHost.app`) that declares the key and is launched with `open`. It needed one approval, and the selftest found the hub through it.
- The bridge loads noble through `src/utils/prebuild-resolver.ts`. A plain `node-gyp-build(repoRoot)` picks the wrong `.node` file on macOS, because `prebuilds/darwin-x64+arm64` holds both noble's and usb's binaries.
- The bridge selftest (`dist/bridge.js --selftest scan`) found Ruby-v1 both through the BLE host wrapper and as a Node child of a sandbox PyCharm 2026.3 (launched with `open`). `--selftest run tools/hw-tests/hello.py` uploads and runs on the hub with exit code 0.
- The hub streams Pybricks event type 3 (`WRITE_TELEMETRY`, not yet in upstream's enum). The bridge drops it quietly.
**Sub-agents:** `Explore` (API inventory), `bridge-dev` (shim + selftest), `intellij-plugin-dev` (scaffold), `hub-tester` (BLE spike).
**Robot:** yes.

### Phase 1: Bridge and RPC protocol (2–3 days)

- [x] Define `docs/rpc-protocol.md` and `bridge/rpc-protocol.ts`. IDE→bridge methods: `scan`, `connect`, `disconnect`, `compileAndRun`, `start`, `stop`, `slots.list/move/clear`, `repl.open/write/close`, `convert`, `analyzeImports`, `autodetect`, `settings.update`. Bridge→IDE notifications: `deviceFound`, `connectionState`, `stdout`, `stderr`, `programState`, `plot`, `log`. Bridge→IDE requests: `ui.quickPick`, `ui.progress`, `ui.message`, `fs.read` (to get unsaved editor contents).
- [x] Encode binary payloads as base64. Correlate requests by `id`. Every notification carries a `deviceId`.
- [x] Handle supervision: the bridge exits when stdin closes; the IDE restarts it on crash and logs stderr to `idea.log`.
- [x] Add Jest tests for the shim and the RPC server, run with the existing `jest` setup and a mocked layer (`mock-layer.ts` / `mock-client.ts` already exist).

**Done when:** a scripted RPC session (`bridge/test/rpc.e2e.ts`) connects, runs a program and receives its stdout, both against the mock client and on the robot.

**Phase 1 result (2026-12-08):** done. `node dist/rpc-e2e.js --mock` and `tools/hw-tests/ble-host.sh dist/rpc-e2e.js --hub Ruby-v1` both pass 9/9 (initialize → scan → connect → compileAndRun `hello.py` → stdout → finished → disconnect → shutdown, exit 0). Protocol: `docs/rpc-protocol.md` v1.
**Sub-agents:** `Plan` (protocol design review), `bridge-dev`, `hub-tester`.
**Robot:** yes, for the e2e test.

### Phase 2: Connection UI (2 days)

- [x] `BridgeService` (project-level service): spawn, JSON-RPC client (Kotlin coroutines + `kotlinx.serialization`), reconnect.
- [x] `LEGO Hub` tool window: devices tree, connect/disconnect actions, auto-connect to the last device, scan timeout and idle-disconnect settings.
- [x] Status-bar widget (`StatusBarWidgetFactory`) showing the hub name, battery and state.
- [x] Settings page (`Tools ▸ LEGO Hub`).

**Done when:** in the sandbox IDE you can scan, connect to and disconnect from the robot from the tool window, and the status bar follows along.

**Phase 2 result (2026-12-08):** done. `BridgeService` is application-level (one hub connection per machine), not project-level. Visual check passed in a sandbox PyCharm 2026.3 launched with `open` (for Bluetooth) against Ruby-v1: scan, connect, disconnect, status bar, settings banner, auto-connect. Open items: `scan` without `action` starts scanning instead of returning a snapshot (bridge or doc fix); no battery level in protocol v1; `verifyPlugin` warns about the `com.intellij.modules.python` dependency.
**Sub-agents:** `intellij-plugin-dev`, `hub-tester` + the person for the visual check.
**Robot:** yes.

### Phase 3: Run, stop, slots, autostart (2 days)

- [x] `LegoHubRunConfigurationType` + `ProgramRunner`: compile (bridge `compileAndRun`, which uses `mpy-cross` and `python-module-collector`), stream output to the run console, stop on the ■ button.
- [x] A "Run current file on hub" action for F5-style use without creating a run config.
- [x] Autostart-on-save header handling.
- [x] HubOS slot actions (move, clear, clear all) and slot selection in the run config.
- [x] Traceback `Filter` → clickable links (reuse `stdout-python-error-helper.ts` parsing through the bridge, or port its regex).

**Done when:** a multi-file Pybricks project runs on the robot from the Run button, `print()` output shows up, an exception links to the right line, and Stop halts the motors.

**Phase 3 result (2026-12-08):** done except the motor half of the Stop check. On Ruby-v1: the multi-file project (`tools/hw-tests/multi/`) runs, a traceback spanning two files maps to the right absolute file and 1-based line, and the visual check in a sandbox PyCharm passed (Run button, producer only for hub programs, traceback links, Run Current File, autostart on ⌘S, Stop on a non-motor loop, and no bridge left running after quitting the IDE). Open items:
- **Motor Stop test** (`tools/hw-tests/motor-stop.py`): waiting for the person's OK.
- **Autostart trigger (decided):** fires only on an explicit save (⌘S / Ctrl+S, File ▸ Save All), never on IntelliJ's auto-save. Not yet re-checked in the IDE.
- **Slots:** tested on the HubOS mock only, because Ruby-v1 runs Pybricks. Upstream bug: on HubOS, imported sibling modules aren't uploaded.
- **Fixed during Phase 3:** an orphaned bridge (stderr EPIPE loop) kept the hub connected after its IDE quit.
**Sub-agents:** `intellij-plugin-dev`, `bridge-dev` (any compile-path shim gaps), `hub-tester`.
**Robot:** yes.

### Phase 4: REPL and console polish (1–2 days)

- [x] A REPL console tab (`ConsoleViewImpl` + input field) connected to `repl.*`.
- [x] stdin forwarding for running programs (`stdin-helper.ts`).

**Done when:** you can type `1+1` and `hub.battery.voltage()` in the REPL and get answers back from the robot.

**Phase 4 result (2026-12-08):** done. Hardware e2e (`tools/hw-tests/ble-host.sh dist/rpc-e2e.js --hub Ruby-v1 --repl --no-multi`) passes 12/12: REPL `1+1` → `2`, battery 8213 mV, and `input()` via `stdin.write`. The visual check of the REPL tab (history, Interrupt, Busy) and of run-console input passed in a sandbox PyCharm. Line endings sent to the hub are normalised to `\r`.
**Sub-agents:** `intellij-plugin-dev`, `hub-tester`.
**Robot:** yes.

### Phase 5: JCEF views (3–4 days)

- [x] `webview-shim/`: `acquireVsCodeApi()` → `JBCefJSQuery`, plus `getState`/`setState`. Serve bundles from plugin resources with `JBCefApp` + a custom scheme handler (no `file://`).
- [x] Theme bridge: map the JetBrains Look-and-Feel to the `--vscode-*` CSS variables the webviews already use, for light and dark.
- [x] **LEGO file editor:** FileTypes for the 8 extensions, a `FileEditorProvider` hosting `BlocklypyWebview`, plus a "Convert to Python" action (bridge `convert` → new `.py` file).
- [x] **Python Preview:** a dependency-graph editor tab (Graphviz WASM runs in JCEF).
- [x] **Datalog:** a tool-window tab; `plot` notifications from the bridge go to the webview; CSV autosave.
- [x] **Autodetect:** a panel plus template creation.

**Done when:** sample `.llsp3` and `.ev3` files (put fixtures in `jetbrains/src/test/testData/`) open with all four views; a program that prints `plot:` lines draws a live chart; both IDE themes look right.

**Phase 5a/5b result (2026-12-08):** JCEF hosting, theme bridge, LEGO viewer (4 views, Convert to Python) and the dependency-graph preview passed the visual check in a sandbox PyCharm, in light and dark. Graphviz runs in the bridge, as it does in the VS Code extension host, not in JCEF. The fixtures are synthetic (`tools/fixtures/lego/make-fixtures.js`) because the repo had no real LEGO files.

**Phase 5c result (2026-12-08):** Phase 5 is done. Hardware e2e (`--plot --autodetect`) passes 14/14 on Ruby-v1. The Datalog tab (live chart, NaN gaps, line/bar, Clear, Export CSV) and Detect Hub (sizing form → template with the entered sizes) passed the visual check. Upstream has no automatic CSV saving, only export, and the port keeps that. Ruby-v1 has Large Motors on A/B, Medium Motors on C/D and Color Sensors on E/F.
**Sub-agents:** `webview-port` (shim + theming), `intellij-plugin-dev` (editor providers), `hub-tester` (datalog on the robot).
**Robot:** only for datalog and autodetect.

### Phase 6: Templates, snippets, pip, help (1–2 days)

- [x] Convert `snippets/*.json` to Live Templates XML with a small script in `tools/`, so the conversion can be re-run when upstream changes.
- [x] File templates for each hub type (from `pybricks/autodetect/template-creation.ts` and `asset/`).
- [x] Pip helper: detect the `pybricks` package in the project SDK, then install or upgrade it.
- [x] Help-portal action, notifications, user hooks.

**Done when:** "New ▸ Pybricks file ▸ SPIKE Prime" creates a runnable file, the snippets expand, and the pip helper installs `pybricks` into a fresh venv.

**Phase 6 result (2026-12-08):** done. Built and tested automatically, and the visual check in a sandbox PyCharm passed (2026-12-09).
- **Snippets:** `node tools/snippets-to-live-templates.js` (`npm run templates:snippets`, `--check` for CI) writes `jetbrains/src/main/resources/liveTemplates/Pybricks.xml`. IntelliJ abbreviations can't contain spaces, so upstream's `init pybricks` becomes `initpybricks`. VS Code choices become `enum(…)` and `$0` becomes `$END$`.
- **File templates:** *New ▸ Pybricks File ▸* SPIKE Prime, SPIKE Essential, Robot Inventor, City, Technic and Move Hub. These are internal file templates, so users can edit them. A test compares their import block with `template-creation.ts`, so upstream drift is caught. The body is motor-safe (`print("Hello from", hub.system.name())`). The rendered SPIKE Prime file compiles with mpy-cross and runs on the mock hub. Ruby-v1 was off, so it hasn't run on hardware yet.
- **Pip helper:** in 2026.3, `PythonPackageManager` and its install/list calls are Internal or Experimental, and `forSdk` is deprecated. So the helper runs `<sdk> -m pip install --upgrade pybricks` (upstream's command) under background progress. It shows a missing-package banner on Python files that import `pybricks`, and asks once per installation like upstream's `ensurePybricksOnce`. The opt-in test (`./gradlew test -Djbport.pipTest.venv=<venv>`) installed pybricks 4.1.1 into a fresh venv.
- **Help:** *Pybricks Help* is in the Help menu and the editor popup, with no shortcut (Shift+F1 is PyCharm's External Documentation). It resolves the `pybricks.<module>.<Class>` under the caret to a docs.pybricks.com page and opens it in a JCEF editor tab.
- **User hooks / notifications:** the bridge adds `deviceNotifications.fields`/`setFilter` and a `command` notification (upstream's multi-select plot-filter prompt). Settings has the device-notification feature flags. A partial `feature-flags` object now merges over the defaults. Checking this needs a hub that sends device notifications (HubOS), so Ruby-v1 can't.
- Tests: `npx jest` 190/190, `./gradlew test buildPlugin verifyPlugin` 99 tests green. verifyPlugin says Compatible, with 3 experimental-API usages: the Python PSI types `PyFile`/`PyClass`/`PyTypedElement` used by the help action.
- **Visual check (passed 2026-12-09):** New ▸ Pybricks File (placement, icon, name dialog), `initpybricks` expansion, the missing-package banner → Install, completion after the install, *Configure Python Interpreter*, the help tab, and the Advanced settings group.
**Sub-agents:** `general-purpose` (conversion script), `intellij-plugin-dev`.
**Robot:** no.

### Phase 7: Packaging, CI, release prep (1–2 days)

- [x] Gradle `buildPlugin` bundles `dist/bridge.js`, the webviews and `prebuilds/` for macOS (arm64 + x64), Windows and Linux.
- [x] Node runtime: decide between "require Node 22" and bundling Node per platform. Measure the plugin size for both.
- [x] GitHub Actions: `npm ci && npm test && npm run build:bridge && ./gradlew test buildPlugin verifyPlugin`.
- [x] `THIRD_PARTY_NOTICES.md` (run `npx license-checker --production` and check Graphviz WASM and `blocklypy` in particular), keep upstream `LICENSE`, and credit upstream in the README.
- [ ] Choose the name (*BlocklyPy for JetBrains* if the upstream author agrees, otherwise *Penguin Pilot*) and the plugin ID. Keep "LEGO"/"Pybricks" out of the start of the name.
- [ ] Contact the upstream author before publishing.

**Done when:** the `.zip` from CI installs into a clean PyCharm 2026.3 on macOS and passes the Phase 8 checklist.

**Phase 7 progress (2026-12-09):** the packaging, CI and notices work is done. Open: the name and ID, contacting upstream, the first CI run (needs a push), the Graphviz license text, and the clean-install check.
- **Bundling:** `npm run package:bridge` builds `dist/bridge-pkg/` (10.6 MB: `bridge.js` with Graphviz WASM inlined, `mpy-cross-v6.wasm`, all-OS `prebuilds/`, `asset/python-libs/`). It runs from any folder; a copy at a path with a space passed the mock e2e 19/19, a BLE scan through `ble-host.sh` and a USB layer init. On Linux, the HCI socket driver now loads from `prebuilds/` (`bridge/native/hci-socket.ts`), so no `node_modules` ship, and a `node:22-slim` arm64 container loaded both layers. Gradle copies the folder to `<plugin>/bridge/`, and the plugin finds it from its own jar, without a hard-coded plugin ID. `./gradlew runIde -PdevBridge` uses the repo's `dist/bridge.js` instead.
- **Node runtime (decided: require Node 22+):** the plugin zip is 6.1 MiB (bridge 10.6 MiB unzipped). A Node 22 binary for macOS arm64 is 113 MB, or 36.9 MB zipped, so bundling Node for 5 platforms would make the zip about 185 MB. Per-platform zips or a first-run download stay possible later. Auto-detect skips Node older than 22, and if none is found the plugin shows one balloon with *Open Settings* and *Download Node.js*.
- **CI:** `.github/workflows/jetbrains.yml` runs on ubuntu-latest with yarn: jest, compile, build:bridge, package:bridge, the template and notices `--check`s, then `./gradlew test buildPlugin verifyPlugin`, and uploads the zip and the verifier report. It hasn't run on GitHub yet, and the Gradle tests have never run headless on Linux.
- **Notices:** `THIRD_PARTY_NOTICES.md` is generated by `tools/third-party-notices.js` (`--check`) from webpack's module graph plus `prebuilds/` and blocklypy's embedded libraries. It lists 63 packages: 54 MIT, 3 ISC, 2 Apache-2.0, 1 BSD-2, 1 BSD-3, jszip (MIT OR GPL-3.0, MIT chosen) and pako (MIT AND Zlib). **To do:** Graphviz is EPL-1.0 (inside `@hpcc-js/wasm-graphviz`). Redistribution is allowed, but the package carries no EPL text, so the EPL-1.0 text has to be added by hand. Upstream `LICENSE` reads "Copyright (c) 2025 dusongpei". The README credits Attila Farago (publisher `afarago`) by name without calling him the copyright holder.
- Tests: `npx jest` 236/236, `./gradlew test buildPlugin verifyPlugin` 114 tests green (1 opt-in skipped). verifyPlugin says Compatible, with the same 3 experimental Python PSI usages as Phase 6.
**Sub-agents:** `general-purpose` (CI, notices), `web-fetch` (Marketplace rules, plugin-verifier docs).
**Robot:** yes, for the final install check.

### Phase 8: Hardware acceptance pass (½ day)

Run the full checklist on the robot from an installed build, not `runIde`:

- [ ] Scan → connect (BLE), and connect over USB if the hub supports it
- [ ] Run a multi-file project; output and traceback links work; Stop works
- [ ] Autostart on save
- [ ] REPL round trip
- [ ] Datalog chart and CSV
- [ ] Open, preview and convert a LEGO file
- [ ] HubOS slots (only if a HubOS hub is available)
- [ ] Disconnect and reconnect, then close the IDE and confirm the bridge process exits

---

## 4. Testing with the robot

- **Robot under test:** LEGO SPIKE Prime Hub "Ruby-v1", Pybricks firmware 4.1.3 (Pybricks profile 1.7.0), BLE (USB not enumerated on this Mac). macOS hides BLE MAC addresses; the noble peripheral id is `9b0764099dd8c53631f792e6f1e6a7c5`. Battery around 8.36 V.
- Agents test hardware through the bridge selftest in Bash, wrapped for Bluetooth: `tools/hw-tests/ble-host.sh dist/bridge.js --selftest scan|run …` (plain `node` is killed by macOS TCC, see the Phase 0 findings). They don't test through the IDE UI. The person running the IDE does the visual checks.
- **Only one Bluetooth connection at a time:** a hub accepts a single connection. Quit VS Code's BlocklyPy, close Pybricks Code tabs, and allow only one `hub-tester` agent at a time.
- Hubs power off on their own after a while without a connection. Keep the robot on USB power and confirm it's on before a test session. The selftest should print a clear "hub not found — is it on?" message.
- Keep test programs **motor-safe**: no driving by default. Use `tools/hw-tests/`, with light/sound/print-only programs plus one opt-in motor test.
- On macOS, the first BLE scan from a new host process triggers a Bluetooth permission prompt. The person has to approve it, because agents can't.

---

## 5. Suggested sub-agents

### Built-in agent types

| Agent | Use it for |
|---|---|
| `Explore` | Read-only sweeps: the `vscode.*` API inventory, finding every call site of a client method, mapping which webview messages each provider handles |
| `Plan` | Reviewing the RPC protocol and the run-configuration design before code is written (Phases 1 and 3) |
| `general-purpose` | Self-contained jobs: the snippet → Live Template converter, CI workflow, third-party notices |
| `web-fetch` | Reading IntelliJ Platform SDK docs, JCEF docs, Marketplace rules and noble/macOS TCC notes |

### Custom agents to add in `.claude/agents/`

| Agent | Role | Tools / limits |
|---|---|---|
| `intellij-plugin-dev` | Kotlin + IntelliJ Platform SDK: actions, tool windows, run configs, JCEF hosting, `plugin.xml`. Prompt with: threading rules (EDT vs. background, `ReadAction`), use services instead of singletons, and `./gradlew test verifyPlugin` must pass | Read, Edit, Write, Bash (Gradle). Works only in `jetbrains/` |
| `bridge-dev` | TypeScript: `bridge/`, `vscode-shim.ts`, RPC server, Jest tests. Rule: edit upstream `src/` only when the shim can't cover it, and tag the edit `// JB-PORT` | Read, Edit, Write, Bash (npm). Works only in `bridge/`, `webview-shim/` and `src/` |
| `webview-port` | JCEF shim, theme-variable mapping, webview bundle loading | Read, Edit, Write, Bash |
| `hub-tester` | Runs the bridge selftest and `tools/hw-tests/` against the robot, then reports pass/fail with logs. **Never edits code.** Runs alone, one at a time, because of the single BLE connection | Read, Bash only |

### Running agents in parallel

- After Phase 1 is merged, `intellij-plugin-dev` (Phases 2–4), `webview-port` (Phase 5) and `general-purpose` (Phase 6 converter) can run side by side in **separate git worktrees**. They touch different directories.
- `hub-tester` runs are always serialized.
- `bridge-dev` owns `src/` edits, so give other agents' `src/` needs to it rather than editing in parallel.

---

## 6. Risks

| Risk | Impact | Mitigation |
|---|---|---|
| macOS Bluetooth permission for a Node child of PyCharm | Blocks BLE entirely | Phase 0 spike first; fall back to a signed helper app; USB still works without it |
| The shim grows large because core code leans on VS Code UI | Merge pain with upstream | Turn UI calls into RPC requests to the IDE; keep the `// JB-PORT` edits small; send generic refactors upstream as PRs |
| JCEF disabled or unavailable (some Linux/remote setups) | Views missing | Detect with `JBCefApp.isSupported()` and fall back to "open in browser" / text-only pseudocode |
| Native prebuilds don't match the user's Node ABI | Bridge crashes on start | Pin a supported Node major version; check it at startup with a clear error; consider bundling Node (Phase 7) |
| Upstream keeps moving (active project) | Port falls behind | Add an `upstream` remote; merge monthly; CI runs upstream's Jest suite |

---

## 7. Keeping in sync with upstream

```bash
git remote add upstream https://github.com/afarago/blocklypy-vscode.git
git fetch upstream && git merge upstream/master
```

Conflicts should stay limited to `// JB-PORT` lines in `src/`. After each merge, rerun `npm test`, the bridge selftest and the Phase 8 checklist.
