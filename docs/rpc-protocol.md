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
| Process | `node dist/bridge.js [--mock] [--no-ble] [--no-usb]`. `BLOCKLYPY_BRIDGE_MOCK=1` equals `--mock` (scripted mock hub). `BLOCKLYPY_BRIDGE_DEBUG=1` enables debug logs on stderr. `BLOCKLYPY_BRIDGE_ROOT` overrides the asset root (packaged plugin). |

## 2. Lifecycle and supervision

1. IDE spawns the bridge and sends `initialize`. Any other method before that (except `ping`, `shutdown`) fails with `NotInitialized`.
2. After the `initialize` response, the bridge starts its connection layers and begins scanning (upstream behaviour).
3. To stop: IDE sends `shutdown` (bridge stops scanning, disconnects the hub, releases BLE/USB), then **closes stdin**.
4. The bridge exits with code 0 when stdin closes, **with or without** `shutdown` (it disconnects hubs first, at most ~5 s). If stdin stays open, it exits 3 s after `shutdown`.
5. Any other exit is a crash: the IDE logs the stderr tail and restarts the bridge (Phase 2), then re-sends `initialize`. Hub connections do not survive a restart.

```json
→ {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":1,"workspaceRoots":["/proj"],"settings":{"blocklypy-vscode.autoconnect-last-device":false},"clientInfo":{"name":"PyCharm","version":"2026.3"}}}
← {"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1,"bridgeVersion":"0.8.4","capabilities":{"methods":["initialize","shutdown","ping","scan","connect","disconnect","compileAndRun","start","stop","settings.update"],"layers":["ble","usb"]}}}
```

## 3. Error codes

