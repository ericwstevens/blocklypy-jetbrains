// JetBrains port: bridge stand-in for src/extension.ts (the VS Code entry point).
// Upstream only needs `extensionContext` (extensionUri → bundled assets) from it.
import * as path from 'path';
import { Uri } from '../vscode-shim';

/** Root that holds dist/ and asset/ (repo root in dev, plugin resources when packaged). */
export const bridgeRoot = process.env.BLOCKLYPY_BRIDGE_ROOT ?? path.resolve(__dirname, '..');

const memento = () => {
    const store = new Map<string, unknown>();
    return {
        get: <T>(key: string, def?: T) => (store.has(key) ? (store.get(key) as T) : def),
        update: (key: string, value: unknown) => {
            store.set(key, value);
            return Promise.resolve();
        },
        keys: () => Array.from(store.keys()),
        setKeysForSync: () => {},
    };
};

export const isDevelopmentMode = false;

export const extensionContext = {
    extensionUri: Uri.file(bridgeRoot),
    extensionPath: bridgeRoot,
    subscriptions: [] as { dispose(): unknown }[],
    globalState: memento(),
    workspaceState: memento(),
    asAbsolutePath: (rel: string) => path.join(bridgeRoot, rel),
    extension: { packageJSON: {} },
};

export function activate(): Promise<void> {
    return Promise.resolve();
}
export function deactivate(): Promise<void> {
    return Promise.resolve();
}
