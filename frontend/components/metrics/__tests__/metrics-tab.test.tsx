import {act, render, screen, waitFor} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import {beforeEach, describe, expect, it, vi} from "vitest";
import {MetricsTab, metricsWindow} from "../metrics-tab";
import type {MetricChartSpec, MetricPoint, MetricsWindow} from "../metrics-tab";

const {subscribeMock} = vi.hoisted(() => ({subscribeMock: vi.fn(() => vi.fn())}));

vi.mock("@/lib/ws-context", () => ({
    useWs: () => ({subscribe: subscribeMock}),
}));

type Point = MetricPoint & {cpu: number};

const live = {
    event: "node.metrics" as const,
    map: (payload: Record<string, unknown>) =>
        payload.node_id === "n1"
            ? {
                  t: String(payload.recorded_at),
                  ts: new Date(String(payload.recorded_at)).getTime(),
                  cpu: Number(payload.cpu_percent),
              }
            : null,
};

function chartSpec(onPoints?: (points: Point[]) => void): MetricChartSpec<Point>[] {
    return [
        {
            title: "CPU Utilization",
            series: [{key: "cpu", label: "CPU", color: "var(--accent)"}],
            formatValue: (v) => `${v.toFixed(1)}%`,
            reference: (points) => {
                onPoints?.(points);
                return null;
            },
        },
    ];
}

describe("MetricsTab", () => {
    beforeEach(() => {
        subscribeMock.mockClear();
    });

    it("shows the loading skeleton and then renders charts", async () => {
        let resolve!: (points: Point[]) => void;
        const loadRange = vi.fn(
            () =>
                new Promise<Point[]>((r) => {
                    resolve = r;
                }),
        );
        const t = new Date().toISOString();
        render(<MetricsTab loadRange={loadRange} live={live} charts={chartSpec()} />);

        expect(document.querySelectorAll(".animate-pulse").length).toBeGreaterThan(0);
        resolve([{t, ts: new Date(t).getTime(), cpu: 12}]);
        await waitFor(() => expect(screen.getByText("CPU Utilization")).toBeInTheDocument());
    });

    it("shows the empty state when the loader returns no points", async () => {
        const loadRange = vi.fn(async () => [] as Point[]);
        render(<MetricsTab loadRange={loadRange} live={live} charts={chartSpec()} />);

        await waitFor(() => expect(screen.getByText(/No metrics available/i)).toBeInTheDocument());
    });

    it("re-loads with the selected range window when a range button is clicked", async () => {
        const loadRange = vi.fn(async () => {
            const t = new Date().toISOString();
            return [{t, ts: new Date(t).getTime(), cpu: 12}];
        });
        render(<MetricsTab loadRange={loadRange} live={live} charts={chartSpec()} />);
        await waitFor(() => expect(screen.getByText("CPU Utilization")).toBeInTheDocument());

        await userEvent.setup().click(screen.getByRole("button", {name: "6h"}));

        await waitFor(() => expect(loadRange).toHaveBeenCalledTimes(2));
        const window: MetricsWindow = loadRange.mock.calls[1][0];
        expect(window.range).toBe("6h");
        expect(window.toMs - window.fromMs).toBe(6 * 3600 * 1000);
        expect(new Date(window.toIso).getTime() - new Date(window.fromIso).getTime()).toBe(6 * 3600 * 1000);
    });

    it("appends live WS samples, ignores other entities, and drops samples outside the range", async () => {
        let seen: Point[] = [];
        const t = new Date().toISOString();
        const loadRange = vi.fn(async () => [{t, ts: new Date(t).getTime(), cpu: 12}]);
        render(<MetricsTab loadRange={loadRange} live={live} charts={chartSpec((points) => (seen = points))} />);
        await waitFor(() => expect(screen.getByText("CPU Utilization")).toBeInTheDocument());

        const handler = subscribeMock.mock.calls[0][1] as (payload: Record<string, unknown>) => void;
        const now = Date.now();
        act(() => {
            handler({node_id: "n1", recorded_at: new Date(now).toISOString(), cpu_percent: 42});
        });
        expect(seen.some((p) => p.cpu === 42)).toBe(true);

        act(() => {
            handler({node_id: "other", recorded_at: new Date(now).toISOString(), cpu_percent: 99});
        });
        expect(seen.some((p) => p.cpu === 99)).toBe(false);

        act(() => {
            handler({node_id: "n1", recorded_at: new Date(now - 2 * 3600 * 1000).toISOString(), cpu_percent: 77});
        });
        expect(seen.some((p) => p.cpu === 77)).toBe(false);
    });

    it("filters chart points and hides empty optional charts", async () => {
        const t = new Date().toISOString();
        const loadRange = vi.fn(async () => [{t, ts: new Date(t).getTime(), cpu: 12}]);
        const charts: MetricChartSpec<Point>[] = [
            ...chartSpec(),
            {
                title: "JVM Heap",
                series: [{key: "cpu", label: "Heap", color: "var(--accent-bright)"}],
                formatValue: (v) => `${v}`,
                filter: () => [],
                hideWhenEmpty: true,
            },
        ];
        render(<MetricsTab loadRange={loadRange} live={live} charts={charts} />);

        await waitFor(() => expect(screen.getByText("CPU Utilization")).toBeInTheDocument());
        expect(screen.queryByText("JVM Heap")).not.toBeInTheDocument();
    });

    it("metricsWindow computes the selected range bounds", () => {
        const now = Date.parse("2026-01-01T12:00:00Z");
        const window = metricsWindow("24h", now);
        expect(window.fromMs).toBe(now - 24 * 3600 * 1000);
        expect(window.toIso).toBe("2026-01-01T12:00:00.000Z");
    });
});
