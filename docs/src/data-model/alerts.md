# Alerts

## Enums

### `alert_scope`

| Value    | Meaning                                             |
|----------|-----------------------------------------------------|
| `NODE`   | Threshold applies to a node-level metric            |
| `SERVER` | Threshold applies to a server-level metric or state |

---

## `alert_thresholds`

Defines a condition that master monitors. When the condition is met, an `alert_events` record is created and a notification is surfaced in the UI. Firings and resolutions are also delivered to Web Push subscriptions and to the notification channels attached to the threshold — see [Notifications](notifications.md).

| Column            | Type               | Description                                                                           |
|-------------------|--------------------|---------------------------------------------------------------------------------------|
| `id`              | UUID               | Primary key                                                                           |
| `scope_type`      | VARCHAR(6)          | `NODE` or `SERVER`                                                                                     |
| `scope_id`        | UUID               | ID of the node or server this threshold applies to                                    |
| `metric`          | VARCHAR(64)        | Metric identifier, e.g. `ram_percent`, `cpu_percent`, `disk_percent`, `server_health` |
| `threshold_value` | NUMERIC            | Numeric trigger value; `NULL` for state-based alerts                                  |
| `threshold_state` | VARCHAR(32)        | State string trigger, e.g. `UNHEALTHY`; `NULL` for numeric alerts                     |
| `created_at`      | TIMESTAMPTZ        |                                                                                       |

!!! note
Exactly one of `threshold_value` or `threshold_state` should be non-null for a given row. Numeric thresholds fire when the metric exceeds the value (e.g. `ram_percent > 90`). State thresholds fire
when the metric equals the specified state string. `server_health` is compared against the agent-reported server status (`STOPPED`, `STARTING`, `HEALTHY`, `STOPPING`, `UNHEALTHY`,
`CRASH_LOOPED`); a `server_health = CRASH_LOOPED` threshold on a server is the crash-loop alert, and it resolves as soon as the server reports any other status. Status thresholds are
opt-in — no threshold rows are created automatically. Editing a threshold's metric or trigger resolves any open
event for that threshold before the new condition is evaluated.

---

## `alert_events`

A log of fired alert conditions. An event is created when a threshold is crossed and resolved when the metric returns to a normal range.

| Column         | Type        | Description                                               |
|----------------|-------------|-----------------------------------------------------------|
| `id`           | UUID        | Primary key                                               |
| `threshold_id` | UUID        | FK → `alert_thresholds`, CASCADE DELETE                   |
| `fired_at`     | TIMESTAMPTZ | When the threshold was first crossed                      |
| `resolved_at`  | TIMESTAMPTZ | `NULL` if the condition is still active                   |
| `message`      | TEXT        | Human-readable description, e.g. `Node node1: RAM at 94%` |

## `alert_threshold_channels`

A direct many-to-many link naming exactly the notification channels a threshold delivers to. Creating
or replacing the links is done with `PATCH /alerts/thresholds/{id}/channels`; every attached channel
must be enabled and its ownership scopes must cover the threshold's scope.

| Column         | Type | Description                           |
|----------------|------|---------------------------------------|
| `threshold_id` | UUID | FK → `alert_thresholds`, CASCADE      |
| `channel_id`   | UUID | FK → `notification_channels`, CASCADE |

## Permissions

`server.alerts` governs server-scoped thresholds/events and delivery; it is scopeable via group assignments (GLOBAL = all servers, NETWORK = servers in one network, SERVER = one server). `node.alerts` governs node-scoped thresholds/events and delivery and is global-only. `system.nodes` is node management and does not grant alert access. The API returns only rows the caller may manage.

Creating and managing notification channels themselves requires `server.notifications` (scopeable) or
`node.notifications` (global-only) — `server.alerts` alone can attach a compatible existing channel to
a threshold but cannot create or edit one.
