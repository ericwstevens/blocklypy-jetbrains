// JetBrains port: bridge stand-in for src/views/BlocklypyViewerProvider.ts.
// The LEGO file viewer is a JCEF editor in the IDE; there is never an active one here.
export enum ViewType {
    Preview = 'preview',
    Pseudo = 'pseudo',
    Pycode = 'pycode',
    Graph = 'graph',
    Loading = 'loading',
}

export class BlocklypyViewerState {}

export class BlocklypyViewerProvider {
    static activeBlocklypyViewer: undefined = undefined;
    static get Instance(): undefined {
        return undefined;
    }
}
