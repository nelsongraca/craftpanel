"use client";

import {useEffect, useState} from "react";
import {useConfigSection} from "@/lib/hooks/useConfigSection";
import {InfoRow} from "@/components/edit/info-row";
import {EditFieldRow, EditInput, EditSelect, EditTextarea, EditSection} from "@/components/edit/edit-fields";
import {McVersionSelect} from "@/components/ui/mc-version";
import {
    updateServer,
    listNetworks,
    updateServerExpiration,
    setServerDisabled,
    updateServerDataDir,
} from "@/lib/generated/sdk.gen";
import type {Network, Server} from "@/lib/types";
import {hasPermission} from "@/lib/permissions";
import {Switch} from "@/components/ui/switch";
import {isCustomType, isPicolimboType} from "@/lib/server-types";

interface EditGeneralProps {
    server: Server;
    permissions: string[];
    /** Bump to force the edit form open from outside (e.g. a link on another tab). */
    forceOpenSignal?: number;
    onSaved: () => void;
}

type GeneralDraft = {
    displayName: string;
    description: string;
    networkId: string;
    mcVersion: string;
    expiresAt: string;
    disabled: boolean;
    jvmMetricsEnabled: boolean;
    dataDirName: string;
    bedrockEnabled: boolean;
    bedrockSignallingPort: string;
};

function draftFromServer(server: Server): GeneralDraft {
    return {
        displayName: server.display_name,
        description: server.description ?? "",
        networkId: server.network_id ?? "",
        mcVersion: server.mc_version,
        expiresAt: server.expires_at ? server.expires_at.slice(0, 16) : "",
        disabled: server.disabled ?? false,
        jvmMetricsEnabled: server.jvm_metrics_enabled ?? true,
        dataDirName: server.data_dir_name ?? "",
        bedrockEnabled: server.bedrock_enabled ?? false,
        bedrockSignallingPort: server.bedrock_signalling_port != null ? String(server.bedrock_signalling_port) : "",
    };
}

