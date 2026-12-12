# Notifications

Alert delivery is split into two independent transports that share one dispatcher:

- **Web Push** — per-user browser/device subscriptions, delivered even when the panel is closed.
- **Network channels** — per-network outbound webhooks (generic, Discord, Slack, Gotify, ntfy).

The dispatcher consumes `AlertFiredEvent`s from the agent event bus, resolves the alert's routing
context, and fans out to both. It never performs network I/O on the event-bus collector; a bounded
worker pool owns delivery so a slow provider cannot backpressure the gRPC streams.

## Delivery gates

| Alert scope | Web Push recipients | Webhook channels |
|-------------|---------------------|------------------|
| `SERVER` | Users with `server.alerts` on the server's scope | The server's network channels |
| `NODE` | Users with global `node.alerts` | Channels with `include_node_alerts = true` in networks that host a server on the node |
| `GLOBAL` | None (unused today) | None |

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

A channel belongs to exactly one network.

| Column               | Type          | Description                                                        |
|----------------------|---------------|--------------------------------------------------------------------|
| `id`                 | UUID          | Primary key                                                        |
| `network_id`         | UUID          | FK → `server_networks`, CASCADE                                    |
| `type`               | VARCHAR(32)   | `GENERIC`, `DISCORD`, `SLACK`, `GOTIFY`, `NTFY`                    |
| `name`               | VARCHAR(100)  | Unique per network                                                 |
| `url`                | VARCHAR(1024) | Target URL (for Discord/Slack, only the origin is stored in clear) |
| `secret_encrypted`   | TEXT          | AES-GCM ciphertext (`enc:v1:`): webhook URL, app token, HMAC key   |
| `config`             | TEXT          | JSON `{topic?, priority?}`                                         |
| `enabled`            | BOOLEAN       |                                                                    |
| `include_node_alerts`| BOOLEAN       | Opt in to node-scoped alerts (default false)                       |
| `last_error`         | TEXT          | Most recent delivery error                                         |
| `last_success_at`    | TIMESTAMPTZ   |                                                                    |
| `created_at`         | TIMESTAMPTZ   |                                                                    |
| `updated_at`         | TIMESTAMPTZ   |                                                                    |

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
in configuration/environment, not the database. Self-hosted targets on a LAN are allowed; the
`network.configure` permission is the trust boundary for outbound URLs.
