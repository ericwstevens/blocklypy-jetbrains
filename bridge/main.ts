// JetBrains port: entry point of dist/bridge.js (Node sidecar for the IDE plugin).
//
//   node dist/bridge.js --selftest scan [--timeout 15] [--mock] [--no-usb] [--no-ble]
//   node dist/bridge.js --selftest run <file.py> [--name <hub>] [--timeout 60] [--mock]
//   node dist/bridge.js            JSON-RPC server over stdio (Phase 1)
import './stdio-guard';

import { log } from './log';
import { installProcessGuard } from './process-guard';

installProcessGuard();

declare const __BRIDGE_VERSION__: string;

async function main(argv: string[]): Promise<number> {
    const i = argv.indexOf('--selftest');
    if (i >= 0) {
        // lazy require so stdio-guard runs before any upstream module is evaluated
        const { runSelftest } = require('./selftest') as typeof import('./selftest');
        return runSelftest(argv.slice(i + 1));
    }
    if (argv.includes('--version')) {
        process.stderr.write(`blocklypy bridge ${__BRIDGE_VERSION__}\n`);
        return 0;
    }
    process.stderr.write('RPC server: Phase 1\n'); // JSON-RPC over stdio lands in Phase 1
    return 0;
}

main(process.argv.slice(2)).then(
    (code) => process.exit(code),
    (err: unknown) => {
        log('error', 'fatal:', err);
        process.exit(1);
    },
);
