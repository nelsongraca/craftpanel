import {act, renderHook} from "@testing-library/react";
import {afterEach, beforeEach, describe, expect, it, vi} from "vitest";
import {NOTIFY_RESOLVED_KEY} from "@/lib/notifications";
import type {AlertPayload} from "@/lib/generated/types.gen";

const {handlers} = vi.hoisted(() => ({
    handlers: new Map<string, (payload: AlertPayload) => void>(),
}));

vi.mock("@/lib/ws-context", () => ({
    useWs: () => ({
        subscribe: (type: string, handler: (payload: AlertPayload) => void) => {
            handlers.set(type, handler);
            return () => handlers.delete(type);
        },
    }),
}));

vi.mock("@/lib/auth-context", () => ({
    useAuth: () => ({
        user: {
            permissions: ["server.view", "system.nodes"],
            server_permissions: {},
            network_permissions: {},
        },
    }),
}));

import {useAlertNotifications} from "../useAlertNotifications";

class FakeNotification {
    static permission: NotificationPermission = "granted";
    static instances: FakeNotification[] = [];
    onclick: (() => void) | null = null;
    closed = false;

    constructor(
        public title: string,
        public options: NotificationOptions,
    ) {
        FakeNotification.instances.push(this);
    }

    close() {
        this.closed = true;
    }
}

function payload(overrides: Partial<AlertPayload> = {}): AlertPayload {
    return {
        event_id: "evt-1",
        threshold_id: "thr-1",
        scope_type: "SERVER",
        scope_id: "srv-1",
        metric: "cpu_percent",
        message: "My Server: cpu_percent at 92%",
        fired_at: "2026-01-01T00:00:00Z",
        resolved_at: null,
        ...overrides,
    };
}

describe("useAlertNotifications", () => {
    beforeEach(() => {
        handlers.clear();
        FakeNotification.instances = [];
        FakeNotification.permission = "granted";
        vi.stubGlobal("Notification", FakeNotification);
        vi.stubGlobal("fetch", vi.fn());
        window.localStorage.clear();
        window.focus = vi.fn();
    });

    afterEach(() => {
        vi.unstubAllGlobals();
    });

    it("shows a notification for a fired alert", () => {
        renderHook(() => useAlertNotifications());
        act(() => handlers.get("alert.fired")!(payload()));

        expect(FakeNotification.instances).toHaveLength(1);
        expect(FakeNotification.instances[0].title).toContain("cpu_percent");
        expect(FakeNotification.instances[0].options.body).toBe("My Server: cpu_percent at 92%");
    });

    it("deduplicates the same event", () => {
        renderHook(() => useAlertNotifications());
        act(() => handlers.get("alert.fired")!(payload()));
        act(() => handlers.get("alert.fired")!(payload()));

        expect(FakeNotification.instances).toHaveLength(1);
    });

    it("closes the firing notification on resolve without raising a new one", () => {
        renderHook(() => useAlertNotifications());
        act(() => handlers.get("alert.fired")!(payload()));
        act(() => handlers.get("alert.resolved")!(payload({resolved_at: "2026-01-01T01:00:00Z"})));

        expect(FakeNotification.instances[0].closed).toBe(true);
        expect(FakeNotification.instances).toHaveLength(1);
    });

    it("shows a resolution notification when the preference is enabled", () => {
        window.localStorage.setItem(NOTIFY_RESOLVED_KEY, "1");
        renderHook(() => useAlertNotifications());
        act(() => handlers.get("alert.fired")!(payload()));
        act(() => handlers.get("alert.resolved")!(payload({resolved_at: "2026-01-01T01:00:00Z"})));

        expect(FakeNotification.instances).toHaveLength(2);
        expect(FakeNotification.instances[1].title).toBe("Alert resolved");
    });

    it("does nothing when the browser permission is not granted", () => {
        FakeNotification.permission = "denied";
        renderHook(() => useAlertNotifications());
        act(() => handlers.get("alert.fired")!(payload()));

        expect(FakeNotification.instances).toHaveLength(0);
    });
});
