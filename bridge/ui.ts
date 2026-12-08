// JetBrains port: pluggable UI handlers behind the vscode.window shim.
// Defaults log to stderr and answer "no selection". Phase 1 replaces them with
// RPC requests to the IDE (ui.message, ui.quickPick, ui.inputBox, ui.progress);
// the selftest installs non-interactive answers.

import { log } from './log';

export type MessageLevel = 'info' | 'warn' | 'error';

export type QuickPickItemLike = string | { label: string; [k: string]: unknown };

export interface UiHandlers {
    /** Notification / modal message; resolves to the chosen item label or undefined. */
    showMessage(
        level: MessageLevel,
        message: string,
        items: string[],
        modal: boolean,
    ): Promise<string | undefined>;
    /** Resolves to the index of the picked item, or undefined. */
    showQuickPick(
        items: QuickPickItemLike[],
        options: { placeHolder?: string; title?: string } | undefined,
    ): Promise<number | undefined>;
    showInputBox(options: {
        prompt?: string;
        value?: string;
        placeHolder?: string;
    }): Promise<string | undefined>;
    /** Progress lifecycle; id is unique per withProgress call. */
    progress(
        id: number,
        event: 'start' | 'report' | 'end',
        data: { title?: string; message?: string; increment?: number },
    ): void;
}

const defaultHandlers: UiHandlers = {
    showMessage(level, message, items, modal) {
        log(level === 'info' ? 'info' : level, `[ui${modal ? ':modal' : ''}] ${message}`);
        if (items.length) log('debug', `[ui] unanswered choices: ${items.join(', ')}`);
        return Promise.resolve(undefined);
    },
    showQuickPick(items, options) {
        log('warn', `[ui] quickPick "${options?.placeHolder ?? ''}" (${items.length} items) unanswered`);
        return Promise.resolve(undefined);
    },
    showInputBox(options) {
        log('warn', `[ui] inputBox "${options.prompt ?? ''}" unanswered`);
        return Promise.resolve(undefined);
    },
    progress(id, event, data) {
        log('debug', `[ui] progress#${id} ${event} ${JSON.stringify(data)}`);
    },
};

let handlers: UiHandlers = defaultHandlers;

export function setUiHandlers(next: Partial<UiHandlers>) {
    handlers = { ...defaultHandlers, ...next };
}

export function ui(): UiHandlers {
    return handlers;
}
