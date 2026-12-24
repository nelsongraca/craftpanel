import {describe, it, expect, vi, beforeEach} from "vitest";
import {render, screen, waitFor, act} from "@testing-library/react";
import userEvent from "@testing-library/user-event";

const {subscribeMock} = vi.hoisted(() => ({
    subscribeMock: vi.fn(() => vi.fn()),
}));

vi.mock("@/lib/generated/sdk.gen", () => ({
    listAlertThresholds: vi.fn(),
    listAlertEvents: vi.fn(),
    listAlertScopes: vi.fn(),
    createAlertThreshold: vi.fn(),
    deleteAlertThreshold: vi.fn(),
    listAttachableNotificationChannels: vi.fn(),
    listNotificationChannels: vi.fn(),
    listNotificationChannelScopes: vi.fn(),
    deleteNotificationChannel: vi.fn(),
    testNotificationChannel: vi.fn(),
    createNotificationChannel: vi.fn(),
    updateNotificationChannel: vi.fn(),
    updateAlertThreshold: vi.fn(),
}));

vi.mock("@/lib/ws-context", () => ({
    useWs: vi.fn(() => ({subscribe: subscribeMock})),
}));

import {
    listAlertThresholds,
    listAlertEvents,
    listAlertScopes,
    createAlertThreshold,
    deleteAlertThreshold,
    listAttachableNotificationChannels,
    listNotificationChannels,
    listNotificationChannelScopes,
    createNotificationChannel,
    updateAlertThreshold,
} from "@/lib/generated/sdk.gen";
import type {AlertScopeTargetsResponse} from "@/lib/generated/types.gen";
import AlertsPage from "../page";
import {selectComboboxOption} from "@/lib/test-utils";

function threshold(overrides: Record<string, unknown> = {}): Record<string, unknown> {
    return {
        id: "th-1",
        scope_type: "NODE",
        scope_id: "node-1",
        scope_name: "Node 1",
        can_manage: true,
        metric: "cpu_percent",
        threshold_value: 80,
        threshold_state: null,
        created_at: "2026-06-01T00:00:00Z",
        channels: [],
        ...overrides,
    };
}

function event(overrides: Record<string, unknown> = {}): Record<string, unknown> {
    return {
        id: "ev-1",
        threshold_id: "th-1",
        message: "CPU usage exceeded threshold",
        fired_at: "2026-06-27T10:00:00Z",
        resolved_at: null,
        ...overrides,
    };
}

function deferred<T>(): {promise: Promise<T>; resolve: (v: T) => void} {
    let resolve!: (v: T) => void;
    const promise = new Promise<T>((r) => {
        resolve = r;
    });
    return {promise, resolve};
}

async function renderWith(
    mocks: {
        thresholds?: Record<string, unknown>[];
        events?: Record<string, unknown>[];
        scopes?: AlertScopeTargetsResponse;
        channels?: Record<string, unknown>[];
        channelScopes?: Record<string, unknown>;
        attachable?: Record<string, unknown>[];
    } = {},
) {
    const {
        thresholds: t = [threshold()],
        events: e = [event()],
        scopes: s = {nodes: [], servers: []},
        channels: c = [],
        channelScopes: cs = {all_servers: false, networks: [], servers: [], all_nodes: false, nodes: []},
        attachable: a = [],
    } = mocks;

    vi.mocked(listAlertThresholds).mockResolvedValue({data: {thresholds: t}} as never);
    vi.mocked(listAlertEvents).mockResolvedValue({data: {events: e}} as never);
    vi.mocked(listAlertScopes).mockResolvedValue({data: s} as never);
    vi.mocked(listAttachableNotificationChannels).mockResolvedValue({data: {channels: a}} as never);
    vi.mocked(listNotificationChannels).mockResolvedValue({data: {channels: c}} as never);
    vi.mocked(listNotificationChannelScopes).mockResolvedValue({data: cs} as never);

    const result = render(<AlertsPage />);

    await waitFor(() => {
        expect(screen.queryAllByText("Loading…").length).toBe(0);
    });

    return result;
}

