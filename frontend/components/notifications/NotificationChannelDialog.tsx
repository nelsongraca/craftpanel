"use client";

import {useState} from "react";
import {
    createNotificationChannel,
    updateNotificationChannel,
} from "@/lib/generated/sdk.gen";
import type {
    CreateNotificationChannelRequest,
    NotificationChannelConfig,
    NotificationChannelResponse,
    NotificationChannelScopeRequest,
    NotificationChannelScopesResponse,
    NotificationChannelType,
    UpdateNotificationChannelRequest,
} from "@/lib/generated/types.gen";
import {BTN_GHOST, BTN_PRIMARY, Field, SelectField, TextField} from "@/components/ui/form-elements";
import {Switch} from "@/components/ui/switch";

const CHANNEL_TYPES: {value: NotificationChannelType; label: string}[] = [
    {value: "GENERIC", label: "Generic webhook"},
    {value: "DISCORD", label: "Discord"},
    {value: "SLACK", label: "Slack"},
    {value: "GOTIFY", label: "Gotify"},
    {value: "NTFY", label: "ntfy"},
];

interface FormState {
    type: NotificationChannelType;
    name: string;
    url: string;
    secret: string;
    topic: string;
    priority: string;
    enabled: boolean;
    clearSecret: boolean;
    allServers: boolean;
    allNodes: boolean;
    networkIds: string[];
    serverIds: string[];
    nodeIds: string[];
}

function initialForm(channel: NotificationChannelResponse | undefined): FormState {
    const byType = (type: string) => channel?.scopes.filter((scope) => scope.type === type) ?? [];
    return {
        type: channel?.type ?? "GENERIC",
        name: channel?.name ?? "",
        url: channel?.url ?? "",
        secret: "",
        topic: channel?.config.topic ?? "",
        priority: channel?.config.priority?.toString() ?? "",
        enabled: channel?.enabled ?? true,
        clearSecret: false,
        allServers: byType("ALL_SERVERS").length > 0,
        allNodes: byType("ALL_NODES").length > 0,
        networkIds: byType("NETWORK").flatMap((scope) => (scope.id ? [scope.id] : [])),
        serverIds: byType("SERVER").flatMap((scope) => (scope.id ? [scope.id] : [])),
        nodeIds: byType("NODE").flatMap((scope) => (scope.id ? [scope.id] : [])),
    };
}

function toggle(list: string[], id: string): string[] {
    return list.includes(id) ? list.filter((value) => value !== id) : [...list, id];
}

function scopesOf(form: FormState): NotificationChannelScopeRequest[] {
    const scopes: NotificationChannelScopeRequest[] = [];
    if (form.allServers) {
        scopes.push({type: "ALL_SERVERS"});
    } else {
        form.networkIds.forEach((id) => scopes.push({type: "NETWORK", id}));
        form.serverIds.forEach((id) => scopes.push({type: "SERVER", id}));
    }
    if (form.allNodes) {
        scopes.push({type: "ALL_NODES"});
    } else {
        form.nodeIds.forEach((id) => scopes.push({type: "NODE", id}));
    }
    return scopes;
}

