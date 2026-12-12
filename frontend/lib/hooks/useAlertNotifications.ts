"use client";

import {useEffect, useRef} from "react";
import {useRouter} from "next/navigation";
import {useAuth} from "@/lib/auth-context";
import {hasPermission, scopedPermissions} from "@/lib/permissions";
import {useWs} from "@/lib/ws-context";
import type {AlertPayload} from "@/lib/generated/types.gen";
import {
    inAppNotificationsEnabled,
    notificationsSupported,
    resolvedNotificationsEnabled,
} from "@/lib/notifications";

/**
 * Raises an OS notification for live alerts while the app is open. Mounted once in the shell,
 * inside the WebSocket provider; the server has already filtered events to what this user may see.
 */
export function useAlertNotifications(): void {
    const {subscribe} = useWs();
    const {user} = useAuth();
    const router = useRouter();
    const open = useRef(new Map<string, Notification>());
    const seen = useRef(new Set<string>());

    useEffect(() => {
        function canNotify(): boolean {
            return notificationsSupported() && Notification.permission === "granted";
        }

        /** Alert access does not imply page access; fall back to the alert list when the page would 403. */
        function targetUrl(payload: AlertPayload): string {
            if (payload.scope_type === "SERVER") {
                const perms = scopedPermissions(
                    user?.permissions ?? [],
                    user?.server_permissions ?? {},
                    payload.scope_id,
                );
                return hasPermission(perms, "server.view") ? `/servers/${payload.scope_id}` : "/alerts";
            }
            if (payload.scope_type === "NODE") {
                return hasPermission(user?.permissions ?? [], "system.nodes") ? `/nodes/${payload.scope_id}` : "/alerts";
            }
            return "/alerts";
        }

        function show(payload: AlertPayload, resolved: boolean): void {
            if (!inAppNotificationsEnabled() || !canNotify()) return;
            if (resolved) {
                // Always clear the firing notification, even when resolutions are muted.
                open.current.get(payload.event_id)?.close();
                open.current.delete(payload.event_id);
                if (!resolvedNotificationsEnabled()) return;
            }
            const key = `${payload.event_id}:${resolved ? "resolved" : "fired"}`;
            if (seen.current.has(key)) return;
            seen.current.add(key);

            const url = targetUrl(payload);
            const notification = new Notification(
                resolved ? "Alert resolved" : `Alert${payload.metric ? `: ${payload.metric}` : ""}`,
                {
                    body: payload.message,
                    tag: `alert-${payload.event_id}`,
                    icon: "/icon-192.png",
                    data: {url},
                },
            );
            if (!resolved) open.current.set(payload.event_id, notification);
            notification.onclick = () => {
                window.focus();
                router.push(url);
                notification.close();
            };
        }

        const unsubscribeFired = subscribe("alert.fired", (payload) => show(payload, false));
        const unsubscribeResolved = subscribe("alert.resolved", (payload) => show(payload, true));
        return () => {
            unsubscribeFired();
            unsubscribeResolved();
        };
    }, [subscribe, router, user]);
}
