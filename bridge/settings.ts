// JetBrains port: in-memory settings map behind vscode.workspace.getConfiguration.
// Seeded at build time from package.json contributes.configuration defaults
// (see webpack.bridge.js). Phase 1 `settings.update` writes here.

declare const __BRIDGE_CONFIG_DEFAULTS__: Record<string, unknown>;

const defaults: Record<string, unknown> =
    typeof __BRIDGE_CONFIG_DEFAULTS__ !== 'undefined' ? __BRIDGE_CONFIG_DEFAULTS__ : {};

const values = new Map<string, unknown>();
for (const [k, v] of Object.entries(defaults)) values.set(k, structuredClone(v));

type Listener = (fullKey: string) => void;
const listeners = new Set<Listener>();

export const settings = {
    get(fullKey: string): unknown {
        return values.get(fullKey);
    },
    has(fullKey: string): boolean {
        return values.has(fullKey);
    },
    getDefault(fullKey: string): unknown {
        return defaults[fullKey];
    },
    set(fullKey: string, value: unknown) {
        if (value === undefined) values.delete(fullKey);
        else values.set(fullKey, value);
        listeners.forEach((l) => l(fullKey));
    },
    entries(): [string, unknown][] {
        return Array.from(values.entries());
    },
    onChange(listener: Listener): () => void {
        listeners.add(listener);
        return () => listeners.delete(listener);
    },
};
