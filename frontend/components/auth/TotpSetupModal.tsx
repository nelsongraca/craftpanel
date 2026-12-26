"use client";

import {useState} from "react";
import {authTotpEnable, authTotpSetup} from "@/lib/generated";
import type {TotpSetup} from "@/lib/types";
import {BTN_GHOST, BTN_PRIMARY, Field, TextField} from "@/components/ui/form-elements";
import {Dialog, DialogContent, DialogHeader, DialogTitle} from "@/components/ui/dialog";

interface TotpSetupModalProps {
    onClose: () => void;
    onEnabled: () => void;
}

export function TotpSetupModal({onClose, onEnabled}: TotpSetupModalProps) {
    const [password, setPassword] = useState("");
    const [starting, setStarting] = useState(false);
    const [setup, setSetup] = useState<TotpSetup | null>(null);
    const [code, setCode] = useState("");
    const [error, setError] = useState("");
    const [busy, setBusy] = useState(false);
    const [enabled, setEnabled] = useState(false);
    const [copied, setCopied] = useState<{ key: string; value: string } | null>(null);

    async function startSetup() {
        if (password.length === 0) return;
        setError("");
        setStarting(true);
        const {data, error: apiError} = await authTotpSetup({body: {password}});
        setStarting(false);
        if (apiError) {
            setError(apiError.message ?? "Could not start TOTP setup");
            return;
        }
        setSetup(data ?? null);
    }

    async function enable() {
        if (!setup || code.trim().length === 0) return;
        setError("");
        setBusy(true);
        const {error: apiError} = await authTotpEnable({body: {code: code.trim()}});
        setBusy(false);
        if (apiError) {
            setError(apiError.message ?? "Invalid verification code");
            return;
        }
        setEnabled(true);
        onEnabled();
    }

    function copy(key: string, value: string) {
        navigator.clipboard.writeText(value).then(() => {
            setCopied({key, value});
            setTimeout(() => setCopied(null), 2000);
        });
    }

    return (
        <Dialog open onOpenChange={(o) => !o && onClose()}>
            <DialogContent className="sm:max-w-md">
                <DialogHeader><DialogTitle>Enable TOTP</DialogTitle></DialogHeader>
                {!setup ? (
                    <form
                        onSubmit={(e) => {
                            e.preventDefault();
                            void startSetup();
                        }}
                        className="space-y-4"
                    >
                        <p className="text-xs text-text-muted">
                            Confirm your current password to generate a new TOTP secret and recovery codes.
                        </p>
                        <Field label="Current password" htmlFor="totp-setup-password">
                            <TextField
                                id="totp-setup-password"
                                type="password"
                                value={password}
                                onChange={(e) => setPassword(e.target.value)}
                                placeholder="Current password"
                                autoComplete="current-password"
                                autoFocus
                                required
                            />
                        </Field>
                        {error && <p className="text-xs text-error py-1">{error}</p>}
                        <div className="flex justify-end gap-2">
                            <button type="button" className={BTN_GHOST} onClick={onClose}>
                                Cancel
                            </button>
                            <button type="submit" className={BTN_PRIMARY} disabled={starting || password.length === 0}>
                                {starting ? "Generating…" : "Continue"}
                            </button>
                        </div>
                    </form>
                ) : setup && !enabled ? (
                    <div className="space-y-5">
                        <div className="flex flex-col items-center gap-3">
                            {/* eslint-disable-next-line @next/next/no-img-element */}
                            <img
                                src={setup.qr_data_uri}
                                alt="TOTP QR code"
                                width={200}
                                height={200}
                                className="rounded border border-border bg-white p-2"
                            />
                            <p className="text-xs text-text-muted text-center">
                                Scan this code with your authenticator app (Google Authenticator, Authy, 1Password, …).
                            </p>
                        </div>

                        <div className="space-y-1.5">
                            <p className="text-xs font-heading font-bold uppercase tracking-widest text-text-muted">
                                Or enter this secret manually
                            </p>
                            <div className="flex items-center gap-2">
                                <code className="flex-1 font-mono text-xs text-text-primary bg-surface-high border border-border rounded px-3 py-2 break-all">
                                    {setup.secret}
                                </code>
                                <button className={BTN_GHOST} onClick={() => copy("secret", setup.secret)}>
                                    {copied?.key === "secret" ? "Copied!" : "Copy"}
                                </button>
                            </div>
                        </div>

                        <form
                            onSubmit={(e) => {
                                e.preventDefault();
                                void enable();
                            }}
                            className="space-y-4"
                        >
                            <Field label="Verification code">
                                <TextField
                                    type="text"
                                    inputMode="numeric"
                                    value={code}
                                    onChange={(e) => setCode(e.target.value)}
                                    placeholder="123456"
                                    autoComplete="one-time-code"
                                    autoFocus
                                    className="font-mono tracking-[0.3em] text-center"
                                />
                                <p className="text-xs text-text-muted mt-1">
                                    Enter the 6-digit code from your authenticator app to confirm setup.
                                </p>
                            </Field>

                            {error && <p className="text-xs text-error py-1">{error}</p>}

                            <div className="flex justify-end gap-2">
                                <button type="button" className={BTN_GHOST} onClick={onClose}>
                                    Cancel
                                </button>
                                <button type="submit" className={BTN_PRIMARY} disabled={busy || code.trim().length !== 6}>
                                    {busy ? "Enabling…" : "Enable TOTP"}
                                </button>
                            </div>
                        </form>
                    </div>
                ) : (
                    <div className="space-y-4">
                        <p className="text-xs text-warning bg-warning/10 border border-warning/30 rounded px-3 py-2">
                            Save these recovery codes in a safe place. Each can be used once to sign in if you
                            lose your authenticator. They won&apos;t be shown again.
                        </p>
                        <div className="space-y-1.5">
                            <p className="text-xs font-heading font-bold uppercase tracking-widest text-text-muted">
                                Recovery codes
                            </p>
                            <div className="flex items-start gap-2">
                                <textarea
                                    readOnly
                                    aria-label="Recovery codes"
                                    value={(setup?.recovery_codes ?? []).join("\n")}
                                    rows={Math.max(setup?.recovery_codes?.length ?? 0, 1)}
                                    onFocus={(e) => e.currentTarget.select()}
                                    className="flex-1 font-mono text-xs text-text-primary bg-surface-high border border-border rounded px-3 py-2 resize-none"
                                />
                                <button
                                    className={BTN_GHOST}
                                    onClick={() => copy("all", (setup?.recovery_codes ?? []).join("\n"))}
                                >
                                    {copied?.key === "all" ? "Copied!" : "Copy all"}
                                </button>
                            </div>
                        </div>
                        <div className="flex justify-end">
                            <button className={BTN_PRIMARY} onClick={onClose}>
                                Done
                            </button>
                        </div>
                    </div>
                )}
            </DialogContent>
        </Dialog>
    );
}
