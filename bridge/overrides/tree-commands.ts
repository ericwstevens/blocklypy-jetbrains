// JetBrains port: bridge stand-in for src/extension/tree-commands.ts.
// The devices tree lives in the IDE; refreshes become 'refresh' events.
import { bridgeEvents } from '../log';

export function RefreshTree(doCheckForStaleDevices: boolean = false, statusOnly?: boolean) {
    bridgeEvents.emit('refresh', { doCheckForStaleDevices, statusOnly: !!statusOnly });
}

export function registerCommandsTree() {}
