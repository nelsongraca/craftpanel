"use client";

import {useState} from "react";
import {InfoRow} from "@/components/edit/info-row";
import {EditFieldRow, EditInput, EditSection} from "@/components/edit/edit-fields";
import {updateServerResources} from "@/lib/generated/sdk.gen";
import type {Server} from "@/lib/types";
import {fmtCpuLimit} from "@/lib/utils/format";
import {useConfigSection} from "@/lib/hooks/useConfigSection";

interface EditResourcesProps {
    server: Server;
    onSaved: () => void;
}

type ResourcesDraft = {
    ramMb: number;
    cpuCores: number;
    itzgTag: string;
};

function draftFromServer(server: Server): ResourcesDraft {
    return {
        ramMb: server.memory_mb,
        cpuCores: server.cpu_limit_millicores / 1000,
        itzgTag: server.itzg_image_tag,
    };
}

export function EditResources({server, onSaved}: EditResourcesProps) {
    const [editing, setEditing] = useState(false);
    const {draft, setDraft, saving, error, reset, save} = useConfigSection<ResourcesDraft>({
        initial: draftFromServer(server),
        persist: async (d) => {
            const {error: resErr} = await updateServerResources({
                path: {id: server.id},
                body: {
                    memory_mb: d.ramMb,
                    cpu_limit_millicores: Math.round(d.cpuCores * 1000),
                    itzg_image_tag: d.itzgTag || undefined,
                },
            });
            return {error: resErr ?? undefined};
        },
        failureMessage: "Failed to save",
    });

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

    return (
        <EditSection
            label="Resources"
            editing={editing}
            saving={saving}
            error={error}
            onEdit={open}
            onCancel={() => setEditing(false)}
            onSave={() => void handleSave()}
        >
            <div>
                <InfoRow label="RAM" value={`${server.memory_mb} MB`} />
                <InfoRow label="CPU" value={fmtCpuLimit(server.cpu_limit_millicores)} />
                <InfoRow label="Image Tag" value={server.itzg_image_tag} />
            </div>
            <div className="space-y-3">
                <EditFieldRow label="RAM (MB)">
                    <EditInput
                        type="number"
                        value={draft.ramMb}
                        onChange={(e) => setDraft((p) => ({...p, ramMb: Number(e.target.value)}))}
                        min={64}
                        step={64}
                    />
                </EditFieldRow>
                <EditFieldRow label="CPU Limit (cores)">
                    <EditInput
                        type="number"
                        value={draft.cpuCores}
                        onChange={(e) => setDraft((p) => ({...p, cpuCores: Number(e.target.value)}))}
                        min={0}
                        step="any"
                    />
                    <p className="mt-1 text-xs text-text-muted">Hard CPU cap in cores. 0 = unlimited.</p>
                </EditFieldRow>
                <EditFieldRow label="itzg Image Tag">
                    <EditInput
                        value={draft.itzgTag}
                        onChange={(e) => setDraft((p) => ({...p, itzgTag: e.target.value}))}
                        placeholder="latest"
                        list="itzg-tags-edit"
                    />
                    <datalist id="itzg-tags-edit">
                        <option value="latest" />
                        <option value="java21" />
                        <option value="java21-jdk" />
                        <option value="java17" />
                        <option value="java17-jdk" />
                        <option value="java11" />
                        <option value="java8" />
                    </datalist>
                </EditFieldRow>
                <p className="text-xs text-text-muted">All changes require a restart to take effect.</p>
            </div>
        </EditSection>
    );
}
