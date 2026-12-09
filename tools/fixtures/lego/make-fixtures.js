#!/usr/bin/env node
// JetBrains port: generates the small synthetic LEGO project fixtures in this folder
// (no LEGO sample files ship with the repo or with the blocklypy package).
//   hello.llsp3 — SPIKE Prime app 3 word-blocks project (manifest.json, icon.svg, scratch.sb3)
//   hello.ev3   — EV3-G desktop project (Program.ev3p block diagram)
// Re-run with: node tools/fixtures/lego/make-fixtures.js
'use strict';
const fs = require('fs');
const path = require('path');
const JSZip = require('jszip');

const OUT = __dirname;
const DATE = new Date('2026-01-01T00:00:00Z'); // reproducible zips

function zipOpts() {
    return { type: 'nodebuffer', compression: 'DEFLATE', platform: 'UNIX' };
}

async function llsp3() {
    const block = (opcode, extra) => ({
        opcode, next: null, parent: null, inputs: {}, fields: {}, shadow: false, topLevel: false, ...extra,
    });
    const blocks = {
        start: block('flipperevents_whenProgramStarts', { next: 'text', topLevel: true, x: 0, y: 0 }),
        text: block('flipperlight_lightDisplayText', {
            parent: 'start', next: 'beep', inputs: { TEXT: [1, [10, 'Hi']] },
        }),
        beep: block('flippersound_beepForTime', {
            parent: 'text', inputs: { NOTE: [1, 'note'], DURATION: [1, [4, '0.2']] },
        }),
        note: block('flippersound_custom-piano', {
            parent: 'beep', shadow: true, fields: { 'field_flippersound_custom-piano': ['60', null] },
        }),
    };
    const project = {
        targets: [
            { isStage: true, name: 'Stage', variables: {}, lists: {}, broadcasts: {}, blocks: {}, comments: {} },
            { isStage: false, name: 'Sprite1', variables: {}, lists: {}, broadcasts: {}, blocks, comments: {} },
        ],
        monitors: [],
        extensions: ['flipperevents', 'flipperlight', 'flippersound'],
        meta: { semver: '3.0.0', vm: '0.2.0', agent: '' },
    };
    const sb3 = new JSZip();
    sb3.file('project.json', JSON.stringify(project), { date: DATE });
    const sb3Buf = await sb3.generateAsync(zipOpts());

    const manifest = {
        type: 'word-blocks', appType: 'llsp3', autoDelete: false, id: 'fixture-hello',
        name: 'hello', slotIndex: 0, workspaceX: 0, workspaceY: 0, zoomLevel: 0.5,
        hardware: { python: { type: 'flipper' }, 'word-blocks': { type: 'flipper' } },
        state: { hasMonitors: false, canvasDrawerOpen: false, playMode: 'download' },
        extraFiles: [], size: sb3Buf.length,
        created: DATE.toISOString(), lastsaved: DATE.toISOString(), version: 108,
    };
    const icon =
        '<svg xmlns="http://www.w3.org/2000/svg" width="120" height="60" viewBox="0 0 120 60">' +
        '<rect x="2" y="2" width="116" height="56" rx="8" fill="#ffd700" stroke="#333"/>' +
        '<text x="60" y="36" font-size="16" text-anchor="middle">when started</text></svg>';
    const z = new JSZip();
    z.file('manifest.json', JSON.stringify(manifest), { date: DATE });
    z.file('icon.svg', icon, { date: DATE });
    z.file('scratch.sb3', sb3Buf, { date: DATE });
    fs.writeFileSync(path.join(OUT, 'hello.llsp3'), await z.generateAsync(zipOpts()));
}

