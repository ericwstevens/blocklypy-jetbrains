// JetBrains port: upstream PromptDeviceNotificationPlotFilter
// (src/commands/device-notifications.ts) split into its data and its effect, so
// the IDE can show the multi-select picker itself (docs/rpc-protocol.md §4
// "Device notifications"): deviceNotifications.fields builds the same items,
// deviceNotifications.setFilter applies the picked result.

import Config, { ConfigKeys } from '../src/extension/config';
import { plotManager } from '../src/plot/plot';
import { deviceNotificationToFilterString } from '../src/spike/utils/device-notification-parser';
import {
    getLastDeviceNotificationPayloads,
    updateDeviceNotifications,
} from '../src/user-hooks/device-notification-hook';
import { DeviceNotificationField, DeviceNotificationsFieldsResult } from './rpc-protocol';

export function currentPlotFilter(): string {
    return Config.get<string>(ConfigKeys.DeviceNotificationPlotFilter) || '';
}

/** The QuickPick items upstream builds, flattened (separator → `group`). */
export function deviceNotificationFields(): DeviceNotificationsFieldsResult {
    const filter = currentPlotFilter();
    const fields: DeviceNotificationField[] = [];
    for (const payload of getLastDeviceNotificationPayloads() ?? []) {
        for (const key of Object.keys(payload)) {
            if (key === 'type' || key === 'port') continue;
            if (typeof (payload as Record<string, unknown>)[key] !== 'number') continue;
            const { label, group } = deviceNotificationToFilterString(payload, key);
            // upstream: substring match on the filter string
            fields.push({ group, key, label, checked: filter.includes(label) });
        }
    }
    return { filter, fields };
}

/**
 * Upstream's tail of PromptDeviceNotificationPlotFilter: store the filter, then
 * re-arm device notifications and reset the plot. Unchanged filter → nothing
 * (upstream). Returns whether anything changed.
 */
export async function setDeviceNotificationFilter(filter: string): Promise<boolean> {
    if (filter === currentPlotFilter()) return false;
    await Config.set(ConfigKeys.DeviceNotificationPlotFilter, filter);
    await updateDeviceNotifications();
    await plotManager.resetPlotParser();
    return true;
}

export { updateDeviceNotifications };
