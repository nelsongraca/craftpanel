# Notifications

Alert delivery is split into two independent transports that share one dispatcher:

- **Web Push** — per-user browser/device subscriptions, delivered even when the panel is closed.
- **Notification channels** — global outbound webhooks (generic, Discord, Slack, Gotify, ntfy) attached
  directly to alert thresholds.

The dispatcher consumes `AlertFiredEvent`s from the agent event bus, resolves the alert's routing
context, and fans out to both. It never performs network I/O on the event-bus collector; a bounded
worker pool owns delivery so a slow provider cannot backpressure the gRPC streams.

## Delivery gates

| Alert scope | Web Push recipients | Webhook channels |
|-------------|---------------------|------------------|
| `SERVER` | Users with `server.alerts` on the server's scope | Channels attached to that threshold |
| `NODE` | Users with global `node.alerts` | Channels attached to that threshold |
| `GLOBAL` | None (unused today) | None |

Routing is a direct many-to-many link: `alert_threshold_channels` names exactly the channels a
threshold notifies. Ownership scopes (`notification_channel_scopes`) only decide which thresholds a
channel may be attached to and who may manage it — they are not consulted during delivery.

Server admins deliberately do not receive node alerts. The Alerts page and threshold/event API use
the same gates: scoped `server.alerts` for server rows and global `node.alerts` for node rows.
`system.nodes` governs node management, not alert delivery.

## `push_subscriptions`

| Column          | Type        | Description                                                        |
|-----------------|-------------|--------------------------------------------------------------------|
| `id`            | UUID        | Primary key                                                        |
| `user_id`       | UUID        | FK → `users`, CASCADE                                              |
| `endpoint`      | VARCHAR(1024) | Push service endpoint; unique across the installation            |
| `p256dh`        | VARCHAR(255) | Subscription public key                                           |
| `auth`          | VARCHAR(255) | Subscription auth secret                                          |
| `user_agent`    | VARCHAR(512) | Device label shown in the Account page                            |
| `created_at`    | TIMESTAMPTZ |                                                                    |
| `last_seen_at`  | TIMESTAMPTZ | Refreshed on every re-registration                                 |
| `failure_count` | INT         | Incremented on delivery failure, reset on success                  |

Endpoints returning `404`/`410` are deleted automatically.

### VAPID keys

Stored in `system_settings`:

- `webpush_vapid_public` — plain URL-safe base64 (65-byte uncompressed P-256 point).
- `webpush_vapid_private` — encrypted at rest with `SecretCipher` (`enc:v1:` marker).

When no keys are configured, master generates a pair on first boot. `PUSH_VAPID_PUBLIC_KEY` /
`PUSH_VAPID_PRIVATE_KEY` override the stored pair; `PUSH_VAPID_SUBJECT` sets the VAPID `sub` claim
(default `mailto:admin@craftpanel.local`). Changing the keypair clears every subscription, because a
subscription is bound to the `applicationServerKey` it was created with.

## `notification_channels`

Channels are global rows managed from the Alerts page. Ownership is expressed separately in
`notification_channel_scopes`, and attachment in `alert_threshold_channels`.

| Column               | Type          | Description                                                        |
|----------------------|---------------|--------------------------------------------------------------------|
| `id`                 | UUID          | Primary key                                                        |
| `type`               | VARCHAR(32)   | `GENERIC`, `DISCORD`, `SLACK`, `GOTIFY`, `NTFY`                    |
| `name`               | VARCHAR(100)  | Unique across the installation (enforced in the service)           |
| `url`                | VARCHAR(1024) | Target URL (for Discord/Slack, only the origin is stored in clear) |
| `secret_encrypted`   | TEXT          | AES-GCM ciphertext (`enc:v1:`): webhook URL, app token, HMAC key   |
| `config`             | TEXT          | JSON `{topic?, priority?}`                                         |
| `enabled`            | BOOLEAN       | Disabled channels are not offered to thresholds                    |
| `last_error`         | TEXT          | Most recent delivery error                                         |
| `last_success_at`    | TIMESTAMPTZ   |                                                                    |
| `created_at`         | TIMESTAMPTZ   |                                                                    |
| `updated_at`         | TIMESTAMPTZ   |                                                                    |

## `notification_channel_scopes`

A channel may own several scopes. A threshold can attach the channel when **any** scope covers the
threshold; a user may manage the channel only when they hold `server.notifications` /
`node.notifications` for **every** scope it has.

| Column       | Type        | Description                                                     |
|--------------|-------------|-----------------------------------------------------------------|
| `id`         | UUID        | Primary key                                                     |
| `channel_id` | UUID        | FK → `notification_channels`, CASCADE                           |
| `scope_type` | VARCHAR(16) | `ALL_SERVERS`, `NETWORK`, `SERVER`, `ALL_NODES`, `NODE`         |
| `scope_id`   | UUID        | Network, server or node ID; `NULL` for `ALL_*`                  |

Redundant combinations are rejected: `ALL_SERVERS` cannot be combined with a network or server
scope, and `ALL_NODES` cannot be combined with a node scope.

## `alert_threshold_channels`

Direct link table. Delivery uses only the rows linked to the firing threshold.

| Column         | Type | Description                                  |
|----------------|------|----------------------------------------------|
| `threshold_id` | UUID | FK → `alert_thresholds`, CASCADE             |
| `channel_id`   | UUID | FK → `notification_channels`, CASCADE        |

## Permissions

`server.notifications` is scopeable (GLOBAL / NETWORK / SERVER) and gates creating, editing,
deleting and testing server-scoped channels; it is seeded into Server Admin. `node.notifications` is
global-only and is granted only through `*` (Super Admin). `server.alerts` / `node.alerts` gate
attaching a compatible channel to a threshold.

### Provider payloads

- **Generic** — versioned JSON `{version, event, alert, network, timestamp}`; optional
  `X-CraftPanel-Signature: sha256=<hex>` HMAC when a secret is set.
- **Discord** — incoming-webhook embed with a red/green colour for fire/resolve.
- **Slack** — incoming-webhook `text` with an emoji prefix.
- **Gotify** — `POST {url}/message` with `X-Gotify-Key`.
- **ntfy** — `POST {url}/{topic}` with `Title`, `Priority`, `Tags`, and optional bearer token.

All deliveries retry transient failures (timeouts, `429`, `5xx`) up to three attempts, honouring a
bounded `Retry-After`. `429`/`5xx` retry; other `4xx` do not.

## Security

Channel credentials are encrypted at rest with the existing `SecretCipher`. They are never returned
by the API — responses carry `has_secret`. Deployment secrets (database, JWT, bootstrap token) remain
in configuration/environment, not the database. Self-hosted targets on a LAN are allowed;
`server.notifications` / `node.notifications` is the trust boundary for outbound URLs.