| Code | Name | When |
|---|---|---|
| -32700 | ParseError | Line is not JSON (`id: null`). |
| -32600 | InvalidRequest | Not a JSON-RPC 2.0 object, batch, bad id, second `initialize`, request during shutdown. |
| -32601 | MethodNotFound | Unknown method. |
| -32602 | InvalidParams | Missing/invalid params; wrong `protocolVersion` (`data.protocolVersion` = bridge's). |
| -32603 | InternalError | Unexpected exception (`message` = its text). |
| -32001 | NotImplemented | Known method not implemented in this build (see `capabilities.methods`). |
| -32002 | NotInitialized | Called before `initialize`. |
| -32003 | Busy | Connection manager busy, or a `compileAndRun` is already running. |
| -32004 | Cancelled | Pending request dropped because the connection closed. |
| -32005 | Timeout | No response within the request's timeout. |
| -32010 | HubNotFound | `connect` id not seen within `timeoutMs`. |
| -32011 | NotConnected | Needs a connected hub. |
| -32012 | ConnectFailed | Connection attempt failed (`message` = reason). |
| -32020 | CompileError | Compilation failed (`data.file`); details also in `stderr` + `diagnostic`. |
| -32021 | RunError | Upload/start failed (`data.file`). |
| -32030 | FileNotFound | Program file unreadable and no buffer given. |

```json
← {"jsonrpc":"2.0","id":7,"error":{"code":-32001,"message":"slots.list is not implemented yet"}}
```

## 4. IDE → bridge requests

| Method | Params | Result | Status |
|---|---|---|---|
| `initialize` | `{protocolVersion, workspaceRoots?: string[], settings?: {key: value}, clientInfo?: {name, version?}}` | `{protocolVersion, bridgeVersion, capabilities: {methods: string[], layers: string[]}}` | ✓ |
| `shutdown` | `{}` | `{}` | ✓ |
| `ping` | `{}` | `{pong: true, time}` | ✓ |
| `scan` | `{action?: "start"\|"stop", timeoutMs?}` | `{scanning, devices: DeviceInfo[]}` (snapshot; later finds arrive as `deviceFound`) | ✓ |
| `connect` | `{deviceId, timeoutMs?: 10000}` | `{device: DeviceInfo, info: [key, value][]}` (e.g. firmware, hub) | ✓ |
| `disconnect` | `{}` | `{}` | ✓ |
| `compileAndRun` | `{file, slot?, documents?: [{path, text}]}` | `{deviceId, file, filename, slot, size}` once the program **started** | ✓ |
| `start` | `{slot?}` | `{}` | ✓ |
| `stop` | `{}` | `{}` | ✓ |
| `settings.update` | `{settings: {key: value}}` (full keys, `null` = reset to default) | `{}` | ✓ |
| `slots.list` / `slots.move` / `slots.clear` | — | — | NotImplemented (Phase 3) |
| `repl.open` / `repl.write` / `repl.close` | — | — | NotImplemented (Phase 4) |
| `convert`, `analyzeImports`, `autodetect` | — | — | NotImplemented (Phase 5/6) |

`DeviceInfo` = `{deviceId, name, deviceType ("pybricks-ble", "hubos-usb", "mock", …), os ("pybricks"|"hubos"|"mock"), rssi: number|null, layer ("ble"|"usb"|"mock")}`. `deviceId` is stable per hub name and type (e.g. `"pybricks-ble:Ruby-v1"`) and is what the IDE should remember for auto-connect.

**`compileAndRun` and unsaved buffers.** The bridge never writes user files.
- `documents` present (recommended): the IDE sends every unsaved `.py` buffer of the project (may be `[]`). They shadow disk content for the program and its imports. No `fs.read` is sent.
- `documents` absent: for the program and every imported `.py` file it reads, the bridge asks `fs.read`; `text: null` means "read disk".
- `slot` is used when the file has no `# LEGO slot:` header (header wins, upstream behaviour). If the hub needs a slot and none is known, the bridge asks via `ui.quickPick`.
- Before compiling, upstream "save current file" becomes an `editor.saveAll` request; the IDE may save or just answer `{}`.

```json
→ {"jsonrpc":"2.0","id":5,"method":"compileAndRun","params":{"file":"/proj/main.py","documents":[{"path":"/proj/main.py","text":"print('hi')\n"}]}}
← {"jsonrpc":"2.0","id":"b-3","method":"editor.saveAll","params":{}}
→ {"jsonrpc":"2.0","id":"b-3","result":{}}
← {"jsonrpc":"2.0","method":"programState","params":{"deviceId":"pybricks-ble:Ruby-v1","state":"compiling"}}
← {"jsonrpc":"2.0","id":5,"result":{"deviceId":"pybricks-ble:Ruby-v1","file":"/proj/main.py","filename":"program.mpy","slot":0,"size":212}}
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
| `programState` | `state: "compiling"\|"uploading"\|"running"\|"finished"\|"error", file?, message?` | Run pipeline; `finished` = running → not running (ended or stopped). |
| `plot` | `kind: "start", columns: string[], rows: number[][]` \| `kind: "data", row: number[]` | Upstream plot manager (datalog). |
| `log` | `message, file?, line?` | Upstream debug channel (the "BlocklyPy" console). `"\u001bc"` = clear. |
| `diagnostic` | `diagnostic: {file, line, message} \| null` | Python error from a traceback; `null` clears all. |
| `status` | `show?, text?, tooltip?` or `message` | Status-bar item / transient status message. |
| `refresh` | `staleCheck, statusOnly` | Upstream "refresh devices tree" hint; the IDE may re-query. |
| `ui.progress` | `progressId, kind: "begin"\|"report"\|"end", title?, cancellable?, message?, increment?` | `withProgress` lifecycle; `increment` is percent since last report. Every `begin` gets an `end`. |

```json
← {"jsonrpc":"2.0","method":"stdout","params":{"deviceId":"pybricks-ble:Ruby-v1","text":"hello 1\n"}}
← {"jsonrpc":"2.0","method":"ui.progress","params":{"deviceId":"hubos-usb:SPIKE","progressId":4,"kind":"begin","title":"Uploading 9000 bytes to hub...","cancellable":true}}
→ {"jsonrpc":"2.0","method":"ui.cancelProgress","params":{"progressId":4}}
```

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
- `npm run build:bridge && npm run e2e:bridge`: spawns `dist/bridge.js --mock` and runs a full session.
- Hardware (macOS): `tools/hw-tests/ble-host.sh dist/rpc-e2e.js --hub <name>`.
