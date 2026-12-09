// JetBrains port: imported first by main.ts so console.* is routed to stderr
// before any upstream module is evaluated. stdout is the RPC channel.
import { guardStderr, redirectConsoleToStderr } from './log';

guardStderr();
redirectConsoleToStderr();
