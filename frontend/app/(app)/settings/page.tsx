"use client";

import {useCallback, useEffect, useRef, useState} from "react";
import Image from "next/image";
import PageHeader from "@/app/components/PageHeader";
import {getSystemSettings, updateSystemSettings} from "@/lib/generated/sdk.gen";
import type {Settings} from "@/lib/types";
import {BTN_PRIMARY, BTN_GHOST, Field, TextField} from "@/components/ui/form-elements";
import {Skeleton} from "@/components/ui/skeleton";
import {useAuth} from "@/lib/auth-context";
import {hasPermission} from "@/lib/permissions";
import {refreshBrandingConfig} from "@/lib/config";

type FormState = {
    app_name: string;
    metric_retention_days: string;
    default_backup_max_count: string;
    default_port_range_start: string;
    default_port_range_end: string;
    restart_max_attempts: string;
    restart_window_seconds: string;
    jvm_metrics_poll_interval_seconds: string;
    rate_limit_login_per_minute: string;
    rate_limit_refresh_per_minute: string;
    image_minecraft: string;
    image_proxy: string;
    image_picolimbo: string;
    image_mc_router: string;
    image_traefik: string;
    console_tail_lines: string;
    dns_domain_suffix: string;
    dns_zone_id: string;
    dns_provider: string;
    cf_api_token: string;
    metrics_poll_interval_seconds: string;
    metrics_collection_concurrency: string;
    agent_reconcile_interval_seconds: string;
    image_refresh_interval_seconds: string;
    disk_usage_running_interval_seconds: string;
    disk_usage_stopped_interval_seconds: string;
};

function toForm(s: Settings): FormState {
    return {
        app_name: s.app_name,
        metric_retention_days: String(s.metric_retention_days),
        default_backup_max_count: String(s.default_backup_max_count),
        default_port_range_start: String(s.default_port_range_start),
        default_port_range_end: String(s.default_port_range_end),
        restart_max_attempts: String(s.restart_max_attempts),
        restart_window_seconds: String(s.restart_window_seconds),
        jvm_metrics_poll_interval_seconds: String(s.jvm_metrics_poll_interval_seconds),
        rate_limit_login_per_minute: String(s.rate_limit_login_per_minute),
        rate_limit_refresh_per_minute: String(s.rate_limit_refresh_per_minute),
        image_minecraft: s.image_minecraft,
        image_proxy: s.image_proxy,
        image_picolimbo: s.image_picolimbo,
        image_mc_router: s.image_mc_router,
        image_traefik: s.image_traefik,
        console_tail_lines: String(s.console_tail_lines),
        dns_domain_suffix: s.dns_domain_suffix ?? "",
        dns_zone_id: s.dns_zone_id ?? "",
        dns_provider: s.dns_provider ?? "none",
        cf_api_token: "",
        metrics_poll_interval_seconds: String(s.metrics_poll_interval_seconds),
        metrics_collection_concurrency: String(s.metrics_collection_concurrency),
        agent_reconcile_interval_seconds: String(s.agent_reconcile_interval_seconds),
        image_refresh_interval_seconds: String(s.image_refresh_interval_seconds),
        disk_usage_running_interval_seconds: String(s.disk_usage_running_interval_seconds),
        disk_usage_stopped_interval_seconds: String(s.disk_usage_stopped_interval_seconds),
    };
}

