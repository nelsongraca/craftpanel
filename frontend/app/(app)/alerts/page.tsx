"use client";

import {useEffect, useState} from "react";
import {AlertTriangle, CheckCircle, Pencil, Plus, Trash2, X} from "lucide-react";
import {
    createAlertThreshold,
    deleteAlertThreshold,
    listAlertEvents,
    listAlertScopes,
    listAlertThresholds,
    listAttachableNotificationChannels,
    updateAlertThreshold,
} from "@/lib/generated/sdk.gen";
import type {
    AlertScopeTargetsResponse,
    CreateAlertThresholdRequest as CreateRequest,
    NotificationChannelAttachableResponse,
    UpdateAlertThresholdRequest as UpdateRequest,
} from "@/lib/generated/types.gen";
import type {AlertEvent, AlertThreshold} from "@/lib/types";
import {useResourceList} from "@/lib/hooks/useResourceList";
import {useWs} from "@/lib/ws-context";
import {timeAgo} from "@/lib/utils/format";
import {Dialog, DialogContent, DialogHeader, DialogTitle, DialogFooter} from "@/components/ui/dialog";
import {SelectField, BTN_PRIMARY} from "@/components/ui/form-elements";
import {SmartList, type SmartListColumn} from "@/components/ui/smart-list";
import PageHeader from "@/app/components/PageHeader";
import {NotificationChannelsSection} from "@/components/notifications/NotificationChannelsSection";

async function loadThresholds() {
    const {data} = await listAlertThresholds();
    return {data: data?.thresholds};
}

// ── Helpers ───────────────────────────────────────────────────────────────────

const METRICS = ["cpu_percent", "ram_percent", "net_in_bytes", "net_out_bytes", "disk_used_percent", "server_health"];

/**
 * `server_health` is a state metric: it matches the agent-reported server status, which is how a
 * crash loop alerts (state = CRASH_LOOPED). Numeric thresholds never evaluate it.
 */
const SERVER_HEALTH_METRIC = "server_health";
const SERVER_STATUSES = ["STOPPED", "STARTING", "HEALTHY", "STOPPING", "UNHEALTHY", "CRASH_LOOPED"];

// ── Columns ───────────────────────────────────────────────────────────────────

const THRESHOLD_COLUMNS: SmartListColumn<AlertThreshold>[] = [
    {
        key: "scope_type",
        header: "Scope",
        title: true,
        render: (t) => (
            <span
                className={`inline-block rounded border px-1.5 py-0.5 font-heading text-xs font-bold tracking-wider uppercase ${
                    t.scope_type === "NODE"
                        ? "border-border bg-surface-high text-text-dim"
                        : "border-accent/30 bg-accent/5 text-accent"
                }`}
            >
                {t.scope_type}
            </span>
        ),
    },
    {
        key: "scope_name",
        header: "Target",
        render: (t) => (
            <span className="text-text-primary" title={t.scope_id}>
                {t.scope_name ?? `${t.scope_id.slice(0, 8)}…`}
            </span>
        ),
    },
    {key: "metric", header: "Metric", render: (t) => <span className="text-text-primary">{t.metric}</span>},
    {
        key: "channels",
        header: "Channels",
        render: (t) =>
            t.channels.length === 0 ? (
                <span className="text-text-muted">—</span>
            ) : (
                <div className="flex max-w-[220px] flex-wrap gap-1">
                    {t.channels.map((channel) => (
                        <span
                            key={channel.id}
                            className="rounded border border-border bg-surface-high px-1.5 py-0.5 text-xs text-text-dim"
                        >
                            {channel.name}
                        </span>
                    ))}
                </div>
            ),
    },
    {
        key: "trigger",
        header: "Trigger",
        render: (t) =>
            t.threshold_value != null ? (
                <span className="text-warning">&gt; {t.threshold_value}</span>
            ) : (
                <span className="text-text-dim">= {t.threshold_state}</span>
            ),
    },
    {
        key: "created",
        header: "Created",
        render: (t) => <span className="text-text-muted">{timeAgo(t.created_at)}</span>,
    },
];

