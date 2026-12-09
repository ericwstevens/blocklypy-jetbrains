// JetBrains port: JSON-RPC message types shared by the bridge and (mirrored in
// Kotlin) the IDE plugin. Source of truth: docs/rpc-protocol.md. Keep in sync.

export const PROTOCOL_VERSION = 1;

/** Prefix of ids the bridge uses for its own requests to the IDE ("b-1", "b-2", …). */
export const BRIDGE_REQUEST_ID_PREFIX = 'b-';

// ---------------------------------------------------------------- JSON-RPC envelope

export type RpcId = number | string;

export interface RpcRequest<P = unknown> {
    jsonrpc: '2.0';
    id: RpcId;
    method: string;
    params?: P;
}
export interface RpcNotification<P = unknown> {
    jsonrpc: '2.0';
    method: string;
    params?: P;
}
export interface RpcErrorObject {
    code: number;
    message: string;
    data?: unknown;
}
export interface RpcSuccess<R = unknown> {
    jsonrpc: '2.0';
    id: RpcId;
    result: R;
}
export interface RpcFailure {
    jsonrpc: '2.0';
    id: RpcId | null;
    error: RpcErrorObject;
}
export type RpcResponse<R = unknown> = RpcSuccess<R> | RpcFailure;
export type RpcMessage = RpcRequest | RpcNotification | RpcResponse;

// ---------------------------------------------------------------- error codes

export const ErrorCodes = {
    // JSON-RPC 2.0 standard
    ParseError: -32700,
    InvalidRequest: -32600,
    MethodNotFound: -32601,
    InvalidParams: -32602,
    InternalError: -32603,
    // application (JSON-RPC "server error" range)
    NotImplemented: -32001,
    NotInitialized: -32002,
    Busy: -32003,
    Cancelled: -32004,
    Timeout: -32005,
    HubNotFound: -32010,
    NotConnected: -32011,
    ConnectFailed: -32012,
    /** the connected hub cannot do this (e.g. slots.* on a Pybricks hub) */
    NotSupported: -32013,
    /** repl.write / stdin.write while no program or REPL is running */
    NotRunning: -32014,
    /** debug.* with no debug session, or continue/step/setVariable while the program is not stopped */
    NoDebugSession: -32015,
    CompileError: -32020,
    RunError: -32021,
    /** convert / analyzeImports: blocklypy, the import parser or Graphviz failed */
    ConvertError: -32022,
    FileNotFound: -32030,
} as const;
export type ErrorCode = (typeof ErrorCodes)[keyof typeof ErrorCodes];

// ---------------------------------------------------------------- method names

/** IDE → bridge requests. */
export const Methods = {
    Initialize: 'initialize',
    Shutdown: 'shutdown',
    Ping: 'ping',
    Scan: 'scan',
    Connect: 'connect',
    Disconnect: 'disconnect',
    CompileAndRun: 'compileAndRun',
    Start: 'start',
    Stop: 'stop',
    SlotsList: 'slots.list',
    SlotsMove: 'slots.move',
    SlotsClear: 'slots.clear',
    ReplOpen: 'repl.open',
    ReplWrite: 'repl.write',
    ReplClose: 'repl.close',
    StdinWrite: 'stdin.write',
    Convert: 'convert',
    AnalyzeImports: 'analyzeImports',
    Autodetect: 'autodetect',
    AutodetectCreateTemplate: 'autodetect.createTemplate',
    PlotGet: 'plot.get',
    PlotClear: 'plot.clear',
    PlotExport: 'plot.export',
    DeviceNotificationsFields: 'deviceNotifications.fields',
    DeviceNotificationsSetFilter: 'deviceNotifications.setFilter',
    SettingsUpdate: 'settings.update',
    DebugStart: 'debug.start',
    DebugSetBreakpoints: 'debug.setBreakpoints',
    DebugContinue: 'debug.continue',
    DebugStep: 'debug.step',
    DebugPause: 'debug.pause',
    DebugSetVariable: 'debug.setVariable',
    DebugStop: 'debug.stop',
} as const;
export type MethodName = (typeof Methods)[keyof typeof Methods];

/** IDE → bridge notifications. */
export const ClientNotifications = {
    CancelProgress: 'ui.cancelProgress',
} as const;

