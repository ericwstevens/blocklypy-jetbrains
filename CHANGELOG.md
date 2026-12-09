# Change Log

All significant updates to the "blocklypy" extension are tracked in this file.

## [Unreleased]

### JetBrains port

- Pybricks snippets as Live Templates for Python (`initpybricks` inserts the
  hub template with a hub-type choice), generated from `snippets/*.json` by
  `node tools/snippets-to-live-templates.js` so they follow upstream changes.
- *New ▸ Pybricks File ▸ SPIKE Prime / SPIKE Essential / Robot Inventor / City
  Hub / Technic Hub / Move Hub* creates a ready-to-run Pybricks program
  (templates are editable under *Settings ▸ Editor ▸ File and Code Templates*).
- *Install or Upgrade Pybricks Package* (Tools menu, LEGO Hub toolbar) installs
  `pybricks` (for code completion) into the project's Python interpreter, and
  Python files that import `pybricks` show a banner offering the install when it
  is missing.
- *Pybricks Help* (Help menu, editor context menu of Python files) opens the
  Pybricks documentation page for the class under the caret (or the docs home)
  in an editor tab.
- Device-notification plotting and logging (upstream feature flags) in
  *Settings ▸ Tools ▸ LEGO Hub*, with *Choose Device Notification Fields to
  Plot…* in the Datalog toolbar.
- Bridge: `deviceNotifications.fields` / `deviceNotifications.setFilter` and a
  `command` notification, so the IDE can run upstream's device-notification
  plot filter prompt; changing the feature flags re-arms device notifications,
  and a partial `feature-flags` object keeps the other flags at their defaults.
- Datalog tab in the LEGO Hub tool window: live chart of a program's `plot:`
  lines (missing values show as gaps), Clear, line/bar toggle and *Export
  CSV…* with an *Open CSV* balloon. *Detect Hub and Create Program…* (Tools
  menu and LEGO Hub toolbar) detects the devices on the connected hub, asks
  for the robot's wheel size and writes a Pybricks starter file.
- Bridge: datalog and device autodetect for the IDE. `plot.get`/`plot.clear`
  and `plot.export` (upstream *Open Data Log CSV*: writes
  `datalog-<date>-<time>.csv` and keeps appending while the plot runs, announced
  by a `datalogFile` notification); `autodetect` reports the hub type, the
  devices on each port and the robot-sizing data for the Autodetect page, and
  `autodetect.createTemplate` writes the Pybricks starter file. Adds a
  motor-safe `tools/hw-tests/plot.py`.
- LEGO project files (`.llsp3`, `.llsp`, `.lms`, `.lmsp`, `.ev3`, `.ev3m`, `.rbf`,
  `.proj`) open in a viewer tab with block preview, pseudocode, Python and call
  graph views (reloads when the file changes); *Convert to Python* writes the
  code to a `.py` file next to it; *Show Hub Program Dependency Graph* shows a
  live import graph for Python files.
- JCEF webview hosting: the upstream Blocklypy, Python preview, Datalog and
  Autodetect pages run unchanged in the IDE through an `acquireVsCodeApi` shim,
  served from plugin resources and themed from the IDE's light/dark Look-and-Feel.
- Bridge: convert LEGO project files (`convert`: Python code, pseudocode,
  block preview and call graph) and build the Python import graph
  (`analyzeImports`, rendered to SVG) for the IDE's viewer tabs; adds small
  `.llsp3`/`.ev3` sample projects under `tools/fixtures/lego/`.
- REPL tab in the LEGO Hub tool window (history, Interrupt, Clear), and typed
  input in the run console goes to the running program's `input()`.
- LEGO Hub run configuration and *Run Current File on Hub* (Ctrl+Alt+F5): run
  Python programs on the hub with live output, clickable tracebacks and Stop;
  autostart on explicit save (⌘S / Ctrl+S, not on auto-save) for `# LEGO autostart`
  files; HubOS slot list with move/clear.
- Bridge: interactive Pybricks REPL (`repl.open`/`repl.write`/`repl.close`) and
  keyboard input for running programs (`stdin.write`, for `input()`), with line
  endings converted for the hub; `programState` now says whether a program or
  the REPL is running.
- Add Node bridge build (`dist/bridge.js`) with a vscode API shim and a
  hardware selftest CLI (`--selftest scan|run`).
- Bridge selftest prints a `hub-info` line (hub type, firmware) and no longer
  crashes at program end or warns about Pybricks telemetry events.
