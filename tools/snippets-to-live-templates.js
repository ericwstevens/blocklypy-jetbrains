#!/usr/bin/env node
/**
 * Converts VS Code snippet files (snippets/*.json) into an IntelliJ Live
 * Templates file (jetbrains/src/main/resources/liveTemplates/Pybricks.xml).
 *
 * Usage:
 *   node tools/snippets-to-live-templates.js            # write the XML
 *   node tools/snippets-to-live-templates.js --check    # exit 1 if the XML on disk is stale
 *   Options: --snippets <dir>  --out <file>
 *
 * Dependency-free. The pure functions are exported for tests.
 */
'use strict';

const fs = require('fs');
const path = require('path');

const ROOT = path.resolve(__dirname, '..');
const DEFAULT_SNIPPETS_DIR = path.join(ROOT, 'snippets');
const DEFAULT_OUT = path.join(ROOT, 'jetbrains', 'src', 'main', 'resources', 'liveTemplates', 'Pybricks.xml');
const GROUP = 'Pybricks';

/** VS Code variable -> IntelliJ expression. Entries mapped to null use $SELECTION$. */
const VARIABLE_MAP = {
    TM_SELECTED_TEXT: null,
    SELECTION: null,
    TM_FILENAME: 'fileName()',
    TM_FILENAME_BASE: 'fileNameWithoutExtension()',
    TM_FILEPATH: 'filePath()',
    TM_LINE_NUMBER: 'lineNumber()',
    CLIPBOARD: 'clipboard()',
    CURRENT_YEAR: 'date("yyyy")',
    CURRENT_YEAR_SHORT: 'date("yy")',
    CURRENT_MONTH: 'date("MM")',
    CURRENT_MONTH_NAME: 'date("MMMM")',
    CURRENT_MONTH_NAME_SHORT: 'date("MMM")',
    CURRENT_DATE: 'date("dd")',
    CURRENT_DAY_NAME: 'date("EEEE")',
    CURRENT_DAY_NAME_SHORT: 'date("EEE")',
    CURRENT_HOUR: 'date("HH")',
    CURRENT_MINUTE: 'date("mm")',
    CURRENT_SECOND: 'date("ss")',
    LINE_COMMENT: 'lineCommentStart()',
    BLOCK_COMMENT_START: 'blockCommentStart()',
    BLOCK_COMMENT_END: 'blockCommentEnd()',
};

// ---------------------------------------------------------------------------
// Parser: VS Code snippet body -> node list
//   { type: 'text', value }
//   { type: 'tabstop', index, children?: Node[], choices?: string[] }
//   { type: 'variable', name, children?: Node[], transform?: boolean }
// ---------------------------------------------------------------------------

/**
 * Parses a VS Code snippet body string.
 * @param {string} src
 * @returns {Array<object>}
 */
