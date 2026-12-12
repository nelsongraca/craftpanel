"use client";

import {useCallback, useEffect, useState} from "react";
import {Pencil, Plus, Send, Trash2} from "lucide-react";
import {
    createNotificationChannel,
    deleteNotificationChannel,
    listNotificationChannels,
    testNotificationChannel,
    updateNotificationChannel,
} from "@/lib/generated/sdk.gen";
import type {
    CreateNotificationChannelRequest,
    NotificationChannelConfig,
    NotificationChannelResponse,
    NotificationChannelType,
    UpdateNotificationChannelRequest,
} from "@/lib/generated/types.gen";
import {BTN_GHOST, BTN_PRIMARY, Field, SelectField, TextField} from "@/components/ui/form-elements";
import {Dialog, DialogContent, DialogHeader, DialogTitle} from "@/components/ui/dialog";
import {Switch} from "@/components/ui/switch";
import {useConfirmDialog} from "@/lib/hooks/useConfirmDialog";
import type {Network} from "@/lib/types";
import {timeAgo} from "@/lib/utils/format";

const CHANNEL_TYPES: {value: NotificationChannelType; label: string}[] = [
    {value: "GENERIC", label: "Generic webhook"},
    {value: "DISCORD", label: "Discord"},
    {value: "SLACK", label: "Slack"},
    {value: "GOTIFY", label: "Gotify"},
    {value: "NTFY", label: "ntfy"},
];

const TYPE_LABEL: Record<NotificationChannelType, string> = {
    GENERIC: "Webhook",
    DISCORD: "Discord",
    SLACK: "Slack",
    GOTIFY: "Gotify",
    NTFY: "ntfy",
};

interface ChannelFormState {
    type: NotificationChannelType;
    name: string;
    url: string;
    secret: string;
    topic: string;
    priority: string;
    includeNodeAlerts: boolean;
    enabled: boolean;
    clearSecret: boolean;
}

function initialForm(channel?: NotificationChannelResponse): ChannelFormState {
    return {
        type: channel?.type ?? "GENERIC",
        name: channel?.name ?? "",
        url: channel?.url ?? "",
        secret: "",
        topic: channel?.config.topic ?? "",
        priority: channel?.config.priority?.toString() ?? "",
        includeNodeAlerts: channel?.include_node_alerts ?? false,
        enabled: channel?.enabled ?? true,
        clearSecret: false,
    };
}

