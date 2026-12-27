# Node Management

A **node** is any machine running the CraftPanel Agent alongside Docker. The master backend orchestrates all nodes and is the sole source of truth for their state.

## Registration

Node registration is fully agent-initiated over gRPC. There is no UI step to create a node beforehand — the agent registers itself on first startup using a shared bootstrap token configured in master.

1. The operator sets `node_bootstrap_token` in the master config file — a single shared secret used by all agents to register
2. The agent is started with the master gRPC address and the bootstrap token as environment variables (or config file)
3. On first startup the agent calls `RegisterNode` over gRPC, providing the bootstrap token and its metadata (hostname, IPs, total RAM and CPU)
4. Master validates the bootstrap token, creates a node record with status `PENDING`, generates a unique 256-bit node key, and returns it to the agent
5. The agent persists the node key to its local config file (mounted on the host) and uses it for all subsequent connections
6. The node remains `PENDING` — master will refuse its control stream connection until an admin trusts it
7. An admin reviews the new node in the UI and clicks **Trust** — the node moves to `ACTIVE` and is ready for use

On subsequent agent restarts the agent reads its stored node key and calls `IdentifyNode` instead of `RegisterNode`. No bootstrap token is needed after first registration.

!!! note "Security"
A leaked bootstrap token can only produce `PENDING` node records. These are harmless — they have no effect on the system until an admin explicitly trusts them. Rotate the bootstrap token in master
config and restart master if it is compromised.

## Key Rotation

A node key can be rotated from the UI at any time. Master immediately invalidates the old key — the agent will be rejected on its next connection and must re-register using the bootstrap token (clear
the local key file and restart the agent).

## Metrics Collection

The agent collects and streams the following to master continuously, reading from the Linux `/proc` filesystem. No additional monitoring software is required on nodes.

| Metric                                     | Source                    |
|--------------------------------------------|---------------------------|
| CPU utilisation (per-core and aggregate)   | `/proc/stat`              |
| RAM usage (total, used, available)         | `/proc/meminfo`           |
| Network I/O (bytes in/out per interface)   | `/proc/net/dev`           |
| Disk usage (total, used, free)             | Java NIO `FileStore` (root mount) |
| Per-container CPU, RAM, network, block I/O | Docker Stats API          |

Master stores metric snapshots at **1-minute intervals** in PostgreSQL. Historical data is retained for a configurable period (default 30 days).

## Capacity Tracking

Each node has a configured resource envelope (total RAM, CPU millicores). The agent reports the node's raw physical total together with its `SYSTEM_RESERVED_RAM_MB` / `SYSTEM_RESERVED_CPU_MILLICORES` reserve; master withholds that
reserve when checking capacity (`total − reserved`) so that OS and infrastructure daemons always retain guaranteed headroom. Master tracks allocated vs. available capacity and prevents over-provisioning when creating or resizing servers.

## Agent Configuration

