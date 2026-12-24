"use client";

import {useEffect, useRef, useState} from "react";
import {CartesianGrid, Line, LineChart, ReferenceLine, ResponsiveContainer, Tooltip, XAxis, YAxis} from "recharts";
import {useWs} from "@/lib/ws-context";
import type {ServerEventMap} from "@/lib/ws-events";
import {Empty, EmptyDescription} from "@/components/ui/empty";
import {Skeleton} from "@/components/ui/skeleton";

export type TimeRange = "1h" | "6h" | "24h";
export const TIME_RANGE_HOURS: Record<TimeRange, number> = {"1h": 1, "6h": 6, "24h": 24};
const HOUR_MS = 3600 * 1000;
const MAX_BUFFER = 10_000;

export interface MetricPoint {
    t: string;
    ts: number;
}

/** The time window a loader should query for one range selection. */
export interface MetricsWindow {
    range: TimeRange;
    fromMs: number;
    toMs: number;
    fromIso: string;
    toIso: string;
}

export interface MetricSeriesSpec<P extends MetricPoint> {
    key: Extract<keyof P, string>;
    label: string;
    color: string;
}

export interface MetricReferenceLine {
    value: number;
    label: string;
}

export interface MetricChartSpec<P extends MetricPoint> {
    title: string;
    series: MetricSeriesSpec<P>[];
    formatValue: (value: number) => string;
    /** Y-axis tick formatter; defaults to [formatValue]. */
    formatAxis?: (value: number) => string;
    yDomain?: [number, number];
    /** Optional limit/total reference line derived from the chart's points. */
    reference?: (points: P[]) => MetricReferenceLine | null;
    /** Optional point filter (e.g. JVM heap samples only). */
    filter?: (points: P[]) => P[];
    /** Hide the whole chart when the filtered data set is empty. */
    hideWhenEmpty?: boolean;
}

type LivePayload = ServerEventMap["node.metrics"] | ServerEventMap["server.metrics"];

export interface MetricsLive<P extends MetricPoint> {
    event: "node.metrics" | "server.metrics";
    /** Maps a WS payload to a live point, or null when it belongs to another entity. */
    map: (payload: LivePayload) => P | null;
}

export interface MetricsTabProps<P extends MetricPoint> {
    loadRange: (window: MetricsWindow) => Promise<P[]>;
    live: MetricsLive<P>;
    charts: MetricChartSpec<P>[];
}

export function metricsWindow(range: TimeRange, nowMs: number = Date.now()): MetricsWindow {
    const toIso = new Date(nowMs).toISOString();
    const fromIso = new Date(nowMs - TIME_RANGE_HOURS[range] * HOUR_MS).toISOString();
    return {
        range,
        fromMs: nowMs - TIME_RANGE_HOURS[range] * HOUR_MS,
        toMs: nowMs,
        fromIso,
        toIso,
    };
}

function fmtAxisTime(t: string) {
    return new Date(t).toLocaleTimeString([], {hour: "2-digit", minute: "2-digit"});
}

const chartStyle = {
    cartesianGrid: {strokeDasharray: "3 3", stroke: "var(--border)"},
    xAxis: {tick: {fill: "var(--text-muted)", fontSize: 10}, tickLine: false, axisLine: false},
    yAxis: {tick: {fill: "var(--text-muted)", fontSize: 10}, tickLine: false, axisLine: false, width: 52},
    tooltip: {
        contentStyle: {
            background: "var(--surface-higher)",
            border: "1px solid var(--border)",
            borderRadius: 4,
            fontSize: 11,
            color: "var(--text-primary)",
        },
    },
};

/**
 * The one resource-history surface for nodes and server containers: owns the time-range selector,
 * historical loading for the selected window, the point buffer, live WS appends, loading/empty
 * states, and chart rendering. Pages supply only a loader, a live-payload mapper, and chart specs.
 */