const EVENT_COLUMNS: SmartListColumn<AlertEvent>[] = [
    {
        key: "state",
        header: "State",
        hiddenOnMobile: true,
        render: (e) =>
            e.resolved_at ? (
                <CheckCircle size={14} strokeWidth={2} className="text-healthy" />
            ) : (
                <AlertTriangle size={14} strokeWidth={2} className="text-error" />
            ),
    },
    {
        key: "message",
        header: "Message",
        title: true,
        render: (e) => <span className="max-w-xs truncate text-text-primary">{e.message}</span>,
    },
    {
        key: "threshold",
        header: "Threshold",
        render: (e) => <span className="text-text-muted">{e.threshold_id.slice(0, 8)}…</span>,
    },
    {key: "fired", header: "Fired", render: (e) => <span className="text-text-muted">{timeAgo(e.fired_at)}</span>},
    {
        key: "resolved",
        header: "Resolved",
        render: (e) =>
            e.resolved_at ? (
                <span className="text-text-muted">{timeAgo(e.resolved_at)}</span>
            ) : (
                <span className="font-heading text-xs font-bold tracking-wider text-error uppercase">Active</span>
            ),
    },
];

// ── Sub-components ────────────────────────────────────────────────────────────

function SectionHeader({title, action}: {title: string; action?: React.ReactNode}) {
    return (
        <div className="mb-4 flex items-center justify-between">
            <h2 className="font-heading text-xs font-bold tracking-widest text-text-muted uppercase">{title}</h2>
            {action}
        </div>
    );
}

// ── Create / edit modal ───────────────────────────────────────────────────────