The agent is configured entirely through environment variables. The canonical list is
[Environment Variables, Ports & Volumes](../usage/environment-variables.md#agent-container-variables);
the table below mirrors it with extra protocol context.

| Variable                        | Default                       | Description                                                                                                                                                                                                                               |
|---------------------------------|-------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `MASTER_HOST`                   | `localhost`                   | Hostname or IP of the master gRPC server                                                                                                                                                                                                  |
| `MASTER_GRPC_PORT`              | `50051`                       | Port of the master gRPC server                                                                                                                                                                                                            |
| `MASTER_HTTP_PORT`              | `8080`                        | Port of the master HTTP server. Used only during private IP auto-discovery (see below).                                                                                                                                                   |
| `APP_PROFILE`                   | `prod`                        | Runtime profile. Set to `dev` to allow plaintext gRPC (development only).                                                                                                                                                                 |
| `NODE_BOOTSTRAP_TOKEN`          | `changeme`                    | Shared secret used for first-time node registration. Not needed after the node key is persisted.                                                                                                                                          |
| `GRPC_TLS_CERT`                 | *(empty — TLS disabled)*      | Path to the TLS CA certificate used to verify the master. Leave empty to disable TLS.                                                                                                                                                     |
| `GRPC_CA_CERT_FILE`             | `/app/config/grpc-ca.crt`     | Path where the agent caches the CA cert received from master during registration. The agent writes this file on first connect; mount a writable directory so it persists across restarts.                                                 |
| `NODE_KEY_FILE`                 | `/app/config/node.key`        | Path where the agent persists its node key after registration. Mount a writable volume so it survives restarts.                                                                                                                           |
| `NODE_HOSTNAME`                 | *(auto-detected)*             | Hostname reported to master. Overrides `InetAddress.getLocalHost().hostName`. Useful in containerised environments where the auto-detected name is an ephemeral container ID.                                                             |
| `NODE_PRIVATE_IP`               | *(auto-discovered)*           | Private IP reported to master. When not set the agent auto-discovers it (see **Private IP discovery** below). Override when auto-discovery returns the wrong address (e.g. multiple NICs, VPN interfaces, or unusual network topologies). |
| `NODE_PUBLIC_IP`                | *(empty)*                     | Public IP reported to master. When set it takes priority over `PUBLIC_IP_URL` and is used verbatim. Set on hosts behind NAT when `PUBLIC_IP_URL` returns the wrong address or to avoid the external lookup.                                    |
| `PULL_MAX_IMAGE_AGE_HOURS`      | `24`                          | Maximum age in hours of a locally-cached Docker image before the agent forces a pull. Prevents serving stale server/proxy images.                                                                                                         |
| `PUBLIC_IP_URL`                 | *(empty)*                     | URL to fetch the node's public IP (e.g. `https://api.ipify.org`). Used only when `NODE_PUBLIC_IP` is unset. When both are empty, the private IP is used as the public IP.                                                                  |
| `DOCKER_SOCKET`                 | `unix:///var/run/docker.sock` | Docker socket path.                                                                                                                                                                                                                       |
| `DATA_PATH`                     | `/data`                       | Container-internal path the agent uses for file access (file browser, backups, migrations).                                                                                                                                               |
| `HOST_DATA_PATH`                | *(value of `DATA_PATH`)*      | Host path Docker uses as the bind-mount source when creating server containers. Must match the node's **Data Path** field in the UI. Defaults to `DATA_PATH`.                                                                             |
| `SERVERS_BY_NAME_PATH`          | `$DATA_PATH/servers-by-name`  | Root of the human-readable `servers-by-name/<name>` symlink overlay.                                                                                                                                                                      |
| `BACKUPS_BY_SERVER_PATH`        | `$DATA_PATH/backups-by-server` | Root of the `backups-by-server/<name>/<timestamp>.tar.gz` symlink overlay.                                                                                                                                                               |
| `CRAFTPANEL_NETWORK`            | `craftpanel`                  | Name of the Docker bridge network shared by the agent, mc-router, and rsync utility containers. Game server containers are **not** on it. The network must exist before the agent starts. See [Docker Network](../networking/index.md#docker-networks). |
| `CRAFTPANEL_CONTAINER_PREFIX`   | `craftpanel`                  | Prefix applied to all container names created by this agent (e.g. `craftpanel-<server-id>`). Change only when running multiple isolated CraftPanel stacks on the same Docker daemon.                                                      |
| `MCROUTER_IMAGE`                | `itzg/mc-router:latest`       | Fallback mc-router image. The master DB setting `image_mc_router` is authoritative; this env var is used only when the pushed value is blank (old master / air-gapped pinned digest).                                                     |
| `MCROUTER_UPDATE_ON_START`      | `true`                        | Pull the mc-router image on every agent startup. Set to `false` to skip the pull and use the locally cached image.                                                                                                                        |
| `MCROUTER_CONTAINER_NAME`       | `craftpanel-mc-router`        | Overrides the mc-router container name.                                                                                                                                                                                                   |
| `MCROUTER_ENABLED`              | `true`                        | When `false`, the agent never provisions, attaches, detaches, or metrics-queries mc-router.                                                                                                                                               |
| `MCROUTER_LOG_LEVEL`            | `warn`                        | mc-router's `LOG_LEVEL` (`debug`, `info`, `warn`, `error`). Defaults to `warn` to suppress the router's per-connection info chatter; set to `info` or `debug` to troubleshoot routing.                                                    |
| `TRAEFIK_IMAGE`                 | `traefik:v3`                  | Fallback managed Traefik image. Master's `image_traefik` setting is authoritative.                                                                                                                                                         |
| `TRAEFIK_UPDATE_ON_START`       | `true`                        | Pull the Traefik image on every agent startup. Set `false` to use the locally cached image.                                                                                                                                                 |
| `TRAEFIK_CONTAINER_NAME`        | `craftpanel-traefik`          | Overrides the managed Traefik container name.                                                                                                                                                                                               |
| `TRAEFIK_ENABLED`               | `true`                        | When `false`, the agent never provisions, attaches, detaches, or reports Traefik.                                                                                                                                                           |
| `TRAEFIK_LOG_LEVEL`             | `warn`                        | Traefik log level (`debug`, `info`, `warn`, `error`).                                                                                                                                                                                      |
| `TRAEFIK_HTTP_PORT`             | `19132`                       | Host TCP port for plain-HTTP NetherNet signalling. Reserved from the extra-port allocator and drift-detected.                                                                                                                             |
| `SYSTEM_RESERVED_RAM_MB`        | `0`                           | Megabytes of RAM the agent will not offer to servers. Reported to master alongside the node's physical total and withheld from allocatable capacity (`total − reserved`). On a co-located node running master + PostgreSQL, `1024`–`2048` is typical. |
| `SYSTEM_RESERVED_CPU_MILLICORES` | `0`                          | CPU millicores the agent will not offer to servers (1000 millicores per core). Reported to master alongside the node's total and withheld from allocatable capacity (`total − reserved`).                                                     |

!!! note "Removed tuning variables"
    `METRICS_POLL_INTERVAL_SECONDS`, `METRICS_COLLECTION_CONCURRENCY` and
    `AGENT_RECONCILE_INTERVAL_SECONDS` no longer exist. Metrics cadence, collection concurrency, and
    the reconcile-sweep interval are install-wide **System Settings** (`metrics_poll_interval_seconds`,
    `metrics_collection_concurrency`, `agent_reconcile_interval_seconds`) that master pushes to every
    agent on connect and live when changed. The crash-restart budget
    (`restart_max_attempts`/`restart_window_seconds`), the JVM heap poll interval
    (`jvm_metrics_poll_interval_seconds`) and the data-directory sizing intervals
    (`disk_usage_running_interval_seconds`/`disk_usage_stopped_interval_seconds`) travel the same
    way. See [System Settings](../data-model/system-settings.md).

### Private IP discovery

The agent reports its private IP to master so server containers on different nodes can reach each other (e.g. during migration via rsync). When `NODE_PRIVATE_IP` is not set, the agent resolves it
automatically using the following fallback chain:

1. **Ask master** — `GET http://<MASTER_HOST>:<MASTER_HTTP_PORT>/api/nodes/my-ip`. Master returns the source IP of the incoming HTTP request. This works correctly in most Docker and VM setups where
   the agent's outbound IP is its private IP on the relevant network.
2. **Local hostname lookup** — `InetAddress.getLocalHost().hostAddress`. Least reliable; may return `127.0.0.1` or a non-routable address on some systems.

Set `NODE_PRIVATE_IP` explicitly when auto-discovery returns the wrong address — for example, on hosts with multiple NICs, VPN tunnels, or Kubernetes pod networks where the outbound IP seen by master
differs from the IP other agents should use to reach this node.

### Public IP discovery

The agent reports its public IP to master for DNS records pointing at exposed servers. It is resolved in this order:

1. **`NODE_PUBLIC_IP`** — used verbatim when set.
2. **`PUBLIC_IP_URL`** — the agent fetches the URL and trims the response (e.g. `https://api.ipify.org`).
3. **Private IP** — when neither is configured, the private IP is reported as the public IP.

Set `NODE_PUBLIC_IP` on hosts behind NAT where the external lookup returns the wrong address, or to avoid the outbound request entirely.

### Data path alignment

The agent uses two separate path env vars because the agent runs inside a container but must also tell the Docker daemon (on the host) where to bind-mount server data:

| Env var          | Purpose                                                                                                                |
|------------------|------------------------------------------------------------------------------------------------------------------------|
| `DATA_PATH`      | Path **inside the agent container** — used for file browser, backups, migrations                                       |
| `HOST_DATA_PATH` | Path **on the host** — passed to Docker as bind-mount source when creating server containers. Defaults to `DATA_PATH`. |

Server data lives at `{HOST_DATA_PATH}/servers/{server-id}` on the host. When master creates a Minecraft container it bind-mounts this exact path into the Minecraft container at `/data`. The agent
reads and writes files via `DATA_PATH`.

In a standard setup where the same absolute path is used on both the host and inside the agent container, set both to the same value (or just set `DATA_PATH`). When paths differ — e.g. host has
`/mnt/data` mounted at `/srv/craftpanel` inside the agent — set `DATA_PATH=/srv/craftpanel` and `HOST_DATA_PATH=/mnt/data`.

Three values must stay in sync:

| Where                        | Value                                             |
|------------------------------|---------------------------------------------------|
| `HOST_DATA_PATH` env var     | Host path for Docker bind-mounts                  |
| Node record in CraftPanel UI | **Data Path** field (editable after registration) |
| Host filesystem              | The directory must exist before the agent starts  |

The data directory must be a **bind-mount** in the agent's Docker compose, not a named volume — Docker containers created by the agent reference the raw host path, so it must be reachable from the
host Docker daemon at the same path:

```yaml
volumes:
  - /srv/craftpanel:/srv/craftpanel   # same path on both sides
```

The directory must exist before the agent starts; the agent does not create it.

### mc-router provisioning

On startup the agent automatically provisions a single `craftpanel-mc-router` container on the local Docker daemon, running with `IN_DOCKER=true`, `DYNAMIC_PROXY_PROTOCOL=true` and `LOG_LEVEL=warn` (configurable via `MCROUTER_LOG_LEVEL`) so it discovers backends from the Docker event stream.
This container routes incoming Minecraft TCP connections to the correct game server container using Docker label-based hostname matching (label `mc-router.host=<hostname>`, plus `mc-router.port` and
`mc-router.network`).

The mc-router container is attached to the `craftpanel` network (controlled by `CRAFTPANEL_NETWORK`) as its home, and to every server network bridge/overlay on the node so it can reach game
server containers by their container name. On startup, and after any recreate, the agent re-attaches it to every server network present locally.
See [Docker Network](../networking/index.md#docker-networks).

The image is pulled whenever the container is created or recreated: with `MCROUTER_UPDATE_ON_START=true` (default) the configured image is pulled first; with `false` it is pulled only when it is
absent locally. Set `false` in environments where image pulls are restricted or where a pinned digest is baked into `MCROUTER_IMAGE`. The mc-router image is configured install-wide in
**Settings → Container Images** (`image_mc_router`); it is pushed to agents live, with `MCROUTER_IMAGE` as a per-node fallback.

The agent reconciles the running container against its configured image reference and env on every check. If the container was built from a **different image reference** (e.g. `image_mc_router`
changed to another tag), or is missing `IN_DOCKER=true` / `DYNAMIC_PROXY_PROTOCOL=true` / the configured `MCROUTER_LOG_LEVEL`, or the docker.sock group membership, it is removed and recreated. A
container that is absent or down is always recreated (picking up the current image). A healthy running container is otherwise left as-is.

### mc-router image updates (planned downtime)

A newer image under the **same tag** (a normal registry update) never restarts a running router. Each agent pre-pulls its managed server and mc-router images on the
`image_refresh_interval_seconds` cadence (default 24 h; `0` disables). When the router's running image id differs from the freshly pulled tag, the node page shows a **Router update available**
badge. Apply it at a chosen time with the **Recreate proxy** button — this briefly disconnects proxied players.

!!! warning "`docker system prune -a` drops pre-pulled images"
    Docker has no way to pin an image that no container references, so `docker system prune -a` removes stopped containers and then unused images — including a freshly pre-pulled update. This is
    cosmetic: the image is re-pulled when the update is applied, and the badge may lag until the next refresh interval. Prefer `docker system prune` (no `-a`), which only removes dangling images.

Server containers behave the same way: a pre-pulled newer image is applied only at the next server **start/restart** — a running server is never restarted for an image update. The server/proxy/PicoLimbo
images are also install-wide settings (`image_minecraft`, `image_proxy`, `image_picolimbo`) — see [System Settings](../data-model/system-settings.md).

### mc-router health and recovery

mc-router provisioning runs in a background supervisor loop — agent startup is not blocked if mc-router is unavailable. If the provisioning fails (e.g. image pull error, Docker daemon transient fault), the agent retries with exponential backoff (starting at 5 seconds, capping at 120 seconds). The node's `health` field reflects the current mc-router state:

| mc-router state | Node health  | Effect                                                              |
|-----------------|--------------|---------------------------------------------------------------------|
| Running         | `HEALTHY`    | Player connections routed normally                                  |
| Down / starting | `DEGRADED`   | New player connections fail; existing server containers unaffected  |

When mc-router recovers the agent reports `router_running = true` on the next metrics poll and master updates `health` to `HEALTHY`.

Starting an **exposed** server (one with a public subdomain or custom hostname) additionally blocks on this reconciliation first, so its `mc-router.host` label routes the moment the container is up rather than waiting for the next supervisor tick. Unexposed servers never touch mc-router.

### Traefik provisioning (Bedrock/NetherNet signalling)

Alongside mc-router the agent manages a single per-host `craftpanel-traefik` container on plain HTTP `TRAEFIK_HTTP_PORT` (default `19132`). It discovers server routes through Docker labels
(`traefik.enable=true` plus router/service labels) generated for any server with **Enable Bedrock** and a signalling port. It mounts `/var/run/docker.sock` read-only, joins the infra network and
every server network, and follows the same update/drift/recreate rules as mc-router (`image_traefik`, same-tag pre-pull, **Recreate Traefik** on the node page).

## Colocation with Master

The master backend, PostgreSQL, and frontend may share hardware with a node agent. In this configuration the master node also hosts server containers alongside the management stack. Resource allocated
to server containers is tracked and subtracted from the node's available capacity the same as any other node.
