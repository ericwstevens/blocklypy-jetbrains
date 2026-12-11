# Bridge RPC protocol (v1)

Source of truth for the IDE plugin (Kotlin `BridgeService`) and the Node bridge (`dist/bridge.js`). TypeScript types: `bridge/rpc-protocol.ts`; server: `bridge/rpc-server.ts`; reference client: `bridge/test/rpc.e2e.ts`. Change all four together and bump `PROTOCOL_VERSION` on incompatible changes.

## 1. Transport

| Rule | Detail |
|---|---|
| Framing | JSON-RPC 2.0, **one JSON object per line**, UTF-8, terminated by `\n` (a trailing `\r` is tolerated). Batches (arrays) are rejected with `InvalidRequest`. |
| Channel | The IDE writes to the bridge's **stdin** and reads its **stdout**. |
| stdout | Carries **only** protocol lines. Every log goes to **stderr**; the IDE copies stderr to `idea.log`. |
| Binary | Base64 strings in fields named `*Base64`. |
| Ids | Responses are matched by `id`. Both sides send requests. IDE ids: numbers (or strings not starting with `b-`). Bridge ids: strings `"b-1"`, `"b-2"`, … |
| Concurrency | Requests are handled concurrently; responses may arrive out of order. While a request is pending, the peer may send requests the other way (e.g. `compileAndRun` triggers `editor.saveAll` and `ui.quickPick`). **The IDE must never block its reader while waiting for a bridge response.** |
| Ordering | Notifications are sent in the order the events happen. They may arrive before or after the response of the request that caused them (e.g. `connectionState: connected` arrives before the `connect` response; `programState: finished` after the `compileAndRun` response). |
| Process | `node dist/bridge.js [--mock \| --mock=hubos] [--no-ble] [--no-usb]`. `BLOCKLYPY_BRIDGE_MOCK=1` equals `--mock` (scripted mock hub, no slots); `BLOCKLYPY_BRIDGE_MOCK=hubos` equals `--mock=hubos` (mock HubOS hub: needs a slot, single-file programs, in-memory slots). `BLOCKLYPY_BRIDGE_DEBUG=1` enables debug logs on stderr. `BLOCKLYPY_BRIDGE_ROOT` overrides the asset root (packaged plugin). |

## 2. Lifecycle and supervision

1. IDE spawns the bridge and sends `initialize`. Any other method before that (except `ping`, `shutdown`) fails with `NotInitialized`.
2. After the `initialize` response, the bridge starts its connection layers and begins scanning (upstream behaviour).
3. To stop: IDE sends `shutdown` (bridge stops scanning, disconnects the hub, releases BLE/USB), then **closes stdin**.
4. The bridge exits with code 0 when stdin closes, **with or without** `shutdown` (it disconnects hubs first, at most ~5 s). If stdin stays open, it exits 3 s after `shutdown`.
   It also runs the same bounded shutdown (hard exit after 5 s) on SIGTERM/SIGINT/SIGHUP and when its parent process dies (checked every 2 s; disable with `BLOCKLYPY_BRIDGE_NO_WATCHDOG=1`). Once stderr is broken it stops logging instead of failing.
5. Any other exit is a crash: the IDE logs the stderr tail and restarts the bridge (Phase 2), then re-sends `initialize`. Hub connections do not survive a restart.

```json
→ {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1,"workspaceRoots":["/proj"],"settings":{"blocklypy-vscode.autoconnect-last-device":false},"clientInfo":{"name":"PyCharm","version":"2026.3"}}}
← {"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"bridgeVersion":"0.8.4","capabilities":{"methods":["initialize","shutdown","ping","scan","connect","disconnect","compileAndRun","start","stop","slots.list","slots.move","slots.clear","repl.open","repl.write","repl.close","stdin.write","settings.update","convert","analyzeImports","autodetect","autodetect.createTemplate","plot.get","plot.clear","plot.export","deviceNotifications.fields","deviceNotifications.setFilter","debug.start","debug.setBreakpoints","debug.continue","debug.step","debug.pause","debug.setVariable","debug.stop"],"layers":["ble","usb"]}}}
```

## 3. Error codes