function ChannelForm({
    networkId,
    channel,
    onSaved,
    onCancel,
}: {
    networkId: string;
    channel?: NotificationChannelResponse;
    onSaved: () => void;
    onCancel: () => void;
}) {
    const [form, setForm] = useState<ChannelFormState>(() => initialForm(channel));
    const [error, setError] = useState("");
    const [saving, setSaving] = useState(false);

    const isDiscordLike = form.type === "DISCORD" || form.type === "SLACK";
    const isNtfy = form.type === "NTFY";

    function set<K extends keyof ChannelFormState>(key: K, value: ChannelFormState[K]) {
        setForm((f) => ({...f, [key]: value}));
    }

    async function submit(e: React.FormEvent) {
        e.preventDefault();
        setError("");
        setSaving(true);
        const config: NotificationChannelConfig = {
            topic: isNtfy ? form.topic.trim() || undefined : undefined,
            priority: form.priority ? Number(form.priority) : undefined,
        };
        try {
            if (channel) {
                const body: UpdateNotificationChannelRequest = {
                    name: form.name,
                    url: isDiscordLike ? undefined : form.url,
                    secret: form.secret.trim() ? form.secret : undefined,
                    clear_secret: form.clearSecret,
                    config,
                    enabled: form.enabled,
                    include_node_alerts: form.includeNodeAlerts,
                };
                const res = await updateNotificationChannel({path: {id: networkId, channelId: channel.id}, body});
                if (res.error) throw new Error((res.error as {message?: string}).message ?? "Failed to update channel");
            } else {
                const body: CreateNotificationChannelRequest = {
                    type: form.type,
                    name: form.name,
                    url: isDiscordLike ? undefined : form.url || undefined,
                    secret: isDiscordLike || form.secret.trim() ? form.secret || undefined : undefined,
                    config,
                    include_node_alerts: form.includeNodeAlerts,
                };
                const res = await createNotificationChannel({path: {id: networkId}, body});
                if (res.error) throw new Error((res.error as {message?: string}).message ?? "Failed to create channel");
            }
            onSaved();
        } catch (err) {
            setError(err instanceof Error ? err.message : "An error occurred");
        } finally {
            setSaving(false);
        }
    }

    return (
        <form onSubmit={submit} className="space-y-3 rounded border border-border bg-surface-high p-3">
            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                <Field label="Type">
                    <SelectField
                        value={form.type}
                        onChange={(e) => {
                            set("type", e.target.value as NotificationChannelType);
                            set("url", "");
                            set("secret", "");
                        }}
                        disabled={!!channel}
                    >
                        {CHANNEL_TYPES.map((t) => (
                            <option key={t.value} value={t.value}>
                                {t.label}
                            </option>
                        ))}
                    </SelectField>
                </Field>
                <Field label="Name">
                    <TextField
                        value={form.name}
                        onChange={(e) => set("name", e.target.value)}
                        required
                        placeholder="Ops alerts"
                    />
                </Field>
            </div>

            {isDiscordLike ? (
                <Field label="Webhook URL">
                    <TextField
                        type="password"
                        value={form.secret}
                        onChange={(e) => set("secret", e.target.value)}
                        required={!channel}
                        placeholder={channel?.has_secret ? "•••• (unchanged)" : "https://discord.com/api/webhooks/…"}
                        autoComplete="off"
                    />
                    <p className="mt-1 text-xs text-text-muted">
                        Stored encrypted. The webhook URL itself is the credential, so it is never displayed again.
                    </p>
                </Field>
            ) : (
                <>
                    <Field
                        label={isNtfy ? "Server URL" : form.type === "GOTIFY" ? "Gotify server URL" : "Endpoint URL"}
                    >
                        <TextField
                            value={form.url}
                            onChange={(e) => set("url", e.target.value)}
                            required={!isNtfy}
                            placeholder={isNtfy ? "https://ntfy.sh" : "https://example.com/webhook"}
                        />
                    </Field>
                    {isNtfy && (
                        <Field label="Topic">
                            <TextField
                                value={form.topic}
                                onChange={(e) => set("topic", e.target.value)}
                                required
                                placeholder="craftpanel-alerts"
                            />
                        </Field>
                    )}
                    <Field
                        label={
                            form.type === "GOTIFY"
                                ? "App token"
                                : isNtfy
                                  ? "Access token (optional)"
                                  : "Signing secret (optional)"
                        }
                    >
                        <TextField
                            type="password"
                            value={form.secret}
                            onChange={(e) => set("secret", e.target.value)}
                            placeholder={
                                channel?.has_secret
                                    ? "•••• (unchanged)"
                                    : form.type === "GENERIC"
                                      ? "Used to sign the payload (HMAC-SHA256)"
                                      : "Optional"
                            }
                            autoComplete="off"
                        />
                    </Field>
                    {channel?.has_secret && (
                        <label className="flex items-center gap-2 text-xs text-text-muted">
                            <input
                                type="checkbox"
                                checked={form.clearSecret}
                                onChange={(e) => set("clearSecret", e.target.checked)}
                            />
                            Clear the stored secret
                        </label>
                    )}
                </>
            )}

            <div className="flex flex-wrap items-center gap-4">
                {(form.type === "GOTIFY" || form.type === "NTFY") && (
                    <Field label="Priority (optional)">
                        <TextField
                            type="number"
                            min={1}
                            max={form.type === "NTFY" ? 5 : 10}
                            value={form.priority}
                            onChange={(e) => set("priority", e.target.value)}
                            className="w-24"
                            placeholder="default"
                        />
                    </Field>
                )}
                <label className="flex items-center gap-2 text-xs text-text-muted">
                    <Switch checked={form.includeNodeAlerts} onCheckedChange={(v) => set("includeNodeAlerts", v)} />
                    Include node alerts
                </label>
                {channel && (
                    <label className="flex items-center gap-2 text-xs text-text-muted">
                        <Switch checked={form.enabled} onCheckedChange={(v) => set("enabled", v)} />
                        Enabled
                    </label>
                )}
            </div>

            {error && <p className="text-xs text-error">{error}</p>}
            <div className="flex justify-end gap-2">
                <button type="button" className={BTN_GHOST} onClick={onCancel}>
                    Cancel
                </button>
                <button type="submit" className={BTN_PRIMARY} disabled={saving}>
                    {saving ? "Saving…" : channel ? "Save" : "Add channel"}
                </button>
            </div>
        </form>
    );
}

