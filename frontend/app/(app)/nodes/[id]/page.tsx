"use client";

import {useCallback, useEffect, useState} from "react";
import {useParams, useRouter} from "next/navigation";
import Link from "next/link";
import {Ban, Check, ChevronRight, KeyRound, Power, RefreshCw, Trash2, X} from "lucide-react";
import {getNode, listServers, recreateNodeRouter, recreateNodeTraefik} from "@/lib/generated/sdk.gen";
import {useAuth} from "@/lib/auth-context";
import {hasPermission} from "@/lib/permissions";
import {useWs} from "@/lib/ws-context";
import type {Node} from "@/lib/types";
import {timeAgo, fmtMb, fillColorBg, fmtPct, fmtCpuCores, allocatable} from "@/lib/utils/format";
import {TokenModal} from "@/components/nodes/token-modal";
import type {ServerResponse as Server} from "@/lib/generated/types.gen";
import {HeaderActionButton} from "@/components/servers/header-action-button";
import {useNodeActions} from "@/components/nodes/node-actions";

import {nodeStatusLabel, nodeStatusVariant} from "@/lib/status";
import {EditNode} from "@/components/nodes/edit-node";
import {ServerList} from "@/components/servers/server-list";
import {ServerActions, useServerActions} from "@/components/servers/server-actions";
import {Badge} from "@/components/ui/badge";
import {ConfirmDialog} from "@/components/ui/confirm-dialog";
import {Skeleton} from "@/components/ui/skeleton";
import {Empty, EmptyDescription} from "@/components/ui/empty";
import {Tabs, TabsList, TabsTrigger, TabsContent} from "@/components/ui/tabs";
import {MetricsTab} from "./metrics-tab";

// ── Sub-components ────────────────────────────────────────────────────────────

function StatCard({label, children}: {label: string; children: React.ReactNode}) {
    return (
        <div className="flex flex-col gap-2 rounded border border-border bg-surface p-4">
            <p className="font-heading text-xs font-bold tracking-widest text-text-muted uppercase">{label}</p>
            {children}
        </div>
    );
}

function ResourceBar({used, total, fmt}: {used: number; total: number; fmt: (v: number) => string}) {
    const pct = total > 0 ? Math.min(100, (used / total) * 100) : 0;
    const cls = fillColorBg(pct);
    return (
        <div className="flex flex-col gap-1.5">
            <p className="font-mono text-[length:var(--fs-stat)] leading-none text-text-primary">{fmt(used)}</p>
            <p className="font-mono text-xs text-text-muted">
                {fmt(used)} / {fmt(total)}
            </p>
            <div className="h-1.5 w-full overflow-hidden rounded-full bg-surface-higher">
                <div className={`h-full rounded-full ${cls}`} style={{width: `${pct}%`}} />
            </div>
        </div>
    );
}

// ── Tabs ──────────────────────────────────────────────────────────────────────

const TABS = ["Overview", "Servers", "Metrics"] as const;
type Tab = (typeof TABS)[number];

const NODE_HEADER_ACTION_BUTTONS = {
    trust: {icon: <Check size={12} strokeWidth={2.5} />, label: "Trust", variant: "green"},
    reject: {icon: <Ban size={12} strokeWidth={2.5} />, label: "Reject", variant: "red"},
    rotate: {icon: <KeyRound size={12} strokeWidth={2.5} />, label: "Rotate Key", variant: "default"},
    shutdown: {icon: <Power size={12} strokeWidth={2.5} />, label: "Shutdown", variant: "amber"},
    decommission: {icon: <Trash2 size={12} strokeWidth={2.5} />, label: "Decommission", variant: "red"},
} as const;

// ── Overview tab ──────────────────────────────────────────────────────────────