export default function SettingsPage() {
    const {user} = useAuth();
    const permissions = user?.permissions ?? [];
    const canEdit = hasPermission(permissions, "system.settings");

    const [form, setForm] = useState<FormState | null>(null);
    const [settingsData, setSettingsData] = useState<Settings | null>(null);
    const [loading, setLoading] = useState(true);
    const [saving, setSaving] = useState(false);
    const [error, setError] = useState("");
    const [success, setSuccess] = useState(false);
    const [logoData, setLogoData] = useState<string | undefined>(undefined);
    const logoRef = useRef<HTMLInputElement>(null);

    const load = useCallback(async () => {
        const {data} = await getSystemSettings();
        if (data) {
            setForm(toForm(data.settings));
            setSettingsData(data.settings);
        }
        setLoading(false);
    }, []);

    useEffect(() => {
        void load();
    }, [load]);

    function set(key: keyof FormState, value: string) {
        setForm((f) => (f ? {...f, [key]: value} : f));
        setSuccess(false);
        setError("");
    }

    function handleLogoFile(e: React.ChangeEvent<HTMLInputElement>) {
        const file = e.target.files?.[0];
        if (!file) return;
        const reader = new FileReader();
        reader.onload = () => {
            setLogoData(reader.result as string);
            setSuccess(false);
            setError("");
        };
        reader.readAsDataURL(file);
    }

    function handleResetLogo() {
        setLogoData("");
        setSuccess(false);
        setError("");
        if (logoRef.current) logoRef.current.value = "";
    }

    function logoPreview(): string | null {
        if (logoData !== undefined) return logoData || null;
        return settingsData?.app_logo ?? null;
    }

    async function handleSubmit(e: React.FormEvent) {
        e.preventDefault();
        if (!form) return;
        setError("");
        setSuccess(false);
        setSaving(true);

        const body: Record<string, unknown> = {
            app_name: form.app_name || undefined,
            metric_retention_days: parseInt(form.metric_retention_days, 10) || undefined,
            default_backup_max_count: parseInt(form.default_backup_max_count, 10) || undefined,
            default_port_range_start: parseInt(form.default_port_range_start, 10) || undefined,
            default_port_range_end: parseInt(form.default_port_range_end, 10) || undefined,
            restart_max_attempts: parseInt(form.restart_max_attempts, 10),
            restart_window_seconds: parseInt(form.restart_window_seconds, 10) || undefined,
            jvm_metrics_poll_interval_seconds: parseInt(form.jvm_metrics_poll_interval_seconds, 10) || undefined,
            rate_limit_login_per_minute: parseInt(form.rate_limit_login_per_minute, 10) || undefined,
            rate_limit_refresh_per_minute: parseInt(form.rate_limit_refresh_per_minute, 10) || undefined,
            image_minecraft: form.image_minecraft || undefined,
            image_proxy: form.image_proxy || undefined,
            image_picolimbo: form.image_picolimbo || undefined,
            image_mc_router: form.image_mc_router || undefined,
            image_traefik: form.image_traefik || undefined,
            console_tail_lines: parseInt(form.console_tail_lines, 10) || undefined,
            dns_domain_suffix: form.dns_domain_suffix,
            dns_zone_id: form.dns_zone_id,
            dns_provider: form.dns_provider,
            metrics_poll_interval_seconds: parseInt(form.metrics_poll_interval_seconds, 10) || undefined,
            metrics_collection_concurrency: parseInt(form.metrics_collection_concurrency, 10) || undefined,
            agent_reconcile_interval_seconds: parseInt(form.agent_reconcile_interval_seconds, 10) || undefined,
            image_refresh_interval_seconds: parseInt(form.image_refresh_interval_seconds, 10),
            // 0 is a meaningful value (sampling disabled), so no `|| undefined` fallback here.
            disk_usage_running_interval_seconds: parseInt(form.disk_usage_running_interval_seconds, 10),
            disk_usage_stopped_interval_seconds: parseInt(form.disk_usage_stopped_interval_seconds, 10),
        };

        // Write-only: only send a token when the operator typed one (blank = keep the stored one).
        if (form.cf_api_token.trim() !== "") {
            body.cf_api_token = form.cf_api_token.trim();
        }

        if (logoData !== undefined) {
            body.app_logo = logoData;
        }

        const {error: apiError} = await updateSystemSettings({body} as never);

        setSaving(false);
        if (apiError) {
            setError(apiError.message ?? "Failed to save settings");
            return;
        }
        setSuccess(true);
        setLogoData(undefined);
        void refreshBrandingConfig();
        void load();
    }

    if (!canEdit) {
        return (
            <div>
                <PageHeader title="Settings" subtitle="Runtime configuration" />
                <div className="px-4 py-6 text-sm text-text-muted">
                    You do not have permission to view or edit system settings.
                </div>
            </div>
        );
    }

    return (
        <div>
            <PageHeader
                title="Settings"
                subtitle="Runtime configuration - changes take effect immediately unless noted"
            />

            <div className="px-4 py-6">
                {loading ? (
                    <div className="space-y-3" data-testid="settings-loading">
                        <Skeleton className="h-4 w-48 bg-surface" />
                        <Skeleton className="h-32 w-full rounded bg-surface" />
                        <Skeleton className="h-4 w-36 bg-surface" />
                    </div>
                ) : form ? (
                    <form onSubmit={handleSubmit} className="max-w-4xl space-y-8">
                        {/* ── Branding ───────────────────────────────────────── */}
                        <section className="space-y-5 rounded-md border border-border bg-surface p-5">
                            <h2 className="border-b border-border pb-3 font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                                Branding
                            </h2>
                            <Field label="App Name">
                                <TextField
                                    type="text"
                                    placeholder="CraftPanel"
                                    value={form.app_name}
                                    onChange={(e) => set("app_name", e.target.value)}
                                />
                                <p className="mt-1 text-xs text-text-muted">
                                    Displayed in the top bar, browser tab, and PWA manifest.
                                </p>
                            </Field>
                            <Field label="Logo">
                                <div className="flex items-center gap-4">
                                    {logoPreview() ? (
                                        <Image
                                            src={logoPreview()!}
                                            alt="Logo preview"
                                            width={40}
                                            height={40}
                                            unoptimized
                                            className="rounded border border-border bg-surface-high object-contain"
                                        />
                                    ) : (
                                        <div className="flex h-10 w-10 items-center justify-center rounded border border-border bg-surface-high text-xs text-text-muted">
                                            —
                                        </div>
                                    )}
                                    <button
                                        type="button"
                                        className={BTN_GHOST}
                                        onClick={() => logoRef.current?.click()}
                                    >
                                        {logoData !== undefined ? "Change Logo" : "Upload Logo"}
                                    </button>
                                    {logoData !== undefined && (
                                        <button
                                            type="button"
                                            className="text-xs text-text-muted transition-colors hover:text-error"
                                            onClick={handleResetLogo}
                                        >
                                            Cancel
                                        </button>
                                    )}
                                    {logoData === undefined && settingsData?.app_logo && (
                                        <button
                                            type="button"
                                            className="text-xs text-text-muted transition-colors hover:text-error"
                                            onClick={handleResetLogo}
                                        >
                                            Reset to Default
                                        </button>
                                    )}
                                </div>
                                <input
                                    ref={logoRef}
                                    type="file"
                                    accept="image/*"
                                    className="hidden"
                                    onChange={handleLogoFile}
                                />
                                <p className="mt-1 text-xs text-text-muted">
                                    Upload a logo image. Displayed in the top bar, login page, and PWA icon. Saved as a
                                    data URI.
                                </p>
                            </Field>
                        </section>

                        {/* ── Metrics & Backups ────────────────────────────────── */}
                        <section className="space-y-5 rounded-md border border-border bg-surface p-5">
                            <h2 className="border-b border-border pb-3 font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                                Metrics &amp; Backups
                            </h2>
                            <Field label="Metric Retention (days)">
                                <TextField
                                    type="number"
                                    min={1}
                                    value={form.metric_retention_days}
                                    onChange={(e) => set("metric_retention_days", e.target.value)}
                                    required
                                />
                            </Field>
                            <p className="-mt-3 text-xs text-text-muted">
                                Server status history and metric samples older than this are pruned daily.
                            </p>
                            <Field label="Default Max Backup Count">
                                <TextField
                                    type="number"
                                    min={1}
                                    value={form.default_backup_max_count}
                                    onChange={(e) => set("default_backup_max_count", e.target.value)}
                                    required
                                />
                            </Field>
                        </section>

                        {/* ── Port Range ──────────────────────────────────────── */}
                        <section className="space-y-5 rounded-md border border-border bg-surface p-5">
                            <h2 className="border-b border-border pb-3 font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                                Default Port Range
                            </h2>
                            <div className="grid grid-cols-2 gap-4">
                                <Field label="Start">
                                    <TextField
                                        type="number"
                                        min={1024}
                                        max={65534}
                                        value={form.default_port_range_start}
                                        onChange={(e) => set("default_port_range_start", e.target.value)}
                                        required
                                    />
                                </Field>
                                <Field label="End">
                                    <TextField
                                        type="number"
                                        min={1025}
                                        max={65535}
                                        value={form.default_port_range_end}
                                        onChange={(e) => set("default_port_range_end", e.target.value)}
                                        required
                                    />
                                </Field>
                            </div>
                        </section>

                        {/* ── Crash Restart ───────────────────────────────────── */}
                        <section className="space-y-5 rounded-md border border-border bg-surface p-5">
                            <h2 className="border-b border-border pb-3 font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                                Crash Restart
                            </h2>
                            <Field label="Max Restart Attempts">
                                <TextField
                                    type="number"
                                    min={0}
                                    value={form.restart_max_attempts}
                                    onChange={(e) => set("restart_max_attempts", e.target.value)}
                                    required
                                />
                                <p className="mt-1 text-xs text-text-muted">
                                    Consecutive crash restarts allowed before the server is marked crash-looped. Set to
                                    0 to disable automatic crash restarts. Pushed to agents live.
                                </p>
                            </Field>
                            <Field label="Restart Window (seconds)">
                                <TextField
                                    type="number"
                                    min={1}
                                    value={form.restart_window_seconds}
                                    onChange={(e) => set("restart_window_seconds", e.target.value)}
                                    required
                                />
                                <p className="mt-1 text-xs text-text-muted">
                                    How long a container must stay up to clear its crash history — a run this long is
                                    not a crash loop. Pushed to agents live.
                                </p>
                            </Field>
                        </section>

                        {/* ── JVM Metrics ─────────────────────────────────────── */}
                        <section className="space-y-5 rounded-md border border-border bg-surface p-5">
                            <h2 className="border-b border-border pb-3 font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                                JVM Metrics
                            </h2>
                            <Field label="JVM Metrics Poll Interval (seconds)">
                                <TextField
                                    type="number"
                                    min={1}
                                    value={form.jvm_metrics_poll_interval_seconds}
                                    onChange={(e) => set("jvm_metrics_poll_interval_seconds", e.target.value)}
                                    required
                                />
                                <p className="mt-1 text-xs text-text-muted">
                                    How often each running server&apos;s JVM heap is sampled. Applied live via the
                                    agent; servers with JVM metrics disabled are skipped. A low interval adds an extra
                                    probe (and a brief JVM safepoint) more often.
                                </p>
                            </Field>
                        </section>

                        {/* ── Agent Runtime ───────────────────────────────────── */}
                        <section className="space-y-5 rounded-md border border-border bg-surface p-5">
                            <h2 className="border-b border-border pb-3 font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                                Agent Runtime
                            </h2>
                            <p className="-mt-2 text-xs text-text-muted">
                                Install-wide agent tuning. Pushed to every connected node live — no restart required.
                            </p>
                            <Field label="Metrics Poll Interval (seconds)">
                                <TextField
                                    type="number"
                                    min={1}
                                    max={3600}
                                    value={form.metrics_poll_interval_seconds}
                                    onChange={(e) => set("metrics_poll_interval_seconds", e.target.value)}
                                    required
                                />
                                <p className="mt-1 text-xs text-text-muted">
                                    How often each node samples container metrics and player counts.
                                </p>
                            </Field>
                            <Field label="Metrics Collection Concurrency">
                                <TextField
                                    type="number"
                                    min={1}
                                    max={64}
                                    value={form.metrics_collection_concurrency}
                                    onChange={(e) => set("metrics_collection_concurrency", e.target.value)}
                                    required
                                />
                                <p className="mt-1 text-xs text-text-muted">
                                    Max servers sampled in parallel per node — bounds Docker-daemon load.
                                </p>
                            </Field>
                            <Field label="Reconcile Sweep Interval (seconds)">
                                <TextField
                                    type="number"
                                    min={0}
                                    max={3600}
                                    value={form.agent_reconcile_interval_seconds}
                                    onChange={(e) => set("agent_reconcile_interval_seconds", e.target.value)}
                                    required
                                />
                                <p className="mt-1 text-xs text-text-muted">
                                    Backstop that re-converges servers with intent that are not running. Set to 0 to
                                    disable the sweep.
                                </p>
                            </Field>
                        </section>

                        {/* ── Rate Limits ─────────────────────────────────────── */}
                        <section className="space-y-5 rounded-md border border-border bg-surface p-5">
                            <h2 className="border-b border-border pb-3 font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                                Auth Rate Limits
                            </h2>
                            <p className="-mt-2 text-xs text-text-muted">
                                Rate limit changes take effect on master restart.
                            </p>
                            <div className="grid grid-cols-2 gap-4">
                                <Field label="Login requests / minute">
                                    <TextField
                                        type="number"
                                        min={1}
                                        value={form.rate_limit_login_per_minute}
                                        onChange={(e) => set("rate_limit_login_per_minute", e.target.value)}
                                        required
                                    />
                                </Field>
                                <Field label="Token refresh / minute">
                                    <TextField
                                        type="number"
                                        min={1}
                                        value={form.rate_limit_refresh_per_minute}
                                        onChange={(e) => set("rate_limit_refresh_per_minute", e.target.value)}
                                        required
                                    />
                                </Field>
                            </div>
                        </section>

                        {/* ── Container Images ────────────────────────────────── */}
                        <section className="space-y-5 rounded-md border border-border bg-surface p-5">
                            <h2 className="border-b border-border pb-3 font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                                Container Images
                            </h2>
                            <p className="-mt-2 text-xs text-text-muted">
                                Server image overrides take effect on master restart. mc-router and Traefik images are
                                pushed to agents live.
                            </p>
                            <Field label="Minecraft image">
                                <TextField
                                    type="text"
                                    placeholder="itzg/minecraft-server"
                                    value={form.image_minecraft}
                                    onChange={(e) => set("image_minecraft", e.target.value)}
                                    required
                                />
                            </Field>
                            <Field label="Proxy image">
                                <TextField
                                    type="text"
                                    placeholder="itzg/mc-proxy"
                                    value={form.image_proxy}
                                    onChange={(e) => set("image_proxy", e.target.value)}
                                    required
                                />
                            </Field>
                            <Field label="PicoLimbo image">
                                <TextField
                                    type="text"
                                    placeholder="ghcr.io/quozul/picolimbo"
                                    value={form.image_picolimbo}
                                    onChange={(e) => set("image_picolimbo", e.target.value)}
                                    required
                                />
                            </Field>
                            <Field label="mc-router image">
                                <TextField
                                    type="text"
                                    placeholder="itzg/mc-router:latest"
                                    value={form.image_mc_router}
                                    onChange={(e) => set("image_mc_router", e.target.value)}
                                    required
                                />
                                <p className="mt-1 text-xs text-text-muted">
                                    Applied live to agents. A running router is never restarted automatically — use the
                                    node page&apos;s &quot;Recreate proxy&quot; action after planning downtime.
                                </p>
                            </Field>
                            <Field label="Traefik image">
                                <TextField
                                    type="text"
                                    placeholder="traefik:v3"
                                    value={form.image_traefik}
                                    onChange={(e) => set("image_traefik", e.target.value)}
                                    required
                                />
                                <p className="mt-1 text-xs text-text-muted">
                                    Applied live to agents. Used for the per-node Traefik container that routes
                                    NetherNet/Geyser signalling over HTTP. A healthy container is never restarted
                                    automatically — use the node page&apos;s &quot;Recreate Traefik&quot; action after
                                    planning downtime.
                                </p>
                            </Field>
                            <Field label="Image refresh interval (seconds)">
                                <TextField
                                    type="number"
                                    min={0}
                                    max={604800}
                                    value={form.image_refresh_interval_seconds}
                                    onChange={(e) => set("image_refresh_interval_seconds", e.target.value)}
                                    required
                                />
                                <p className="mt-1 text-xs text-text-muted">
                                    How often agents pre-pull managed server and mc-router images so an update is ready
                                    when applied at the next restart. Set to 0 to disable pre-pulling. Note:
                                    <code> docker system prune -a</code> can discard pre-pulled images no container
                                    uses.
                                </p>
                            </Field>
                        </section>

                        {/* ── Disk Usage ──────────────────────────────────────── */}
                        <section className="space-y-5 rounded-md border border-border bg-surface p-5">
                            <h2 className="border-b border-border pb-3 font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                                Disk Usage
                            </h2>
                            <p className="-mt-2 text-xs text-text-muted">
                                Install-wide sizing of each server&apos;s data directory, pushed to every connected node
                                live. The agent measures at most one server per minute (the stalest one), so these are
                                per-server intervals, not a node-wide sweep period.
                            </p>
                            <Field label="Running server interval (seconds)">
                                <TextField
                                    type="number"
                                    min={0}
                                    max={86400}
                                    value={form.disk_usage_running_interval_seconds}
                                    onChange={(e) => set("disk_usage_running_interval_seconds", e.target.value)}
                                    required
                                />
                                <p className="mt-1 text-xs text-text-muted">
                                    How often a running server&apos;s data directory is re-measured. Set to 0 to disable
                                    sampling for running servers. Each measurement is a metadata walk — cheap for a
                                    world, noticeable on a tree with hundreds of thousands of files.
                                </p>
                            </Field>
                            <Field label="Stopped server interval (seconds)">
                                <TextField
                                    type="number"
                                    min={0}
                                    max={604800}
                                    value={form.disk_usage_stopped_interval_seconds}
                                    onChange={(e) => set("disk_usage_stopped_interval_seconds", e.target.value)}
                                    required
                                />
                                <p className="mt-1 text-xs text-text-muted">
                                    How often a stopped server&apos;s data directory is re-measured. Stopped data only
                                    moves through uploads, edits and backups, so this is usually much longer. Set to 0
                                    to disable sampling for stopped servers.
                                </p>
                            </Field>
                        </section>

                        {/* ── DNS (Cloudflare) ────────────────────────────────── */}
                        <section className="space-y-5 rounded-md border border-border bg-surface p-5">
                            <h2 className="border-b border-border pb-3 font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                                DNS (Cloudflare)
                            </h2>
                            <p className="-mt-2 text-xs text-text-muted">
                                Optional. Required to expose servers publicly. Applies to the whole install — see the
                                docs for the one-time Cloudflare setup.
                            </p>
                            <Field label="DNS Provider">
                                <select
                                    className="w-full rounded border border-border bg-surface-high px-3 py-2 text-sm text-text-primary"
                                    value={form.dns_provider}
                                    onChange={(e) => set("dns_provider", e.target.value)}
                                >
                                    <option value="none">None (IP:port only)</option>
                                    <option value="cloudflare">Cloudflare</option>
                                </select>
                                <p className="mt-1 text-xs text-text-muted">
                                    Changing the provider verifies the zone against the new credentials before saving.
                                </p>
                            </Field>
                            {form.dns_provider === "cloudflare" && (
                                <Field label="Cloudflare API Token">
                                    <TextField
                                        type="password"
                                        placeholder={
                                            settingsData?.cf_api_token_set
                                                ? "configured — leave blank to keep"
                                                : "paste your Cloudflare API token"
                                        }
                                        value={form.cf_api_token}
                                        onChange={(e) => set("cf_api_token", e.target.value)}
                                        autoComplete="new-password"
                                    />
                                    <p className="mt-1 text-xs text-text-muted">
                                        {settingsData?.cf_api_token_set
                                            ? "A token is configured. Leave blank to keep it; typing a new value replaces it."
                                            : "Required for Cloudflare. Stored encrypted; it is never shown again."}
                                    </p>
                                </Field>
                            )}
                            <Field label="DNS Zone ID">
                                <TextField
                                    type="text"
                                    placeholder="32-hex Cloudflare zone ID"
                                    value={form.dns_zone_id}
                                    onChange={(e) => set("dns_zone_id", e.target.value)}
                                />
                            </Field>
                            <Field label="DNS Domain Suffix">
                                <TextField
                                    type="text"
                                    placeholder="mc.example.com"
                                    value={form.dns_domain_suffix}
                                    onChange={(e) => set("dns_domain_suffix", e.target.value)}
                                />
                            </Field>
                        </section>

                        {/* ── Console ──────────────────────────────────────────── */}
                        <section className="space-y-5 rounded-md border border-border bg-surface p-5">
                            <h2 className="border-b border-border pb-3 font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                                Console
                            </h2>
                            <Field label="History lines shown on console open">
                                <TextField
                                    type="number"
                                    min={1}
                                    max={5000}
                                    value={form.console_tail_lines}
                                    onChange={(e) => set("console_tail_lines", e.target.value)}
                                    required
                                />
                            </Field>
                        </section>

                        {error && <p className="text-xs text-error">{error}</p>}
                        {success && <p className="text-xs text-healthy">Settings saved.</p>}

                        <div className="flex justify-end">
                            <button type="submit" className={BTN_PRIMARY} disabled={saving}>
                                {saving ? "Saving…" : "Save Settings"}
                            </button>
                        </div>
                    </form>
                ) : (
                    <div className="text-xs text-error">Failed to load settings.</div>
                )}
            </div>
        </div>
    );
}