- Add the IntelliJ Platform plugin scaffold (`jetbrains/`, PyCharm 2026.3,
  JDK 21 toolchain) with an empty `LEGO Hub` tool window.
- Add `tools/hw-tests/ble-host.sh`, which runs Node inside a small app bundle
  that declares Bluetooth usage, so macOS lets terminal-launched hardware tests
  use Bluetooth; plus a BLE scan spike and a motor-safe `hello.py`.
- Add `docs/vscode-api-inventory.md`, mapping every `vscode.*` call the bridge
  pulls in to shim, IDE RPC or drop.
- The bridge now runs a JSON-RPC 2.0 server on stdin/stdout (documented in
  `docs/rpc-protocol.md`): scan, connect, compile-and-run with unsaved editor
  buffers, start/stop, and program output, prompts and progress sent to the IDE.
- Add Jest tests for the bridge shim and RPC server (`npm run test:bridge`) and
  a scripted RPC session test (`npm run e2e:bridge`, or on a hub through
  `tools/hw-tests/ble-host.sh dist/rpc-e2e.js --hub <name>`).
- The plugin now starts the Node bridge in the background, talks to it over
  JSON-RPC and restarts it if it crashes (no UI for it yet).
- Add a `LEGO Hub` tool window to scan for hubs and connect, disconnect, stop
  the program or restart the bridge; double-click a hub to connect.
- Add a status bar item that shows the hub name and connection state and opens
  the tool window.
- Add a `Tools ▸ LEGO Hub` settings page (Node.js and bridge paths, auto-connect
  to the last hub, connection, visibility and idle-disconnect timeouts). The
  plugin reconnects to the last hub once per session when it shows up.
- Bridge prompts (choices, text input, messages with buttons) now open IDE
  dialogs.
- Bridge: list, move and clear HubOS program slots (`slots.*`; Pybricks hubs
  answer "not supported"), and a mock HubOS hub for tests
  (`BLOCKLYPY_BRIDGE_MOCK=hubos`).
- Bridge: `scan` without an action now just returns the current device list.
- Bridge: hub tracebacks produce a diagnostic with the absolute path of the
  project file (imported modules too, 1-based line), and a run that ends in an
  exception reports `programState: "error"`.
- Add multi-file hardware fixtures (`tools/hw-tests/multi/`) and an opt-in,
  person-supervised motor stop test (`tools/hw-tests/motor-stop.py`).
- Fixed: the bridge exits reliably when the IDE closes or dies (stdin closed,
  parent process gone, or SIGTERM/SIGINT/SIGHUP), instead of lingering and
  holding the hub connection.

### Changed

- Prepare next release notes.
- Run VS Code integration tests in GitHub Actions using `xvfb-run` so
  `vscode-test` works in CI headless environments.
- Run the build workflow on `build-test-*` and `v*` tag pushes for CI
  validation.
- Run Jest unit tests as part of the main build job in GitHub Actions.
- Allow manual Build workflow runs to target a specific tag/branch/SHA via
  `workflow_dispatch` input.

### Added

- Add focused unit tests for Pybricks appdata instrumentation protocol
  encoding and decoding.
- Add unit tests for `DataViewExtended` covering little/big-endian behavior,
  boundary reads/writes, and overflow semantics.
- Add notification parser tests for device and tunnel byte-buffer payload
  decoding into typed objects.
- Add unit tests for Python traceback parsing, plot ring-buffer behavior, and
  Pybricks autodetect hub/device signature handling.
- Add native prebuild resolver unit tests for platform/arch routing and host
  binary presence checks.

### Fixed

- Load Jest global types for TypeScript test files under `src/` so editor
  diagnostics recognize `describe`, `it`, and `expect`.
- Stabilize `retryWithTimeout` unit tests by attaching rejection assertions
  before advancing fake timers and by checking backoff timing deterministically.
- Fix tunnel notification payload decoding bounds so short and multi-element
  payloads are parsed completely.
- Improve Python traceback parsing to handle SyntaxError/IndentationError
  formats that include code snippets and caret lines.

## [0.7.33] - 2026-06-05

### Changed

- Activate the extension on URI open (`onUri`) so `vscode://afarago.blocklypy-vscode/import?source=clipboard` works without manual activation.

### Fixed

