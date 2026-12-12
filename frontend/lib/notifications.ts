export const NOTIFY_INAPP_KEY = "craftpanel:notify:inapp";
export const NOTIFY_RESOLVED_KEY = "craftpanel:notify:resolved";
export const NOTIFY_PUSH_KEY = "craftpanel:notify:push";

function read(key: string, fallback: boolean): boolean {
    if (typeof window === "undefined") return fallback;
    const raw = window.localStorage.getItem(key);
    if (raw === null) return fallback;
    return raw === "1";
}

function write(key: string, value: boolean): void {
    if (typeof window === "undefined") return;
    window.localStorage.setItem(key, value ? "1" : "0");
}

/** In-panel OS notifications while the tab is open. Default on (permission still required). */
export function inAppNotificationsEnabled(): boolean {
    return read(NOTIFY_INAPP_KEY, true);
}

export function setInAppNotificationsEnabled(value: boolean): void {
    write(NOTIFY_INAPP_KEY, value);
}

/** Whether resolutions also raise a notification. Default off — firings are the actionable ones. */
export function resolvedNotificationsEnabled(): boolean {
    return read(NOTIFY_RESOLVED_KEY, false);
}

export function setResolvedNotificationsEnabled(value: boolean): void {
    write(NOTIFY_RESOLVED_KEY, value);
}

/** Whether this browser opted in to Web Push. Default off; the server subscription is the source of truth. */
export function pushOptIn(): boolean {
    return read(NOTIFY_PUSH_KEY, false);
}

export function setPushOptIn(value: boolean): void {
    write(NOTIFY_PUSH_KEY, value);
}

export function alertUrl(scopeType: string, scopeId: string): string {
    if (scopeType === "SERVER") return `/servers/${scopeId}`;
    if (scopeType === "NODE") return `/nodes/${scopeId}`;
    return "/alerts";
}

export function notificationsSupported(): boolean {
    return typeof window !== "undefined" && "Notification" in window;
}

export function pushSupported(): boolean {
    return typeof navigator !== "undefined" && "serviceWorker" in navigator && "PushManager" in window;
}