/** Bridge → IDE notifications. */
export const Notifications = {
    DeviceFound: 'deviceFound',
    DeviceLost: 'deviceLost',
    ScanState: 'scanState',
    ConnectionState: 'connectionState',
    Stdout: 'stdout',
    Stderr: 'stderr',
    ProgramState: 'programState',
    Plot: 'plot',
    DatalogFile: 'datalogFile',
    Log: 'log',
    Diagnostic: 'diagnostic',
    Status: 'status',
    Refresh: 'refresh',
    Progress: 'ui.progress',
    /** upstream code ran a command the IDE implements (`command` ∈ ForwardedCommands) */
    Command: 'command',
    DebugBreakpointLines: 'debug.breakpointLines',
    DebugBreakpoints: 'debug.breakpoints',
    DebugStopped: 'debug.stopped',
    DebugTerminated: 'debug.terminated',
} as const;
export type NotificationName = (typeof Notifications)[keyof typeof Notifications];

/** Bridge → IDE requests. */
export const ClientMethods = {
    QuickPick: 'ui.quickPick',
    InputBox: 'ui.inputBox',
    Message: 'ui.message',
    FsRead: 'fs.read',
    SaveAll: 'editor.saveAll',
} as const;
export type ClientMethodName = (typeof ClientMethods)[keyof typeof ClientMethods];

// ---------------------------------------------------------------- shared shapes

export interface DeviceInfo {
    deviceId: string;
    name: string;
    /** e.g. "pybricks-ble", "hubos-usb", "mock" */
    deviceType: string;
    /** "pybricks" | "hubos" | "mock" */
    os: string;
    rssi: number | null;
    /** layer kind, e.g. "ble", "usb", "mock" */
    layer: string;
}

export type ConnectionStateValue = 'connecting' | 'connected' | 'disconnected';
export type ProgramStateValue = 'compiling' | 'uploading' | 'running' | 'finished' | 'error';
/** what is (or was) running: a user program or the interactive REPL */
export type ProgramMode = 'program' | 'repl';

export interface OpenDocument {
    path: string;
    text: string;
}

/** Every bridge → IDE notification carries deviceId (null when not device-specific). */
export interface DeviceScoped {
    deviceId: string | null;
}

// ---------------------------------------------------------------- IDE → bridge params/results

export interface InitializeParams {
    protocolVersion: number;
    workspaceRoots?: string[];
    /** full setting keys, e.g. "blocklypy-vscode.autoconnect-last-device" */
    settings?: Record<string, unknown>;
    clientInfo?: { name: string; version?: string };
}
export interface InitializeResult {
    protocolVersion: number;
    bridgeVersion: string;
    capabilities: {
        /** methods that are implemented (others return NotImplemented) */
        methods: string[];
        /** connection layers that initialized, e.g. ["ble", "usb"] or ["mock"] */
        layers: string[];
    };
}

export type EmptyResult = Record<string, never>;

export interface PingResult {
    pong: true;
    time: number;
}

export interface ScanParams {
    /** omitted: return the current snapshot without starting or stopping scanning */
    action?: 'start' | 'stop';
    /** stop scanning after this many ms (start only; default: keep scanning) */
    timeoutMs?: number;
}
export interface ScanResult {
    scanning: boolean;
    devices: DeviceInfo[];
}

export interface ConnectParams {
    deviceId: string;
    /** wait up to this long for the device to be (re)discovered; default 10000 */
    timeoutMs?: number;
}
export interface ConnectResult {
    device: DeviceInfo;
    /** e.g. [["firmware","v3.6.1"],["hub","SPIKE Prime"]] */
    info: [string, string][];
}

export interface CompileAndRunParams {
    /** absolute path of the program to compile */
    file: string;
    /** HubOS slot; overrides a `# LEGO slot:` header only when given */
    slot?: number;
    /** unsaved editor buffers; the bridge reads these instead of disk */
    documents?: OpenDocument[];
}
export interface CompileAndRunResult {
    deviceId: string;
    file: string;
    filename: string;
    slot: number | null;
    /** compiled size in bytes */
    size: number;
}

export interface StartParams {
    slot?: number;
}

/** One HubOS program slot (0..19). */
export interface SlotInfo {
    slot: number;
    /** source file name of the program this bridge uploaded, e.g. "main.py"; null if unknown */
    name: string | null;
    /** uploaded size in bytes; null if unknown */
    size: number | null;
    /** true if this bridge session knows the slot holds a program */
    used: boolean;
}
export interface SlotsListResult {
    slots: SlotInfo[];
}
export interface SlotsMoveParams {
    from: number;
    to: number;
}
/** exactly one of slot / all */
export interface SlotsClearParams {
    slot?: number;
    all?: boolean;
}

