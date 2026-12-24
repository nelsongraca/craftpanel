"use client";

/** Renders backend-forwarding warnings carried in a proxy save result. */
export function ForwardingWarnings({result}: {result: unknown}) {
    const warnings = (result as {forwarding_warnings?: string[]} | undefined)?.forwarding_warnings ?? [];
    if (warnings.length === 0) return null;
    return (
        <div className="space-y-1 rounded border border-warning/30 bg-warning/10 px-3 py-2 text-xs text-warning">
            {warnings.map((w, i) => (
                <p key={i}>{w}</p>
            ))}
        </div>
    );
}