export function MetricsTab<P extends MetricPoint>({loadRange, live, charts}: MetricsTabProps<P>) {
    const [range, setRange] = useState<TimeRange>("1h");
    const [loading, setLoading] = useState(true);
    const [buffer, setBuffer] = useState<P[]>([]);
    const {subscribe} = useWs();

    const liveRef = useRef(live);
    useEffect(() => {
        liveRef.current = live;
    }, [live]);

    useEffect(() => {
        let cancelled = false;
        setLoading(true);
        void (async () => {
            try {
                const points = await loadRange(metricsWindow(range));
                if (!cancelled) setBuffer(points);
            } catch {
                if (!cancelled) setBuffer([]);
            } finally {
                if (!cancelled) setLoading(false);
            }
        })();
        return () => {
            cancelled = true;
        };
    }, [loadRange, range]);

    useEffect(() => {
        return subscribe(live.event, (payload) => {
            const point = liveRef.current.map(payload as LivePayload);
            if (!point) return;
            setBuffer((prev) => {
                const cutoff = Date.now() - TIME_RANGE_HOURS[range] * HOUR_MS;
                const next = [...prev, point].filter((p) => p.ts >= cutoff);
                return next.length > MAX_BUFFER ? next.slice(-MAX_BUFFER) : next;
            });
        });
    }, [subscribe, live.event, range]);

    if (loading) {
        return (
            <div className="space-y-4 px-4 py-6">
                {Array.from({length: 3}).map((_, i) => (
                    <Skeleton key={i} className="h-40 bg-surface" />
                ))}
            </div>
        );
    }

    const cutoff = TIME_RANGE_HOURS[range] * HOUR_MS;
    const now = new Date().getTime();
    const points = buffer.filter((p) => p.ts >= now - cutoff);

    if (points.length === 0) {
        return (
            <div className="px-4 py-10">
                <Empty className="rounded-md border-2 border-border py-10">
                    <EmptyDescription>No metrics available for the selected time range</EmptyDescription>
                </Empty>
            </div>
        );
    }

    return (
        <div className="space-y-6 px-4 py-6">
            <div className="flex items-center gap-1">
                {(["1h", "6h", "24h"] as TimeRange[]).map((r) => (
                    <button
                        key={r}
                        onClick={() => setRange(r)}
                        className={[
                            "rounded border px-3 py-1 font-heading text-xs font-bold tracking-widest uppercase transition-colors",
                            range === r
                                ? "border-accent bg-accent text-on-accent"
                                : "border-border text-text-muted hover:bg-surface-high hover:text-text-primary",
                        ].join(" ")}
                    >
                        {r}
                    </button>
                ))}
            </div>

            {charts.map((chart) => {
                const data = chart.filter ? chart.filter(points) : points;
                if (data.length === 0 && chart.hideWhenEmpty) return null;
                const reference = chart.reference?.(data) ?? null;
                const axisFormat = chart.formatAxis ?? chart.formatValue;
                return (
                    <div key={chart.title} className="rounded border border-border bg-surface p-4">
                        <p className="mb-4 font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                            {chart.title}
                        </p>
                        {chart.series.length > 1 && (
                            <div className="mb-3 flex items-center gap-4">
                                {chart.series.map((series) => (
                                    <div key={series.key} className="flex items-center gap-1.5">
                                        <div className="h-0.5 w-3 rounded" style={{background: series.color}} />
                                        <span className="font-mono text-xs text-text-muted">{series.label}</span>
                                    </div>
                                ))}
                            </div>
                        )}
                        <ResponsiveContainer width="100%" height={140}>
                            <LineChart data={data} margin={{top: 0, right: 8, bottom: 0, left: 0}}>
                                <CartesianGrid {...chartStyle.cartesianGrid} />
                                <XAxis dataKey="t" tickFormatter={fmtAxisTime} {...chartStyle.xAxis} />
                                <YAxis domain={chart.yDomain} tickFormatter={axisFormat} {...chartStyle.yAxis} />
                                <Tooltip
                                    {...chartStyle.tooltip}
                                    // eslint-disable-next-line @typescript-eslint/no-explicit-any
                                    formatter={(v: any, name: any) => {
                                        const series = chart.series.find((s) => s.key === name);
                                        return [chart.formatValue(Number(v)), series?.label ?? String(name)];
                                    }}
                                    // eslint-disable-next-line @typescript-eslint/no-explicit-any
                                    labelFormatter={(t: any) => fmtAxisTime(String(t))}
                                />
                                {reference && (
                                    <ReferenceLine
                                        y={reference.value}
                                        stroke="var(--border)"
                                        strokeDasharray="4 2"
                                        label={{
                                            value: reference.label,
                                            fill: "var(--text-muted)",
                                            fontSize: 10,
                                            position: "insideTopRight",
                                        }}
                                    />
                                )}
                                {chart.series.map((series) => (
                                    <Line
                                        key={series.key}
                                        type="monotone"
                                        dataKey={series.key}
                                        stroke={series.color}
                                        strokeWidth={1.5}
                                        dot={false}
                                    />
                                ))}
                            </LineChart>
                        </ResponsiveContainer>
                    </div>
                );
            })}
        </div>
    );
}