/** repl.write / stdin.write: what the user typed plus "\n" (Ctrl-C "\u0003", Ctrl-D "\u0004") */
export interface InputWriteParams {
    text: string;
}

/** LEGO viewer tabs, in upstream order (BlocklypyViewerProvider ViewType, minus "loading"). */
export type ViewerView = 'preview' | 'pseudo' | 'pycode' | 'graph';

export interface ConvertParams {
    /** absolute path of the LEGO project file (.llsp3, .lms, .ev3, …) */
    path: string;
    /** file bytes; when given, the bridge does not read `path` (it still names the file) */
    contentBase64?: string;
}
/** Upstream convertFileToPython() result: what the viewer webview shows per view. */
export interface ConvertResult {
    /** project name(s), e.g. "hello" */
    filename: string;
    /** Python code (webview view "pycode") */
    pycode: string | null;
    /** pseudocode (view "pseudo") */
    pseudo: string | null;
    /** block preview (view "preview"): SVG markup, or a data:image/jpg URL (WeDo 2.0) */
    preview: string | null;
    /** call graph rendered by Graphviz (view "graph"): SVG markup */
    graph: string | null;
    /** views with content, in upstream order; the first one is the initial view */
    views: ViewerView[];
}

export interface AnalyzeImportsParams {
    /** absolute path of the entry .py file */
    file: string;
    /** unsaved editor buffers; absent → the bridge asks fs.read per module */
    documents?: OpenDocument[];
}
export interface AnalyzeImportsResult {
    /** dependency graph rendered by Graphviz (webview `setContent` content); "" if none */
    svg: string;
    /** Graphviz DOT source of the graph; null if none */
    dot: string | null;
    /** entry module ("__main__") and every local module it imports, transitively */
    modules: { name: string; path: string }[];
}

/** plot.get result: the current plot, as DatalogWebview `setHeaders` wants it (`null` cells = missing, upstream NaN). */
export interface PlotGetResult {
    /** "timestamp" first, then the plot columns */
    columns: string[];
    rows: (number | null)[][];
}
export type { PlotExportParams } from './datalog';
export interface PlotExportResult {
    /** the CSV written; null when there is no plot data (upstream "No plot data available.") */
    path: string | null;
}
export type {
    AutodetectResult,
    AutodetectSizing,
    CreateTemplateParams as AutodetectCreateTemplateParams,
    CreateTemplateResult as AutodetectCreateTemplateResult,
    HubTypeInfo,
} from './autodetect';

export interface SettingsUpdateParams {
    settings: Record<string, unknown>;
}

/** One numeric field of the last device notification (upstream filter QuickPick item). */
export interface DeviceNotificationField {
    /** QuickPick separator, e.g. "ImuValues", "Motor[A]" */
    group: string;
    /** payload key, e.g. "yaw" (the QuickPick item's label) */
    key: string;
    /** filter token, e.g. "ImuValues.yaw" (the QuickPick item's description) */
    label: string;
    /** the current filter contains `label` */
    checked: boolean;
}
export interface DeviceNotificationsFieldsResult {
    /** current `device-notification-plot-filter` ("" when unset) */
    filter: string;
    /** empty when no device notification has arrived yet */
    fields: DeviceNotificationField[];
}
export interface DeviceNotificationsSetFilterParams {
    /** comma-separated labels, e.g. "ImuValues.yaw, Motor[A].speed" ("" = none) */
    filter: string;
}

/**
 * Upstream command ids (vscode.commands.executeCommand) that the bridge forwards
 * to the IDE as a `command` notification: upstream id → `command` value.
 */
export const ForwardedCommands: Record<string, string> = {
    'blocklypy-vscode.promptDeviceNotificationPlotFilter': 'promptDeviceNotificationPlotFilter',
};
export interface CommandNotificationParams extends DeviceScoped {
    /** one of the ForwardedCommands values */
    command: string;
}

// ---------------------------------------------------------------- bridge → IDE notification params

