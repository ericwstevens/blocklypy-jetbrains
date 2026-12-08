// JetBrains port: bridge stand-in for src/extension/commands.ts.
// Shared code only passes Commands.* ids to vscode.commands.executeCommand
// (a no-op in the shim), so a proxy that yields the qualified id is enough.
import { EXTENSION_KEY } from '../../src/const';

export const Commands = new Proxy({} as Record<string, string>, {
    get: (_t, key) => `${EXTENSION_KEY}.${String(key)}`,
});

export const CommandMetaData: unknown[] = [];

export function registerCommands() {}
