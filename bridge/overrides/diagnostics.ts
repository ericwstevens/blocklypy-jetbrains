// JetBrains port: bridge stand-in for src/extension/diagnostics.ts.
// Python errors become 'diagnostic' bridge events; messages go through the
// vscode shim (bridge/ui.ts handlers → RPC ui.message in Phase 1).
import { bridgeEvents } from '../log';
import { resolveHubFile } from '../traceback';
import { window } from '../vscode-shim';

/** Upstream passes 0-based lines and hub-side names; the event has an absolute path and a 1-based line. */
export function reportPythonError(filename: string, line: number, message: string) {
    if (message === 'SystemExit:') return Promise.resolve();
    bridgeEvents.emit('diagnostic', { filename: resolveHubFile(filename), hubName: filename, line: line + 1, message });
    return Promise.resolve();
}

export function clearPythonErrors() {
    bridgeEvents.emit('diagnostic', undefined);
}

export function showInfo(message: string) {
    void window.showInformationMessage(message);
}
export function showWarning(message: string) {
    void window.showWarningMessage(message);
}
export function showError(message: string) {
    void window.showErrorMessage(message);
}
export async function showInfoAsync(message: string) {
    await window.showInformationMessage(message);
}
export async function showWarningAsync(message: string) {
    await window.showWarningMessage(message);
}
export async function showErrorAsync(message: string) {
    await window.showErrorMessage(message);
}
