/// <reference lib="esnext" />
/// <reference lib="webworker" />
import {defaultCache} from "@serwist/turbopack/worker";
import type {PrecacheEntry, SerwistGlobalConfig} from "serwist";
import {Serwist} from "serwist";

declare global {
    interface WorkerGlobalScope extends SerwistGlobalConfig {
        __SW_MANIFEST: (PrecacheEntry | string)[] | undefined;
    }
}

declare const self: ServiceWorkerGlobalScope;

const serwist = new Serwist({
    precacheEntries: self.__SW_MANIFEST,
    skipWaiting: true,
    clientsClaim: true,
    navigationPreload: true,
    runtimeCaching: defaultCache,
});

serwist.addEventListeners();

interface AlertPushData {
    title?: string;
    body?: string;
    url?: string;
    tag?: string;
    state?: "fired" | "resolved";
    eventId?: string;
}

const ALERT_ICON = "/icon-192.png";

self.addEventListener("push", (event: PushEvent) => {
    const data = (() => {
        try {
            return event.data?.json() as AlertPushData | undefined;
        } catch {
            return undefined;
        }
    })();
    if (!data) return;

    event.waitUntil(
        (async () => {
            const clientList = await self.clients.matchAll({type: "window", includeUncontrolled: true});
            // An open panel already receives the same alert over the dashboard WebSocket (including
            // while the tab is in the background), so an OS notification here would be a duplicate.
            // Push is only surfaced once every app window is closed.
            if (clientList.length > 0) return;

            if (data.state === "resolved") {
                const existing = await self.registration.getNotifications({tag: data.tag});
                existing.forEach((notification) => notification.close());
                return;
            }

            await self.registration.showNotification(data.title ?? "CraftPanel alert", {
                body: data.body ?? "",
                tag: data.tag,
                icon: ALERT_ICON,
                badge: ALERT_ICON,
                data: {url: data.url ?? "/alerts"},
            });
        })(),
    );
});

self.addEventListener("notificationclick", (event: NotificationEvent) => {
    event.notification.close();
    const target = (event.notification.data as {url?: string} | undefined)?.url ?? "/alerts";
    event.waitUntil(
        (async () => {
            const url = new URL(target, self.location.origin);
            const clientList = await self.clients.matchAll({type: "window", includeUncontrolled: true});
            for (const client of clientList) {
                const clientUrl = new URL(client.url);
                if (clientUrl.origin === url.origin && clientUrl.pathname === url.pathname) {
                    await client.focus();
                    return;
                }
            }
            await self.clients.openWindow(url.href);
        })(),
    );
});
