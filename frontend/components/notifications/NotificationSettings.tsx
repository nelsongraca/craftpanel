"use client";

import {useEffect, useState} from "react";
import {Bell, BellOff, CheckCircle2, ShieldAlert, Send} from "lucide-react";
import {Switch} from "@/components/ui/switch";
import {BTN_GHOST, BTN_PRIMARY} from "@/components/ui/form-elements";
import {usePushNotifications} from "@/lib/hooks/usePushNotifications";
import {
    inAppNotificationsEnabled,
    notificationsSupported,
    resolvedNotificationsEnabled,
    setInAppNotificationsEnabled,
    setResolvedNotificationsEnabled,
} from "@/lib/notifications";

export function NotificationSettings() {
    const push = usePushNotifications();
    const [inApp, setInApp] = useState(true);
    const [resolved, setResolved] = useState(false);
    const [mounted, setMounted] = useState(false);
    const [tested, setTested] = useState(false);
    const [permission, setPermission] = useState<NotificationPermission | "unsupported">("unsupported");

    useEffect(() => {
        const granted = notificationsSupported() && Notification.permission === "granted";
        // The stored preference only takes effect once the browser permission is granted; showing
        // the switch off until then makes turning it on trigger the permission prompt.
        setInApp(inAppNotificationsEnabled() && granted);
        setResolved(resolvedNotificationsEnabled());
        setPermission(notificationsSupported() ? Notification.permission : "unsupported");
        setMounted(true);
    }, []);

    const supported = mounted && notificationsSupported();

    async function toggleInApp(value: boolean) {
        if (value && notificationsSupported() && Notification.permission === "default") {
            const granted = await Notification.requestPermission();
            setPermission(granted);
            if (granted !== "granted") {
                setInApp(false);
                setInAppNotificationsEnabled(false);
                return;
            }
        }
        setInApp(value);
        setInAppNotificationsEnabled(value);
    }

    function toggleResolved(value: boolean) {
        setResolved(value);
        setResolvedNotificationsEnabled(value);
    }

    async function enablePush() {
        await push.enable();
        setPermission(notificationsSupported() ? Notification.permission : "unsupported");
    }

    async function disablePush() {
        await push.disable();
        setPermission(notificationsSupported() ? Notification.permission : "unsupported");
    }

    function sendTest() {
        if (!notificationsSupported() || Notification.permission !== "granted") return;
        new Notification("CraftPanel test notification", {
            body: "Alerts will appear like this while the panel is open.",
            icon: "/icon-192.png",
        });
        setTested(true);
    }

    return (
        <section className="space-y-4 rounded-md border border-border bg-surface p-5">
            <h2 className="border-b border-border pb-3 font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                Notifications
            </h2>

            {!supported ? (
                <p className="flex items-center gap-2 text-sm text-text-muted">
                    <BellOff size={15} strokeWidth={2} />
                    This browser does not support notifications.
                </p>
            ) : (
                <>
                    <div className="flex items-center justify-between gap-4">
                        <div>
                            <p className="text-sm text-text-primary">Alert notifications in this browser</p>
                            <p className="text-xs text-text-muted">
                                Show an operating-system notification when an alert fires while the panel is open.
                            </p>{" "}
                        </div>
                        <Switch
                            checked={inApp}
                            onCheckedChange={toggleInApp}
                            aria-label="Alert notifications in this browser"
                        />
                    </div>

                    <div className="flex items-center justify-between gap-4">
                        <div>
                            <p className="text-sm text-text-primary">Notify when an alert resolves</p>
                            <p className="text-xs text-text-muted">
                                Resolutions are quiet by default; enable them if you want closure.
                            </p>
                        </div>
                        <Switch
                            checked={resolved}
                            onCheckedChange={toggleResolved}
                            aria-label="Notify when an alert resolves"
                        />
                    </div>

                    <div className="flex flex-col gap-2 border-t border-border pt-4 sm:flex-row sm:items-center sm:justify-between">
                        <div className="flex items-start gap-2">
                            {permission === "granted" ? (
                                <CheckCircle2 size={16} className="mt-0.5 shrink-0 text-healthy" />
                            ) : (
                                <ShieldAlert size={16} className="mt-0.5 shrink-0 text-text-muted" />
                            )}
                            <div>
                                <p className="text-sm text-text-primary">Push notifications on this device</p>
                                <p className="text-xs text-text-muted">
                                    {permission === "denied"
                                        ? "Blocked by the browser. Re-enable notifications for this site in your browser settings."
                                        : push.subscribed
                                          ? `Enabled on this device. ${push.deviceCount} device${push.deviceCount === 1 ? "" : "s"} registered.`
                                          : "Delivered while the panel is closed, even on a phone."}
                                </p>
                            </div>
                        </div>
                        <div className="flex shrink-0 gap-2">
                            {push.subscribed ? (
                                <button className={BTN_GHOST} onClick={() => void disablePush()} disabled={push.busy}>
                                    {push.busy ? "Working…" : "Disable on this device"}
                                </button>
                            ) : (
                                <button
                                    className={BTN_PRIMARY}
                                    onClick={() => void enablePush()}
                                    disabled={push.busy || permission === "denied"}
                                >
                                    <Bell size={13} strokeWidth={2} className="mr-1 inline" />
                                    {push.busy ? "Enabling…" : "Enable push"}
                                </button>
                            )}
                            {permission === "granted" && (
                                <button className={BTN_GHOST} onClick={sendTest} title="Show a test notification">
                                    <Send size={13} strokeWidth={2} />
                                </button>
                            )}
                        </div>
                    </div>

                    {push.error && <p className="text-xs text-error">{push.error}</p>}
                    {tested && permission === "granted" && (
                        <p className="text-xs text-healthy">Test notification sent to this device.</p>
                    )}
                </>
            )}
        </section>
    );
}