export function NotificationChannelDialog({
    scopes,
    channel,
    onSaved,
    onCancel,
}: {
    scopes: NotificationChannelScopesResponse;
    channel?: NotificationChannelResponse;
    onSaved: () => void;
    onCancel: () => void;
}) {
    const [form, setForm] = useState<FormState>(() => initialForm(channel));
    const [error, setError] = useState("");
    const [saving, setSaving] = useState(false);

    const isDiscordLike = form.type === "DISCORD" || form.type === "SLACK";
    const isNtfy = form.type === "NTFY";

    function set<K extends keyof FormState>(key: K, value: FormState[K]) {
        setForm((f) => ({...f, [key]: value}));
    }

    async function submit(e: React.FormEvent) {
        e.preventDefault();
        setError("");
        const selectedScopes = scopesOf(form);
        if (selectedScopes.length === 0) {
            setError("Choose at least one scope for this channel");
            return;
        }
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
                    scopes: selectedScopes,
                };
                const res = await updateNotificationChannel({path: {channelId: channel.id}, body});
                if (res.error) throw new Error((res.error as {message?: string}).message ?? "Failed to update channel");
            } else {
                const body: CreateNotificationChannelRequest = {
                    type: form.type,
                    name: form.name,
                    url: isDiscordLike ? undefined : form.url || undefined,
                    secret: form.secret || undefined,
                    config,
                    scopes: selectedScopes,
                };
                const res = await createNotificationChannel({body});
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
        <form onSubmit={submit} className="space-y-4">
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
                    <TextField value={form.name} onChange={(e) => set("name", e.target.value)} required placeholder="Ops alerts" />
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
                    <Field label={isNtfy ? "Server URL" : form.type === "GOTIFY" ? "Gotify server URL" : "Endpoint URL"}>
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

            <div className="space-y-2 rounded border border-border bg-surface-high p-3">
                <p className="font-heading text-xs font-bold tracking-widest text-text-muted uppercase">Applies to</p>
                <p className="text-xs text-text-muted">
                    A channel can only receive alerts from thresholds inside these scopes.
                </p>

                {scopes.all_servers && (
                    <label className="flex items-center gap-2 text-sm text-text-primary">
                        <input
                            type="checkbox"
                            checked={form.allServers}
                            onChange={(e) => {
                                set("allServers", e.target.checked);
                                if (e.target.checked) {
                                    set("networkIds", []);
                                    set("serverIds", []);
                                }
                            }}
                        />
                        All servers
                    </label>
                )}

                {!form.allServers && scopes.networks.length > 0 && (
                    <div>
                        <p className="mb-1 text-xs text-text-muted">Networks</p>
                        <div className="max-h-32 space-y-1 overflow-y-auto">
                            {scopes.networks.map((network) => (
                                <label key={network.id} className="flex items-center gap-2 text-sm text-text-primary">
                                    <input
                                        type="checkbox"
                                        checked={form.networkIds.includes(network.id ?? "")}
                                        onChange={() => set("networkIds", toggle(form.networkIds, network.id ?? ""))}
                                    />
                                    {network.name}
                                </label>
                            ))}
                        </div>
                    </div>
                )}

                {!form.allServers && scopes.servers.length > 0 && (
                    <div>
                        <p className="mb-1 text-xs text-text-muted">Servers</p>
                        <div className="max-h-32 space-y-1 overflow-y-auto">
                            {scopes.servers.map((server) => (
                                <label key={server.id} className="flex items-center gap-2 text-sm text-text-primary">
                                    <input
                                        type="checkbox"
                                        checked={form.serverIds.includes(server.id ?? "")}
                                        onChange={() => set("serverIds", toggle(form.serverIds, server.id ?? ""))}
                                    />
                                    {server.name}
                                </label>
                            ))}
                        </div>
                    </div>
                )}

                {scopes.all_nodes && (
                    <label className="flex items-center gap-2 text-sm text-text-primary">
                        <input
                            type="checkbox"
                            checked={form.allNodes}
                            onChange={(e) => {
                                set("allNodes", e.target.checked);
                                if (e.target.checked) set("nodeIds", []);
                            }}
                        />
                        All nodes
                    </label>
                )}

                {!form.allNodes && scopes.nodes.length > 0 && (
                    <div>
                        <p className="mb-1 text-xs text-text-muted">Nodes</p>
                        <div className="max-h-32 space-y-1 overflow-y-auto">
                            {scopes.nodes.map((node) => (
                                <label key={node.id} className="flex items-center gap-2 text-sm text-text-primary">
                                    <input
                                        type="checkbox"
                                        checked={form.nodeIds.includes(node.id ?? "")}
                                        onChange={() => set("nodeIds", toggle(form.nodeIds, node.id ?? ""))}
                                    />
                                    {node.name}
                                </label>
                            ))}
                        </div>
                    </div>
                )}
            </div>

            {channel && (
                <label className="flex items-center gap-2 text-xs text-text-muted">
                    <Switch checked={form.enabled} onCheckedChange={(v) => set("enabled", v)} />
                    Enabled
                </label>
            )}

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