function OverviewTab({
    node,
    servers,
    onSaved,
    canEdit,
}: {
    node: Node;
    servers: Server[];
    onSaved: () => void;
    canEdit: boolean;
}) {
    const allocatableRamMb = allocatable(node.total_ram_mb, node.reserved_ram_mb);
    const allocatableCpuMillicores = allocatable(node.total_cpu_millicores, node.reserved_cpu_millicores);
    const cpuPct =
        allocatableCpuMillicores > 0
            ? Math.min(100, (node.allocated_cpu_millicores / allocatableCpuMillicores) * 100)
            : 0;
    const ramUsedMb = Math.max(node.allocated_ram_mb, node.system_ram_used_mb ?? 0);
    const ramUsagePct = node.total_ram_mb > 0 ? Math.min(100, (ramUsedMb / node.total_ram_mb) * 100) : 0;
    const cpuUsagePct = node.system_cpu_percent != null ? Math.min(100, node.system_cpu_percent) : 0;

    return (
        <div className="space-y-6 px-4 py-6">
            {/* Stat cards */}
            <div className="grid grid-cols-2 gap-4 md:grid-cols-4">
                <StatCard label="RAM Allocated">
                    <ResourceBar used={node.allocated_ram_mb} total={allocatableRamMb} fmt={fmtMb} />
                </StatCard>
                <StatCard label="CPU Allocated">
                    <div className="flex flex-col gap-1.5">
                        <p className="font-mono text-[length:var(--fs-stat)] leading-none text-text-primary">
                            {cpuPct.toFixed(0)}%
                        </p>
                        <p className="font-mono text-xs text-text-muted">
                            {fmtCpuCores(node.allocated_cpu_millicores)} / {fmtCpuCores(allocatableCpuMillicores)}
                        </p>
                        <div className="h-1.5 w-full overflow-hidden rounded-full bg-surface-higher">
                            <div
                                className={`h-full rounded-full ${fillColorBg(cpuPct)}`}
                                style={{width: `${cpuPct}%`}}
                            />
                        </div>
                    </div>
                </StatCard>
                <StatCard label="Servers">
                    <p className="font-mono text-[length:var(--fs-stat)] leading-none text-text-primary">
                        {servers.length}
                    </p>
                    <p className="font-mono text-xs text-text-muted">
                        {servers.filter((s) => s.status === "HEALTHY").length} healthy
                    </p>
                </StatCard>
                <StatCard label="Status">
                    <Badge variant={nodeStatusVariant(node.status, node.health)}>
                        {nodeStatusLabel(node.status, node.health)}
                    </Badge>
                    {node.last_seen_at && (
                        <p className="text-xs text-text-muted">last seen {timeAgo(node.last_seen_at)}</p>
                    )}
                </StatCard>
            </div>

            {/* Info panel — inline editable */}
            <EditNode node={node} onSaved={onSaved} canEdit={canEdit} />

            {/* Resource usage bars */}
            <div className="grid grid-cols-1 gap-4 md:grid-cols-2">
                <div className="rounded border border-border bg-surface p-4">
                    <p className="mb-3 font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                        RAM Usage
                    </p>
                    <div className="flex items-center gap-3">
                        <div className="h-3 flex-1 overflow-hidden rounded-full bg-surface-higher">
                            <div
                                className={`h-full rounded-full transition-all ${fillColorBg(ramUsagePct)}`}
                                style={{width: `${ramUsagePct}%`}}
                            />
                        </div>
                        <span className="w-36 shrink-0 text-right font-mono text-xs text-text-dim">
                            {fmtMb(ramUsedMb)} / {fmtMb(node.total_ram_mb)}
                        </span>
                    </div>
                </div>
                <div className="rounded border border-border bg-surface p-4">
                    <p className="mb-3 font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                        CPU Usage
                    </p>
                    <div className="flex items-center gap-3">
                        <div className="h-3 flex-1 overflow-hidden rounded-full bg-surface-higher">
                            <div
                                className={`h-full rounded-full transition-all ${fillColorBg(cpuUsagePct)}`}
                                style={{width: `${cpuUsagePct}%`}}
                            />
                        </div>
                        <span className="w-36 shrink-0 text-right font-mono text-xs text-text-dim">
                            {node.system_cpu_percent != null ? fmtPct(node.system_cpu_percent) : "-"}
                        </span>
                    </div>
                </div>
            </div>
        </div>
    );
}

// ── Main page ─────────────────────────────────────────────────────────────────

