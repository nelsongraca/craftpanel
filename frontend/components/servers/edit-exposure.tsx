"use client";

import {type KeyboardEvent, useState} from "react";
import {TagChip} from "@/components/ui/tag-chip";
import {InfoRow} from "@/components/edit/info-row";
import {EditFieldRow, EditInput, EditSection} from "@/components/edit/edit-fields";
import {updateServerExposure} from "@/lib/generated/sdk.gen";
import type {Server} from "@/lib/types";
import {useConfigSection} from "@/lib/hooks/useConfigSection";

interface EditExposureProps {
    server: Server;
    onSaved: () => void;
}

type ExposureDraft = {
    exposedExternally: boolean;
    publicSubdomain: string;
    customHostnames: string[];
    hostnameDraft: string;
};

// Custom hostnames are stored comma-separated (mc-router's label format); split for display.
function parseHostnames(raw: string | null | undefined): string[] {
    if (!raw) return [];
    return Array.from(
        new Set(
            raw
                .split(",")
                .map((h) => h.trim())
                .filter(Boolean),
        ),
    );
}

function draftFromServer(server: Server): ExposureDraft {
    return {
        exposedExternally: server.exposed_externally,
        publicSubdomain: server.public_subdomain ?? "",
        customHostnames: parseHostnames(server.custom_hostname),
        hostnameDraft: "",
    };
}

export function EditExposure({server, onSaved}: EditExposureProps) {
    const [editing, setEditing] = useState(false);
    const {draft, setDraft, saving, error, reset, save} = useConfigSection<ExposureDraft>({
        initial: draftFromServer(server),
        persist: async (d) => {
            // Fold an uncommitted draft in so typing then saving does not drop the last hostname.
            const pending = d.hostnameDraft.trim();
            const hostnames = pending ? Array.from(new Set([...d.customHostnames, pending])) : d.customHostnames;
            const {error: expErr} = await updateServerExposure({
                path: {id: server.id},
                body: {
                    exposed_externally: d.exposedExternally,
                    // Disabling exposure unsets the hostnames; don't resend stale state values.
                    public_subdomain: d.exposedExternally ? d.publicSubdomain || null : null,
                    custom_hostname: d.exposedExternally && hostnames.length > 0 ? hostnames.join(",") : null,
                },
            });
            return {error: expErr ?? undefined};
        },
        failureMessage: "Failed to save",
    });

    const savedHostnames = parseHostnames(server.custom_hostname);

    function open() {
        reset(draftFromServer(server));
        setEditing(true);
    }

    async function handleSave() {
        const res = await save();
        if (!res.error) {
            onSaved();
            setEditing(false);
        }
    }

    function addDraft() {
        const value = draft.hostnameDraft.trim();
        if (!value) return;
        setDraft((prev) => ({
            ...prev,
            customHostnames: prev.customHostnames.includes(value)
                ? prev.customHostnames
                : [...prev.customHostnames, value],
            hostnameDraft: "",
        }));
    }

    function removeHostname(hostname: string) {
        setDraft((prev) => ({...prev, customHostnames: prev.customHostnames.filter((h) => h !== hostname)}));
    }

    function onDraftKeyDown(e: KeyboardEvent<HTMLInputElement>) {
        if (e.key === "Enter" || e.key === ",") {
            e.preventDefault();
            addDraft();
        } else if (e.key === "Backspace" && draft.hostnameDraft === "" && draft.customHostnames.length > 0) {
            setDraft((prev) => ({...prev, customHostnames: prev.customHostnames.slice(0, -1)}));
        }
    }

    return (
        <EditSection
            label="Public Access"
            editing={editing}
            saving={saving}
            error={error}
            onEdit={open}
            onCancel={() => setEditing(false)}
            onSave={() => void handleSave()}
        >
            <div>
                <InfoRow label="Exposed" value={server.exposed_externally ? "Yes" : "No"} />
                <InfoRow label="Public Subdomain" value={server.public_subdomain ?? "-"} />
                <InfoRow
                    label="Custom Hostnames"
                    value={
                        savedHostnames.length > 0 ? (
                            <span className="flex flex-wrap justify-end gap-1">
                                {savedHostnames.map((h) => (
                                    <TagChip key={h} label={h} />
                                ))}
                            </span>
                        ) : (
                            "-"
                        )
                    }
                />
                {server.canonical_hostname && <InfoRow label="Canonical" value={server.canonical_hostname} />}
            </div>
            <div className="space-y-3">
                <EditFieldRow label="Expose Externally">
                    <div className="flex items-center gap-2 pt-1">
                        <input
                            type="checkbox"
                            id="expose-externally"
                            checked={draft.exposedExternally}
                            onChange={(e) => setDraft((p) => ({...p, exposedExternally: e.target.checked}))}
                            className="h-4 w-4 accent-[var(--accent)]"
                        />
                        <label htmlFor="expose-externally" className="font-mono text-xs text-text-primary">
                            Expose via mc-router
                        </label>
                    </div>
                </EditFieldRow>
                {draft.exposedExternally && (
                    <>
                        <EditFieldRow label="Public Subdomain">
                            <EditInput
                                value={draft.publicSubdomain}
                                onChange={(e) => setDraft((p) => ({...p, publicSubdomain: e.target.value}))}
                                placeholder="myserver"
                            />
                            <p className="mt-1 text-xs text-text-muted">
                                Subdomain under the platform domain (e.g. myserver.mc.example.com)
                            </p>
                        </EditFieldRow>
                        <EditFieldRow label="Custom Hostnames">
                            {draft.customHostnames.length > 0 && (
                                <div className="flex flex-wrap gap-1.5">
                                    {draft.customHostnames.map((h) => (
                                        <TagChip key={h} label={h} onRemove={() => removeHostname(h)} />
                                    ))}
                                </div>
                            )}
                            <div className="mt-1.5 flex items-center gap-2">
                                <EditInput
                                    value={draft.hostnameDraft}
                                    onChange={(e) => setDraft((p) => ({...p, hostnameDraft: e.target.value}))}
                                    onKeyDown={onDraftKeyDown}
                                    onBlur={addDraft}
                                    placeholder="play.example.com"
                                />
                                <button
                                    type="button"
                                    onClick={addDraft}
                                    className="shrink-0 rounded border border-border px-3 py-1.5 font-heading text-xs font-bold tracking-wider text-text-dim uppercase transition-colors hover:border-accent hover:text-text-primary"
                                >
                                    Add
                                </button>
                            </div>
                            <p className="mt-1 text-xs text-text-muted">
                                Your own domains (bring-your-own-DNS). Separate multiple with commas or Enter.
                            </p>
                        </EditFieldRow>
                    </>
                )}
            </div>
        </EditSection>
    );
}