async function ev3() {
    const SEQ = 'NationalInstruments:SourceModel:DataTypes:X3SequenceWireDataType';
    const program = `<?xml version="1.0" encoding="utf-8"?>
<SourceFile Version="1.0.2.10" xmlns="http://www.ni.com/SourceModel.xsd">
    <Namespace Name="Project">
        <VirtualInstrument IsTopLevel="false" Version="1.0.2.0" OverridingModelDefinitionType="X3VIDocument" xmlns="http://www.ni.com/VirtualInstrument.xsd">
            <BlockDiagram Name="__RootDiagram__">
                <StartBlock Id="n0" Bounds="0 0 70 91" Target="X3\\.Lib:StartBlockTest">
                    <Terminal Id="SequenceOut" Direction="Output" DataType="${SEQ}" Wire="w0" Hotspot="1 0.5" Bounds="52 0 18 91" />
                </StartBlock>
                <ConfigurableMethodCall Id="n1" Bounds="105 0 133 127" Target="DisplayString\\.vix">
                    <ConfigurableMethodTerminal ConfiguredValue="True">
                        <Terminal Id="Clear\\ Screen" Direction="Input" DataType="Boolean" Hotspot="0.5 1" Bounds="0 0 0 0" />
                    </ConfigurableMethodTerminal>
                    <ConfigurableMethodTerminal ConfiguredValue="Hi">
                        <Terminal Id="Text" Direction="Input" DataType="String" Hotspot="0.5 1" Bounds="0 0 0 0" />
                    </ConfigurableMethodTerminal>
                    <ConfigurableMethodTerminal ConfiguredValue="0">
                        <Terminal Id="X" Direction="Input" DataType="Single" Hotspot="0.5 1" Bounds="0 0 0 0" />
                    </ConfigurableMethodTerminal>
                    <ConfigurableMethodTerminal ConfiguredValue="0">
                        <Terminal Id="Y" Direction="Input" DataType="Single" Hotspot="0.5 1" Bounds="0 0 0 0" />
                    </ConfigurableMethodTerminal>
                    <ConfigurableMethodTerminal ConfiguredValue="0">
                        <Terminal Id="Color" Direction="Input" DataType="Boolean" Hotspot="0.5 1" Bounds="0 0 0 0" />
                    </ConfigurableMethodTerminal>
                    <ConfigurableMethodTerminal ConfiguredValue="2">
                        <Terminal Id="Font" Direction="Input" DataType="Int32" Hotspot="0.5 1" Bounds="0 0 0 0" />
                    </ConfigurableMethodTerminal>
                    <Terminal Id="SequenceIn" Direction="Input" DataType="${SEQ}" Wire="w0" Hotspot="0 0.5" Bounds="0 0 0 0" />
                    <Terminal Id="SequenceOut" Direction="Output" DataType="${SEQ}" Wire="w1" Hotspot="1 0.5" Bounds="0 0 0 0" />
                </ConfigurableMethodCall>
                <ConfigurableMethodCall Id="n2" Bounds="270 0 133 127" Target="PlayNote\\.vix">
                    <ConfigurableMethodTerminal ConfiguredValue="C4">
                        <Terminal Id="Note" Direction="Input" DataType="Single" Hotspot="0.5 1" Bounds="0 0 0 0" />
                    </ConfigurableMethodTerminal>
                    <ConfigurableMethodTerminal ConfiguredValue="0.2">
                        <Terminal Id="Duration" Direction="Input" DataType="Single" Hotspot="0.5 1" Bounds="0 0 0 0" />
                    </ConfigurableMethodTerminal>
                    <ConfigurableMethodTerminal ConfiguredValue="100">
                        <Terminal Id="Volume" Direction="Input" DataType="Single" Hotspot="0.5 1" Bounds="0 0 0 0" />
                    </ConfigurableMethodTerminal>
                    <ConfigurableMethodTerminal ConfiguredValue="0">
                        <Terminal Id="Play\\ Type" Direction="Input" DataType="Int32" Hotspot="0.5 1" Bounds="0 0 0 0" />
                    </ConfigurableMethodTerminal>
                    <Terminal Id="SequenceIn" Direction="Input" DataType="${SEQ}" Wire="w1" Hotspot="0 0.5" Bounds="0 0 0 0" />
                    <Terminal Id="SequenceOut" Direction="Output" DataType="${SEQ}" Hotspot="1 0.5" Bounds="0 0 0 0" />
                </ConfigurableMethodCall>
                <Wire Id="w0" Joints="N(n0:SequenceOut) N(n1:SequenceIn)" />
                <Wire Id="w1" Joints="N(n1:SequenceOut) N(n2:SequenceIn)" />
            </BlockDiagram>
        </VirtualInstrument>
    </Namespace>
</SourceFile>
`;
    const z = new JSZip();
    z.file('Program.ev3p', program, { date: DATE });
    z.file('___ProjectDescription', 'Fixture: display "Hi" and beep', { date: DATE });
    fs.writeFileSync(path.join(OUT, 'hello.ev3'), await z.generateAsync(zipOpts()));
}

Promise.all([llsp3(), ev3()]).then(
    () => console.log(`wrote ${OUT}/hello.llsp3 and ${OUT}/hello.ev3`),
    (e) => {
        console.error(e);
        process.exit(1);
    },
);
