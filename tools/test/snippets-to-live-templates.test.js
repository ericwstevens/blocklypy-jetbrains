'use strict';

const fs = require('fs');
const os = require('os');
const path = require('path');
const { execFileSync, spawnSync } = require('child_process');

const {
    convertBody,
    snippetsToTemplates,
    templatesToXml,
    generate,
    DEFAULT_OUT,
} = require('../snippets-to-live-templates');

const SCRIPT = path.join(__dirname, '..', 'snippets-to-live-templates.js');

describe('convertBody', () => {
    test('choice becomes an enum() variable with the first choice as default', () => {
        const { value, variables } = convertBody('import ${1|PrimeHub,CityHub|}');
        expect(value).toBe('import $VAR1$');
        expect(variables).toEqual([
            {
                name: 'VAR1',
                expression: 'enum("PrimeHub","CityHub")',
                defaultValue: '"PrimeHub"',
                alwaysStopAt: true,
            },
        ]);
    });

    test('repeated tabstops mirror the same variable, declared once', () => {
        const { value, variables } = convertBody('${1:hub} = ${1}()\nprint($1, $2)');
        expect(value).toBe('$VAR1$ = $VAR1$()\nprint($VAR1$, $VAR2$)');
        expect(variables.map((v) => v.name)).toEqual(['VAR1', 'VAR2']);
        expect(variables[0].defaultValue).toBe('"hub"');
        expect(variables[1].defaultValue).toBe('');
    });

    test('$0 becomes $END$', () => {
        expect(convertBody('a\n$0').value).toBe('a\n$END$');
        expect(convertBody('a${0}b').value).toBe('a$END$b');
    });

    test('literal and escaped $ become $$; \\} and \\\\ unescape', () => {
        expect(convertBody('cost \\$5 and $ alone \\} \\\\').value).toBe('cost $$5 and $$ alone } \\');
    });

    test('variables map to IntelliJ expressions or $SELECTION$', () => {
        const warn = jest.fn();
        const { value, variables } = convertBody('$TM_FILENAME_BASE ${CURRENT_YEAR} $TM_SELECTED_TEXT ${FOO:bar}', warn);
        expect(value).toBe('$TM_FILENAME_BASE$ $CURRENT_YEAR$ $SELECTION$ $FOO$');
        expect(variables.find((v) => v.name === 'TM_FILENAME_BASE').expression).toBe('fileNameWithoutExtension()');
        expect(variables.find((v) => v.name === 'CURRENT_YEAR').expression).toBe('date("yyyy")');
        expect(variables.find((v) => v.name === 'FOO')).toMatchObject({ expression: '', defaultValue: '"bar"' });
        expect(warn).toHaveBeenCalledTimes(1);
    });
});

describe('snippetsToTemplates / templatesToXml', () => {
    test('Python context, abbreviation without spaces, non-python skipped', () => {
        const info = jest.fn();
        const templates = snippetsToTemplates(
            {
                py: { scope: 'python', prefix: ['init pybricks', 'pyb'], body: ['x = $1', '$0'], description: 'd' },
                js: { scope: 'javascript', prefix: 'js', body: 'x' },
                noscope: { prefix: 'ns', body: 'y' },
            },
            { info },
        );
        expect(templates.map((t) => t.name)).toEqual(['initpybricks', 'pyb', 'ns']);
        expect(templates[2].description).toBe('noscope');
        expect(info).toHaveBeenCalledWith(expect.stringContaining('skipping "js"'));

        const xml = templatesToXml(templates);
        expect(xml).toContain('<template name="initpybricks" value="x = $VAR1$&#10;$END$" description="d"');
        expect(xml).toContain('toReformat="false" toShortenFQNames="true"');
        expect(xml).toContain('<option name="Python" value="true" />');
        expect(xml.endsWith('</templateSet>\n')).toBe(true);
    });
});

describe('repository output', () => {
    test('committed Pybricks.xml matches the generator (--check semantics)', () => {
        const { xml, templates } = generate();
        expect(fs.readFileSync(DEFAULT_OUT, 'utf8')).toBe(xml);
        const t = templates.find((x) => x.name === 'initpybricks');
        expect(t).toBeDefined();
        expect(xml).toContain(
            'expression="enum(&quot;PrimeHub&quot;,&quot;EssentialHub&quot;,&quot;InventorHub&quot;,&quot;CityHub&quot;,&quot;TechnicHub&quot;)" defaultValue="&quot;PrimeHub&quot;" alwaysStopAt="true"',
        );
        expect(xml).toContain('hub = $VAR1$()&#10;$END$');
    });

    test('--check exits 0 when up to date and 1 when stale', () => {
        execFileSync(process.execPath, [SCRIPT, '--check'], { stdio: 'pipe' });

        const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'lt-'));
        const out = path.join(tmp, 'Pybricks.xml');
        fs.writeFileSync(out, 'stale\n');
        const res = spawnSync(process.execPath, [SCRIPT, '--check', '--out', out], { encoding: 'utf8' });
        expect(res.status).toBe(1);
        expect(res.stderr).toContain('out of date');
        fs.rmSync(tmp, { recursive: true, force: true });
    });
});
