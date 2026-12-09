// JetBrains port: upstream datalog commands (src/extension/commands.ts
// DataLogOpenCSV / DatalogClear, src/views/DatalogView.ts initial data) on top
// of the upstream plotManager (src/plot/plot.ts), without VS Code UI.
//
// CSV export = upstream PlotManager.openDataFile(): write the header and every
// row so far to `<folder>/datalog-YYYYMMDD-HHMMSS.csv`, then (while the plot is
// running) let plotManager append each new row until it closes the stream
// (`plot: end`, the next program start, plot.clear). Two deviations: the
// initial block ends with "\n" (upstream omits it, so the first appended row
// was glued to the last one), and the IDE is told about the file through
// `onFile` instead of showTextDocument.

import * as fs from 'fs';
import * as path from 'path';
import { plotManager } from '../src/plot/plot';
import { getActiveFileFolder, getDateTimeString } from '../src/utils/files';

export interface PlotExportParams {
    /** exact target file; wins over folder */
    path?: string;
    /** folder for an upstream-named file (default: upstream getActiveFileFolder: workspace root, else temp dir) */
    folder?: string;
}

export interface DatalogFileEvent {
    path: string;
    /** true: rows are still being appended; false: the file is complete */
    streaming: boolean;
    /** data rows written so far (header excluded) */
    rows: number;
}

const cell = (v: unknown) => (typeof v === 'number' && !Number.isNaN(v) ? v.toString() : '');

/** Current plot (DatalogView setHeaders on resolve / setChartType). */
export function plotSnapshot(): { columns: string[]; rows: number[][] } {
    return { columns: plotManager.datalogcolumns, rows: plotManager.data };
}

/** upstream Commands.DatalogClear */
export async function plotClear() {
    await plotManager.resetPlotParser();
}

/** upstream Commands.DataLogOpenCSV; resolves with the file path, or null when there is no data. */
export async function plotExport(
    p: PlotExportParams | undefined,
    onFile: (e: DatalogFileEvent) => void,
): Promise<{ path: string | null }> {
    const columns = plotManager.datalogcolumns;
    const data = plotManager.data;
    if (!columns.length || !data.length) return { path: null }; // upstream: "No plot data available."

    let target: string;
    if (p?.path) target = path.resolve(p.path);
    else {
        const folder = p?.folder ? path.resolve(p.folder) : getActiveFileFolder().fsPath;
        target = path.join(folder, `datalog-${getDateTimeString(new Date())}.csv`);
    }
    await fs.promises.mkdir(path.dirname(target), { recursive: true });

    const csv = [columns.join(','), ...data.map((row) => row.map(cell).join(','))].join('\n') + '\n';
    const stream = fs.createWriteStream(target, { flags: 'w', flush: true });
    await new Promise<void>((resolve, reject) => {
        stream.once('error', reject);
        stream.write(csv, (e) => (e ? reject(e) : resolve()));
    });

    let rows = data.length;
    const counter = plotManager.onPlotData.event(() => rows++);
    const streaming = plotManager.running;
    if (streaming) {
        // upstream openDataFile: keep the stream open; plotManager appends and closes it
        const pm = plotManager as unknown as { _datastream: fs.WriteStream | null };
        const previous = pm._datastream;
        pm._datastream = stream;
        previous?.end();
        stream.once('close', () => {
            counter.dispose();
            onFile({ path: target, streaming: false, rows });
        });
    } else {
        counter.dispose();
        await new Promise<void>((resolve) => stream.end(resolve));
    }
    onFile({ path: target, streaming, rows: data.length });
    return { path: target };
}