| Code | Name | When |
|---|---|---|
| -32700 | ParseError | Line is not JSON (`id: null`). |
| -32600 | InvalidRequest | Not a JSON-RPC 2.0 object, batch, bad id, second `initialize`, request during shutdown. |
| -32601 | MethodNotFound | Unknown method. |
| -32602 | InvalidParams | Missing/invalid params; wrong `protocolVersion` (`data.protocolVersion` = bridge's). |
| -32603 | InternalError | Unexpected exception (`message` = its text). |
| -32001 | NotImplemented | Known method not implemented in this build (see `capabilities.methods`; none at the moment). |
| -32002 | NotInitialized | Called before `initialize`. |
| -32003 | Busy | Connection manager busy, or a `compileAndRun` is already running. |
| -32004 | Cancelled | Pending request dropped because the connection closed. |
| -32005 | Timeout | No response within the request's timeout. |
| -32010 | HubNotFound | `connect` id not seen within `timeoutMs`. |
| -32011 | NotConnected | Needs a connected hub. |
| -32012 | ConnectFailed | Connection attempt failed (`message` = reason). |
| -32013 | NotSupported | The connected hub cannot do this (`slots.*` on a Pybricks or mock hub; `repl.*`/`stdin.write` on HubOS). |
| -32014 | NotRunning | `repl.write` while the REPL is not running; `stdin.write` while nothing runs. |
| -32020 | CompileError | Compilation failed (`data.file`); details also in `stderr` + `diagnostic`. |
| -32021 | RunError | Upload/start failed (`data.file`), or the hub refused/failed a slot operation. |
| -32022 | ConvertError | `convert`/`analyzeImports` failed: blocklypy, the Python import parser or Graphviz threw (`message` = its text, `data.file`). |
| -32015 | NoDebugSession | `debug.*` (other than `debug.start`, `debug.setBreakpoints`) with no debug session, or `debug.continue`/`step`/`setVariable` while the program is not stopped. |
| -32030 | FileNotFound | Program / LEGO / entry file unreadable and no buffer (`documents`, `contentBase64`) given. |

```json
← {"jsonrpc":"2.0","id":7,"error":{"code":-32011,"message":"no hub connected"}}
```

## 4. IDE → bridge requests

| Method | Params | Result | Status |
|---|---|---|---|
| `initialize` | `{protocolVersion, workspaceRoots?: string[], settings?: {key: value}, clientInfo?: {name, version?}}` | `{protocolVersion, bridgeVersion, capabilities: {methods: string[], layers: string[]}}` | ✓ |
| `shutdown` | `{}` | `{}` | ✓ |
| `ping` | `{}` | `{pong: true, time}` | ✓ |
| `scan` | `{action?: "start"\|"stop", timeoutMs?}` | `{scanning, devices: DeviceInfo[]}`. No `action`: snapshot only, scanning is not started or stopped. `start` (optional `timeoutMs` auto-stop) / `stop` change scanning; later finds arrive as `deviceFound` | ✓ |
| `connect` | `{deviceId, timeoutMs?: 10000}` | `{device: DeviceInfo, info: [key, value][]}` (e.g. firmware, hub) | ✓ |
| `disconnect` | `{}` | `{}` | ✓ |
| `compileAndRun` | `{file, slot?, documents?: [{path, text}]}` | `{deviceId, file, filename, slot, size}` once the program **started** | ✓ |
| `start` | `{slot?}` | `{}` | ✓ |
| `stop` | `{}` | `{}` | ✓ |
| `settings.update` | `{settings: {key: value}}` (full keys, `null` = reset to default; object values merge over the default, see §4 Device notifications) | `{}` | ✓ |
| `slots.list` | `{}` | `{slots: [{slot, name: string\|null, size: number\|null, used: boolean}]}` (20 entries, slot 0..19) | ✓ |
| `slots.move` | `{from, to}` (0..19, different) | `{}` | ✓ |
| `slots.clear` | `{slot}` **or** `{all: true}` (exactly one) | `{}` | ✓ |
| `repl.open` | `{}` | `{}` once the hub reports the REPL running (≤ 5 s, else `RunError`) | ✓ |
| `repl.write` | `{text}` | `{}` once sent to the hub | ✓ |
| `repl.close` | `{}` | `{}` | ✓ |
| `stdin.write` | `{text}` | `{}` once sent to the hub | ✓ |
| `convert` | `{path, contentBase64?}` | `ConvertResult` (below) | ✓ |
| `analyzeImports` | `{file, documents?: [{path, text}]}` | `{svg, dot: string\|null, modules: [{name, path}]}` (below) | ✓ |
| `autodetect` | `{}` | `AutodetectResult` (below) | ✓ |
| `autodetect.createTemplate` | `{hubType?, devices?, wheelDiameter?, axleTrack?, targetDir?, filename?}` | `{path: string\|null, code}` (below) | ✓ |
| `plot.get` | `{}` | `{columns: string[], rows: (number\|null)[][]}` (below) | ✓ |
| `plot.clear` | `{}` | `{}` | ✓ |
| `plot.export` | `{folder?, path?}` | `{path: string\|null}` (below) | ✓ |
| `deviceNotifications.fields` | `{}` | `{filter: string, fields: [{group, key, label, checked: boolean}]}` (below) | ✓ |
| `deviceNotifications.setFilter` | `{filter: string}` | `{}` (below) | ✓ |

`DeviceInfo` = `{deviceId, name, deviceType ("pybricks-ble", "hubos-usb", "mock", …), os ("pybricks"|"hubos"|"mock"), rssi: number|null, layer ("ble"|"usb"|"mock")}`. `deviceId` is stable per hub name and type (e.g. `"pybricks-ble:Ruby-v1"`) and is what the IDE should remember for auto-connect.

**Slots (HubOS v3 only).** Not connected → `NotConnected`; a hub without slots (Pybricks, `--mock`) → `NotSupported`; bad numbers or not exactly one of `slot`/`all` → `InvalidParams`; `slots.move`/`slots.clear` during a `compileAndRun` → `Busy`.
- HubOS has no documented slot-listing message, so `slots.list` reports what **this bridge process** uploaded (`compileAndRun`), moved and cleared on that hub (by `deviceId`; survives reconnects, not bridge restarts). `used: false` means "not known to hold a program"; `name` is the source file name (e.g. `"main.py"`), `size` the uploaded bytes.
- The bridge does not ask for confirmation: the IDE confirms before `slots.clear`. A failed single-slot clear is not an error (the hub also refuses empty slots; upstream behaviour) and is logged to the `log` channel. `slots.move` fails with `RunError` if the hub refuses (e.g. empty source slot); if the target held a known program the bridge assumes a swap.
- After a successful clear, the bridge starts the now-empty slot (slot 0 for `all`) to reset the hub screen (upstream workaround); the IDE may see `programState` `running`/`finished` for it. `slots.move` does not do this.

```json
→ {"jsonrpc":"2.0","id":8,"method":"slots.move","params":{"from":3,"to":7}}
← {"jsonrpc":"2.0","id":8,"result":{}}
→ {"jsonrpc":"2.0","id":9,"method":"slots.list","params":{}}
← {"jsonrpc":"2.0","id":9,"result":{"slots":[{"slot":0,"name":null,"size":null,"used":false},…,{"slot":7,"name":"main.py","size":212,"used":true},…]}}
→ {"jsonrpc":"2.0","id":10,"method":"slots.list","params":{}}
← {"jsonrpc":"2.0","id":10,"error":{"code":-32013,"message":"pybricks-ble hubs have no program slots"}}
```

**REPL and stdin (Pybricks hubs, `--mock`).** Upstream *Start REPL* and `stdin-helper.ts` without the VS Code terminal.
- `repl.open` starts the hub's built-in REPL (Pybricks "start user program" with the REPL program id). Not connected → `NotConnected`; hub without REPL (HubOS, Pybricks hubs without the capability) → `NotSupported`; a program or REPL already running (or a `compileAndRun` in progress) → `Busy`. The bridge does not stop a running program for you.
- REPL output (banner, echo of typed lines, results, `>>> ` prompts) arrives as ordinary `stdout` notifications, verbatim with the hub's `\r\n`. A partial line (a prompt without newline) is sent ~500 ms after it arrives (upstream line buffering).
- `programState` carries `mode`: `"repl"` for `running`/`finished` of the REPL, `"program"` for everything else (also `compiling`/`uploading`/`error`). The REPL ends with `finished` (mode `repl`) after `repl.close`, Ctrl-D on an empty line, a hub button press or a disconnect; a traceback typed into the REPL does not end it and never makes it `error`.
- `repl.write` (REPL running, else `NotRunning`) and `stdin.write` (anything running — a program's `input()`/`sys.stdin` reads, or the REPL — else `NotRunning`): the IDE sends exactly what the user typed plus `"\n"`; Ctrl-C as `"\u0003"`, Ctrl-D as `"\u0004"`. **Line endings:** the bridge turns every `\r\n`, `\n` and lone `\r` into the hub's Enter key, `\r` for Pybricks and the mock (MicroPython readline ends lines on `\r` and ignores `\n`); other characters pass unchanged. It then splits the UTF-8 bytes into writes of at most `maxWriteSize − 1` bytes (Pybricks WriteStdin; never inside a character) and sends them in order; concurrent writes do not interleave. Both: `NotConnected` without a hub, `InvalidParams` if `text` is not a string, `NotSupported` on HubOS, `RunError` if the hub write fails.
- `repl.close` stops the REPL (Pybricks "stop user program"). Idempotent: answers `{}` and does nothing when the REPL is not running (it never stops a user program). `NotConnected` without a hub.

```json
→ {"jsonrpc":"2.0","id":11,"method":"repl.open","params":{}}
← {"jsonrpc":"2.0","method":"programState","params":{"deviceId":"pybricks-ble:Ruby-v1","state":"running","mode":"repl"}}
← {"jsonrpc":"2.0","id":11,"result":{}}
← {"jsonrpc":"2.0","method":"stdout","params":{"deviceId":"pybricks-ble:Ruby-v1","text":">>> "}}
→ {"jsonrpc":"2.0","id":12,"method":"repl.write","params":{"text":"1+1\n"}}
← {"jsonrpc":"2.0","id":12,"result":{}}
← {"jsonrpc":"2.0","method":"stdout","params":{"deviceId":"pybricks-ble:Ruby-v1","text":"1+1\r\n"}}
← {"jsonrpc":"2.0","method":"stdout","params":{"deviceId":"pybricks-ble:Ruby-v1","text":"2\r\n"}}
→ {"jsonrpc":"2.0","id":13,"method":"repl.close","params":{}}
← {"jsonrpc":"2.0","id":13,"result":{}}
← {"jsonrpc":"2.0","method":"programState","params":{"deviceId":"pybricks-ble:Ruby-v1","state":"finished","mode":"repl"}}
```

**LEGO viewer and Python preview (`convert`, `analyzeImports`).** The computation behind upstream's two read-only custom editors (`BlocklypyViewerProvider`, `PythonPreviewProvider`); the IDE hosts the unchanged webviews and posts the messages itself. Neither needs a hub. **Graphviz runs in the bridge** (as in the VS Code extension host; the WASM is inlined in `@hpcc-js/wasm-graphviz`'s JS and bundled into `dist/bridge.js`, no extra asset); the webviews only display finished SVG.
- `convert {path, contentBase64?}` runs upstream `convertFileToPython` (blocklypy, all LEGO formats: `.llsp3 .llsp .lms .lmsp .ev3 .ev3m .rbf .proj`). `contentBase64` (file bytes, e.g. an unsaved/virtual file) replaces reading `path`; `path` still names the file. `.proj` (WeDo 2.0) also reads `<name>/LobbyPreview.jpg` from disk if present. Result, with upstream's field names:
  `{filename, pycode, pseudo, preview, graph, views}`: `pycode`/`pseudo` text (`\r\n` line ends), `preview` SVG markup or a `data:image/jpg;base64,…` URL (WeDo), `graph` Graphviz SVG of the call graph; each `null` when absent. `views` lists the non-null ones in upstream order `preview, pseudo, pycode, graph` (EV3/SPIKE-2 files have no `preview`). Viewer webview: initial view = `views[0]`; post `{command:"showView", view, content: result[view]}` (rotate through `views` like upstream `nextView`); `{command:"setErrorLine", line, message}` stays IDE-side.
- `analyzeImports {file, documents?}` = upstream `PythonPreviewProvider.refreshWebviewAsync`: collects `file` (`__main__`) and every local module it imports (`import a.b` / `from a.b import …` → `<dir of file>/a/b.py`, transitively; upstream rules), then renders blocklypy's module dependency graph. `documents` works as for `compileAndRun` (absent → one `fs.read` per module). Result: `svg` (`""` when there is no graph) → post `{command:"setContent", content: svg}`; `dot` (DOT source, or `null`); `modules` `[{name, path}]` (absolute paths) — upstream re-renders when any of these files changes, so the IDE should watch them. Missing entry file → `FileNotFound`; a parse failure → `ConvertError` (upstream keeps the old graph; the IDE should too).
- Both run concurrently with other requests (including a `compileAndRun`); their `documents` are private to the request.

```json
→ {"jsonrpc":"2.0","id":14,"method":"convert","params":{"path":"/proj/hello.llsp3"}}
← {"jsonrpc":"2.0","id":14,"result":{"filename":"hello.llsp3","pycode":"\"\"\"\r\nProject:    hello\r\n…","pseudo":"flipperevents_whenProgramStarts()\r\n…","preview":"<svg …>…</svg>","graph":"<?xml …?>\n<svg …>…</svg>\n","views":["preview","pseudo","pycode","graph"]}}
→ {"jsonrpc":"2.0","id":15,"method":"analyzeImports","params":{"file":"/proj/main.py","documents":[]}}
← {"jsonrpc":"2.0","id":15,"result":{"svg":"<?xml …?>\n<svg …>…</svg>\n","dot":"digraph { … }","modules":[{"name":"__main__","path":"/proj/main.py"},{"name":"helper","path":"/proj/helper.py"}]}}
```

**Datalog (`plot` notifications, `plot.*`).** Upstream `plotManager` (`src/plot/plot.ts`) parses `plot:` lines of the program output (feature flag `plot-data-from-stdout`, on by default) and HubOS device notifications. The IDE hosts the unchanged DatalogWebview and forwards 1:1:
- `plot {kind:"start", columns, rows}` → post `{command:"setHeaders", cols: columns, rows}` (no `chartType` key: keeps the mode). Sent when a program starts (reset: `columns:["timestamp"]`, `rows:[]`), on `plot: start …`, when new columns appear, and on `plot.clear`. Upstream also focuses the Datalog view when `columns.length > 1`. `columns[0]` is always `"timestamp"` (seconds since the plot started); specs may carry `axis:`/`range:` suffixes the page parses.
- `plot {kind:"data", row}` → post `{command:"addData", row}` (same length as the last `columns`).
- **Missing values are `null`** (upstream `NaN`, which JSON cannot carry; e.g. a `plot: temperature: 23` line flushed without the other columns). The page turns rows into `Float64Array`s, where `null` becomes `0` but `NaN` a gap, so the host must map `null` → `NaN` in `rows`/`row` before posting.
- `plot.get {}` → current `{columns, rows}` (≤ 10000 rows): what upstream posts when the view resolves and for *Toggle chart type* (`setHeaders` with `chartType: null`; the toggle is IDE-only).
- `plot.clear {}` = upstream *Clear datalog* (`resetPlotParser`): sends the reset `plot start` and closes a streaming CSV.
- `plot.export {folder?, path?}` = upstream *Open Data Log CSV*. No data → `{path: null}` (upstream "No plot data available."; nothing written). Otherwise writes `<folder>/datalog-YYYYMMDD-HHMMSS.csv` (local time; `folder` defaults to upstream's: first workspace root, else the OS temp dir; `path` overrides the whole name): header `timestamp,<columns>`, every row so far, `\n` line ends, empty cell for a missing value. If the plot is still running, each new row is appended until upstream closes the file (`plot: end`, the next program start, `plot.clear`, a new export). Upstream then opens the file in an editor: the IDE does that on `datalogFile`. Write failure → `InternalError`.
- Notification `datalogFile {path, streaming, rows}`: after the export wrote the file (`streaming: true` while rows are still appended) and once more with `streaming: false` when appending stops (refresh the editor). `rows` = data rows in the file.
- Upstream does **not** autosave without the command; neither does the bridge.
- `plot-data-from-stdout` is on by default; a partial `feature-flags` object leaves it on (object settings merge over their default, §4 Device notifications).

```json
← {"jsonrpc":"2.0","method":"plot","params":{"deviceId":"pybricks-ble:Ruby-v1","kind":"start","columns":["timestamp","voltage","sine","cosine"],"rows":[]}}
← {"jsonrpc":"2.0","method":"plot","params":{"deviceId":"pybricks-ble:Ruby-v1","kind":"data","row":[0.105,8.29,0.407,null]}}
→ {"jsonrpc":"2.0","id":16,"method":"plot.export","params":{"folder":"/proj"}}
← {"jsonrpc":"2.0","method":"datalogFile","params":{"deviceId":"pybricks-ble:Ruby-v1","path":"/proj/datalog-20261208-171502.csv","streaming":true,"rows":12}}
← {"jsonrpc":"2.0","id":16,"result":{"path":"/proj/datalog-20261208-171502.csv"}}
← {"jsonrpc":"2.0","method":"datalogFile","params":{"deviceId":"pybricks-ble:Ruby-v1","path":"/proj/datalog-20261208-171502.csv","streaming":false,"rows":30}}
```

**Autodetect and Pybricks templates (`autodetect`, `autodetect.createTemplate`).** Upstream *New Pybricks file* / *Insert Pybricks template* (`template-creation.ts` `selectHubTemplate`) without its UI: the IDE shows the hub-type picker, the AutoDetectWebview and the folder chooser.
- `autodetect {}` runs upstream `autodetectPybricksHub`: on a connected **Pybricks BLE** hub with a REPL it starts the REPL, pastes `asset/python-libs/hub-autodetect.py` and reads its `AUTODETECT [[port, id], …]` line (≤ 10 s). The script only constructs `PUPDevice(Port.X)` and reads `.info()['id']` per port: **no motor command, nothing moves**. The IDE sees `programState running`/`finished` with `mode:"repl"` and the REPL echo on `stdout`. Without a hub, or on HubOS / other hubs, nothing runs and the result is empty (upstream). A program or REPL already running → `Busy`; detection failures are silent (upstream): `devices: []`.
  Result `AutodetectResult`: `{hubName: string|null, hubType: {hubType, label}|null, devices: Device[], sizing: Sizing|null, hubTypes: {hubType, label}[]}`.
  `Device` = upstream `DeviceObjectType` `{port, variable, init, description, portType, isMotor?}` (e.g. `{"port":"A","variable":"motor_a","init":"Motor(Port.A)","description":"SPIKE Prime Medium Motor","portType":48,"isMotor":true}`), empty ports left out, no DriveBase yet.
  `sizing` = exactly the AutoDetectWebview `initialize` payload minus `command`: `{hubType: label, wheelDiameter: 56, axleTrack: 104, wheelPorts: "AB", devices: [{port, description}]}`; non-null only when upstream would show the page (a hub type and 2+ motors; the pair is upstream's choice). `hubType: null` → the IDE asks (upstream quick pick over `hubTypes`, placeholder "Select the hub type for your Pybricks program").
- `autodetect.createTemplate {hubType?, devices?, wheelDiameter?, axleTrack?, targetDir?, filename?}`: `wheelDiameter`/`axleTrack` = what the page submits (mm); leave both out when the user cancelled (upstream defaults 56/104). `hubType` (id, e.g. `"PrimeHub"`) and `devices` default to the last `autodetect` of this bridge process. Builds upstream's template (docstring header: file name, git author, date, project = first workspace root, `Hub: <name>, <label>` when a hub is connected; imports; one line per device; `DriveBase` + example comments when 2+ motors). `targetDir` (absolute) → writes `<targetDir>/<filename>` (default `main.py`; never overwrites: `main_2.py`, `main_3.py`, …) and returns its `path`; without `targetDir` only `code` (for *Insert template*), `path: null`. Unknown `hubType`, non-positive sizes, a relative `targetDir` or a `filename` with a path → `InvalidParams`; write failure → `InternalError`.

```json
→ {"jsonrpc":"2.0","id":17,"method":"autodetect","params":{}}
← {"jsonrpc":"2.0","id":17,"result":{"hubName":"Ruby-v1","hubType":{"hubType":"PrimeHub","label":"SPIKE Prime Hub"},"devices":[{"port":"A","variable":"motor_a","init":"Motor(Port.A)","description":"SPIKE Prime Medium Motor","portType":48,"isMotor":true},…],"sizing":{"hubType":"SPIKE Prime Hub","wheelDiameter":56,"axleTrack":104,"wheelPorts":"AB","devices":[{"port":"A","description":"SPIKE Prime Medium Motor"},…]},"hubTypes":[{"hubType":"EssentialHub","label":"SPIKE Essential Hub"},…]}}
→ {"jsonrpc":"2.0","id":18,"method":"autodetect.createTemplate","params":{"wheelDiameter":62.4,"axleTrack":120,"targetDir":"/proj"}}
← {"jsonrpc":"2.0","id":18,"result":{"path":"/proj/main.py","code":"\"\"\"\nmain.py\n\nAuthor: …\nDate: 2026-12-08\n…robot = DriveBase(motor_a, motor_b, wheel_diameter=62.4, axle_track=120) # DriveBase based on detected motors\n…"}}
```

**Device notifications (`deviceNotifications.*`, `command`, feature flags).** Upstream's device-notification hook (`src/user-hooks/device-notification-hook.ts`) runs in the bridge; its plot-filter prompt (`PromptDeviceNotificationPlotFilter`, a multi-select QuickPick) is split so the IDE shows the picker.
- **Feature flags.** `settings.update` / `initialize` `settings` key `blocklypy-vscode.feature-flags` takes an object of booleans. The IDE may send `log-device-notification`, `plot-device-notification`, `log-tunnel-notification` (and the existing `autostart-on-magicheader`, `plot-data-from-stdout`, `autoconnect-first-usb-device`, `pybricks-application-interface-for-pybricks-protocol`); unknown keys are stored and ignored. Object values **merge over the package.json default** (`{autostart-on-magicheader: true, plot-data-from-stdout: true}`), as VS Code's `get()` does: an omitted flag keeps its default, send `false` to turn one off; each update replaces the previous object (it is not merged with earlier updates). `null` resets to the default. When the effective flags change and a hub is connected, the bridge runs upstream `updateDeviceNotifications()` (upstream re-arms on its feature-flag config change): with `log-` or `plot-device-notification` on, HubOS hubs get their periodic device notifications enabled, and an empty filter raises the prompt (`command` below). The flags are read per notification, so turning `plot-device-notification` off stops plotting at once (upstream does not send "interval 0" to the hub).
- `deviceNotifications.fields {}` → `{filter, fields}`: `filter` = current `blocklypy-vscode.device-notification-plot-filter` (`""` when unset); `fields` = upstream's QuickPick items from the last device-notification packet, in order: for each payload, each **numeric** key except `type`/`port`: `group` (separator, e.g. `"ImuValues"`, `"Motor[A]"`), `key` (item label, e.g. `"yaw"`), `label` (the filter token = item description, e.g. `"Motor[A].speed"`), `checked` (`filter` contains `label`, upstream substring test). No hub → `NotConnected`; no packet yet (upstream forgets the last packet on connect and when a program starts or stops) → `fields: []` (upstream: "No device notifications received yet from the connected device."; the IDE shows it).
- `deviceNotifications.setFilter {filter}` → `{}`: what upstream does after the pick. `filter` = the picked `label`s joined with `", "` (`""` = none). If it differs from the current filter, the bridge stores it in the same setting `settings.update` writes, runs `updateDeviceNotifications()` and resets the plot (`plot {kind:"start"}` reset, like `plot.clear`); an unchanged filter does nothing (upstream). Never raises the prompt itself, so `""` does not loop. Works without a hub. Non-string `filter` → `InvalidParams`.
- Notification `command {command}`: upstream code ran a command the IDE implements (`vscode.commands.executeCommand`). Allowed values (`ForwardedCommands` in `bridge/rpc-protocol.ts`; new ones may be added, the IDE ignores unknown values): `"promptDeviceNotificationPlotFilter"` → the IDE calls `deviceNotifications.fields`, shows a multi-select picker (or the "no notifications yet" message) and answers with `deviceNotifications.setFilter` (or nothing on cancel). Sent when `updateDeviceNotifications()` runs with `log-`/`plot-device-notification` on and an empty filter: on a feature-flag change (above) and when a HubOS hub connects. Repeats within one event-loop turn are merged (upstream raises it twice on HubOS). Other upstream commands are ignored (debug log).

```json
→ {"jsonrpc":"2.0","id":19,"method":"settings.update","params":{"settings":{"blocklypy-vscode.feature-flags":{"log-device-notification":true,"plot-device-notification":true,"log-tunnel-notification":false}}}}
← {"jsonrpc":"2.0","method":"command","params":{"deviceId":"hubos-usb:SPIKE","command":"promptDeviceNotificationPlotFilter"}}
← {"jsonrpc":"2.0","id":19,"result":{}}
→ {"jsonrpc":"2.0","id":20,"method":"deviceNotifications.fields","params":{}}
← {"jsonrpc":"2.0","id":20,"result":{"filter":"","fields":[{"group":"Battery","key":"batteryLevel","label":"Battery.batteryLevel","checked":false},{"group":"ImuValues","key":"yaw","label":"ImuValues.yaw","checked":false},…,{"group":"Motor[A]","key":"speed","label":"Motor[A].speed","checked":false},…]}}
→ {"jsonrpc":"2.0","id":21,"method":"deviceNotifications.setFilter","params":{"filter":"ImuValues.yaw, Motor[A].speed"}}
← {"jsonrpc":"2.0","method":"plot","params":{"deviceId":"hubos-usb:SPIKE","kind":"start","columns":["timestamp"],"rows":[]}}
← {"jsonrpc":"2.0","id":21,"result":{}}
```

**`compileAndRun` and unsaved buffers.** The bridge never writes user files.
- `documents` present (recommended): the IDE sends every unsaved `.py` buffer of the project (may be `[]`). They shadow disk content for the program and its imports. No `fs.read` is sent.
- `documents` absent: for the program and every imported `.py` file it reads, the bridge asks `fs.read`; `text: null` means "read disk".
- `slot` is used when the file has no `# LEGO slot:` header (header wins, upstream behaviour). If the hub needs a slot and none is known, the bridge asks via `ui.quickPick`.
- Before compiling, upstream "save current file" becomes an `editor.saveAll` request; the IDE may save or just answer `{}`.

```json
→ {"jsonrpc":"2.0","id":5,"method":"compileAndRun","params":{"file":"/proj/main.py","documents":[{"path":"/proj/main.py","text":"print('hi')\n"}]}}
← {"jsonrpc":"2.0","id":"b-3","method":"editor.saveAll","params":{}}
→ {"jsonrpc":"2.0","id":"b-3","result":{}}
← {"jsonrpc":"2.0","method":"programState","params":{"deviceId":"pybricks-ble:Ruby-v1","state":"compiling","mode":"program"}}
← {"jsonrpc":"2.0","id":5,"result":{"deviceId":"pybricks-ble:Ruby-v1","file":"/proj/main.py","filename":"program.mpy","slot":0,"size":212}}
```

### Debugging (`debug.*`)

The upstream debug tunnel (`src/debug-tunnel/`): the program is compiled with trap calls inserted on eligible lines and run on a **Pybricks** hub over the AppData channel. Each trap reports the line and a snapshot of local variables; the bridge decides whether to stop (breakpoint, step, pause) or resume the hub at once. HubOS hubs answer `NotSupported`. One session at a time; it ends when the program ends, the hub disconnects, or `debug.stop`.

| Method | Params | Result |
|---|---|---|
| `debug.start` | `{file, documents?: [{path, text}], breakpoints?: [{file, lines: number[]}], stopOnEntry?: false}` | `{sessionId}` once the program **started** (same pipeline and `programState`/`stdout`/`diagnostic` notifications as `compileAndRun`). Errors: `NotConnected`, `NotSupported` (not Pybricks), `Busy` (a run or session already active), `CompileError`, `RunError`, `FileNotFound`. The bridge turns on the debug feature flag it needs for the session itself. |
| `debug.setBreakpoints` | `{file, lines: number[]}` (replaces all breakpoints of `file`; 1-based) | `{breakpoints: [{line, verified}]}`. Allowed with or without a session; `verified` is `false` until compiled, then whether the line can stop. Effective at once (traps are on every eligible line). |
| `debug.continue` | `{}` | `{}` resume until the next breakpoint |
| `debug.step` | `{}` | `{}` resume and stop at the next trap (any eligible line) |
| `debug.pause` | `{}` | `{}` stop at the next trap; `debug.stopped` with `reason: "pause"` follows when the program reaches one |
| `debug.setVariable` | `{name, value: string}` (Python literal text) | `{variable: DebugVariable}` as the hub now reports it |
| `debug.stop` | `{}` | `{}` stops the program and ends the session (`debug.terminated` follows) |

`DebugVariable` = `{name, value: string, type: string, children?: DebugVariable[]}`; `value` is display text (strings are quoted), `type` is `int`/`float`/`str`/`bool`/`NoneType`, `children` for containers the hub expanded (the hub currently sends scalars only).

Behaviour notes and limitations:
- Debug builds instrument **every simple statement that starts a line** (not `def`/`if`/`for`/`try`/…, continuation lines or nested one-liners) of the program and of every imported user module, so breakpoints, `step` and `pause` work on those lines and `debug.setBreakpoints` takes effect at once. Each trap costs a hub round trip (≈0.2-0.5 s over BLE even when it does not stop), so tight loops run slowly under the debugger.
- Breakpoints work in imported modules of a multi-file project. The hub reports base names only; two modules with the same base name in different folders are ambiguous (the one with a breakpoint on that line wins).
- A hub trap shows only the variables the line references that were assigned earlier (upstream rule); `debug.setVariable` supports scalar literals (`5`, `1.5`, `'x'`, `True`, `None`) and answers once the hub confirms it (up to 3 s; the hub has a single receive slot, so the next request waits); the hub applies it before running the line.
- `debug.stopped` and `debug.terminated` that happen before the `debug.start` response is written are held back until it is out, so the response always comes first.
- `debug.pause` while stopped is a no-op; `stopOnEntry` stops at the first instrumented line (`reason: "entry"`).
- The mock hub (`--mock`) plays a Pybricks hub for debugging and executes the program straight-line (assignments, `print`; no control flow).

Bridge → IDE notifications (see §6 for `deviceId`):

| Method | Params | When |
|---|---|---|
| `debug.breakpointLines` | `{file, lines: number[]}` | After compiling, per instrumented file: the lines that can stop. The IDE may mark other breakpoints invalid. |
| `debug.breakpoints` | `{file, breakpoints: [{line, verified}]}` | Verification changed (after compile, or first hit). |
| `debug.stopped` | `{sessionId, reason: "entry"\|"breakpoint"\|"step"\|"pause"\|"exception", file, line, variables: DebugVariable[], message?}` | Program paused on the hub. `file` absolute, `line` 1-based. |
| `debug.terminated` | `{sessionId, reason: "finished"\|"error"\|"stopped"\|"disconnected"}` | Session over. `programState` still reports the run's end as usual. |

```json
→ {"jsonrpc":"2.0","id":30,"method":"debug.start","params":{"file":"/proj/main.py","breakpoints":[{"file":"/proj/main.py","lines":[4]}]}}
← {"jsonrpc":"2.0","method":"debug.breakpointLines","params":{"deviceId":"pybricks-ble:Ruby-v1","file":"/proj/main.py","lines":[1,2,4,5]}}
← {"jsonrpc":"2.0","id":30,"result":{"sessionId":1}}
← {"jsonrpc":"2.0","method":"debug.stopped","params":{"deviceId":"pybricks-ble:Ruby-v1","sessionId":1,"reason":"breakpoint","file":"/proj/main.py","line":4,"variables":[{"name":"i","value":"3","type":"int"}]}}
→ {"jsonrpc":"2.0","id":31,"method":"debug.continue","params":{}}
← {"jsonrpc":"2.0","method":"debug.terminated","params":{"deviceId":"pybricks-ble:Ruby-v1","sessionId":1,"reason":"finished"}}
```

## 5. IDE → bridge notifications

| Method | Params | Meaning |
|---|---|---|
| `ui.cancelProgress` | `{progressId}` | User cancelled a cancellable `ui.progress`; the bridge cancels the task's token (the task then fails, e.g. upload `RunError`). |

## 6. Bridge → IDE notifications

Every notification has `deviceId`: the connected (or affected) hub's id, or `null` when not device-specific.

| Method | Params (besides `deviceId`) | Source / when |
|---|---|---|
| `deviceFound` | `device: DeviceInfo` | First sighting, a name change, or an RSSI change (≤ 1 per 2 s per device). |
| `deviceLost` | — | Device left the layer's list (polled every 3 s, never the connected one). |
| `scanState` | `scanning: boolean` (`deviceId: null`) | Scanning started/stopped (incl. `scan.timeoutMs`). |
| `connectionState` | `state: "connecting"\|"connected"\|"disconnected", device: DeviceInfo\|null` | Hub connection changes (also unexpected disconnects). |
| `stdout` | `text` | Program output, one or more lines incl. `\n`. |
| `stderr` | `text` | Bridge-side errors for the run console (compile/upload failures). Hub tracebacks come on `stdout`. |
| `programState` | `state: "compiling"\|"uploading"\|"running"\|"finished"\|"error", mode: "program"\|"repl", file?, line?, message?` | Run pipeline; `mode: "repl"` for the REPL (§4). When the program stops (running → not running) exactly one of: `finished` (ended normally or stopped) or `error` with `{file, line, message}` of the traceback (§6.1). `error` also ends a failed compile/upload (`file` = program, `message`). |
| `plot` | `kind: "start", columns: string[], rows: (number\|null)[][]` \| `kind: "data", row: (number\|null)[]` | Upstream plot manager (datalog); `null` = missing value (§4 Datalog). |
| `datalogFile` | `path, streaming: boolean, rows` | `plot.export` wrote a CSV (`streaming: true`), and when appending to it stopped (`false`). |
| `log` | `message, file?, line?` | Upstream debug channel (the "BlocklyPy" console). `"\u001bc"` = clear. |
| `diagnostic` | `diagnostic: {file, line, message} \| null` | Python error: hub traceback (§6.1) or import-parse error while compiling. `file` absolute, `line` 1-based. `null` clears all (sent when a compile starts and on disconnect). |
| `status` | `show?, text?, tooltip?` or `message` | Status-bar item / transient status message. |
| `refresh` | `staleCheck, statusOnly` | Upstream "refresh devices tree" hint; the IDE may re-query. |
| `ui.progress` | `progressId, kind: "begin"\|"report"\|"end", title?, cancellable?, message?, increment?` | `withProgress` lifecycle; `increment` is percent since last report. Every `begin` gets an `end`. |
| `debug.*` | see §4 Debugging | Debug session events. |
| `command` | `command: "promptDeviceNotificationPlotFilter"` (more values may follow; ignore unknown ones) | Upstream ran a command the IDE implements (§4 Device notifications). |

```json
← {"jsonrpc":"2.0","method":"stdout","params":{"deviceId":"pybricks-ble:Ruby-v1","text":"hello 1\n"}}
← {"jsonrpc":"2.0","method":"ui.progress","params":{"deviceId":"hubos-usb:SPIKE","progressId":4,"kind":"begin","title":"Uploading 9000 bytes to hub...","cancellable":true}}
→ {"jsonrpc":"2.0","method":"ui.cancelProgress","params":{"progressId":4}}
```

### 6.1 Tracebacks

Hub output is forwarded **verbatim** on `stdout`. A MicroPython traceback looks like this (Pybricks; `fail.py` imports `helper.py`):

```
Traceback (most recent call last):
  File "fail.py", line 13, in <module>
  File "helper.py", line 12, in run_step
  File "fail.py", line 9, in explode
ValueError: test traceback
```

**Hub-side names → local paths.** The compiler embeds each module's path in its `.mpy`: the program passed to `compileAndRun` appears as its **basename** (`fail.py`), every imported project module as its path **relative to the program's folder** with `/` separators (`import helper` → `helper.py`, `import pkg.util` → `pkg/util.py`). So the IDE's console filter for `File "<name>", line N` resolves `<name>` against `dirname(file)` of the last `compileAndRun` (lines are 1-based). Names that do not resolve to a project file (firmware modules, `<stdin>`) should not become links. `SystemExit` (Stop) produces no diagnostic and ends as `finished`.

The bridge parses the same output (upstream `stdout-python-error-helper.ts`): for the **last frame** and the final `*Error`/`*Exception` line it sends

```json
← {"jsonrpc":"2.0","method":"diagnostic","params":{"deviceId":"pybricks-ble:Ruby-v1","diagnostic":{"file":"/proj/fail.py","line":9,"message":"ValueError: test traceback"}}}
← {"jsonrpc":"2.0","method":"programState","params":{"deviceId":"pybricks-ble:Ruby-v1","state":"error","mode":"program","file":"/proj/fail.py","line":9,"message":"ValueError: test traceback"}}
```

with the same mapping (modules of the last compile first, then the program folder; hub-side absolute paths fall back to their basename). `programState` is sent up to ~150 ms after the hub reports the program stopped, so the traceback's `diagnostic` always comes first.

## 7. Bridge → IDE requests

The bridge waits without a timeout for UI requests (the user may take time). If the IDE answers with an error, the bridge treats it as "dismissed".

| Method | Params | Result |
|---|---|---|
| `ui.message` | `{level: "info"\|"warn"\|"error", message, modal, items: string[]}` | `{choice: string\|null}`. With no `items`, answer at once (`null`) and show a balloon. |
| `ui.quickPick` | `{title?, placeHolder?, items: [{label, description?, detail?}]}` | `{index: number\|null}` |
| `ui.inputBox` | `{title?, prompt?, value?, placeHolder?, password?}` | `{value: string\|null}` |
| `fs.read` | `{path}` (absolute) | `{text: string\|null}`: unsaved buffer, or `null` to read disk. Timeout 10 s. |
| `editor.saveAll` | `{}` | `{}` |

```json
← {"jsonrpc":"2.0","id":"b-1","method":"ui.quickPick","params":{"placeHolder":"Enter the slot number to upload program to","items":[{"label":"0"},{"label":"1"}]}}
→ {"jsonrpc":"2.0","id":"b-1","result":{"index":0}}
```

## 8. Testing

- `npm run test:bridge`: Jest, in-memory streams + mock hub (`bridge/test/rpc-server.test.ts`).
- `npm run build:bridge && npm run e2e:bridge`: spawns `dist/bridge.js --mock` and runs a full session, including the multi-file fixtures `tools/hw-tests/multi/main.py` and `fail.py` (traceback), and with `--repl` the REPL (`1+1`, battery voltage) and stdin (`tools/hw-tests/echo-input.py`) steps. REPL/stdin Jest tests: `bridge/test/rpc-repl.test.ts` (the mock REPL evaluates arithmetic, `print(…)` and `….battery.voltage()`; a mock program that calls `input("…")` prints the prompt and `[mock hub] input: <line>`). Slots: `bridge/test/rpc-slots.test.ts` (mock HubOS hub). Device notifications: `bridge/test/rpc-device-notifications.test.ts` (stubbed payloads via `setLastDeviceNotificationPayloads`; the mock e2e runs a `deviceNotifications` step). Datalog + autodetect: `bridge/test/rpc-datalog.test.ts` (the mock prints the literal `print("plot: …")` lines of the main module; its REPL answers `hub-autodetect.py` with motors on A/B, colour sensor D, ultrasonic F; the template is checked against upstream `selectHubTemplate`); the mock e2e always runs the `plot` and `autodetect` steps. `convert`/`analyzeImports`: `bridge/test/rpc-convert.test.ts` (real blocklypy + Graphviz) with the synthetic LEGO fixtures `tools/fixtures/lego/hello.llsp3` and `hello.ev3` (regenerate with `node tools/fixtures/lego/make-fixtures.js`); the e2e runs both methods against the bundle too. The mock hub turns `raise X("…")` in a compiled user module into a traceback.
- Hardware (macOS): `tools/hw-tests/ble-host.sh dist/rpc-e2e.js --hub <name> [--repl] [--plot] [--autodetect]` (`--plot` runs `tools/hw-tests/plot.py`: 30 rows of battery voltage/sine/cosine, 100 ms apart, motor-safe).