export interface DeviceFoundParams extends DeviceScoped {
    deviceId: string;
    device: DeviceInfo;
}
export interface DeviceLostParams extends DeviceScoped {
    deviceId: string;
}
export interface ScanStateParams extends DeviceScoped {
    deviceId: null;
    scanning: boolean;
}
export interface ConnectionStateParams extends DeviceScoped {
    state: ConnectionStateValue;
    device: DeviceInfo | null;
}
export interface OutputParams extends DeviceScoped {
    text: string;
}
export interface ProgramStateParams extends DeviceScoped {
    state: ProgramStateValue;
    /** "repl" for the interactive REPL (repl.open), else "program" */
    mode: ProgramMode;
    /** "error": the program (compile/upload) or the traceback's file, absolute */
    file?: string;
    /** "error" after a hub traceback: 1-based line in `file` */
    line?: number;
    message?: string;
}
/** Values are numbers or null (= missing, upstream NaN; JSON has no NaN). */
export type PlotParams = DeviceScoped &
    (
        | { kind: 'start'; columns: string[]; rows: (number | null)[][] }
        | { kind: 'data'; row: (number | null)[] }
    );
export interface DatalogFileParams extends DeviceScoped {
    /** absolute path of the CSV */
    path: string;
    /** true: rows are still appended while the plot runs; false: the file is complete */
    streaming: boolean;
    /** data rows in the file (header excluded) */
    rows: number;
}
export interface LogParams extends DeviceScoped {
    message: string;
    file?: string;
    line?: number;
}
export interface DiagnosticParams extends DeviceScoped {
    /** null clears all diagnostics; file is absolute, line is 1-based */
    diagnostic: { file: string; line: number; message: string } | null;
}
export interface StatusParams extends DeviceScoped {
    show?: boolean;
    text?: string;
    tooltip?: string;
    message?: string;
}
export interface RefreshParams extends DeviceScoped {
    staleCheck: boolean;
    statusOnly: boolean;
}
export interface ProgressParams extends DeviceScoped {
    progressId: number;
    kind: 'begin' | 'report' | 'end';
    title?: string;
    cancellable?: boolean;
    message?: string;
    /** percent added since the last report */
    increment?: number;
}
export interface CancelProgressParams {
    progressId: number;
}

// ---------------------------------------------------------------- bridge → IDE request params/results

export interface QuickPickParams {
    title?: string;
    placeHolder?: string;
    items: { label: string; description?: string; detail?: string }[];
}
export interface QuickPickResult {
    index: number | null;
}
export interface InputBoxParams {
    title?: string;
    prompt?: string;
    value?: string;
    placeHolder?: string;
    password?: boolean;
}
export interface InputBoxResult {
    value: string | null;
}
export interface MessageParams {
    level: 'info' | 'warn' | 'error';
    message: string;
    modal: boolean;
    items: string[];
}
export interface MessageResult {
    choice: string | null;
}
export interface FsReadParams {
    path: string;
}
export interface FsReadResult {
    /** null: no unsaved buffer for this path (bridge reads disk) */
    text: string | null;
}

// ---------------------------------------------------------------- debugging (debug.*)

export interface DebugFileBreakpoints {
    /** absolute path */
    file: string;
    /** 1-based */
    lines: number[];
}
export interface DebugStartParams {
    file: string;
    documents?: OpenDocument[];
    breakpoints?: DebugFileBreakpoints[];
    stopOnEntry?: boolean;
}
export interface DebugStartResult {
    sessionId: number;
}
export interface DebugBreakpointState {
    line: number;
    verified: boolean;
}
export interface DebugSetBreakpointsParams extends DebugFileBreakpoints {}
export interface DebugSetBreakpointsResult {
    breakpoints: DebugBreakpointState[];
}
export interface DebugSetVariableParams {
    name: string;
    /** Python literal text */
    value: string;
}
export interface DebugVariable {
    name: string;
    /** display text */
    value: string;
    type: string;
    children?: DebugVariable[];
}
export interface DebugSetVariableResult {
    variable: DebugVariable;
}
export type DebugStopReason = 'entry' | 'breakpoint' | 'step' | 'pause' | 'exception';
export type DebugTerminateReason = 'finished' | 'error' | 'stopped' | 'disconnected';
export interface DebugBreakpointLinesParams extends DeviceScoped, DebugFileBreakpoints {}
export interface DebugBreakpointsParams extends DeviceScoped {
    file: string;
    breakpoints: DebugBreakpointState[];
}
export interface DebugStoppedParams extends DeviceScoped {
    sessionId: number;
    reason: DebugStopReason;
    file: string;
    line: number;
    variables: DebugVariable[];
    message?: string;
}
export interface DebugTerminatedParams extends DeviceScoped {
    sessionId: number;
    reason: DebugTerminateReason;
}