export function EditGeneral({server, permissions, forceOpenSignal, onSaved}: EditGeneralProps) {
    const isCustom = isCustomType(server.server_type);
    const isPicolimbo = isPicolimboType(server.server_type);
    const canSetExpiry = hasPermission(permissions, "server.expires");
    const canDisable = hasPermission(permissions, "server.disable");
    const canOverrideDir = hasPermission(permissions, "server.dir_override");
    const canConfigure = hasPermission(permissions, "server.configure");

    const [editing, setEditing] = useState(false);
    const [networks, setNetworks] = useState<Network[]>([]);
    const {draft, setDraft, saving, error, reset, save} = useConfigSection<GeneralDraft>({
        initial: draftFromServer(server),
        persist: async (d) => {
            const body: Record<string, unknown> = {};
            if (d.displayName !== server.display_name) body.display_name = d.displayName;
            if (d.description !== (server.description ?? "")) body.description = d.description || "";
            if (d.networkId !== (server.network_id ?? "")) body.network_id = d.networkId || "";
            if (d.mcVersion !== server.mc_version) body.mc_version = d.mcVersion;
            if (d.jvmMetricsEnabled !== (server.jvm_metrics_enabled ?? true))
                body.jvm_metrics_enabled = d.jvmMetricsEnabled;
            const wasBedrockEnabled = server.bedrock_enabled ?? false;
            if (d.bedrockEnabled !== wasBedrockEnabled) body.bedrock_enabled = d.bedrockEnabled;
            if (d.bedrockEnabled) {
                const port = Number(d.bedrockSignallingPort);
                if (!Number.isInteger(port) || port < 1 || port > 65535) {
                    return {error: {message: "NetherNet signalling port must be between 1 and 65535"}};
                }
                if (port !== server.bedrock_signalling_port) body.bedrock_signalling_port = port;
            } else if (wasBedrockEnabled) {
                body.bedrock_signalling_port = null;
            }

            // Update general fields via PATCH /servers/{id}
            const {error: updateErr} = await updateServer({
                path: {id: server.id},
                body: body as Parameters<typeof updateServer>[0]["body"],
            });
            if (updateErr) return {error: updateErr};

            // Update expiration via dedicated endpoint if permission and changed
            if (canSetExpiry) {
                const prev = server.expires_at ? server.expires_at.slice(0, 16) : "";
                if (d.expiresAt !== prev) {
                    const {error: expireErr} = await updateServerExpiration({
                        path: {id: server.id},
                        body: d.expiresAt ? {expires_at: new Date(d.expiresAt).toISOString()} : {expires_at: null},
                    });
                    if (expireErr) return {error: {message: expireErr.message ?? "Failed to save expiration"}};
                }
            }

            // Update disabled state via dedicated endpoint if permission and changed
            if (canDisable && d.disabled !== (server.disabled ?? false)) {
                const {error: disableErr} = await setServerDisabled({
                    path: {id: server.id},
                    body: {disabled: d.disabled},
                });
                if (disableErr) return {error: {message: disableErr.message ?? "Failed to update disabled state"}};
            }

            // Data directory override via dedicated endpoint if permission and changed
            if (canOverrideDir) {
                const prev = server.data_dir_name ?? "";
                if (d.dataDirName.trim() !== prev) {
                    const {error: dirErr} = await updateServerDataDir({
                        path: {id: server.id},
                        body: {data_dir_name: d.dataDirName.trim() || null},
                    });
                    if (dirErr) return {error: {message: dirErr.message ?? "Failed to update data directory"}};
                }
            }

            return {};
        },
        failureMessage: "Failed to save",
    });

    useEffect(() => {
        let cancelled = false;
        listNetworks().then(({data}) => {
            if (!cancelled && data) setNetworks(data);
        });
        return () => {
            cancelled = true;
        };
    }, []);

    function open() {
        reset(draftFromServer(server));
        setEditing(true);
    }

    useEffect(() => {
        if (forceOpenSignal !== undefined) open();
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [forceOpenSignal]);

    async function handleSave() {
        const res = await save();
        if (!res.error) {
            onSaved();
            setEditing(false);
        }
    }

    return (
        <EditSection
            label="General Settings"
            editing={editing}
            saving={saving}
            error={error}
            onEdit={open}
            onCancel={() => setEditing(false)}
            onSave={() => void handleSave()}
        >
            <div>
                <InfoRow label="Display Name" value={server.display_name} />
                <InfoRow label="Description" value={server.description ?? "-"} />
                <InfoRow label="Network" value={networks.find((n) => n.id === server.network_id)?.name ?? "-"} />
                {!isCustom && !isPicolimbo && <InfoRow label="MC Version" value={server.mc_version} />}
                <InfoRow
                    label="Expires"
                    value={server.expires_at ? new Date(server.expires_at).toLocaleString() : "Never"}
                />
                <InfoRow label="Data Directory" value={server.data_dir_name || server.id} />
            </div>
            <div className="space-y-3">
                <EditFieldRow label="Display Name">
                    <EditInput
                        value={draft.displayName}
                        onChange={(e) => setDraft((p) => ({...p, displayName: e.target.value}))}
                        placeholder={server.display_name}
                    />
                </EditFieldRow>
                <EditFieldRow label="Description">
                    <EditTextarea
                        value={draft.description}
                        onChange={(e) => setDraft((p) => ({...p, description: e.target.value}))}
                        placeholder="Optional description"
                    />
                </EditFieldRow>
                <EditFieldRow label="Network">
                    <EditSelect
                        value={draft.networkId}
                        onChange={(e) => setDraft((p) => ({...p, networkId: e.target.value}))}
                    >
                        <option value="">None</option>
                        {networks.map((n) => (
                            <option key={n.id} value={n.id}>
                                {n.name}
                            </option>
                        ))}
                    </EditSelect>
                </EditFieldRow>
                {canSetExpiry && (
                    <EditFieldRow label="Expires At">
                        <EditInput
                            type="datetime-local"
                            value={draft.expiresAt}
                            onChange={(e) => setDraft((p) => ({...p, expiresAt: e.target.value}))}
                            placeholder="Optional expiration date/time"
                        />
                    </EditFieldRow>
                )}
                {canDisable && (
                    <EditFieldRow label="Disabled">
                        <div className="flex items-center gap-3">
                            <Switch
                                checked={draft.disabled}
                                onCheckedChange={(checked) => setDraft((p) => ({...p, disabled: checked}))}
                            />
                            <span className="text-xs text-text-muted">
                                {draft.disabled
                                    ? "Server cannot be started until re-enabled. If running, it will be stopped."
                                    : "Server can be started and stopped normally."}
                            </span>
                        </div>
                    </EditFieldRow>
                )}
                {canOverrideDir && (
                    <EditFieldRow label="Data Directory">
                        <EditInput
                            value={draft.dataDirName}
                            onChange={(e) => setDraft((p) => ({...p, dataDirName: e.target.value}))}
                            placeholder={server.id}
                        />
                        <p className="mt-1 text-xs text-text-muted">
                            Overrides the data directory name (defaults to the server ID). No files are moved — the
                            directory must already hold the data; a running server is flagged restart-pending and picks
                            up the new path on the next start or restart.
                        </p>
                    </EditFieldRow>
                )}
                {!isPicolimbo && (
                    <EditFieldRow label="Minecraft Version">
                        <McVersionSelect
                            value={draft.mcVersion}
                            onChange={(v) => setDraft((p) => ({...p, mcVersion: v}))}
                            placeholder="1.21.4"
                            fieldSize="sm"
                            surface="bg"
                        />
                        <p className="mt-1 text-xs text-text-muted">Requires restart to take effect.</p>
                    </EditFieldRow>
                )}
                {canConfigure && !isPicolimbo && (
                    <EditFieldRow label="Enable Bedrock">
                        <div className="flex items-center gap-3">
                            <Switch
                                checked={draft.bedrockEnabled}
                                onCheckedChange={(checked) => setDraft((p) => ({...p, bedrockEnabled: checked}))}
                            />
                            <span className="text-xs text-text-muted">
                                Route NetherNet signalling through the node&apos;s managed Traefik on this server&apos;s
                                existing public hostnames.
                            </span>
                        </div>
                        {draft.bedrockEnabled && (
                            <div className="mt-3">
                                <label
                                    htmlFor="bedrock-signalling-port"
                                    className="mb-1 block font-heading text-xs tracking-wider text-text-dim uppercase"
                                >
                                    NetherNet Signalling Port
                                </label>
                                <EditInput
                                    id="bedrock-signalling-port"
                                    type="number"
                                    min={1}
                                    max={65535}
                                    value={draft.bedrockSignallingPort}
                                    onChange={(e) => setDraft((p) => ({...p, bedrockSignallingPort: e.target.value}))}
                                    placeholder="19132"
                                />
                                <p className="mt-1 text-xs text-text-muted">
                                    Container-internal TCP port where Geyser serves HTTP signalling. Plain HTTP routing
                                    uses the node&apos;s managed Traefik (TCP 19132 by default) and requires the server
                                    to be exposed with at least one hostname. Do not publish this TCP port as an extra
                                    port; expose only Geyser&apos;s gameplay UDP port.
                                </p>
                            </div>
                        )}
                    </EditFieldRow>
                )}
                {!isPicolimbo && (
                    <EditFieldRow label="JVM Metrics">
                        <div className="flex items-center gap-3">
                            <Switch
                                checked={draft.jvmMetricsEnabled}
                                onCheckedChange={(checked) => setDraft((p) => ({...p, jvmMetricsEnabled: checked}))}
                            />
                            <span className="text-xs text-text-muted">
                                {draft.jvmMetricsEnabled
                                    ? "Collect JVM heap and non-heap usage for this server."
                                    : "JVM memory metrics are not collected for this server."}
                            </span>
                        </div>
                        <p className="mt-1 text-xs text-text-muted">Requires restart to take effect.</p>
                    </EditFieldRow>
                )}
            </div>
        </EditSection>
    );
}
