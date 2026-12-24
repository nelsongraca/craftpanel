"use client";

import {useCallback, useMemo} from "react";
import {getNodeMetrics} from "@/lib/generated/sdk.gen";
import {fmtBytes, fmtMb} from "@/lib/utils/format";
import {MetricsTab as SharedMetricsTab} from "@/components/metrics/metrics-tab";
import type {MetricChartSpec, MetricPoint, MetricsLive, MetricsWindow} from "@/components/metrics/metrics-tab";

type MetricsPoint = MetricPoint & {
    cpu: number;
    ramUsed: number;
    ramTotal: number;
    diskUsed: number;
    diskTotal: number;
    netIn: number;
    netOut: number;
};

/**
 * Node metrics adapter: historical series from the range endpoint and live samples from
 * `node.metrics`, rendered by the shared MetricsTab.
 */
export function MetricsTab({nodeId}: {nodeId: string}) {
    const loadRange = useCallback(
        async ({fromIso, toIso}: MetricsWindow) => {
            const {data} = await getNodeMetrics({
                path: {id: nodeId},
                query: {from: fromIso, to: toIso},
            });
            if (!data) return [];
            return data.timestamps.map((t, i) => ({
                t,
                ts: new Date(t).getTime(),
                cpu: data.cpu_percent[i] ?? 0,
                ramUsed: data.ram_used_mb[i] ?? 0,
                ramTotal: data.ram_total_mb[i] ?? 0,
                diskUsed: data.disk_used_bytes[i] ?? 0,
                diskTotal: data.disk_total_bytes[i] ?? 0,
                netIn: data.net_in_bytes[i] ?? 0,
                netOut: data.net_out_bytes[i] ?? 0,
            }));
        },
        [nodeId],
    );

    const live = useMemo<MetricsLive<MetricsPoint>>(
        () => ({
            event: "node.metrics",
            map: (payload) => {
                if (!("node_id" in payload) || payload.node_id !== nodeId) return null;
                const t = payload.recorded_at ?? new Date().toISOString();
                return {
                    t,
                    ts: new Date(t).getTime(),
                    cpu: payload.cpu_percent ?? 0,
                    ramUsed: payload.ram_used_mb ?? 0,
                    ramTotal: payload.ram_total_mb ?? 0,
                    diskUsed: payload.disk_used_bytes ?? 0,
                    diskTotal: payload.disk_total_bytes ?? 0,
                    netIn: payload.net_in_bytes ?? 0,
                    netOut: payload.net_out_bytes ?? 0,
                };
            },
        }),
        [nodeId],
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
                reference: (points) => {
                    const lastRamTotal = points.at(-1)?.ramTotal ?? 0;
                    return lastRamTotal > 0 ? {value: lastRamTotal, label: `Total ${fmtMb(lastRamTotal)}`} : null;
                },
            },
            {
                title: "Disk Usage",
                series: [{key: "diskUsed", label: "Disk Used", color: "var(--warning)"}],
                formatValue: fmtBytes,
                formatAxis: fmtBytes,
                reference: (points) => {
                    const lastDiskTotal = points.at(-1)?.diskTotal ?? 0;
                    return lastDiskTotal > 0 ? {value: lastDiskTotal, label: `Total ${fmtBytes(lastDiskTotal)}`} : null;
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
        ],
        [],
    );

    return <SharedMetricsTab loadRange={loadRange} live={live} charts={charts} />;
}
