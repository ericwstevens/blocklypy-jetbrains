'use strict';

const {
    packageNameFromPath,
    packageDirFromPath,
    prebuildOwner,
    licenseOf,
    isAllowedLicense,
    repositoryUrl,
    normalizeText,
    fenceFor,
    groupByLicenseText,
    licenseCounts,
    reviewItems,
    render,
} = require('../third-party-notices');

const pkg = (name, version, license, text, extra = {}) => ({
    name,
    version,
    license,
    repository: `https://github.com/example/${name.replace(/^@.*\//, '')}`,
    licenseText: text,
    noticeText: '',
    shippedIn: ['bridge'],
    ...extra,
});

describe('package paths', () => {
    test('plain and scoped packages, nested node_modules wins', () => {
        expect(packageNameFromPath('/r/node_modules/lodash/lodash.js')).toBe('lodash');
        expect(packageNameFromPath('/r/node_modules/@lezer/lr/dist/index.js')).toBe('@lezer/lr');
        expect(packageNameFromPath('/r/node_modules/serialport/node_modules/debug/src/index.js')).toBe('debug');
        expect(packageNameFromPath('C:\\r\\node_modules\\@a\\b\\x.js')).toBe('@a/b');
        expect(packageNameFromPath('/r/src/extension.ts')).toBeNull();
        expect(packageDirFromPath('/r/node_modules/a/node_modules/@s/b/lib/x.js')).toBe(
            ['', 'r', 'node_modules', 'a', 'node_modules', '@s', 'b'].join(require('path').sep),
        );
    });

    test('prebuild files map to their packages', () => {
        expect(prebuildOwner('linux-x64/@stoprocent+noble.glibc.node')).toBe('@stoprocent/noble');
        expect(prebuildOwner('linux-arm/@stoprocent+bluetooth-hci-socket.armv7.node')).toBe(
            '@stoprocent/bluetooth-hci-socket',
        );
        expect(prebuildOwner('darwin-x64+arm64/@stoprocent+noble.node')).toBe('@stoprocent/noble');
        expect(prebuildOwner('win32-x64/node.napi.node')).toBe('@serialport/bindings-cpp');
        expect(prebuildOwner('usb/prebuilds/linux-x64/node.napi.musl.node')).toBe('usb');
        expect(prebuildOwner('README.md')).toBeNull();
    });
});

describe('licenses', () => {
    test('licenseOf reads string, object and legacy array forms', () => {
        expect(licenseOf({ license: 'MIT' })).toBe('MIT');
        expect(licenseOf({ license: { type: 'ISC' } })).toBe('ISC');
        expect(licenseOf({ licenses: [{ type: 'MIT' }, { type: 'Apache-2.0' }] })).toBe('(MIT OR Apache-2.0)');
        expect(licenseOf({})).toBe('UNKNOWN');
    });

    test.each([
        ['MIT', true],
        ['Apache-2.0', true],
        ['(MIT OR GPL-3.0-or-later)', true],
        ['(MIT AND Zlib)', false],
        ['MIT AND BSD-3-Clause', true],
        ['EPL-1.0', false],
        ['GPL-2.0 WITH Classpath-exception-2.0', false],
        ['UNKNOWN', false],
        ['(MIT', false],
        ['', false],
    ])('isAllowedLicense(%p) is %p', (expr, ok) => {
        expect(isAllowedLicense(expr)).toBe(ok);
    });
});

describe('repositoryUrl', () => {
    test.each([
        ['git+https://github.com/a/b.git', 'https://github.com/a/b'],
        ['git://github.com/a/b.git', 'https://github.com/a/b'],
        ['git@github.com:a/b.git', 'https://github.com/a/b'],
        ['a/b', 'https://github.com/a/b'],
        ['gitlab:a/b', 'https://gitlab.com/a/b'],
        [{ type: 'git', url: 'https://github.com/a/b.git', directory: 'packages/c' }, 'https://github.com/a/b/tree/HEAD/packages/c'],
        [undefined, ''],
    ])('%p', (input, expected) => {
        expect(repositoryUrl(input)).toBe(expected);
    });
});

describe('text helpers', () => {
    test('normalizeText strips BOM, CRLF, trailing spaces and outer blank lines', () => {
        expect(normalizeText('\uFEFF\n\nMIT  \r\nline\t\r\n\n')).toBe('MIT\nline');
    });

    test('fenceFor outgrows backtick runs in the text', () => {
        expect(fenceFor('plain')).toBe('```');
        expect(fenceFor('has ```` inside')).toBe('`````');
    });
});

describe('grouping and rendering', () => {
    const packages = [
        pkg('b', '1.0.0', 'MIT', 'MIT text A'),
        pkg('a', '2.0.0', 'MIT', 'MIT text A'),
        pkg('c', '1.0.0', 'ISC', 'ISC text'),
        pkg('z', '0.1.0', '(MIT AND Zlib)', 'zlib-ish', { shippedIn: ['embedded in blocklypy'] }),
        pkg('nofile', '1.0.0', 'MIT', ''),
    ];
    const components = [
        { name: 'Graphviz', license: 'EPL-1.0', url: 'https://graphviz.org/license/', note: 'Inlined.', embeddedIn: 'g@1' },
    ];

    test('identical texts are grouped, sorted by license then package', () => {
        const groups = groupByLicenseText(packages);
        expect(groups.map((g) => [g.license, g.packages.map((p) => p.name)])).toEqual([
            ['(MIT AND Zlib)', ['z']],
            ['ISC', ['c']],
            ['MIT', ['a', 'b']],
        ]);
    });

    test('licenseCounts sorts by count then name', () => {
        expect(licenseCounts(packages)).toEqual([
            ['MIT', 3],
            ['(MIT AND Zlib)', 1],
            ['ISC', 1],
        ]);
    });

    test('reviewItems flags non-allowed licenses, missing texts and components', () => {
        const items = reviewItems(packages, components);
        expect(items).toHaveLength(3);
        expect(items[0]).toContain('`z@0.1.0`: license `(MIT AND Zlib)`');
        expect(items[1]).toContain('`nofile@1.0.0`: no license file');
        expect(items[2]).toContain('Graphviz: license `EPL-1.0`');
    });

    test('render is deterministic regardless of input order', () => {
        const a = render({ packages, components });
        const b = render({ packages: packages.slice().reverse(), components });
        expect(a).toBe(b);
        expect(a.indexOf('## Needs review')).toBeLessThan(a.indexOf('## Packages'));
        expect(a).toContain('| a | 2.0.0 | MIT | bridge | <https://github.com/example/a> |');
        expect(a).toContain('### MIT: `a@2.0.0`, `b@1.0.0`');
        expect(a.endsWith('\n')).toBe(true);
        expect(a.endsWith('\n\n')).toBe(false);
    });

    test('render escapes pipes in table cells', () => {
        const md = render({ packages: [pkg('p', '1', 'MIT OR ISC', 'x', { shippedIn: ['a|b'] })], components: [] });
        expect(md).toContain('| a\\|b |');
    });
});
