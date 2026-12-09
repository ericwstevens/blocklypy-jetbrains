// JetBrains port: bridge stand-in for src/extension/commands.ts.
// Shared code only passes Commands.* ids to vscode.commands.executeCommand, so a
// proxy that yields the qualified id is enough. Upstream ids are the enum member
// name in lowerCamelCase (`PromptDeviceNotificationPlotFilter` →
// `blocklypy-vscode.promptDeviceNotificationPlotFilter`); the shim forwards the
// ids in ForwardedCommands (bridge/rpc-protocol.ts) to the IDE and ignores the
// rest, so only those must match upstream exactly (checked in
// bridge/test/rpc-device-notifications.test.ts).
import { EXTENSION_KEY } from '../../src/const';

export const Commands = new Proxy({} as Record<string, string>, {
    get: (_t, key) => {
        const name = String(key);
        return `${EXTENSION_KEY}.${name.charAt(0).toLowerCase()}${name.slice(1)}`;
    },
});

export const CommandMetaData: unknown[] = [];

export function registerCommands() {}