function ThresholdDialog({
    scopes,
    threshold,
    onClose,
    onSaved,
}: {
    scopes: AlertScopeTargetsResponse;
    threshold?: AlertThreshold;
    onClose: () => void;
    onSaved: (threshold: AlertThreshold) => void;
}) {
    const editing = threshold !== undefined;
    const [open, setOpen] = useState(true);
    const [scopeType, setScopeType] = useState<"NODE" | "SERVER">(
        threshold ? (threshold.scope_type === "NODE" ? "NODE" : "SERVER") : scopes.nodes.length > 0 ? "NODE" : "SERVER",
    );
    const [scopeId, setScopeId] = useState(threshold?.scope_id ?? "");
    const [metric, setMetric] = useState(threshold?.metric ?? METRICS[0]);
    const [valueType, setValueType] = useState<"numeric" | "state">(
        threshold?.threshold_state != null ? "state" : "numeric",
    );
    const [thresholdValue, setThresholdValue] = useState(threshold?.threshold_value?.toString() ?? "80");
    const [thresholdState, setThresholdState] = useState(threshold?.threshold_state ?? "UNHEALTHY");
    const [saving, setSaving] = useState(false);
    const [error, setError] = useState<string | null>(null);
    const [channels, setChannels] = useState<NotificationChannelAttachableResponse[]>([]);
    const [channelIds, setChannelIds] = useState<string[]>(threshold?.channels.map((channel) => channel.id) ?? []);

    // `server_health` only exists per server; hide it when the caller has no server scope or is
    // editing a node threshold (the scope is immutable on edit).
    const showServerHealth =
        threshold?.scope_type !== "NODE" && (scopes.servers.length > 0 || threshold?.metric === SERVER_HEALTH_METRIC);
    const metrics = showServerHealth ? METRICS : METRICS.filter((m) => m !== SERVER_HEALTH_METRIC);

    useEffect(() => {
        setChannels([]);
        if (!scopeId.trim()) return;
        let cancelled = false;
        void listAttachableNotificationChannels({query: {scope_type: scopeType, scope_id: scopeId}}).then(({data}) => {
            if (!cancelled) setChannels(data?.channels ?? []);
        });
        return () => {
            cancelled = true;
        };
    }, [scopeType, scopeId]);

    function handleScopeTypeChange(t: "NODE" | "SERVER") {
        setScopeType(t);
        setScopeId("");
        setChannelIds([]);
        // server_health only exists per server; a node-scoped state threshold would never evaluate.
        if (t === "NODE" && metric === SERVER_HEALTH_METRIC) {
            setMetric(METRICS[0]);
            setValueType("numeric");
        }
    }

    function handleScopeIdChange(id: string) {
        setScopeId(id);
        setChannelIds([]);
    }

    function handleMetricChange(m: string) {
        setMetric(m);
        if (m === SERVER_HEALTH_METRIC) {
            setValueType("state");
            setThresholdState("CRASH_LOOPED");
            if (!editing && scopeType !== "SERVER") {
                setScopeType("SERVER");
                setScopeId("");
                setChannelIds([]);
            }
        }
    }

    function handleClose() {
        setOpen(false);
        onClose();
    }

    async function submit() {
        setSaving(true);
        setError(null);
        const trigger =
            valueType === "numeric" ? {threshold_value: parseFloat(thresholdValue)} : {threshold_state: thresholdState};
        if (threshold) {
            const body: UpdateRequest = {
                metric,
                ...trigger,
                channel_ids: channelIds,
            };
            const {error, data} = await updateAlertThreshold({path: {id: threshold.id}, body});
            setSaving(false);
            if (error || !data) {
                setError(error?.message ?? "Failed to update threshold");
                return;
            }
            onSaved(data);
        } else {
            const body: CreateRequest = {
                scope_type: scopeType,
                scope_id: scopeId.trim(),
                metric,
                ...trigger,
                channel_ids: channelIds,
            };
            const {error, data} = await createAlertThreshold({body});
            setSaving(false);
            if (error || !data) {
                setError(error?.message ?? "Failed to create threshold");
                return;
            }
            onSaved(data);
        }
        handleClose();
    }

    return (
        <Dialog open={open} onOpenChange={setOpen}>
            <DialogContent className="w-full max-w-md">
                <DialogHeader>
                    <DialogTitle>{editing ? "Edit Alert Threshold" : "New Alert Threshold"}</DialogTitle>
                </DialogHeader>

                {error && <p className="text-xs text-error">{error}</p>}

                <div className="space-y-4">
                    <div className="space-y-1">
                        <label className="font-heading text-xs font-bold tracking-wider text-text-muted uppercase">
                            Scope Type
                        </label>
                        <SelectField
                            surface="bg"
                            fieldSize="sm"
                            className="w-full"
                            value={scopeType}
                            disabled={editing}
                            onChange={(e) => handleScopeTypeChange(e.target.value as "NODE" | "SERVER")}
                        >
                            {scopes.nodes.length > 0 && <option value="NODE">Node</option>}
                            {scopes.servers.length > 0 && <option value="SERVER">Server</option>}
                        </SelectField>
                    </div>

                    <div className="space-y-1">
                        <label className="font-heading text-xs font-bold tracking-wider text-text-muted uppercase">
                            {scopeType === "NODE" ? "Node" : "Server"}
                        </label>
                        <SelectField
                            surface="bg"
                            fieldSize="sm"
                            className="w-full"
                            value={scopeId}
                            disabled={editing}
                            onChange={(e) => handleScopeIdChange(e.target.value)}
                        >
                            <option value="">- select -</option>
                            {(scopeType === "NODE" ? scopes.nodes : scopes.servers).map((item) => (
                                <option key={item.id} value={item.id}>
                                    {item.display_name}
                                </option>
                            ))}
                        </SelectField>
                    </div>

                    {scopeId.trim() && (
                        <div className="space-y-1">
                            <label className="font-heading text-xs font-bold tracking-wider text-text-muted uppercase">
                                Notify Channels
                            </label>
                            {channels.length === 0 ? (
                                <p className="text-xs text-text-muted">
                                    No notification channels can be attached to this scope.
                                </p>
                            ) : (
                                <div className="max-h-32 space-y-1 overflow-y-auto rounded border border-border bg-bg p-2">
                                    {channels.map((channel) => (
                                        <label
                                            key={channel.id}
                                            className="flex items-center gap-2 text-xs text-text-primary"
                                        >
                                            <input
                                                type="checkbox"
                                                checked={channelIds.includes(channel.id)}
                                                onChange={() =>
                                                    setChannelIds((current) =>
                                                        current.includes(channel.id)
                                                            ? current.filter((value) => value !== channel.id)
                                                            : [...current, channel.id],
                                                    )
                                                }
                                            />
                                            <span className="font-heading text-xs font-bold tracking-wider text-text-dim uppercase">
                                                {channel.type}
                                            </span>
                                            {channel.name}
                                        </label>
                                    ))}
                                </div>
                            )}
                        </div>
                    )}

                    <div className="space-y-1">
                        <label className="font-heading text-xs font-bold tracking-wider text-text-muted uppercase">
                            Metric
                        </label>
                        <SelectField
                            surface="bg"
                            fieldSize="sm"
                            className="w-full"
                            value={metric}
                            onChange={(e) => handleMetricChange(e.target.value)}
                        >
                            {metrics.map((m) => (
                                <option key={m} value={m}>
                                    {m}
                                </option>
                            ))}
                        </SelectField>
                    </div>

                    {metric !== SERVER_HEALTH_METRIC && (
                        <div className="space-y-1">
                            <label className="font-heading text-xs font-bold tracking-wider text-text-muted uppercase">
                                Trigger Type
                            </label>
                            <div className="flex gap-2">
                                {(["numeric", "state"] as const).map((t) => (
                                    <button
                                        key={t}
                                        onClick={() => setValueType(t)}
                                        className={`flex-1 rounded border py-1.5 font-heading text-xs font-bold tracking-wider uppercase transition-colors ${
                                            valueType === t
                                                ? "border-accent bg-accent/10 text-accent"
                                                : "border-border text-text-muted hover:text-text-primary"
                                        }`}
                                    >
                                        {t}
                                    </button>
                                ))}
                            </div>
                        </div>
                    )}

                    {valueType === "numeric" ? (
                        <div className="space-y-1">
                            <label className="font-heading text-xs font-bold tracking-wider text-text-muted uppercase">
                                Threshold Value
                            </label>
                            <input
                                type="number"
                                value={thresholdValue}
                                onChange={(e) => setThresholdValue(e.target.value)}
                                className="w-full rounded border border-border bg-bg px-2.5 py-1.5 font-mono text-xs text-text-primary focus:border-accent focus:outline-none"
                            />
                            <p className="text-xs text-text-muted">Alert fires when metric exceeds this value.</p>
                        </div>
                    ) : (
                        <div className="space-y-1">
                            <label className="font-heading text-xs font-bold tracking-wider text-text-muted uppercase">
                                Threshold State
                            </label>
                            {metric === SERVER_HEALTH_METRIC ? (
                                <>
                                    <SelectField
                                        surface="bg"
                                        fieldSize="sm"
                                        className="w-full"
                                        value={thresholdState}
                                        onChange={(e) => setThresholdState(e.target.value)}
                                    >
                                        {SERVER_STATUSES.map((s) => (
                                            <option key={s} value={s}>
                                                {s}
                                            </option>
                                        ))}
                                    </SelectField>
                                    <p className="text-xs text-text-muted">
                                        Fires when the server reports this status. Use CRASH_LOOPED to alert on a crash
                                        loop.
                                    </p>
                                </>
                            ) : (
                                <input
                                    value={thresholdState}
                                    onChange={(e) => setThresholdState(e.target.value)}
                                    placeholder="UNHEALTHY"
                                    className="w-full rounded border border-border bg-bg px-2.5 py-1.5 font-mono text-xs text-text-primary focus:border-accent focus:outline-none"
                                />
                            )}
                        </div>
                    )}
                </div>

                <DialogFooter>
                    <button
                        onClick={handleClose}
                        className="px-3 py-1 font-heading text-xs font-bold tracking-wider text-text-muted uppercase transition-colors hover:text-text-primary"
                    >
                        Cancel
                    </button>
                    <button
                        onClick={() => void submit()}
                        disabled={saving || !scopeId.trim()}
                        className="rounded bg-accent px-4 py-1.5 font-heading text-xs font-bold tracking-wider text-on-accent uppercase transition-colors hover:bg-accent-bright disabled:opacity-50"
                    >
                        {saving ? (editing ? "Saving…" : "Creating…") : editing ? "Save" : "Create"}
                    </button>
                </DialogFooter>
            </DialogContent>
        </Dialog>
    );
}

