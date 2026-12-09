// JetBrains port: entry point of dist/bridge.js (Node sidecar for the IDE plugin).
//
//   node dist/bridge.js --selftest scan [--timeout 15] [--mock] [--no-usb] [--no-ble]
//   node dist/bridge.js --selftest run <file.py> [--name <hub>] [--timeout 60] [--mock]
//   node dist/bridge.js [--mock | --mock=hubos] [--no-usb] [--no-ble]
//       JSON-RPC server on stdin/stdout (docs/rpc-protocol.md); exits within 5 s
//       when stdin closes, on SIGTERM/SIGINT/SIGHUP or when the parent process
//       dies (ppid watchdog; BLOCKLYPY_BRIDGE_NO_WATCHDOG=1 disables it). BLOCKLYPY_BRIDGE_MOCK=1 is the same as --mock,
//       BLOCKLYPY_BRIDGE_MOCK=hubos as --mock=hubos (mock HubOS hub with slots).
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
    return runRpcServer(argv);
}

function runRpcServer(argv: string[]): Promise<number> {
    const { startBridgeServer } = require('./rpc-server') as typeof import('./rpc-server');
    const { loadBridgeLayers } = require('./layers') as typeof import('./layers');
    const env = process.env.BLOCKLYPY_BRIDGE_MOCK ?? '';
    const mock: boolean | 'hubos' =
        argv.includes('--mock=hubos') || /^hubos$/i.test(env)
            ? 'hubos'
            : argv.includes('--mock') || /^(1|true|yes)$/i.test(env);
    const layerOpts = { mock, ble: !argv.includes('--no-ble'), usb: !argv.includes('--no-usb') };
    log('info', `rpc server ${__BRIDGE_VERSION__} on stdio (pid ${process.pid}${mock ? `, mock hub${mock === 'hubos' ? ' (hubos)' : ''}` : ''})`);
    const { installShutdownGuard } = require('./lifecycle') as typeof import('./lifecycle');
    return new Promise<number>((resolve) => {
        const server = startBridgeServer(process.stdin, process.stdout, {
            version: __BRIDGE_VERSION__,
            layers: () => loadBridgeLayers(layerOpts),
            // let queued protocol lines reach the IDE before exiting
            onExit: (code) => process.stdout.write('', () => resolve(code)),
        });
        // stdin EOF/error, SIGTERM/SIGINT/SIGHUP or parent death: exit within 5 s
        const guard = installShutdownGuard({ shutdown: (reason) => server.terminate(reason) });
        server.conn.onClose((reason) => guard.trigger(reason));
    });
}

main(process.argv.slice(2)).then(
    (code) => process.exit(code),
    (err: unknown) => {
        log('error', 'fatal:', err);
        process.exit(1);
    },
);