- Fix BLE scan on macOS by applying the `@stoprocent/noble` webpack prebuild path patch before packaging so native bindings resolve from the extension `prebuilds/` directory instead of the VS Code extensions folder.
- Fix Pybricks BLE connect failures by normalizing standard Device Information characteristic UUIDs to 128-bit form during service discovery and lookup.
- Fix `withProgress` location errors by targeting the `blocklypy-vscode-commands-tree` view instead of the activity bar container id.
- Restore shared `prebuilds/*/node.napi*` binaries from `@serialport/bindings-cpp` to prevent USB scan failures (`"binding.list" Method not implemented`).
- Split native prebuilds into separate `prebuilds/noble/` and `prebuilds/serialport/` directories so `node-gyp-build` no longer loads the BLE addon when initializing USB serial on macOS.
- Patch `@serialport/bindings-cpp` to load serialport prebuilds from the extension bundle path used by webpack.

## [0.7.31] - 2026-06-04

### Changed

- Add URI-based clipboard import handler and publishing changelog checks.
- Auto-commit CHANGELOG.md during publish when it is the only uncommitted file.

## [0.7.22] - 2025-11-10

### Fixed

- Fixed echoing terminal input in Pybricks REPL mode.
- Standardized string quotes and improved device payload handling.
- Fixed ColorSensor usage.
- Improved file saving logic.

## [0.7.21] - 2025-11-09

### Fixed

- Inconsistent F5 / Control+F5 handling

## [0.7.20] - 2025-11-08

### Added

- Help portal command and UI integration.
- Added datalogview bar chart mode.

## [0.7.18] - 2025-11-06

### Refactor

- Improved startup performance by moving connection manager initialization.

### Fixed

- Updated plotManager initialization.
- Memory management improvements.
- Simplified type-checked ESLint configuration.

## [0.7.19] - 2025-11-05

### Added

- Auto-detection for LEGO hubs and connected devices, including DriveBase.

## [0.7.16] - 2025-11-02

## Added

- Addded Pybricks templates and auto-detection for LEGO hubs
- Added comprehensive "Getting Started" walktrough
- Added idle disconnection feature

## [0.7.13] - 2025-10-31

## Added

- Added Jupyter notebook support with "MicroPython on LEGO Hub" kernel
- Upload enhanced with progress display and cancellation support

## [0.7.10] - 2025-10-21

## Added

- Improve log visuals
- Showing errors in converted files

## Fixed

- fixed inconsistent F5 / Control+F5 handling

## [0.7.7] - 2025-10-19

## Added

- AIPP (AppData Instrumentation Protocol for Pybricks) channel handling
- VSCode debug session over AIPP for a single file with breakpoints, variable
  get/set
- Plot over AIPP
- Device Notification monitoring to data log
- Pybricks REPL starting from command
- Experimental: REPL sending hubmonitor
- Offical SPIKE Prime HubOS support, including SPIKE Essential and Robot
  Inventor Mindstorms Hubs.
- HubOS tunnel handling, weather notification response, plotting / logging
- USB support for HubOS

## [0.4.1] - 2025-09-16

## Added

- Added advanced data logging per "plot: " lines

## [0.3.2] - 2025-09-14

### Added

- Added data logging per "plot: " lines

## [0.3.1] - 2025-09-13

### Added

- Command to stop user programs
- Enhanced bidirectional debug channel terminal support

### Changed

- Conversion warnings now appear in the debug channel
- Fixed issue where compiling and uploading an empty workspace (0 bytes) caused
  errors
- Improved handling of the debug terminal

## [0.3.0] - 2025-09-12

### Added

- Redesigned and simplified device management UI
- Support for `hub.ble.broadcast` events

## [0.2.4] - 2025-09-09

### Added

- Improved device connection logic
- Display of BLE signal strength

### Changed

- Corrected settings management issues

## [0.2.1] - 2025-09-07

### Added

- Error display now supports LEGO files

### Changed

- Fixed visibility of title button based on connection status

## [0.2.0] - 2025-09-07

### Added

- Screenshot support for WeDo 2.0

## [0.1.2] - 2025-09-06

### Added

- Icon theming for light and dark modes
- Content-aware display modes: preview, Python code, pseudocode, and graph
- Enhanced README and screenshots

### Changed

- Document handling now supports multiple LEGO documents

## [0.1.1] - 2025-09-05

### Added

- Initial release
- Pybricks BLE connection and code compilation
- Support for opening BlocklyPy files



