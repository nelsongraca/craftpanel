"use client";

import {useCallback, useEffect, useState} from "react";
import {listPushSubscriptions} from "@/lib/generated/sdk.gen";
import {pushOptIn, pushSupported} from "@/lib/notifications";
import {disablePushNotifications, enablePushNotifications, syncPushSubscription} from "@/lib/push";

export interface PushNotificationState {
    supported: boolean;
    permission: NotificationPermission | "unsupported";
    subscribed: boolean;
    deviceCount: number;
    busy: boolean;
    error: string;
    enable: () => Promise<void>;
    disable: () => Promise<void>;
}

/** Per-device Web Push state for the Account page. */
export function usePushNotifications(): PushNotificationState {
    const [supported, setSupported] = useState(false);
    const [permission, setPermission] = useState<NotificationPermission | "unsupported">("unsupported");
    const [subscribed, setSubscribed] = useState(false);
    const [deviceCount, setDeviceCount] = useState(0);
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState("");

    const refresh = useCallback(async () => {
        const isSupported = pushSupported();
        setSupported(isSupported);
        setPermission(isSupported && typeof Notification !== "undefined" ? Notification.permission : "unsupported");

        const {data} = await listPushSubscriptions();
        setDeviceCount(data?.subscriptions.length ?? 0);

        if (!isSupported) return;
        const reg = await navigator.serviceWorker.getRegistration().catch(() => undefined);
        const subscription = await reg?.pushManager.getSubscription().catch(() => undefined);
        setSubscribed(!!subscription && pushOptIn());
    }, []);

    useEffect(() => {
        let cancelled = false;
        async function init() {
            await syncPushSubscription();
            if (!cancelled) await refresh();
        }
        void init();
        return () => {
            cancelled = true;
        };
    }, [refresh]);

    const enable = useCallback(async () => {
        setBusy(true);
        setError("");
        const result = await enablePushNotifications();
        await refresh();
        setBusy(false);
        if (!result.ok) setError(result.error ?? "Failed to enable push notifications");
    }, [refresh]);

    const disable = useCallback(async () => {
        setBusy(true);
        setError("");
        await disablePushNotifications();
        await refresh();
        setBusy(false);
    }, [refresh]);

    return {supported, permission, subscribed, deviceCount, busy, error, enable, disable};
}
