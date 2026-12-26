"use client";

import {useState} from "react";
import {authTotpRegenerateRecoveryCodes} from "@/lib/generated";
import {BTN_GHOST, BTN_PRIMARY, Field, TextField} from "@/components/ui/form-elements";
import {Dialog, DialogContent, DialogHeader, DialogTitle} from "@/components/ui/dialog";

interface TotpRegenerateRecoveryCodesModalProps {
    onClose: () => void;
    onRegenerated: () => void;
}

export function TotpRegenerateRecoveryCodesModal({onClose, onRegenerated}: TotpRegenerateRecoveryCodesModalProps) {
    const [password, setPassword] = useState("");
    const [code, setCode] = useState("");
    const [error, setError] = useState("");
    const [busy, setBusy] = useState(false);
    const [recoveryCodes, setRecoveryCodes] = useState<string[] | null>(null);
    const [copied, setCopied] = useState(false);

    async function regenerate() {
        if (password.length === 0 || code.trim().length !== 6) return;
        setError("");
        setBusy(true);
        const {data, error: apiError} = await authTotpRegenerateRecoveryCodes({
            body: {password, code: code.trim()},
        });
        setBusy(false);
        if (apiError) {
            setError(apiError.message ?? "Could not regenerate recovery codes");
            return;
        }
        setRecoveryCodes(data?.recovery_codes ?? []);
        onRegenerated();
    }

    function copy() {
        navigator.clipboard.writeText((recoveryCodes ?? []).join("\n")).then(() => {
            setCopied(true);
            setTimeout(() => setCopied(false), 2000);
        });
    }

    return (
        <Dialog open onOpenChange={(o) => !o && onClose()}>
            <DialogContent className="sm:max-w-md">
                <DialogHeader>
                    <DialogTitle>Regenerate recovery codes</DialogTitle>
                </DialogHeader>
                {recoveryCodes === null ? (
                    <form
                        onSubmit={(e) => {
                            e.preventDefault();
                            void regenerate();
                        }}
                        className="space-y-4"
                    >
                        <p className="text-xs text-text-muted">
                            Confirm your current password and authenticator code to replace your recovery codes.
                        </p>
                        <Field label="Current password" htmlFor="totp-regenerate-password">
                            <TextField
                                id="totp-regenerate-password"
                                type="password"
                                value={password}
                                onChange={(e) => setPassword(e.target.value)}
                                placeholder="Current password"
                                autoComplete="current-password"
                                autoFocus
                                required
                            />
                        </Field>
                        <Field label="Current verification code">
                            <TextField
                                type="text"
                                inputMode="numeric"
                                value={code}
                                onChange={(e) => setCode(e.target.value)}
                                placeholder="123456"
                                autoComplete="one-time-code"
                                className="text-center font-mono tracking-[0.3em]"
                                required
                            />
                        </Field>
                        {error && <p className="py-1 text-xs text-error">{error}</p>}
                        <div className="flex justify-end gap-2">
                            <button type="button" className={BTN_GHOST} onClick={onClose}>
                                Cancel
                            </button>
                            <button
                                type="submit"
                                className={BTN_PRIMARY}
                                disabled={busy || password.length === 0 || code.trim().length !== 6}
                            >
                                {busy ? "Regenerating…" : "Regenerate codes"}
                            </button>
                        </div>
                    </form>
                ) : (
                    <div className="space-y-4">
                        <p className="rounded border border-warning/30 bg-warning/10 px-3 py-2 text-xs text-warning">
                            These new recovery codes replace all previous recovery codes. Save them in a safe place now
                            — they won&apos;t be shown again.
                        </p>
                        <div className="space-y-1.5">
                            <p className="font-heading text-xs font-bold tracking-widest text-text-muted uppercase">
                                Recovery codes
                            </p>
                            <div className="flex items-start gap-2">
                                <textarea
                                    readOnly
                                    aria-label="Recovery codes"
                                    value={recoveryCodes.join("\n")}
                                    rows={Math.max(recoveryCodes.length, 1)}
                                    onFocus={(e) => e.currentTarget.select()}
                                    className="flex-1 resize-none rounded border border-border bg-surface-high px-3 py-2 font-mono text-xs text-text-primary"
                                />
                                <button className={BTN_GHOST} onClick={copy}>
                                    {copied ? "Copied!" : "Copy all"}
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
