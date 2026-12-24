"use client";

import {useCallback, useMemo} from "react";
import {getServerMetrics} from "@/lib/generated/sdk.gen";
import {fmtBytes, fmtMb} from "@/lib/utils/format";
import {MetricsTab as SharedMetricsTab} from "@/components/metrics/metrics-tab";
import type {MetricChartSpec, MetricPoint, MetricsLive, MetricsWindow} from "@/components/metrics/metrics-tab";

type MetricsPoint = MetricPoint & {
    cpu: number;
    ramUsed: number;
    netIn: number;
    netOut: number;
    blockIn: number;
    blockOut: number;
    heapUsed: number | null;
    heapMax: number | null;
};

/**
 * Server container metrics adapter: historical series from the range endpoint and live samples
 * from `server.metrics`, rendered by the shared MetricsTab.
 */
export function MetricsTab({serverId, ramLimitMb}: {serverId: string; ramLimitMb: number}) {
    const loadRange = useCallback(
        async ({fromIso, toIso}: MetricsWindow) => {
            const {data} = await getServerMetrics({
                path: {id: serverId},
                query: {from: fromIso, to: toIso},
            });
            if (!data) return [];
            const series = data.series;
            const heapUsedByT = new Map(series.heap_used_bytes?.map((p) => [p.t, p.v]) ?? []);
            const heapMaxByT = new Map(series.heap_max_bytes?.map((p) => [p.t, p.v]) ?? []);
            return series.cpu_percent.map((p, i) => ({
                t: p.t,
                ts: new Date(p.t).getTime(),
                cpu: p.v,
                ramUsed: series.ram_used_mb[i]?.v ?? 0,
                netIn: series.net_in_bytes[i]?.v ?? 0,
                netOut: series.net_out_bytes[i]?.v ?? 0,
                blockIn: series.block_in_bytes?.[i]?.v ?? 0,
                blockOut: series.block_out_bytes?.[i]?.v ?? 0,
                heapUsed: heapUsedByT.get(p.t) ?? null,
                heapMax: heapMaxByT.get(p.t) ?? null,
            }));
        },
        [serverId],
    );

    const live = useMemo<MetricsLive<MetricsPoint>>(
        () => ({
            event: "server.metrics",
            map: (payload) => {
                if (!("server_id" in payload) || payload.server_id !== serverId) return null;
                const t = payload.recorded_at ?? new Date().toISOString();
                return {
                    t,
                    ts: new Date(t).getTime(),
                    cpu: payload.cpu_percent ?? 0,
                    ramUsed: payload.ram_used_mb ?? 0,
                    netIn: payload.net_in_bytes ?? 0,
                    netOut: payload.net_out_bytes ?? 0,
                    blockIn: payload.block_in_bytes ?? 0,
                    blockOut: payload.block_out_bytes ?? 0,
                    heapUsed: payload.heap_used_bytes ?? null,
                    heapMax: payload.heap_max_bytes ?? null,
                };
            },
        }),
        [serverId],
    );

    const charts = useMemo<MetricChartSpec<MetricsPoint>[]>(
        () => [
            {
                title: "CPU Utilization",
                series: [{key: "cpu", label: "CPU", color: "var(--accent)"}],
                formatValue: (v) => `${v.toFixed(1)}%`,
                formatAxis: (v) => `${v}%`,
                yDomain: [0, 100],
            },
            {
                title: "RAM Usage",
                series: [{key: "ramUsed", label: "RAM Used", color: "var(--healthy)"}],
                formatValue: fmtMb,
                formatAxis: fmtMb,
                reference: () => (ramLimitMb > 0 ? {value: ramLimitMb, label: `Limit ${fmtMb(ramLimitMb)}`} : null),
            },
            {
                title: "JVM Heap",
                series: [{key: "heapUsed", label: "Heap Used", color: "var(--accent-bright)"}],
                formatValue: fmtBytes,
                formatAxis: fmtBytes,
                filter: (points) => points.filter((p) => p.heapUsed != null),
                hideWhenEmpty: true,
                reference: (points) => {
                    const lastHeapMax = points.at(-1)?.heapMax ?? null;
                    return lastHeapMax != null && lastHeapMax > 0
                        ? {value: lastHeapMax, label: `Max ${fmtBytes(lastHeapMax)}`}
                        : null;
                },
            },
            {
                title: "Network I/O",
                series: [
                    {key: "netIn", label: "Net \u2193", color: "var(--healthy)"},
                    {key: "netOut", label: "Net \u2191", color: "var(--accent)"},
                ],
                formatValue: fmtBytes,
                formatAxis: fmtBytes,
            },
            {
                title: "Block I/O",
                series: [
                    {key: "blockIn", label: "Read", color: "var(--warning)"},
                    {key: "blockOut", label: "Write", color: "var(--accent)"},
                ],
                formatValue: fmtBytes,
                formatAxis: fmtBytes,
            },
        ],
        [ramLimitMb],
    );

    return <SharedMetricsTab loadRange={loadRange} live={live} charts={charts} />;
}
