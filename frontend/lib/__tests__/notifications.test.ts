import {beforeEach, describe, expect, it} from "vitest";
import {
    alertUrl,
    inAppNotificationsEnabled,
    NOTIFY_INAPP_KEY,
    NOTIFY_PUSH_KEY,
    NOTIFY_RESOLVED_KEY,
    pushOptIn,
    resolvedNotificationsEnabled,
    setInAppNotificationsEnabled,
    setPushOptIn,
    setResolvedNotificationsEnabled,
} from "../notifications";

describe("notification preferences", () => {
    beforeEach(() => window.localStorage.clear());

    it("defaults in-app alerts on, resolutions off, push off", () => {
        expect(inAppNotificationsEnabled()).toBe(true);
        expect(resolvedNotificationsEnabled()).toBe(false);
        expect(pushOptIn()).toBe(false);
    });

    it("persists toggles in localStorage", () => {
        setInAppNotificationsEnabled(false);
        setResolvedNotificationsEnabled(true);
        setPushOptIn(true);

        expect(window.localStorage.getItem(NOTIFY_INAPP_KEY)).toBe("0");
        expect(window.localStorage.getItem(NOTIFY_RESOLVED_KEY)).toBe("1");
        expect(window.localStorage.getItem(NOTIFY_PUSH_KEY)).toBe("1");
        expect(inAppNotificationsEnabled()).toBe(false);
        expect(resolvedNotificationsEnabled()).toBe(true);
        expect(pushOptIn()).toBe(true);
    });

    it("maps scopes to click-through URLs", () => {
        expect(alertUrl("SERVER", "s1")).toBe("/servers/s1");
        expect(alertUrl("NODE", "n1")).toBe("/nodes/n1");
        expect(alertUrl("GLOBAL", "x")).toBe("/alerts");
    });
});
