# Cloning a Server

Cloning copies a server's *configuration* under a new name: display name, description, server
type/loader, Minecraft version, environment variables, mods and plugins, and every other setting the
create form exposes. Node, network, resources and expiry can be overridden at clone time; omissions
inherit from the source.

Disk data is **not** copied unless you ask for it.

## Data copy modes

`POST /api/servers/{id}/clone` accepts an optional `data_copy` block. Omitting it keeps the
configuration-only behaviour; including it starts a background copy of the source's data directory.

| Mode     | Copies                                                                  |
|----------|------------------------------------------------------------------------|
| `all`    | The whole data directory — worlds, logs, backups, plugin data, configs. |
| `config` | Configuration only. Worlds, logs, crash reports and backups excluded.   |
| `custom` | Only what the rsync `include`/`exclude` patterns select.                |

`config` is the upgrade-testing case: plugin and server configuration, `ops.json`, `whitelist.json`
and `server.properties` come across, but the world does not, so the clone generates a fresh one.
The world name is read from the source server's `LEVEL` environment variable (default `world`).

`custom` takes rsync filter rules:

```json
{
  "name": "survival-test",
  "data_copy": {
    "mode": "custom",
    "include": ["world/", "plugins/**"],
    "exclude": ["*.log"]
  }
}
```

If `include` is non-empty it is treated as an allowlist — the agent adds `--include=*/` and
`--exclude=*` around it. Patterns are validated (non-blank, ≤200 characters, ≤50 rules, no `..`
segments) before the new server row is created, so an invalid selection never leaves a stray server
behind.

## Lifecycle

1. The new server row is created immediately and returned with `201 Created`.
2. The copy runs as a background job; `ServerResponse.clone_job` reports `RUNNING`, `COMPLETED` or
   `FAILED` along with `percent` and `bytes_transferred`.
3. The clone cannot be started while the copy is `RUNNING` — `POST /api/servers/{id}/start` answers
   `409 Conflict`. Starting early would have the container generate a fresh world over the copy.
4. Deleting the clone cancels the copy and releases its rsync port.

If a copy fails, `clone_job.status` is `FAILED` and `clone_job.error` says why. Retrying re-runs the
job with the same selection as a new job row:

```
POST /api/servers/{id}/clone-data/retry
```

The endpoint returns `409` while a copy is active and `404` when the server never had a data copy.
rsync skips files already transferred, so a retry after a partial failure is cheap.

## Consistency and permissions

The copy is live: the source keeps running, and a world written while rsync reads it may be
inconsistent. Stop the source first if you need a guaranteed-consistent copy.

`data_copy` additionally requires `server.files` on the source server, because it reads the
source's data directory (`server.create` and `server.view` are needed for every clone).
