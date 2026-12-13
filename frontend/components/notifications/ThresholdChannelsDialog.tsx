"use client";

import {useEffect, useState} from "react";
import {
    listAttachableNotificationChannels,
    updateAlertThresholdChannels,
} from "@/lib/generated/sdk.gen";
import type {NotificationChannelAttachableResponse} from "@/lib/generated/types.gen";
import type {AlertThreshold} from "@/lib/types";
import {BTN_GHOST, BTN_PRIMARY} from "@/components/ui/form-elements";
import {Dialog, DialogContent, DialogHeader, DialogTitle} from "@/components/ui/dialog";

export function ThresholdChannelsDialog({
    threshold,
    onSaved,
    onClose,
}: {
    threshold: AlertThreshold;
    onSaved: (updated: AlertThreshold) => void;
    onClose: () => void;
}) {
    const [channels, setChannels] = useState<NotificationChannelAttachableResponse[]>([]);
    const [selected, setSelected] = useState<string[]>(threshold.channels.map((channel) => channel.id));
    const [loading, setLoading] = useState(true);
    const [saving, setSaving] = useState(false);
    const [error, setError] = useState("");

    useEffect(() => {
        let cancelled = false;
        async function load() {
            setLoading(true);
            const {data, error: apiError} = await listAttachableNotificationChannels({
                query: {scope_type: threshold.scope_type, scope_id: threshold.scope_id},
            });
            if (cancelled) return;
            if (apiError) setError((apiError as {message?: string}).message ?? "Failed to load channels");
            setChannels(data?.channels ?? []);
            setLoading(false);
        }
        void load();
        return () => {
            cancelled = true;
        };
    }, [threshold.scope_type, threshold.scope_id]);

    function toggle(id: string) {
        setSelected((current) => (current.includes(id) ? current.filter((value) => value !== id) : [...current, id]));
    }

    async function save() {
        setSaving(true);
        setError("");
        const {data, error: apiError} = await updateAlertThresholdChannels({
            path: {id: threshold.id},
            body: {channel_ids: selected},
        });
        setSaving(false);
        if (apiError || !data) {
            setError((apiError as {message?: string} | undefined)?.message ?? "Failed to update channels");
            return;
        }
        onSaved(data);
        onClose();
    }

    return (
        <Dialog open onOpenChange={(open) => !open && onClose()}>
            <DialogContent className="sm:max-w-lg">
                <DialogHeader>
                    <DialogTitle>Channels — {threshold.scope_name ?? threshold.scope_id}</DialogTitle>
                </DialogHeader>

                <p className="text-xs text-text-muted">
                    Only channels whose scope covers this threshold can be attached.
                </p>

                {loading ? (
                    <p className="text-xs text-text-muted">Loading…</p>
                ) : channels.length === 0 ? (
                    <p className="rounded border border-dashed border-border px-3 py-6 text-center text-xs text-text-muted">
                        No channels can be attached to this scope yet.
                    </p>
                ) : (
                    <div className="max-h-64 space-y-1 overflow-y-auto">
                        {channels.map((channel) => (
                            <label key={channel.id} className="flex items-center gap-2 rounded px-2 py-1.5 text-sm text-text-primary hover:bg-surface-high">
                                <input
                                    type="checkbox"
                                    checked={selected.includes(channel.id)}
                                    onChange={() => toggle(channel.id)}
                                />
                                <span className="font-heading text-xs font-bold tracking-wider text-text-dim uppercase">
                                    {channel.type}
                                </span>
                                {channel.name}
                            </label>
                        ))}
                    </div>
                )}

                {error && <p className="text-xs text-error">{error}</p>}

                <div className="flex justify-end gap-2">
                    <button type="button" className={BTN_GHOST} onClick={onClose}>
                        Cancel
                    </button>
                    <button
                        type="button"
                        className={BTN_PRIMARY}
                        onClick={() => void save()}
                        disabled={saving || loading}
                    >
                        {saving ? "Saving…" : "Save"}
                    </button>
                </div>
            </DialogContent>
        </Dialog>
    );
}
