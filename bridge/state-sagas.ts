// JetBrains port: the non-UI part of upstream's state "sagas"
// (src/extension/context-utils.ts registerContextUtils, wired up by the VS Code
// activate()). The bridge does not run activate(), so mirror the state reactions
// that shared code relies on; the UI parts (context keys, status bar, tree) are
// IDE-side.
import { setState, onStateChange, StateProp } from '../src/logic/state';
import { clearStdOutDataHelpers } from '../src/logic/stdout-helper';
import { setLastDeviceNotificationPayloads } from '../src/user-hooks/device-notification-hook';

let registered = false;

export function registerBridgeStateSagas() {
    if (registered) return;
    registered = true;
    onStateChange((event) => {
        switch (event.prop) {
            case StateProp.Connected:
                setState(StateProp.Running, false);
                break;
            case StateProp.Running:
                // a new program run starts with a fresh stdout parser (python error
                // tracebacks, plot lines); otherwise the error parser starts out
                // "inside a traceback" and warns on the first line of output
                if (event.value) clearStdOutDataHelpers();
                // upstream: device-notification fields are re-learned per run
                setLastDeviceNotificationPayloads(undefined);
                break;
        }
    });
}
