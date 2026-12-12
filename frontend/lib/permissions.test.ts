import {describe, it, expect} from 'vitest'
import {canAccessAlerts, hasPermission, scopedPermissions} from './permissions'

describe('hasPermission', () => {
    it('grants everything with wildcard *', () => {
        expect(hasPermission(['*'], 'server.start')).toBe(true)
        expect(hasPermission(['*'], 'system.settings')).toBe(true)
    })

    it('grants matching namespace with .* wildcard', () => {
        expect(hasPermission(['server.*'], 'server.start')).toBe(true)
        expect(hasPermission(['server.*'], 'server.stop')).toBe(true)
        expect(hasPermission(['server.*'], 'server.console')).toBe(true)
    })

    it('does not grant different namespace with .* wildcard', () => {
        expect(hasPermission(['server.*'], 'system.settings')).toBe(false)
        expect(hasPermission(['system.*'], 'server.start')).toBe(false)
    })

    it('grants exact match', () => {
        expect(hasPermission(['server.start'], 'server.start')).toBe(true)
    })

    it('rejects non-matching exact permission', () => {
        expect(hasPermission(['server.start'], 'server.stop')).toBe(false)
    })

    it('returns false for empty permissions', () => {
        expect(hasPermission([], 'server.start')).toBe(false)
    })

    it('grants when any permission in list matches', () => {
        expect(hasPermission(['server.view', 'server.start'], 'server.start')).toBe(true)
    })

    it('does not treat partial prefix as wildcard', () => {
        expect(hasPermission(['server'], 'server.start')).toBe(false)
    })
})

describe('scopedPermissions', () => {
    it('unions global and server-scoped permissions without duplicates', () => {
        const perms = scopedPermissions(
            ['server.view'],
            {'s1': ['server.restart', 'server.view']},
            's1',
        )
        expect(perms.sort()).toEqual(['server.restart', 'server.view'])
    })

    it('falls back to global only when no server id is given', () => {
        expect(scopedPermissions(['server.view'], {'s1': ['server.restart']}, undefined))
            .toEqual(['server.view'])
    })

    it('returns global only when the server has no scoped permissions', () => {
        expect(scopedPermissions(['server.view'], {}, 's1')).toEqual(['server.view'])
    })

    it('scoped permissions alone surface when no global permissions exist', () => {
        expect(scopedPermissions([], {'s1': ['server.restart']}, 's1'))
            .toEqual(['server.restart'])
    })
})

describe('canAccessAlerts', () => {
    it('uses the explicit alert_access flags when present', () => {
        expect(canAccessAlerts({permissions: [], alert_access: {server_alerts: true, node_alerts: false}})).toBe(true)
        expect(canAccessAlerts({permissions: [], alert_access: {server_alerts: false, node_alerts: true}})).toBe(true)
        expect(canAccessAlerts({permissions: ['system.nodes'], alert_access: {server_alerts: false, node_alerts: false}})).toBe(false)
    })

    it('falls back to legacy permissions when alert_access is absent', () => {
        expect(canAccessAlerts({permissions: ['system.alerts']})).toBe(true)
        expect(canAccessAlerts({permissions: ['system.nodes']})).toBe(true)
        expect(canAccessAlerts({permissions: ['server.view']})).toBe(false)
    })

    it('falls back to scoped server.alerts grants', () => {
        expect(canAccessAlerts({permissions: [], server_permissions: {s1: ['server.alerts']}})).toBe(true)
        expect(canAccessAlerts({permissions: [], network_permissions: {n1: ['server.alerts']}})).toBe(true)
    })

    it('returns false without a user', () => {
        expect(canAccessAlerts(null)).toBe(false)
    })
})
