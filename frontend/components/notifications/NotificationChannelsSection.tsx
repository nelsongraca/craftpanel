"use client";

import {useCallback, useEffect, useState} from "react";
import {Pencil, Plus, Send, Trash2} from "lucide-react";
import {
    deleteNotificationChannel,
    listNotificationChannelScopes,
    listNotificationChannels,
    testNotificationChannel,
} from "@/lib/generated/sdk.gen";
import type {
    NotificationChannelResponse,
    NotificationChannelScopesResponse,
    NotificationChannelType,
} from "@/lib/generated/types.gen";
import {Dialog, DialogContent, DialogHeader, DialogTitle} from "@/components/ui/dialog";
import {BTN_PRIMARY} from "@/components/ui/form-elements";
import {SmartList, type SmartListColumn} from "@/components/ui/smart-list";
import {useConfirmDialog} from "@/lib/hooks/useConfirmDialog";
import {timeAgo} from "@/lib/utils/format";
import {NotificationChannelDialog} from "@/components/notifications/NotificationChannelDialog";

const TYPE_LABEL: Record<NotificationChannelType, string> = {
    GENERIC: "Webhook",
    DISCORD: "Discord",
    SLACK: "Slack",
    GOTIFY: "Gotify",
    NTFY: "ntfy",
};

const EMPTY_SCOPES: NotificationChannelScopesResponse = {
    all_servers: false,
    networks: [],
    servers: [],
    all_nodes: false,
    nodes: [],
};

function scopeSummary(channel: NotificationChannelResponse): string {
    if (channel.scopes.length === 0) return "—";
    return channel.scopes.map((scope) => scope.name).join(" · ");
}

