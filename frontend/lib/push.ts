"use client";

import {getPushVapidKey, subscribeToPush, unsubscribeFromPush} from "@/lib/generated/sdk.gen";
import {pushOptIn, setPushOptIn, pushSupported} from "@/lib/notifications";

/** VAPID keys are URL-safe base64; PushManager wants raw bytes. */
export function urlBase64ToUint8Array(base64Url: string): Uint8Array<ArrayBuffer> {
    const padded = base64Url
        .replace(/-/g, "+")
        .replace(/_/g, "/")
        .padEnd(Math.ceil(base64Url.length / 4) * 4, "=");
    const raw = window.atob(padded);
    const bytes = new Uint8Array(new ArrayBuffer(raw.length));
    for (let i = 0; i < raw.length; i += 1) bytes[i] = raw.charCodeAt(i);
    return bytes;
}

export interface PushResult {
    ok: boolean;
    error?: string;
}

async function registration(): Promise<ServiceWorkerRegistration | null> {
    if (!pushSupported()) return null;
    // `ready` never settles if the service worker failed to register; don't hang the UI on it.
    return Promise.race([
        navigator.serviceWorker.ready,
        new Promise<null>((resolve) => setTimeout(() => resolve(null), 5000)),
    ]);
}

function toBytes(value: BufferSource | null | undefined): Uint8Array | null {
    if (!value) return null;
    if (value instanceof ArrayBuffer) return new Uint8Array(value);
    return new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
}

function sameBytes(a: Uint8Array | null, b: Uint8Array): boolean {
    if (!a || a.length !== b.length) return false;
    for (let i = 0; i < a.length; i += 1) {
        if (a[i] !== b[i]) return false;
    }
    return true;
}

/** Registers (or refreshes) this browser's push subscription with master. */
export async function enablePushNotifications(): Promise<PushResult> {
    if (!pushSupported()) return {ok: false, error: "This browser does not support push notifications"};
    if (Notification.permission === "denied") {
        return {ok: false, error: "Notifications are blocked for this site. Re-enable them in the browser settings."};
    }
    const permission = Notification.permission === "granted" ? "granted" : await Notification.requestPermission();
    if (permission !== "granted") return {ok: false, error: "Notification permission was not granted"};

    const reg = await registration();
    if (!reg) return {ok: false, error: "The service worker is not ready yet — reload the page and try again"};

    const {data, error} = await getPushVapidKey();
    if (error || !data?.public_key) return {ok: false, error: error?.message ?? "Could not load the push key"};
    const applicationServerKey = urlBase64ToUint8Array(data.public_key);

    let subscription = await reg.pushManager.getSubscription();
    // A subscription is bound to the VAPID key it was created with. If master rotated its key, the
    // stale subscription would silently 403 on every send, so replace it.
    if (subscription && !sameBytes(toBytes(subscription.options.applicationServerKey), applicationServerKey)) {
        await subscription.unsubscribe().catch(() => undefined);
        subscription = null;
    }
    subscription ??= await reg.pushManager.subscribe({
        userVisibleOnly: true,
        applicationServerKey,
    });

    const json = subscription.toJSON();
    const {error: subscribeError} = await subscribeToPush({
        body: {
            endpoint: json.endpoint ?? subscription.endpoint,
            keys: {
                p256dh: json.keys?.p256dh ?? "",
                auth: json.keys?.auth ?? "",
            },
        },
    });
    if (subscribeError) {
        return {ok: false, error: subscribeError.message ?? "Failed to register this device"};
    }

    setPushOptIn(true);
    return {ok: true};
}

/** Removes this browser's subscription both locally and on master. */
export async function disablePushNotifications(): Promise<PushResult> {
    const reg = await registration();
    const subscription = await reg?.pushManager.getSubscription();
    if (subscription) {
        await unsubscribeFromPush({body: {endpoint: subscription.endpoint}}).catch(() => undefined);
        await subscription.unsubscribe().catch(() => undefined);
    }
    setPushOptIn(false);
    return {ok: true};
}

/**
 * Removes this device's subscription from master without cancelling the browser subscription.
 * Used on logout so a signed-out device stops receiving the previous user's alerts; a later login
 * re-registers it via [syncPushSubscription].
 */
export async function forgetPushSubscription(): Promise<void> {
    const reg = await registration();
    const subscription = await reg?.pushManager.getSubscription();
    if (!subscription) return;
    await unsubscribeFromPush({body: {endpoint: subscription.endpoint}}).catch(() => undefined);
}

/**
 * Re-registers a previously opted-in device on app start. A subscription can disappear when the
 * browser revokes it or the master database was restored; this makes the server row match reality.
 */
export async function syncPushSubscription(): Promise<void> {
    if (!pushSupported() || !pushOptIn() || Notification.permission !== "granted") return;
    try {
        const reg = await registration();
        const existing = await reg?.pushManager.getSubscription();
        if (!existing) return;
        const json = existing.toJSON();
        await subscribeToPush({
            body: {
                endpoint: json.endpoint ?? existing.endpoint,
                keys: {
                    p256dh: json.keys?.p256dh ?? "",
                    auth: json.keys?.auth ?? "",
                },
            },
        });
    } catch {
        // Best effort: a failed sync must never break the app shell.
    }
}
