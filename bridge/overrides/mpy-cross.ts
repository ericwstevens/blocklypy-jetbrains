// JetBrains port: stand-in for '@pybricks/mpy-cross-v6' as imported by src/.
// Each compile() boots a fresh emscripten runtime, which installs process
// handlers that rethrow any uncaught error / unhandled rejection and so turn a
// harmless stray rejection anywhere in the bridge into a crash (exit code 7).
// Strip those handlers; bridge/process-guard.ts logs such errors instead.
import { compile as upstreamCompile } from '@pybricks/mpy-cross-v6';
import { withoutForeignProcessHandlers } from '../process-guard';

export function compile(...args: Parameters<typeof upstreamCompile>): ReturnType<typeof upstreamCompile> {
    return withoutForeignProcessHandlers(() => upstreamCompile(...args));
}