export function NetworkNotificationsDialog({network, onClose}: {network: Network; onClose: () => void}) {
    const [channels, setChannels] = useState<NotificationChannelResponse[]>([]);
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
        const {data, error: apiError} = await listNotificationChannels({path: {id: network.id}});
        if (apiError) setError((apiError as {message?: string}).message ?? "Failed to load channels");
        setChannels(data?.channels ?? []);
        setLoading(false);
    }, [network.id]);

    useEffect(() => {
        void load();
    }, [load]);

    function requestDelete(channel: NotificationChannelResponse) {
        confirm({
            title: "Delete Channel",
            description: `Delete "${channel.name}"? Alerts will stop being delivered here.`,
            destructive: true,
            confirmLabel: "Delete",
            onConfirm: async () => {
                const res = await deleteNotificationChannel({path: {id: network.id, channelId: channel.id}});
                if (res.error) throw new Error((res.error as {message?: string}).message ?? "Failed to delete channel");
                await load();
            },
        });
    }

    async function test(channel: NotificationChannelResponse) {
        setTestingId(channel.id);
        setTestResult(null);
        const {data, error: apiError} = await testNotificationChannel({path: {id: network.id, channelId: channel.id}});
        setTestingId(null);
        if (apiError) {
            setTestResult({
                id: channel.id,
                success: false,
                error: (apiError as {message?: string}).message ?? "Request failed",
            });
            return;
        }
        setTestResult({id: channel.id, success: data?.success ?? false, error: data?.error ?? undefined});
        await load();
    }

    return (
        <Dialog open onOpenChange={(o) => !o && onClose()}>
            <DialogContent className="sm:max-w-2xl">
                <DialogHeader>
                    <DialogTitle>Notifications — {network.name}</DialogTitle>
                </DialogHeader>

                <p className="text-xs text-text-muted">
                    Alerts for servers in this network are delivered here. Node alerts are only included for channels
                    that opt in.
                </p>

                {error && <p className="text-xs text-error">{error}</p>}

                {loading ? (
                    <p className="text-xs text-text-muted">Loading…</p>
                ) : channels.length === 0 && !formOpen ? (
                    <p className="rounded border border-dashed border-border px-3 py-6 text-center text-xs text-text-muted">
                        No channels yet. Add one to send alerts to Discord, Gotify, ntfy, or a custom webhook.
                    </p>
                ) : (
                    <div className="space-y-2">
                        {channels.map((channel) => (
                            <div key={channel.id} className="rounded border border-border bg-surface p-3">
                                <div className="flex items-start justify-between gap-3">
                                    <div className="min-w-0">
                                        <div className="flex flex-wrap items-center gap-2">
                                            <span className="rounded border border-border bg-surface-high px-1.5 py-0.5 font-heading text-xs font-bold tracking-wider text-text-dim uppercase">
                                                {TYPE_LABEL[channel.type]}
                                            </span>
                                            <span className="truncate text-sm text-text-primary">{channel.name}</span>
                                            {!channel.enabled && <span className="text-xs text-warning">disabled</span>}
                                            {channel.include_node_alerts && (
                                                <span className="text-xs text-text-muted">node alerts</span>
                                            )}
                                        </div>
                                        <p className="mt-1 truncate font-mono text-xs text-text-muted">{channel.url}</p>
                                        {channel.last_error && (
                                            <p className="mt-1 text-xs text-error">Last error: {channel.last_error}</p>
                                        )}
                                        {channel.last_success_at && (
                                            <p className="mt-1 text-xs text-text-muted">
                                                Last success {timeAgo(channel.last_success_at)}
                                            </p>
                                        )}
                                    </div>
                                    <div className="flex shrink-0 items-center gap-1">
                                        <button
                                            type="button"
                                            className="rounded p-1.5 text-text-muted transition-colors hover:bg-surface-high hover:text-text-primary disabled:opacity-50"
                                            title="Send test"
                                            disabled={testingId === channel.id}
                                            onClick={() => void test(channel)}
                                        >
                                            <Send size={13} />
                                        </button>
                                        <button
                                            type="button"
                                            className="rounded p-1.5 text-text-muted transition-colors hover:bg-surface-high hover:text-text-primary"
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
                                            className="rounded p-1.5 text-text-muted transition-colors hover:bg-surface-high hover:text-error"
                                            title="Delete"
                                            onClick={() => requestDelete(channel)}
                                        >
                                            <Trash2 size={13} />
                                        </button>
                                    </div>
                                </div>
                                {testResult?.id === channel.id && (
                                    <p className={`mt-2 text-xs ${testResult.success ? "text-healthy" : "text-error"}`}>
                                        {testResult.success
                                            ? "Test notification delivered."
                                            : `Test failed: ${testResult.error ?? "unknown error"}`}
                                    </p>
                                )}
                            </div>
                        ))}
                    </div>
                )}

                {formOpen ? (
                    <ChannelForm
                        networkId={network.id}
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
                ) : (
                    <div className="flex justify-end">
                        <button
                            type="button"
                            className={BTN_PRIMARY + " flex items-center gap-1.5"}
                            onClick={() => {
                                setEditing(null);
                                setFormOpen(true);
                            }}
                        >
                            <Plus size={13} strokeWidth={2.5} />
                            Add channel
                        </button>
                    </div>
                )}

                {dialog}
            </DialogContent>
        </Dialog>
    );
}