// ── Main page ─────────────────────────────────────────────────────────────────

export default function AlertsPage() {
    const {subscribe} = useWs();

    const {
        data: thresholds,
        initialLoad: loading,
        setData: setThresholds,
    } = useResourceList(loadThresholds, [], {pollMs: 0});
    const [events, setEvents] = useState<AlertEvent[]>([]);
    const [scopes, setScopes] = useState<AlertScopeTargetsResponse>({nodes: [], servers: []});
    const [pageError, setPageError] = useState("");
    const [activeOnly, setActiveOnly] = useState(false);
    const [showCreate, setShowCreate] = useState(false);
    const [editingThreshold, setEditingThreshold] = useState<AlertThreshold | null>(null);
    const [deleteId, setDeleteId] = useState<string | null>(null);
    const [deleteError, setDeleteError] = useState<string | null>(null);

    useEffect(() => {
        void listAlertEvents().then(({data, error}) => {
            if (error) setPageError((error as {message?: string}).message ?? "Failed to load alert events");
            else if (data?.events) setEvents(data.events);
        });
    }, []);

    useEffect(() => {
        void listAlertScopes().then(({data, error}) => {
            if (error) setPageError((error as {message?: string}).message ?? "Failed to load alert scopes");
            else if (data) setScopes(data);
        });
    }, []);

    // Live alert.fired / alert.resolved updates via WS
    useEffect(() => {
        const unsubFired = subscribe("alert.fired", (payload) => {
            const event: AlertEvent = {
                id: payload.event_id,
                threshold_id: payload.threshold_id,
                message: payload.message,
                fired_at: payload.fired_at!,
            };
            setEvents((prev) => [event, ...prev]);
        });
        const unsubResolved = subscribe("alert.resolved", (payload) => {
            setEvents((prev) =>
                prev.map((e) => (e.id === payload.event_id ? {...e, resolved_at: payload.resolved_at!} : e)),
            );
        });
        return () => {
            unsubFired();
            unsubResolved();
        };
    }, [subscribe]);

    async function confirmDelete(id: string) {
        setDeleteId(id);
        setDeleteError(null);
        const {error} = await deleteAlertThreshold({path: {id}});
        if (error) {
            setDeleteError(error.message ?? "Failed to delete threshold");
        } else {
            setThresholds((prev) => prev.filter((t) => t.id !== id));
            setEvents((prev) => prev.filter((e) => e.threshold_id !== id));
        }
        setDeleteId(null);
    }

    const displayedEvents = activeOnly ? events.filter((e) => !e.resolved_at) : events;
    const canCreate = scopes.nodes.length > 0 || scopes.servers.length > 0;

    return (
        <div>
            <PageHeader title="Alerts" subtitle="Configure metric thresholds and view fired alert events." />

            <div className="space-y-8 px-4 py-6">
                {pageError && (
                    <div className="flex items-center justify-between rounded border border-error/30 bg-error/10 px-3 py-2 text-xs text-error">
                        <span>{pageError}</span>
                        <button onClick={() => setPageError("")} className="ml-4 hover:opacity-70" aria-label="Dismiss">
                            <X size={13} />
                        </button>
                    </div>
                )}
                {deleteError && (
                    <div className="flex items-center justify-between rounded border border-error/30 bg-error/10 px-3 py-2 text-xs text-error">
                        <span>{deleteError}</span>
                        <button
                            onClick={() => setDeleteError(null)}
                            className="ml-4 hover:opacity-70"
                            aria-label="Dismiss"
                        >
                            <X size={13} />
                        </button>
                    </div>
                )}

                {/* ── Thresholds ── */}
                <SmartList
                    items={thresholds}
                    columns={THRESHOLD_COLUMNS}
                    keyFor={(t) => t.id}
                    loading={loading}
                    empty="No thresholds configured."
                    header={
                        <SectionHeader
                            title="Thresholds"
                            action={
                                canCreate && (
                                    <button
                                        onClick={() => setShowCreate(true)}
                                        className={BTN_PRIMARY + " flex items-center gap-1.5"}
                                    >
                                        <Plus size={11} strokeWidth={2.5} />
                                        New Threshold
                                    </button>
                                )
                            }
                        />
                    }
                    actions={(t) =>
                        t.can_manage ? (
                            <>
                                <button
                                    onClick={() => setEditingThreshold(t)}
                                    className="text-text-muted transition-colors hover:text-accent"
                                    title="Edit threshold"
                                >
                                    <Pencil size={13} strokeWidth={2} />
                                </button>
                                <button
                                    onClick={() => void confirmDelete(t.id)}
                                    disabled={deleteId === t.id}
                                    className="text-text-muted transition-colors hover:text-error disabled:opacity-40"
                                    title="Delete threshold"
                                >
                                    {deleteId === t.id ? (
                                        <span className="inline-block h-3 w-3 animate-spin rounded-full border border-current border-t-transparent" />
                                    ) : (
                                        <Trash2 size={13} strokeWidth={2} />
                                    )}
                                </button>
                            </>
                        ) : null
                    }
                />

                {/* ── Notification channels ── */}
                <NotificationChannelsSection />

                {/* ── Events ── */}
                <SmartList
                    items={displayedEvents}
                    columns={EVENT_COLUMNS}
                    keyFor={(e) => e.id}
                    loading={loading}
                    empty={activeOnly ? "No active alerts." : "No alert events."}
                    header={
                        <SectionHeader
                            title="Alert Events"
                            action={
                                <button
                                    onClick={() => setActiveOnly((v) => !v)}
                                    className={`rounded border px-3 py-1 font-heading text-xs font-bold tracking-wider uppercase transition-colors ${
                                        activeOnly
                                            ? "border-error/50 bg-error/10 text-error"
                                            : "border-border text-text-muted hover:text-text-primary"
                                    }`}
                                >
                                    {activeOnly ? "Active Only" : "All Events"}
                                </button>
                            }
                        />
                    }
                />
            </div>

            {showCreate && (
                <ThresholdDialog
                    scopes={scopes}
                    onClose={() => setShowCreate(false)}
                    onSaved={(t) => setThresholds((prev) => [t, ...prev])}
                />
            )}

            {editingThreshold && (
                <ThresholdDialog
                    scopes={scopes}
                    threshold={editingThreshold}
                    onClose={() => setEditingThreshold(null)}
                    onSaved={(updated) => {
                        setThresholds((prev) => prev.map((t) => (t.id === updated.id ? updated : t)));
                        void listAlertEvents().then(({data}) => {
                            if (data?.events) setEvents(data.events);
                        });
                    }}
                />
            )}
        </div>
    );
}