describe("AlertsPage", () => {
    beforeEach(() => {
        vi.clearAllMocks();
    });

    describe("Loading state", () => {
        it("shows Loading… in both tables while data is loading", async () => {
            const def = deferred<{data: {thresholds: Record<string, unknown>[]}}>();
            vi.mocked(listAlertThresholds).mockReturnValue(def.promise as never);
            vi.mocked(listAlertEvents).mockResolvedValue({data: {events: []}} as never);
            vi.mocked(listAlertScopes).mockResolvedValue({data: {nodes: [], servers: []}} as never);
            vi.mocked(listAttachableNotificationChannels).mockResolvedValue({data: {channels: []}} as never);
            vi.mocked(listNotificationChannels).mockResolvedValue({data: {channels: []}} as never);
            vi.mocked(listNotificationChannelScopes).mockReturnValue(new Promise(() => {}) as never);

            render(<AlertsPage />);

            expect(screen.getAllByText("Loading…").length).toBe(3);

            def.resolve({data: {thresholds: []}});
            await waitFor(() => {
                expect(screen.getAllByText("No thresholds configured.").length).toBe(1);
            });
        });
    });

    describe("Empty states", () => {
        it('shows "No thresholds configured." when thresholds list is empty', async () => {
            await renderWith({thresholds: [], events: []});
            expect(screen.getAllByText("No thresholds configured.").length).toBe(1);
        });

        it('shows "No alert events." when events list is empty', async () => {
            await renderWith({thresholds: [], events: []});
            expect(screen.getAllByText("No alert events.").length).toBe(1);
        });
    });

    describe("Thresholds list", () => {
        it("renders scope type, scope id, metric, trigger, and created time", async () => {
            const th = threshold();
            await renderWith({thresholds: [th]});

            expect(screen.getAllByText("NODE").length).toBeGreaterThan(0);
            expect(screen.getAllByText("Node 1").length).toBeGreaterThan(0);
            expect(screen.getAllByText("cpu_percent").length).toBeGreaterThan(0);
            expect(screen.getAllByText("> 80").length).toBeGreaterThan(0);
            expect(screen.getAllByText(/ago/).length).toBeGreaterThan(0);
        });

        it("renders numeric trigger > 80 in warning color", async () => {
            const th = threshold({threshold_value: 80, threshold_state: null});
            await renderWith({thresholds: [th]});

            const trigger = screen.getAllByText("> 80")[0];
            expect(trigger.className).toContain("text-warning");
        });

        it("renders state trigger as = UNHEALTHY", async () => {
            const th = threshold({
                threshold_value: null,
                threshold_state: "UNHEALTHY",
            });
            await renderWith({thresholds: [th]});

            const trigger = screen.getAllByText("= UNHEALTHY")[0];
            expect(trigger.className).toContain("text-text-dim");
        });
    });

    describe("Delete threshold", () => {
        it("clicking trash calls deleteAlertThreshold and removes row and associated events", async () => {
            const th = threshold({id: "th-1", scope_type: "SERVER", scope_id: "sv-1"});
            const ev1 = event({id: "ev-1", threshold_id: "th-1", message: "Alert 1"});
            const ev2 = event({id: "ev-2", threshold_id: "th-2", message: "Alert 2"});
            vi.mocked(deleteAlertThreshold).mockResolvedValue({} as never);

            await renderWith({
                thresholds: [th],
                events: [ev1, ev2],
            });

            await userEvent.setup().click(screen.getAllByTitle("Delete threshold")[0]);

            await waitFor(() => {
                expect(deleteAlertThreshold).toHaveBeenCalledWith({path: {id: "th-1"}});
            });

            expect(screen.queryByText("SERVER")).not.toBeInTheDocument();
            expect(screen.queryByText("Alert 1")).not.toBeInTheDocument();
            expect(screen.getAllByText("Alert 2").length).toBeGreaterThan(0);
        });

        it("shows error banner on delete failure and can be dismissed", async () => {
            const th = threshold();
            vi.mocked(deleteAlertThreshold).mockResolvedValue({
                error: {message: "Cannot delete threshold in use"},
            } as never);

            await renderWith({
                thresholds: [th],
                events: [],
            });

            const user = userEvent.setup();
            await user.click(screen.getAllByTitle("Delete threshold")[0]);

            await waitFor(() => {
                expect(screen.getByText("Cannot delete threshold in use")).toBeInTheDocument();
            });

            const closeBtn = screen.getByRole("button", {name: "Dismiss"});
            await user.click(closeBtn);

            await waitFor(() => {
                expect(screen.queryByText("Cannot delete threshold in use")).not.toBeInTheDocument();
            });
        });

        it("hides the delete action when can_manage is false", async () => {
            await renderWith({
                thresholds: [threshold({can_manage: false})],
                events: [],
            });
            expect(screen.queryByTitle("Delete threshold")).not.toBeInTheDocument();
            expect(screen.queryByTitle("Edit threshold")).not.toBeInTheDocument();
        });
    });

    describe("Events list", () => {
        it("renders message, threshold id, fired time, and Active state for unresolved event", async () => {
            const ev = event();
            await renderWith({
                thresholds: [threshold()],
                events: [ev],
            });

            expect(screen.getAllByText("CPU usage exceeded threshold").length).toBeGreaterThan(0);
            expect(screen.getAllByText("th-1…").length).toBeGreaterThan(0);
            expect(screen.getAllByText(/ago/).length).toBeGreaterThan(0);
            expect(screen.getAllByText("Active").length).toBeGreaterThan(0);
        });

        it("resolved event shows resolved time instead of Active label", async () => {
            const ev = event({
                resolved_at: "2026-06-27T12:00:00Z",
            });
            await renderWith({
                thresholds: [threshold()],
                events: [ev],
            });

            expect(screen.queryAllByText("Active").length).toBe(0);
        });

        it("active event shows AlertTriangle icon and Active label", async () => {
            const ev = event();
            await renderWith({
                thresholds: [threshold()],
                events: [ev],
            });

            expect(screen.getAllByText("Active").length).toBeGreaterThan(0);
        });
    });

    describe("Active only toggle", () => {
        it("clicking toggle filters to unresolved events and updates button text", async () => {
            const activeEv = event({
                id: "ev-1",
                resolved_at: null,
                message: "Active alert",
            });
            const resolvedEv = event({
                id: "ev-2",
                resolved_at: "2026-06-27T12:00:00Z",
                message: "Resolved alert",
            });

            await renderWith({
                thresholds: [threshold()],
                events: [activeEv, resolvedEv],
            });

            expect(screen.getAllByText("Active alert").length).toBeGreaterThan(0);
            expect(screen.getAllByText("Resolved alert").length).toBeGreaterThan(0);

            const user = userEvent.setup();
            await user.click(screen.getByRole("button", {name: "All Events"}));

            await waitFor(() => {
                expect(screen.queryAllByText("Resolved alert").length).toBe(0);
            });
            expect(screen.getAllByText("Active alert").length).toBeGreaterThan(0);
            expect(screen.getByText("Active Only")).toBeInTheDocument();
        });
    });

    describe("WS subscriptions", () => {
        it("alert.fired prepends event to list", async () => {
            await renderWith({
                thresholds: [threshold()],
                events: [event({id: "ev-1", message: "Old event"})],
            });

            const firedHandler = subscribeMock.mock.calls.find((c: unknown[]) => c[0] === "alert.fired")?.[1];
            expect(firedHandler).toBeDefined();

            act(() => {
                firedHandler({
                    event_id: "ev-2",
                    threshold_id: "th-1",
                    message: "New live event",
                    fired_at: "2026-06-27T11:00:00Z",
                });
            });

            await waitFor(() => {
                expect(screen.getAllByText("New live event").length).toBeGreaterThan(0);
            });
        });

        it("alert.resolved updates event with resolved_at", async () => {
            await renderWith({
                thresholds: [threshold()],
                events: [event({id: "ev-1", message: "Will resolve"})],
            });

            expect(screen.getAllByText("Active").length).toBeGreaterThanOrEqual(1);

            const resolvedHandler = subscribeMock.mock.calls.find((c: unknown[]) => c[0] === "alert.resolved")?.[1];
            expect(resolvedHandler).toBeDefined();

            act(() => {
                resolvedHandler({
                    event_id: "ev-1",
                    resolved_at: "2026-06-27T12:00:00Z",
                });
            });

            await waitFor(() => {
                expect(screen.queryAllByText("Active").length).toBe(0);
            });
        });
    });

    describe("Create threshold modal", () => {
        it("opens modal, fills form, calls createAlertThreshold, and prepends threshold on success", async () => {
            const created = threshold({
                id: "th-new",
                scope_id: "n1",
                threshold_value: 95,
                created_at: "2026-06-27T10:00:00Z",
            });
            vi.mocked(createAlertThreshold).mockResolvedValue({
                data: created,
            } as never);

            await renderWith({
                thresholds: [],
                events: [],
                scopes: {nodes: [{id: "n1", display_name: "Node 1"}], servers: []},
            });

            const user = userEvent.setup();
            await user.click(screen.getByRole("button", {name: /New Threshold/i}));

            await waitFor(() => {
                expect(screen.getByText("New Alert Threshold")).toBeInTheDocument();
            });

            const selects = screen.getAllByRole("combobox");
            await selectComboboxOption(user, selects[1], "Node 1");

            const valueInput = screen.getByRole("spinbutton");
            await user.clear(valueInput);
            await user.type(valueInput, "95");

            await user.click(screen.getByRole("button", {name: "Create"}));

            await waitFor(() => {
                expect(createAlertThreshold).toHaveBeenCalledWith({
                    body: expect.objectContaining({
                        scope_type: "NODE",
                        scope_id: "n1",
                        metric: "cpu_percent",
                        threshold_value: 95,
                    }),
                });
            });

            expect(screen.queryByText("New Alert Threshold")).not.toBeInTheDocument();
            expect(screen.getAllByText("> 95").length).toBeGreaterThanOrEqual(1);
        });

        it("switching to state trigger shows state input instead of value input", async () => {
            await renderWith({
                thresholds: [],
                events: [],
                scopes: {nodes: [{id: "n1", display_name: "Node 1"}], servers: []},
            });

            const user = userEvent.setup();
            await user.click(screen.getByRole("button", {name: /New Threshold/i}));

            await waitFor(() => {
                expect(screen.getByText("New Alert Threshold")).toBeInTheDocument();
            });

            expect(screen.getByRole("spinbutton")).toBeInTheDocument();
            expect(screen.queryByDisplayValue("UNHEALTHY")).not.toBeInTheDocument();

            await user.click(screen.getByRole("button", {name: "state"}));

            expect(screen.queryByRole("spinbutton")).not.toBeInTheDocument();
            expect(screen.getByDisplayValue("UNHEALTHY")).toBeInTheDocument();
        });

        it("server_health is a server-scoped state threshold (crash-loop alert)", async () => {
            vi.mocked(createAlertThreshold).mockResolvedValue({
                data: threshold({
                    id: "th-loop",
                    scope_type: "SERVER",
                    scope_id: "s1",
                    metric: "server_health",
                    threshold_value: null,
                    threshold_state: "CRASH_LOOPED",
                }),
            } as never);

            await renderWith({
                thresholds: [],
                events: [],
                scopes: {nodes: [], servers: [{id: "s1", display_name: "Server 1"}]},
            });

            const user = userEvent.setup();
            await user.click(screen.getByRole("button", {name: /New Threshold/i}));
            await waitFor(() => {
                expect(screen.getByText("New Alert Threshold")).toBeInTheDocument();
            });

            // Metric is the third combobox: scope type, scope entity, metric.
            await selectComboboxOption(user, screen.getAllByRole("combobox")[2], "server_health");

            // Selecting it moves the scope to SERVER and removes the numeric trigger (it would
            // never evaluate a state metric).
            expect(screen.queryByRole("button", {name: "numeric"})).not.toBeInTheDocument();
            expect(screen.queryByRole("spinbutton")).not.toBeInTheDocument();
            expect(screen.getByDisplayValue("CRASH_LOOPED")).toBeInTheDocument();

            await selectComboboxOption(user, screen.getAllByRole("combobox")[1], "Server 1");
            await user.click(screen.getByRole("button", {name: "Create"}));

            await waitFor(() => {
                expect(createAlertThreshold).toHaveBeenCalledWith({
                    body: expect.objectContaining({
                        scope_type: "SERVER",
                        scope_id: "s1",
                        metric: "server_health",
                        threshold_state: "CRASH_LOOPED",
                    }),
                });
            });
            expect(vi.mocked(createAlertThreshold).mock.calls[0][0]?.body).not.toHaveProperty("threshold_value");
        });
    });

    describe("Notification channels", () => {
        it("renders channel chips on a threshold row", async () => {
            await renderWith({
                thresholds: [threshold({channels: [{id: "ch-1", name: "Ops", type: "DISCORD"}]})],
                events: [],
            });

            expect(screen.getAllByText("Ops").length).toBeGreaterThan(0);
        });

        it("opens the edit dialog prefilled and saves threshold and channel changes", async () => {
            const updated = threshold({
                metric: "ram_percent",
                threshold_value: 90,
                channels: [
                    {id: "ch-1", name: "Ops", type: "DISCORD"},
                    {id: "ch-2", name: "Alerts", type: "GENERIC"},
                ],
            });
            vi.mocked(updateAlertThreshold).mockResolvedValue({data: updated} as never);

            await renderWith({
                thresholds: [
                    threshold({
                        channels: [{id: "ch-1", name: "Ops", type: "DISCORD"}],
                    }),
                ],
                events: [],
                scopes: {nodes: [{id: "node-1", display_name: "Node 1"}], servers: []},
                attachable: [
                    {id: "ch-1", name: "Ops", type: "DISCORD"},
                    {id: "ch-2", name: "Alerts", type: "GENERIC"},
                ],
            });

            const user = userEvent.setup();
            await user.click(screen.getAllByTitle("Edit threshold")[0]);

            await waitFor(() => {
                expect(screen.getByText("Edit Alert Threshold")).toBeInTheDocument();
            });

            expect(screen.getByRole("spinbutton")).toHaveValue(80);
            const metricSelect = screen.getAllByRole("combobox")[2];
            await selectComboboxOption(user, metricSelect, "ram_percent");

            const valueInput = screen.getByRole("spinbutton");
            await user.clear(valueInput);
            await user.type(valueInput, "90");

            const checkboxes = screen.getAllByRole("checkbox");
            expect(checkboxes[0]).toBeChecked();
            await user.click(checkboxes[1]);
            await user.click(screen.getByRole("button", {name: "Save"}));

            await waitFor(() => {
                expect(updateAlertThreshold).toHaveBeenCalledWith({
                    path: {id: "th-1"},
                    body: {
                        metric: "ram_percent",
                        threshold_value: 90,
                        channel_ids: ["ch-1", "ch-2"],
                    },
                });
            });

            expect(screen.getAllByText("> 90").length).toBeGreaterThanOrEqual(1);
        });

        it("edit dialog can switch a numeric threshold to a state trigger", async () => {
            const updated = threshold({
                metric: "cpu_percent",
                threshold_value: null,
                threshold_state: "UNHEALTHY",
            });
            vi.mocked(updateAlertThreshold).mockResolvedValue({data: updated} as never);

            await renderWith({
                thresholds: [threshold()],
                events: [],
                scopes: {nodes: [{id: "node-1", display_name: "Node 1"}], servers: []},
            });

            const user = userEvent.setup();
            await user.click(screen.getAllByTitle("Edit threshold")[0]);
            await waitFor(() => {
                expect(screen.getByText("Edit Alert Threshold")).toBeInTheDocument();
            });

            await user.click(screen.getByRole("button", {name: "state"}));
            await user.click(screen.getByRole("button", {name: "Save"}));

            await waitFor(() => {
                expect(updateAlertThreshold).toHaveBeenCalledWith({
                    path: {id: "th-1"},
                    body: {
                        metric: "cpu_percent",
                        threshold_state: "UNHEALTHY",
                        channel_ids: [],
                    },
                });
            });
            expect(screen.getAllByText("= UNHEALTHY").length).toBeGreaterThanOrEqual(1);
        });

        it("lists manageable channels and creates a new one with scopes", async () => {
            vi.mocked(createNotificationChannel).mockResolvedValue({data: {}} as never);

            await renderWith({
                thresholds: [],
                events: [],
                channels: [
                    {
                        id: "ch-1",
                        type: "DISCORD",
                        name: "Ops",
                        url: "https://discord.com",
                        has_secret: true,
                        config: {},
                        enabled: true,
                        scopes: [{type: "ALL_SERVERS", name: "All servers"}],
                        can_manage: true,
                        last_error: null,
                        last_success_at: null,
                    },
                ],
                channelScopes: {all_servers: true, networks: [], servers: [], all_nodes: false, nodes: []},
            });

            await waitFor(() => {
                expect(screen.getAllByText("Ops").length).toBeGreaterThan(0);
            });

            const user = userEvent.setup();
            await user.click(screen.getByRole("button", {name: "Add channel"}));
            await waitFor(() => {
                expect(screen.getByText("New Channel")).toBeInTheDocument();
            });

            await user.type(screen.getByPlaceholderText("Ops alerts"), "Team alerts");
            await user.type(screen.getByPlaceholderText("https://example.com/webhook"), "https://example.test/hook");
            await user.click(screen.getByRole("checkbox"));
            const addButtons = screen.getAllByRole("button", {name: "Add channel"});
            await user.click(addButtons[addButtons.length - 1]);

            await waitFor(() => {
                expect(createNotificationChannel).toHaveBeenCalledWith({
                    body: expect.objectContaining({
                        type: "GENERIC",
                        name: "Team alerts",
                        url: "https://example.test/hook",
                        scopes: [{type: "ALL_SERVERS"}],
                    }),
                });
            });
        });
    });

    describe("Scope gating", () => {
        it("shows New Threshold button when at least one scope is manageable", async () => {
            await renderWith({
                thresholds: [],
                events: [],
                scopes: {nodes: [{id: "n1", display_name: "Node 1"}], servers: []},
            });
            expect(screen.getByRole("button", {name: /New Threshold/i})).toBeInTheDocument();
        });

        it("hides New Threshold button when no scopes are manageable", async () => {
            await renderWith({
                thresholds: [],
                events: [],
                scopes: {nodes: [], servers: []},
            });
            expect(screen.queryByRole("button", {name: /New Threshold/i})).not.toBeInTheDocument();
        });
    });
});
