// JetBrains port: bridge stand-in for src/views/DatalogView.ts.
// Plot data reaches the IDE through plotManager events (Phase 1), not a webview.
export const enum ChartType {
    Line = 'line',
    Bar = 'bar',
}

export class DatalogView {
    static get Instance(): undefined {
        return undefined;
    }
}