function parseSnippetBody(src) {
    let pos = 0;

    function pushText(nodes, s) {
        const last = nodes[nodes.length - 1];
        if (last && last.type === 'text') last.value += s;
        else nodes.push({ type: 'text', value: s });
    }

    // Parses until end of input, or an unescaped '}' when inPlaceholder.
    function parseNodes(inPlaceholder) {
        const nodes = [];
        while (pos < src.length) {
            const ch = src[pos];
            if (ch === '\\') {
                const next = src[pos + 1];
                if (next === '$' || next === '}' || next === '\\') {
                    pushText(nodes, next);
                    pos += 2;
                } else {
                    pushText(nodes, ch);
                    pos += 1;
                }
                continue;
            }
            if (inPlaceholder && ch === '}') {
                return nodes;
            }
            if (ch === '$') {
                const node = parseDollar();
                if (node) nodes.push(node);
                else {
                    pushText(nodes, '$');
                    pos += 1;
                }
                continue;
            }
            pushText(nodes, ch);
            pos += 1;
        }
        return nodes;
    }

    // At a '$'. Returns a node and advances, or returns null without advancing.
    function parseDollar() {
        const start = pos;
        const rest = src.slice(pos + 1);
        let m = /^\d+/.exec(rest);
        if (m) {
            pos += 1 + m[0].length;
            return { type: 'tabstop', index: Number(m[0]) };
        }
        m = /^[_a-zA-Z][_a-zA-Z0-9]*/.exec(rest);
        if (m) {
            pos += 1 + m[0].length;
            return { type: 'variable', name: m[0] };
        }
        if (rest[0] !== '{') return null;

        // ${...}
        pos += 2;
        m = /^\d+/.exec(src.slice(pos));
        if (m) {
            const index = Number(m[0]);
            pos += m[0].length;
            const c = src[pos];
            if (c === '}') {
                pos += 1;
                return { type: 'tabstop', index };
            }
            if (c === ':') {
                pos += 1;
                const children = parseNodes(true);
                if (src[pos] !== '}') return fail(start);
                pos += 1;
                return { type: 'tabstop', index, children };
            }
            if (c === '|') {
                pos += 1;
                const choices = parseChoices();
                if (!choices) return fail(start);
                return { type: 'tabstop', index, choices };
            }
            return fail(start);
        }
        m = /^[_a-zA-Z][_a-zA-Z0-9]*/.exec(src.slice(pos));
        if (m) {
            const name = m[0];
            pos += name.length;
            const c = src[pos];
            if (c === '}') {
                pos += 1;
                return { type: 'variable', name };
            }
            if (c === ':') {
                pos += 1;
                const children = parseNodes(true);
                if (src[pos] !== '}') return fail(start);
                pos += 1;
                return { type: 'variable', name, children };
            }
            if (c === '/') {
                // ${VAR/regex/format/options}: transforms are not supported; skip to the closing '}'.
                let depth = 0;
                while (pos < src.length) {
                    const d = src[pos];
                    if (d === '\\') {
                        pos += 2;
                        continue;
                    }
                    if (d === '{') depth += 1;
                    if (d === '}') {
                        if (depth === 0) break;
                        depth -= 1;
                    }
                    pos += 1;
                }
                if (src[pos] !== '}') return fail(start);
                pos += 1;
                return { type: 'variable', name, transform: true };
            }
        }
        return fail(start);
    }

    function fail(start) {
        pos = start;
        return null;
    }

    // After '${n|'. Reads "a,b,c|}" with \, \| \\ escapes.
    function parseChoices() {
        const choices = [];
        let cur = '';
        while (pos < src.length) {
            const ch = src[pos];
            if (ch === '\\' && pos + 1 < src.length && ',|\\$}'.includes(src[pos + 1])) {
                cur += src[pos + 1];
                pos += 2;
                continue;
            }
            if (ch === ',') {
                choices.push(cur);
                cur = '';
                pos += 1;
                continue;
            }
            if (ch === '|' && src[pos + 1] === '}') {
                choices.push(cur);
                pos += 2;
                return choices;
            }
            cur += ch;
            pos += 1;
        }
        return null;
    }

    return parseNodes(false);
}

// ---------------------------------------------------------------------------
// Rendering: nodes -> IntelliJ template value + variables
// ---------------------------------------------------------------------------

/** Plain text of nodes (nested placeholders flattened to their default text). */
function flattenText(nodes) {
    return (nodes || [])
        .map((n) => {
            if (n.type === 'text') return n.value;
            if (n.type === 'tabstop') return n.choices ? n.choices[0] || '' : flattenText(n.children);
            if (n.type === 'variable') return n.children ? flattenText(n.children) : '';
            return '';
        })
        .join('');
}