export function NotificationChannelsSection() {
    const [channels, setChannels] = useState<NotificationChannelResponse[]>([]);
    const [scopes, setScopes] = useState<NotificationChannelScopesResponse>(EMPTY_SCOPES);
    const [loading, setLoading] = useState(true);
    const [error, setError] = useState("");
    const [formOpen, setFormOpen] = useState(false);
    const [editing, setEditing] = useState<NotificationChannelResponse | null>(null);
    const [testingId, setTestingId] = useState<string | null>(null);
    const [testResult, setTestResult] = useState<{id: string; success: boolean; error?: string} | null>(null);
    const {confirm, dialog} = useConfirmDialog();

    const load = useCallback(async () => {
        setLoading(true);
        setError("");
        const [channelRes, scopeRes] = await Promise.all([listNotificationChannels(), listNotificationChannelScopes()]);
        if (channelRes.error) setError((channelRes.error as {message?: string}).message ?? "Failed to load channels");
        if (scopeRes.error) setError((scopeRes.error as {message?: string}).message ?? "Failed to load channel scopes");
        setChannels(channelRes.data?.channels ?? []);
        setScopes(scopeRes.data ?? EMPTY_SCOPES);
        setLoading(false);
    }, []);

    useEffect(() => {
        void load();
    }, [load]);

    const canCreate = scopes.all_servers ||
        scopes.networks.length > 0 ||
        scopes.servers.length > 0 ||
        scopes.all_nodes ||
        scopes.nodes.length > 0;

    function requestDelete(channel: NotificationChannelResponse) {
        confirm({
            title: "Delete Channel",
            description: `Delete "${channel.name}"? Alerts will stop being delivered here.`,
            destructive: true,
            confirmLabel: "Delete",
            onConfirm: async () => {
                const res = await deleteNotificationChannel({path: {channelId: channel.id}});
                if (res.error) throw new Error((res.error as {message?: string}).message ?? "Failed to delete channel");
                await load();
            },
        });
    }

    async function test(channel: NotificationChannelResponse) {
        setTestingId(channel.id);
        setTestResult(null);
        const {data, error: apiError} = await testNotificationChannel({path: {channelId: channel.id}});
        setTestingId(null);
        if (apiError) {
            setTestResult({id: channel.id, success: false, error: (apiError as {message?: string}).message ?? "Request failed"});
            return;
        }
        setTestResult({id: channel.id, success: data?.success ?? false, error: data?.error ?? undefined});
        await load();
    }

    if (loading) {
        return (
            <div>
                <SectionHeading />
                <p className="text-xs text-text-muted">Loading…</p>
            </div>
        );
    }

    // Alert-only users (no server/node notification permission) see nothing here.
    if (!canCreate && channels.length === 0) return null;

    const columns: SmartListColumn<NotificationChannelResponse>[] = [
        {
            key: "name",
            header: "Channel",
            title: true,
            render: (channel) => (
                <div className="flex flex-wrap items-center gap-2">
                    <span className="rounded border border-border bg-surface-high px-1.5 py-0.5 font-heading text-xs font-bold tracking-wider text-text-dim uppercase">
                        {TYPE_LABEL[channel.type]}
                    </span>
                    <span className="text-text-primary">{channel.name}</span>
                    {!channel.enabled && <span className="text-xs text-warning">disabled</span>}
                </div>
            ),
        },
        {
            key: "scopes",
            header: "Applies to",
            render: (channel) => <span className="text-xs text-text-dim">{scopeSummary(channel)}</span>,
        },
        {
            key: "health",
            header: "Health",
            render: (channel) => (
                <div className="space-y-0.5">
                    {channel.last_error && <p className="max-w-[260px] truncate text-xs text-error">{channel.last_error}</p>}
                    {channel.last_success_at && <p className="text-xs text-text-muted">OK {timeAgo(channel.last_success_at)}</p>}
                </div>
            ),
        },
    ];

    return (
        <div>
            <div className="mb-4 flex items-center justify-between">
                <h2 className="font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                    Notification Channels
                </h2>
                {canCreate && (
                    <button
                        type="button"
                        className={BTN_PRIMARY + " flex items-center gap-1.5"}
                        onClick={() => {
                            setEditing(null);
                            setFormOpen(true);
                        }}
                    >
                        <Plus size={11} strokeWidth={2.5} />
                        Add channel
                    </button>
                )}
            </div>

            {error && <p className="mb-2 text-xs text-error">{error}</p>}

            <SmartList
                items={channels}
                columns={columns}
                keyFor={(channel) => channel.id}
                loading={loading}
                empty="No notification channels configured."
                actions={(channel) => (
                    <>
                        <button
                            type="button"
                            className="text-text-muted transition-colors hover:text-text-primary disabled:opacity-40"
                            title="Send test"
                            disabled={testingId === channel.id}
                            onClick={() => void test(channel)}
                        >
                            <Send size={13} />
                        </button>
                        <button
                            type="button"
                            className="text-text-muted transition-colors hover:text-text-primary"
                            title="Edit"
                            onClick={() => {
                                setEditing(channel);
                                setFormOpen(true);
                            }}
                        >
                            <Pencil size={13} />
                        </button>
                        <button
                            type="button"
                            className="text-text-muted transition-colors hover:text-error"
                            title="Delete"
                            onClick={() => requestDelete(channel)}
                        >
                            <Trash2 size={13} />
                        </button>
                    </>
                )}
            />

            {testResult && (
                <p className={`mt-2 text-xs ${testResult.success ? "text-healthy" : "text-error"}`}>
                    {testResult.success ? "Test notification delivered." : `Test failed: ${testResult.error ?? "unknown error"}`}
                </p>
            )}

            {formOpen && (
                <Dialog open onOpenChange={(open) => !open && setFormOpen(false)}>
                    <DialogContent className="sm:max-w-2xl">
                        <DialogHeader>
                            <DialogTitle>{editing ? "Edit Channel" : "New Channel"}</DialogTitle>
                        </DialogHeader>
                        <NotificationChannelDialog
                            scopes={scopes}
                            channel={editing ?? undefined}
                            onSaved={async () => {
                                setFormOpen(false);
                                setEditing(null);
                                await load();
                            }}
                            onCancel={() => {
                                setFormOpen(false);
                                setEditing(null);
                            }}
                        />
                    </DialogContent>
                </Dialog>
            )}

            {dialog}
        </div>
    );
}

function SectionHeading() {
    return (
        <div className="mb-4">
            <h2 className="font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                Notification Channels
            </h2>
        </div>
    );
}
