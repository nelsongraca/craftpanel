# Monitoring & Alerts

Base path: `/api/alerts`

| Method | Path                               | Permission                                | Description                                  |
|--------|------------------------------------|-------------------------------------------|----------------------------------------------|
| GET    | `/alerts/thresholds`               | `server.alerts` (scoped) or `node.alerts` | List alert thresholds visible to the caller   |
| POST   | `/alerts/thresholds`               | `server.alerts` (scoped) or `node.alerts` | Create an alert threshold                     |
| PATCH  | `/alerts/thresholds/{id}`          | `server.alerts` (scoped) or `node.alerts` | Update a threshold's metric, trigger, and optionally channels |
| PATCH  | `/alerts/thresholds/{id}/channels` | `server.alerts` (scoped) or `node.alerts` | Replace the threshold's notification channels |
| DELETE | `/alerts/thresholds/{id}`          | `server.alerts` (scoped) or `node.alerts` | Delete a threshold                            |
| GET    | `/alerts/events`                   | `server.alerts` (scoped) or `node.alerts` | List visible alert events                     |
| GET    | `/alerts/scopes`                   | `server.alerts` (scoped) or `node.alerts` | List nodes/servers the caller can configure   |

Notification channels live under `/api/notification-channels` and require `server.notifications`
(scopeable) or `node.notifications` (global-only); `server.alerts` / `node.alerts` is enough to attach
a compatible channel.

| Method | Path                                     | Permission                                   | Description                                  |
|--------|------------------------------------------|----------------------------------------------|----------------------------------------------|
| GET    | `/notification-channels`                 | `server.notifications` or `node.notifications` | List channels the caller can manage        |
| POST   | `/notification-channels`                 | same                                         | Create a channel with one or more scopes     |
| PATCH  | `/notification-channels/{id}`            | same, for **every** scope the channel owns   | Update a channel                             |
| DELETE | `/notification-channels/{id}`            | same, for **every** scope the channel owns   | Delete a channel                             |
| POST   | `/notification-channels/{id}/test`       | same, for **every** scope the channel owns   | Send a test notification                     |
| GET    | `/notification-channels/scopes`          | `server.notifications` or `node.notifications` | List scopes the caller may create channels for |
| GET    | `/notification-channels/attachable`      | `server.alerts` (SERVER) or `node.alerts` (NODE) | List channels attachable to a threshold scope |

`server.alerts` is scopeable: a GLOBAL group assignment covers every server, a NETWORK assignment covers that network's servers, and a SERVER assignment covers one server. `node.alerts` is global-only. `system.nodes` governs node management and does not grant alert access.

Node and server metrics are available via their respective endpoints — see [Nodes](nodes.md#get-nodesidmetrics) and [Servers](servers.md#get-serversidmetrics).

---

## `GET /alerts/thresholds`

**Response `200`:**

```json
{
  "thresholds": [
    {
      "id": "<uuid>",
      "scope_type": "NODE",
      "scope_id": "<node-uuid>",
      "scope_name": "node-1",
      "can_manage": true,
      "metric": "ram_percent",
      "threshold_value": 90,
      "threshold_state": null,
      "created_at": "2026-05-04T10:00:00Z",
      "channels": [{"id": "<channel-uuid>", "name": "Ops", "type": "DISCORD"}]
    },
    {
      "id": "<uuid>",
      "scope_type": "SERVER",
      "scope_id": "<server-uuid>",
      "scope_name": "Survival",
      "can_manage": true,
      "metric": "server_health",
      "threshold_value": null,
      "threshold_state": "UNHEALTHY",
      "created_at": "2026-05-04T10:00:00Z",
      "channels": []
    }
  ]
}
```

---

## `POST /alerts/thresholds`

Exactly one of `threshold_value` or `threshold_state` must be provided.

**Request — numeric threshold:**

```json
{
  "scope_type": "NODE",
  "scope_id": "<node-uuid>",
  "metric": "ram_percent",
  "threshold_value": 90,
  "channel_ids": ["<channel-uuid>"]
}
```

Fires when the metric exceeds the value. `channel_ids` is optional; each channel must be enabled and
its ownership scopes must cover the threshold scope.

**Request — state-based threshold:**

```json
{
  "scope_type": "SERVER",
  "scope_id": "<server-uuid>",
  "metric": "server_health",
  "threshold_state": "UNHEALTHY"
}
```

Fires when the metric equals the specified state string.

**Response `201`:** threshold object.

**Errors:** `422` if both or neither of `threshold_value` and `threshold_state` are provided; `403` if the caller lacks alert access to the target scope.

---

## `PATCH /alerts/thresholds/{id}`

Updates the threshold's metric and trigger, and optionally its attached channels. The threshold's
scope/target is immutable; delete and recreate it to move it to another node or server.

```json
{
  "metric": "ram_percent",
  "threshold_value": 90,
  "channel_ids": ["<channel-uuid>"]
}
```

Exactly one of `threshold_value` or `threshold_state` must be provided. Switching between numeric and
state triggers is allowed. Omit `channel_ids` (or send `null`) to leave attached channels unchanged;
send `[]` to detach all. If the metric or trigger changes, any open event for the threshold is
resolved.

**Response `200`:** the updated threshold, including `channels`.

---

## `PATCH /alerts/thresholds/{id}/channels`

Replaces the full set of channels attached to a threshold.

```json
{"channel_ids": ["<channel-uuid>"]}
```

An empty list detaches every channel. **Response `200`:** the updated threshold, including `channels`.

---

## `DELETE /alerts/thresholds/{id}`

Also deletes all `alert_events` associated with this threshold.

**Response `204`.**

---

## `GET /alerts/events`

**Query parameters:**

| Param         | Required | Description                                                |
|---------------|----------|------------------------------------------------------------|
| `scope_type`  | No       | Filter by `NODE` or `SERVER`                               |
| `scope_id`    | No       | Filter to a specific node or server UUID                   |
| `active_only` | No       | `true` to return only unresolved events (no `resolved_at`) |

**Response `200`:**

```json
{
  "events": [
    {
      "id": "<uuid>",
      "threshold_id": "<uuid>",
      "message": "Node node-1: RAM at 94%",
      "fired_at": "2026-05-04T10:00:00Z",
      "resolved_at": null
    },
    {
      "id": "<uuid>",
      "threshold_id": "<uuid>",
      "message": "Server Survival: status UNHEALTHY",
      "fired_at": "2026-05-03T22:00:00Z",
      "resolved_at": "2026-05-03T22:04:15Z"
    }
  ]
}
```