/** IntelliJ expression string literal. */
function exprString(s) {
    return '"' + s.replace(/\\/g, '\\\\').replace(/"/g, '\\"') + '"';
}

/**
 * Converts a snippet body to an IntelliJ template value and variable list.
 * @param {string} body
 * @param {(msg: string) => void} [warn]
 * @returns {{ value: string, variables: Array<{name: string, expression: string, defaultValue: string, alwaysStopAt: boolean}> }}
 */
function convertBody(body, warn = () => {}) {
    const nodes = parseSnippetBody(body);
    const tabstops = new Map(); // index -> { expression, defaultValue }
    const namedVars = new Map(); // name -> variable (in first-seen order)
    let out = '';

    function noteTabstop(node) {
        let entry = tabstops.get(node.index);
        if (!entry) {
            entry = { expression: '', defaultValue: '' };
            tabstops.set(node.index, entry);
        }
        if (node.choices && !entry.expression && !entry.defaultValue) {
            entry.expression = 'enum(' + node.choices.map(exprString).join(',') + ')';
            entry.defaultValue = exprString(node.choices[0] || '');
        } else if (node.children && !entry.expression && !entry.defaultValue) {
            const text = flattenText(node.children);
            if (text) entry.defaultValue = exprString(text);
        }
    }

    function render(list) {
        for (const node of list) {
            if (node.type === 'text') {
                out += node.value.replace(/\$/g, '$$$$');
            } else if (node.type === 'tabstop') {
                if (node.index === 0) {
                    if (node.children || node.choices) out += flattenText([node]).replace(/\$/g, '$$$$');
                    out += '$END$';
                } else {
                    noteTabstop(node);
                    out += '$VAR' + node.index + '$';
                }
            } else if (node.type === 'variable') {
                if (node.transform) warn(`variable transform on ${node.name} is not supported; ignored`);
                if (Object.prototype.hasOwnProperty.call(VARIABLE_MAP, node.name)) {
                    const expr = VARIABLE_MAP[node.name];
                    if (expr === null) {
                        out += '$SELECTION$';
                    } else {
                        if (!namedVars.has(node.name)) {
                            const def = node.children ? flattenText(node.children) : '';
                            namedVars.set(node.name, {
                                name: node.name,
                                expression: expr,
                                defaultValue: def ? exprString(def) : '',
                                alwaysStopAt: false,
                            });
                        }
                        out += '$' + node.name + '$';
                    }
                } else {
                    warn(`unknown snippet variable ${node.name}; emitted as an editable variable`);
                    if (!namedVars.has(node.name)) {
                        const def = node.children ? flattenText(node.children) : node.name;
                        namedVars.set(node.name, {
                            name: node.name,
                            expression: '',
                            defaultValue: exprString(def),
                            alwaysStopAt: true,
                        });
                    }
                    out += '$' + node.name + '$';
                }
            }
        }
    }

    render(nodes);

    const variables = [...tabstops.keys()]
        .sort((a, b) => a - b)
        .map((i) => ({ name: 'VAR' + i, ...tabstops.get(i), alwaysStopAt: true }));
    variables.push(...namedVars.values());
    return { value: out, variables };
}

// ---------------------------------------------------------------------------
// Snippets -> templates -> XML
// ---------------------------------------------------------------------------

function isPythonScope(scope) {
    if (scope === undefined || scope === null || String(scope).trim() === '') return true;
    return String(scope)
        .split(',')
        .map((s) => s.trim().toLowerCase())
        .includes('python');
}

function toAbbreviation(prefix) {
    return String(prefix).replace(/\s+/g, '');
}

/**
 * Converts a parsed snippet file object to template descriptors.
 * @param {Record<string, any>} snippets
 * @param {{ warn?: (m: string) => void, info?: (m: string) => void, source?: string }} [opts]
 */
function snippetsToTemplates(snippets, opts = {}) {
    const warn = opts.warn || (() => {});
    const info = opts.info || (() => {});
    const src = opts.source ? `${opts.source}: ` : '';
    const templates = [];
    for (const [key, snip] of Object.entries(snippets)) {
        if (!snip || typeof snip !== 'object') continue;
        if (!isPythonScope(snip.scope)) {
            info(`${src}skipping "${key}" (scope "${snip.scope}" is not python)`);
            continue;
        }
        const body = Array.isArray(snip.body) ? snip.body.join('\n') : String(snip.body ?? '');
        const prefixes = Array.isArray(snip.prefix) ? snip.prefix : [snip.prefix ?? key];
        const description = snip.description || snip.name || key;
        const { value, variables } = convertBody(body, (m) => warn(`${src}"${key}": ${m}`));
        for (const p of prefixes) {
            const name = toAbbreviation(p);
            if (!name) {
                warn(`${src}"${key}": empty prefix skipped`);
                continue;
            }
            templates.push({ name, value, description, variables, source: key });
        }
    }
    return templates;
}

function xmlAttr(s) {
    return String(s)
        .replace(/&/g, '&amp;')
        .replace(/</g, '&lt;')
        .replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;')
        .replace(/\r/g, '&#13;')
        .replace(/\n/g, '&#10;')
        .replace(/\t/g, '&#9;');
}

/** Renders template descriptors to the Live Templates XML document. */
function templatesToXml(templates, group = GROUP) {
    const lines = [];
    lines.push('<?xml version="1.0" encoding="UTF-8"?>');
    lines.push('<!-- GENERATED FILE: do not edit by hand.');
    lines.push('     Generated by tools/snippets-to-live-templates.js from snippets/*.json.');
    lines.push('     Regenerate with: npm run templates:snippets -->');
    lines.push(`<templateSet group="${xmlAttr(group)}">`);
    for (const t of templates) {
        lines.push(
            `  <template name="${xmlAttr(t.name)}" value="${xmlAttr(t.value)}" description="${xmlAttr(
                t.description,
            )}" toReformat="false" toShortenFQNames="true">`,
        );
        for (const v of t.variables) {
            lines.push(
                `    <variable name="${xmlAttr(v.name)}" expression="${xmlAttr(v.expression)}" defaultValue="${xmlAttr(
                    v.defaultValue,
                )}" alwaysStopAt="${v.alwaysStopAt ? 'true' : 'false'}" />`,
            );
        }
        lines.push('    <context>');
        lines.push('      <option name="Python" value="true" />');
        lines.push('    </context>');
        lines.push('  </template>');
    }
    lines.push('</templateSet>');
    return lines.join('\n') + '\n';
}

/**
 * Reads every *.json in snippetsDir (sorted) and returns the XML and templates.
 * @param {string} [snippetsDir]
 * @param {{ warn?: (m: string) => void, info?: (m: string) => void }} [opts]
 */
function generate(snippetsDir = DEFAULT_SNIPPETS_DIR, opts = {}) {
    const warn = opts.warn || (() => {});
    const files = fs
        .readdirSync(snippetsDir)
        .filter((f) => f.endsWith('.json'))
        .sort();
    const templates = [];
    const seen = new Set();
    for (const f of files) {
        const json = JSON.parse(fs.readFileSync(path.join(snippetsDir, f), 'utf8'));
        for (const t of snippetsToTemplates(json, { ...opts, source: f })) {
            if (seen.has(t.name)) {
                warn(`${f}: duplicate abbreviation "${t.name}" (from "${t.source}") skipped`);
                continue;
            }
            seen.add(t.name);
            templates.push(t);
        }
    }
    return { xml: templatesToXml(templates), templates };
}

function main(argv = process.argv.slice(2)) {
    let check = false;
    let snippetsDir = DEFAULT_SNIPPETS_DIR;
    let out = DEFAULT_OUT;
    for (let i = 0; i < argv.length; i++) {
        const a = argv[i];
        if (a === '--check') check = true;
        else if (a === '--snippets') snippetsDir = path.resolve(argv[++i]);
        else if (a === '--out') out = path.resolve(argv[++i]);
        else {
            console.error(`Unknown argument: ${a}`);
            return 2;
        }
    }
    const opts = {
        warn: (m) => console.warn(`warning: ${m}`),
        info: (m) => console.log(m),
    };
    const { xml, templates } = generate(snippetsDir, opts);
    const rel = path.relative(process.cwd(), out) || out;
    if (check) {
        const current = fs.existsSync(out) ? fs.readFileSync(out, 'utf8') : null;
        if (current !== xml) {
            console.error(`${rel} is out of date with snippets/. Run: npm run templates:snippets`);
            return 1;
        }
        console.log(`${rel} is up to date (${templates.length} template(s)).`);
        return 0;
    }
    fs.mkdirSync(path.dirname(out), { recursive: true });
    fs.writeFileSync(out, xml);
    for (const t of templates) {
        console.log(`${t.name}: ${t.description} (${t.variables.length} variable(s)) <- "${t.source}"`);
    }
    console.log(`Wrote ${templates.length} template(s) to ${rel}`);
    return 0;
}

module.exports = {
    parseSnippetBody,
    convertBody,
    snippetsToTemplates,
    templatesToXml,
    generate,
    main,
    isPythonScope,
    toAbbreviation,
    DEFAULT_OUT,
    DEFAULT_SNIPPETS_DIR,
};

if (require.main === module) {
    process.exitCode = main();
}