export default function NodeDetailPage() {
    const params = useParams();
    const id = params.id as string;
    const router = useRouter();
    const {user} = useAuth();
    const permissions = user?.permissions ?? [];
    const {subscribe} = useWs();

    const [node, setNode] = useState<Node | null>(null);
    const [servers, setServers] = useState<Server[]>([]);
    const [loading, setLoading] = useState(true);
    const [notFound, setNotFound] = useState(false);
    const [activeTab, setActiveTab] = useState<Tab>("Overview");

    // Modals
    const [tokenKey, setTokenKey] = useState<string | null>(null);
    const [routerConfirmOpen, setRouterConfirmOpen] = useState(false);
    const [traefikConfirmOpen, setTraefikConfirmOpen] = useState(false);

    const fetchNode = useCallback(async () => {
        const {data, response} = await getNode({path: {id}});
        if (response?.status === 404) setNotFound(true);
        if (data) setNode(data);
        setLoading(false);
    }, [id]);

    const fetchServers = useCallback(async () => {
        const {data} = await listServers();
        if (data) setServers(data.filter((s) => s.node_id === id));
    }, [id]);

    const recreateRouter = useCallback(async () => {
        const {error: apiError} = await recreateNodeRouter({path: {id}});
        if (apiError) throw new Error(apiError.message ?? "Failed to send recreate command");
        void fetchNode();
    }, [id, fetchNode]);

    const recreateTraefik = useCallback(async () => {
        const {error: apiError} = await recreateNodeTraefik({path: {id}});
        if (apiError) throw new Error(apiError.message ?? "Failed to send recreate command");
        void fetchNode();
    }, [id, fetchNode]);

    const {
        allowedActions: allowedServerActions,
        run: runServerAction,
        remove: removeServer,
        duplicate: duplicateServer,
        pendingFor: serverPendingFor,
        actionError: serverActionError,
        setActionError: setServerActionError,
        dialog: serverActionsDialog,
    } = useServerActions({
        permissions,
        serverPermissionsMap: user?.server_permissions ?? {},
        onChanged: () => void fetchServers(),
    });

    useEffect(() => {
        void fetchNode();
        void fetchServers();
        const timer = setInterval(fetchNode, 30_000);
        return () => clearInterval(timer);
    }, [fetchNode, fetchServers]);

    useEffect(() => {
        return subscribe("node.status", (payload) => {
            if (payload.node_id !== id) return;
            void fetchNode();
        });
    }, [subscribe, id, fetchNode]);

    const {
        allowedActions: allowedNodeActions,
        trust,
        reject,
        rotate,
        shutdown,
        decommission,
        pendingFor: nodePendingFor,
        actionError,
        setActionError,
        dialog: nodeActionsDialog,
    } = useNodeActions({
        onChanged: () => void fetchNode(),
        onTokenRotated: setTokenKey,
        onDecommissioned: () => router.push("/nodes"),
    });

    // ── Guards ─────────────────────────────────────────────────────────────────

    if (loading) {
        return (
            <div className="space-y-4 px-4 pt-4">
                <Skeleton className="h-4 w-40 bg-surface" />
                <Skeleton className="h-8 w-64 bg-surface" />
                <Skeleton className="h-4 w-48 bg-surface" />
            </div>
        );
    }

    if (notFound || !node) {
        return (
            <Empty className="min-h-[200px]">
                <EmptyDescription>
                    Node not found.{" "}
                    <Link href="/nodes" className="text-accent hover:underline">
                        Back to nodes
                    </Link>
                </EmptyDescription>
            </Empty>
        );
    }

    const canManage = hasPermission(permissions, "system.nodes");

    // ── Render ─────────────────────────────────────────────────────────────────

    return (
        <div className="flex h-full min-h-0 flex-col">
            {/* ── Page header ── */}
            <div className="shrink-0 border-b border-border px-4 pt-4 pb-3">
                {/* Breadcrumb */}
                <div className="mb-4 flex items-center gap-1.5 font-heading text-xs font-bold tracking-wider text-text-muted uppercase">
                    <Link href="/nodes" className="transition-colors hover:text-text-primary">
                        Nodes
                    </Link>
                    <ChevronRight size={11} strokeWidth={2.5} />
                    <span className="text-text-dim">{node.display_name}</span>
                </div>

                {/* Name row + actions */}
                <div className="flex items-start justify-between gap-4">
                    <div className="flex flex-wrap items-center gap-3">
                        <h1 className="font-display text-[1.375rem] leading-none font-bold tracking-wide text-text-primary uppercase">
                            {node.display_name}
                        </h1>
                        <Badge variant={nodeStatusVariant(node.status, node.health)}>
                            {nodeStatusLabel(node.status, node.health)}
                        </Badge>
                        {node.router_update_available && <Badge variant="warning">Router update available</Badge>}
                        {node.traefik_update_available && <Badge variant="warning">Traefik update available</Badge>}
                        {node.traefik_running === false && node.status === "ACTIVE" && (
                            <Badge variant="destructive">Traefik down</Badge>
                        )}
                    </div>

                    {canManage && (
                        <div className="flex shrink-0 flex-wrap items-center gap-2">
                            {node.router_update_available && (
                                <HeaderActionButton
                                    icon={<RefreshCw size={12} strokeWidth={2.5} />}
                                    label="Recreate proxy"
                                    loading={false}
                                    onClick={() => setRouterConfirmOpen(true)}
                                    variant="amber"
                                />
                            )}
                            {node.traefik_update_available && (
                                <HeaderActionButton
                                    icon={<RefreshCw size={12} strokeWidth={2.5} />}
                                    label="Recreate Traefik"
                                    loading={false}
                                    onClick={() => setTraefikConfirmOpen(true)}
                                    variant="amber"
                                />
                            )}
                            {allowedNodeActions(node, servers.length).map((action) => {
                                const {icon, label, variant} = NODE_HEADER_ACTION_BUTTONS[action];
                                return (
                                    <HeaderActionButton
                                        key={action}
                                        icon={icon}
                                        label={label}
                                        loading={nodePendingFor(node.id) === action}
                                        onClick={() => {
                                            switch (action) {
                                                case "trust":
                                                    void trust(node.id);
                                                    break;
                                                case "reject":
                                                    reject(node.id);
                                                    break;
                                                case "rotate":
                                                    rotate(node.id);
                                                    break;
                                                case "shutdown":
                                                    shutdown(node);
                                                    break;
                                                case "decommission":
                                                    decommission(node);
                                                    break;
                                            }
                                        }}
                                        variant={variant}
                                    />
                                );
                            })}
                        </div>
                    )}
                </div>

                {/* Meta */}
                <p className="mt-2 font-mono text-xs text-text-muted">
                    {node.hostname} · {node.private_ip} · {node.agent_version ?? "unknown agent"}
                </p>
            </div>

            {/* Error banner */}
            {(actionError || serverActionError) && (
                <div className="mx-6 mt-4 flex items-center justify-between rounded border border-error/30 bg-error/10 px-3 py-2 text-xs text-error">
                    <span>{actionError ?? serverActionError}</span>
                    <button
                        onClick={() => {
                            setActionError(null);
                            setServerActionError(null);
                        }}
                        className="ml-4 hover:opacity-70"
                    >
                        <X size={13} />
                    </button>
                </div>
            )}

            {/* Tab bar */}
            <Tabs
                value={activeTab}
                onValueChange={(value) => setActiveTab(value as Tab)}
                className="min-h-0 flex-1 overflow-hidden"
            >
                <div className="shrink-0 border-b border-border bg-surface pb-[7px]">
                    <TabsList
                        variant="line"
                        className="h-auto w-full flex-wrap justify-start rounded-none bg-transparent px-6 py-0 group-data-horizontal/tabs:h-auto"
                    >
                        {TABS.map((tab) => (
                            <TabsTrigger
                                key={tab}
                                value={tab}
                                className="shrink-0 rounded-none border-none px-2 py-2 font-heading text-xs font-bold tracking-widest text-text-dim uppercase after:bottom-0 after:h-0.5 after:bg-accent hover:text-text-primary sm:px-4 sm:py-3 data-active:bg-transparent data-active:text-accent data-active:shadow-none"
                            >
                                {tab}
                                {tab === "Servers" && servers.length > 0 && (
                                    <span className="ml-1.5 font-mono text-xs text-text-muted">{servers.length}</span>
                                )}
                            </TabsTrigger>
                        ))}
                    </TabsList>
                </div>

                <TabsContent value="Overview" className="overflow-auto">
                    <OverviewTab node={node} servers={servers} onSaved={fetchNode} canEdit={canManage} />
                </TabsContent>
                <TabsContent value="Servers" className="overflow-auto">
                    <div className="px-4 py-4">
                        <ServerList
                            servers={servers}
                            nodes={[node]}
                            showNodeColumn={false}
                            empty="No servers assigned to this node"
                            onRowClick={(server) => router.push(`/servers/${server.id}`)}
                            renderActions={(server) => (
                                <ServerActions
                                    actions={allowedServerActions(server)}
                                    pending={serverPendingFor(server.id)}
                                    onAction={(action) => runServerAction(server.id, action)}
                                    onDelete={() => removeServer(server)}
                                    onDuplicate={() => duplicateServer(server)}
                                />
                            )}
                            actionsHeader="Actions"
                        />
                    </div>
                </TabsContent>
                <TabsContent value="Metrics" className="overflow-auto">
                    <MetricsTab nodeId={id} />
                </TabsContent>
            </Tabs>

            {/* Modals */}
            {tokenKey && <TokenModal nodeKey={tokenKey} onClose={() => setTokenKey(null)} />}
            <ConfirmDialog
                open={routerConfirmOpen}
                onOpenChange={setRouterConfirmOpen}
                title="Recreate mc-router?"
                description="All players connected through mc-router will be briefly disconnected while the proxy is recreated. Apply this during a planned downtime window."
                confirmLabel="Recreate now"
                destructive
                onConfirm={recreateRouter}
            />
            <ConfirmDialog
                open={traefikConfirmOpen}
                onOpenChange={setTraefikConfirmOpen}
                title="Recreate Traefik?"
                description="Players connecting to Bedrock/NetherNet servers through this node's Traefik signalling proxy will be briefly unable to establish new sessions while it is recreated. Apply this during a planned downtime window."
                confirmLabel="Recreate now"
                destructive
                onConfirm={recreateTraefik}
            />
            {nodeActionsDialog}
            {serverActionsDialog}
        </div>
    );
}
