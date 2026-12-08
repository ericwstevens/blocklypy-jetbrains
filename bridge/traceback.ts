// JetBrains port: maps file names in hub tracebacks back to local project files.
//
// The compiler (src/logic/compile.ts) embeds each module's `path` in its .mpy:
// the main program as its basename ("main.py"), imports relative to the main
// program's folder with "/" separators ("helper.py", "pkg/util.py"). The hub
// prints those names in `File "<name>", line N` traceback lines.

import * as fs from 'fs';
import * as path from 'path';
import { compiledModules } from '../src/logic/compile';

let mainFile: string | undefined;

/** Remember the program being compiled/run; names resolve relative to its folder. */
export function setTracebackProgram(file: string | undefined) {
    mainFile = file ? path.resolve(file) : undefined;
}

export function getTracebackProgram() {
    return mainFile;
}

/**
 * Absolute local path for a hub-side file name. Order: modules of the last
 * compile (by hub path, then basename), `__main__`, the program folder, an
 * existing absolute path. Unknown names still resolve against the program
 * folder; with no program known the name is returned unchanged.
 */
export function resolveHubFile(name: string): string {
    const norm = name.replace(/\\/g, '/').replace(/^\.\//, '');
    const modules = Array.from(compiledModules.values());
    const hit = modules.find((m) => m.path.replace(/\\/g, '/') === norm);
    if (hit) return hit.uri.fsPath;
    if (norm === '__main__.py' || norm === '__main__') return mainFile ?? name;
    if (path.isAbsolute(name) && fs.existsSync(name)) return name;
    // hub-side absolute paths (e.g. /flash/...): only the basename is meaningful
    const rel = norm.startsWith('/') ? path.posix.basename(norm) : norm;
    const base = path.posix.basename(rel);
    const byBase = modules.find((m) => path.basename(m.uri.fsPath) === base);
    if (byBase) return byBase.uri.fsPath;
    return mainFile ? path.join(path.dirname(mainFile), ...rel.split('/')) : name;
}
