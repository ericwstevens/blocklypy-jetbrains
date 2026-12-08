// JetBrains port: bridge stand-in for src/extension/statusbar.ts → 'status' events.
import { bridgeEvents } from '../log';

export function setStatusBarItem(show: boolean, text?: string, tooltip?: string) {
    bridgeEvents.emit('status', { show, text, tooltip });
}

export function showStatusBarMessage(message: string, _hideAfterTimeout?: number) {
    bridgeEvents.emit('status', { message });
}
