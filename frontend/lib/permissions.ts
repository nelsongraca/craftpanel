export function hasPermission(permissions: string[], node: string): boolean {
    return permissions.some((p) => {
        if (p === "*") return true;
        if (p.endsWith(".*")) return node.startsWith(p.slice(0, -1));
        return p === node;
    });
}

export interface AlertAccessUser {
    permissions: string[];
    server_permissions?: Record<string, string[]>;
    network_permissions?: Record<string, string[]>;
    alert_access?: {server_alerts: boolean; node_alerts: boolean};
}

/**
 * Whether the user has any alert access at all (`server.alerts` scoped somewhere, or `node.alerts`).
 * Master computes this explicitly in `/me`; the permission-map fallback only covers a rolling
 * upgrade against an older master that still uses `system.alerts` / `system.nodes`.
 */
export function canAccessAlerts(user: AlertAccessUser | null | undefined): boolean {
    if (!user) return false;
    if (user.alert_access) return user.alert_access.server_alerts || user.alert_access.node_alerts;
    return hasPermission(user.permissions, "system.alerts") ||
        hasPermission(user.permissions, "system.nodes") ||
        Object.values(user.server_permissions ?? {}).some((perms) => hasPermission(perms, "server.alerts")) ||
        Object.values(user.network_permissions ?? {}).some((perms) => hasPermission(perms, "server.alerts"));
}

/**
 * Effective permissions for a resource (`serverId` or `networkId`): the caller's globals plus any
 * permissions scoped to that resource, de-duplicated. With no resource id, the globals alone.
 */
export function scopedPermissions(
    globalPermissions: string[],
    scopedPermissions: Record<string, string[]>,
    resourceId: string | undefined
): string[] {
    if (!resourceId) return globalPermissions;
    const scoped = scopedPermissions[resourceId] ?? [];
    return Array.from(new Set([...globalPermissions, ...scoped]));
}
