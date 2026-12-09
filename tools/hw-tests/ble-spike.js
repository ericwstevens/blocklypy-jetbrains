#!/usr/bin/env node
// JetBrains port, Phase 0 BLE permission spike.
// Scans with @stoprocent/noble for LEGO hubs (Pybricks or HubOS) and prints
// one JSON line per event to stdout. Usage: node tools/hw-tests/ble-spike.js [seconds] [--all]
// --all also lists every named BLE device (to debug a hub that isn't recognised).
'use strict';
const path = require('path');
const repoRoot = path.resolve(__dirname, '..', '..');

// The repo's noble patch points node-gyp-build at the webpack dist folder;
// redirect it to the repo's own prebuilds/ so this runs from node_modules.
const ngbPath = require.resolve('node-gyp-build', {
    paths: [path.join(repoRoot, 'node_modules/@stoprocent/noble')],
});
require(ngbPath);
const nobleBinary = path.join(repoRoot, 'prebuilds', `${process.platform}-x64+arm64`, '@stoprocent+noble.node');
require.cache[ngbPath].exports = () => require(nobleBinary);

const seconds = Number(process.argv[2] || 15);
const showAll = process.argv.includes('--all');
const emit = (o) => console.log(JSON.stringify({ t: Date.now(), ...o }));
const PYBRICKS = 'c5f50001828046da89f46d8051307599';
const SPIKE16 = 'fd02';
const PNP16 = '2a50';

const noble = require(path.join(repoRoot, 'node_modules/@stoprocent/noble')).withBindings('default');
emit({ ev: 'start', pid: process.pid, ppid: process.ppid, node: process.version, seconds });
const seen = new Map();
noble.on('stateChange', (state) => {
    emit({ ev: 'state', state });
    if (state === 'poweredOn') noble.startScanning([], true);
});
noble.on('discover', (p) => {
    const a = p.advertisement;
    if (!a.localName) return;
    const uuids = a.serviceUuids || [];
    const sd = (a.serviceData || []).map((s) => s.uuid);
    const kind = uuids.includes(PYBRICKS) || sd.includes(PNP16) ? 'pybricks'
        : uuids.includes(SPIKE16) ? 'hubos' : null;
    if ((!kind && !showAll) || seen.has(p.id)) return;
    seen.set(p.id, true);
    emit({
        ev: kind ? 'hub' : 'device', kind, name: a.localName, id: p.id, address: p.address, rssi: p.rssi,
        serviceUuids: uuids, serviceData: (a.serviceData || []).map((s) => ({ uuid: s.uuid, data: s.data.toString('hex') })),
        manufacturerData: a.manufacturerData ? a.manufacturerData.toString('hex') : null,
    });
});
setTimeout(() => {
    emit({ ev: 'done', devices: seen.size, finalState: noble.state });
    try { noble.stopScanning(); } catch {}
    process.exit(seen.size ? 0 : 2);
}, seconds * 1000);
