# Networking & Player Ingress

## Two-Network Model

Each node operates two categories of Docker networks:

| Network               | Name                       | Created by                        | Purpose                                                                                   |
|-----------------------|----------------------------|-----------------------------------|-------------------------------------------------------------------------------------------|
| Infra network         | `craftpanel`               | Operator (pre-created)            | Connects the agent, mc-router, and rsync utility containers                               |
| Server Network bridge | `craftpanel-net-<uuid>`    | Agent (bridge) / Master (overlay) | Per-Server-Network isolation; containers in the same network reach each other by hostname |
| Standalone server     | `craftpanel-server-<uuid>` | Agent (bridge)                    | Isolates standalone servers (no assigned network)                                         |

### Who creates what

| Actor | Creates |
|---|---|
| Operator | `craftpanel` infra network — must exist before the agent starts |
| Master | `craftpanel-net-<uuid>` overlay networks when `DOCKER_ENDPOINT` is configured (Swarm mode) |
| Agent | `craftpanel-net-<uuid>` bridge networks on the local node; `craftpanel-server-<uuid>` bridges for standalone servers |

## mc-router

Each node runs one instance of [`itzg/mc-router`](https://github.com/itzg/mc-router). It listens on port **25565** and routes incoming Minecraft connections by hostname, reading its routing table from
**Docker container labels**. Master sets the appropriate labels when creating or updating containers — no direct API communication between master and mc-router is required.

The mc-router container is named **`craftpanel-mc-router`** (override via `MCROUTER_CONTAINER_NAME`). It is host-global — one router serves every server on the node, and co-located agents
share it. Docker container names are scoped to a single daemon, so the same name on different nodes is not a collision.

Game traffic flows directly from players to mc-router to containers. It never passes through the master backend.

mc-router is attached to the `craftpanel` infra network **and** to every server network bridge/overlay on the node. This allows it to reach game containers across all networks while players only need to connect on port 25565.

### Lifecycle management

The **agent** provisions and manages the mc-router container automatically — no manual setup is required on the node. In a background supervisor loop (and, for exposed servers, synchronously before a
start) the agent:

1. Recreates the container when its image **reference** drifts (e.g. the install-wide `image_mc_router` setting changed) or when it is missing the required env flags / configured log level / docker.sock
   group, and always recreates it when it is absent or down
2. Otherwise leaves a healthy running container in place — a newer image under the **same tag** never restarts it. The node page reports an "update available" badge and offers an explicit **Recreate
   proxy** action for planned downtime
3. Attaches mc-router to every server network bridge/overlay that exists locally — and re-attaches after a recreate, which otherwise loses all per-server attachments

The image is pulled whenever the container is created or recreated. `MCROUTER_UPDATE_ON_START=false` skips the pull unless the image is absent locally — useful when the image is pinned to a specific
digest or when image pulls are restricted. See [Agent Configuration](../nodes/index.md#agent-configuration) for the full list of env vars.

## Traefik (NetherNet signalling)

NetherNet replaced RakNet for Bedrock clients: joining now starts with an HTTP(S) **signalling** request over TCP, followed by WebRTC gameplay over UDP. CraftPanel manages one
[Traefik](https://traefik.io/) container per node to reverse-proxy that signalling layer.

- The agent provisions `craftpanel-traefik` (override via `TRAEFIK_CONTAINER_NAME`) alongside mc-router, attached to the infra network and every server network.
- Traefik listens on plain HTTP `TRAEFIK_HTTP_PORT` (default `19132`). It uses the Docker provider (`craftpanel.managed=true`) to discover per-server routers.
- A server with **Enable Bedrock** and a **NetherNet signalling port** gets Traefik labels generated from its existing mc-router hostname list (`managed + custom hostnames`). Requests with
  a matching `Host` header are proxied to the server's container-internal signalling TCP port.
- Only hostname connections can be routed. Traefik does not proxy gameplay UDP; expose Geyser's WebRTC UDP port as a normal extra port and let the user configure Geyser's advertised address.
- No TLS is configured in v1: signalling is plain HTTP and Minecraft shows its "trust on first use" prompt. The Java mc-router stays on TCP `25565`; Traefik's public port is reserved from the
  extra-port allocator.
- Geyser remains user-configured for v1: select the NetherNet transport, set HTTP signalling on the configured container port, and expose only gameplay UDP.

Lifecycle mirrors mc-router: the image is set by `image_traefik` (default `traefik:v3`), pre-pulled on `image_refresh_interval_seconds`, never auto-restarted on same-tag updates, and recreated at a
planned downtime via the node page's **Recreate Traefik** action. Traefik drift (image reference, entrypoint/port, Docker-provider args, log level, docker.sock group) triggers a recreate. A server
start blocks on Traefik readiness only when that server carries a Bedrock route.

## Docker Networks

### The `craftpanel` infra network

The operator must create this network before starting the agent:

```bash
docker network create craftpanel
```

The network name defaults to `craftpanel` and is configurable via the `CRAFTPANEL_NETWORK` env var on the agent. The agent verifies the network exists on startup and **fails fast** if it cannot be
found — it will not start with a missing network.

The agent container must be explicitly attached to this network in the Compose file:

```yaml
services:
  craftpanel-agent:
    # ...
    networks:
      - craftpanel

networks:
  craftpanel:
    external: true
```

Game server containers are **not** placed on the `craftpanel` infra network. They are attached only to their server network bridge (`craftpanel-net-<uuid>`) or standalone bridge (
`craftpanel-server-<uuid>`). mc-router is attached to both the infra network and every server bridge, giving it connectivity to all game containers without exposing them to the infra network directly.

### Server Network bridges (`craftpanel-net-<uuid>`)

When master assigns a server to a Server Network, it derives the Docker network name from the Server Network UUID and sets it in `StartContainerCommand.docker_network`. The agent does not re-derive this name — it uses the value sent by master directly.

**Agent network lifecycle:**

1. On `StartContainerCommand`: if the bridge named `craftpanel-net-<uuid>` does not exist, the agent creates it
2. Agent starts the container and attaches it to the bridge
3. Agent attaches mc-router to the bridge before the container starts, so routing is ready the moment the container's label is visible
4. On container removal: if no other containers remain on the bridge, the agent detaches mc-router and deletes the bridge

### Standalone server bridges (`craftpanel-server-<uuid>`)

Servers with no assigned Server Network are placed on an isolated bridge named `craftpanel-server-<uuid>`. The agent creates this bridge when the container starts and deletes it when the server is removed.

### Security note

Game server containers are isolated on their own bridges and are **not** on the shared `craftpanel` infra network. Servers in different Server Networks cannot reach each other directly. Servers in the
same Server Network share a bridge and can reach each other by container hostname — this is intentional (required for proxy-to-backend routing).

The only shared surface is mc-router, which is attached to all bridges. mc-router does not forward arbitrary traffic between networks; it only proxies inbound Minecraft connections on port 25565.

## Deployment Topologies

### Single-node

All servers run on one node. The agent creates bridge networks locally. No Swarm required. Server Networks and standalone servers are fully supported.

```
Node 1
├── craftpanel (infra bridge)
│   ├── craftpanel-agent
│   └── craftpanel-mc-router-<node-id>
├── craftpanel-net-<uuid> (bridge)
│   ├── velocity-proxy
│   └── survival-server
└── craftpanel-server-<uuid> (bridge, standalone)
    └── creative-server
```

### Multi-node with Swarm

Master is configured with `DOCKER_ENDPOINT` pointing at a Swarm manager. Master creates `craftpanel-net-<uuid>` as an **overlay** network so containers on different nodes can communicate via Docker Swarm networking. Cross-node Server Networks are supported.

```
Swarm overlay: craftpanel-net-<uuid>
  Node 1: velocity-proxy ──▶ (overlay) ──▶ Node 2: survival-server
```

### Multi-node without Swarm

Each agent runs independently. Master does not manage overlay networks. Server Networks whose members are all on the same node work normally using bridges. Cross-node Server Networks are **rejected at the API level with 422** — see [Server Networks](../servers/networks.md#cross-node-constraints).

## DNS Structure

| Record                  | Type | Value            | Managed by                           |
|-------------------------|------|------------------|--------------------------------------|
| `node1.mc.domain.tld`   | A    | Node 1 public IP | Administrator (static)               |
| `node2.mc.domain.tld`   | A    | Node 2 public IP | Administrator (static)               |
| `*.node1.mc.domain.tld` | A    | Node 1 public IP | Administrator (static, wildcard)     |
| `<name>.mc.domain.tld`  | A    | Current node IP  | Master (dynamic, per exposed server) |

## External Exposure

Each server has an **expose externally** toggle. When enabled:

1. The user chooses a subdomain (e.g. `survival`) — master validates it is unique
2. The public hostname becomes `survival.mc.domain.tld`
3. Master creates an A record via the DNS provider API (Cloudflare recommended, TTL 60 seconds) pointing to the current node's IP
4. The mc-router label `mc-router.host=survival.mc.domain.tld` is set on the container — applied on the next start/restart. A running server is flagged **restart pending**, never restarted automatically
5. Once the container is (re)created, mc-router on the node picks up the label and begins routing that hostname to the container
6. The public hostname is shown on the server detail page for users to add to their Minecraft client

### Custom domains (bring your own DNS)

In addition to the managed subdomain, a server can have one or more **custom hostnames** — user-supplied FQDNs such as `play.their-domain.com`. The panel only configures mc-router routing for these hostnames; it never manages DNS for custom domains. They are stored as a single comma-separated `custom_hostname` value (mc-router's host-list format) and shown as individual chips in the UI.

**User responsibility:** The user must point an A record (or CNAME to an A record) at the node's public IP themselves using their own DNS provider. The panel cannot create, update, or delete records in user-owned DNS zones.

**Additive routing:** The managed subdomain and every custom hostname can be active simultaneously. The mc-router label becomes a comma-joined list, e.g. `survival.mc.domain.tld,play.their-domain.com,creative.their-domain.com`. All addresses work.

**Canonical hostname:** The **canonical (display) hostname** shown on the server detail page (`canonical_hostname` API field) is the first custom hostname when any are set, otherwise the managed subdomain hostname. Setting custom hostnames does not remove the managed subdomain route.

**Setting, adding, or clearing custom hostnames does not restart the server.** The mc-router label is baked in at container creation, so a change marks the server **restart pending** (surfaced in the UI); the new routing names take effect on the next start or restart.

**Validation:** Every custom hostname must be a valid RFC-1123 hostname. The panel rejects the whole list when any entry:

- Is already in use by another server's custom hostnames
- Matches an existing managed DNS record name
- Is under a panel-managed domain suffix (e.g. anything ending in `.mc.domain.tld`) — those must go through the managed subdomain path

Duplicates within the submitted list are collapsed.

**Disabling external exposure** unsets the custom hostnames along with the managed subdomain: custom hostnames are mc-router routing names, so they do not outlive the exposure they belong to.

!!! warning "Custom domains and migration"
    When a server is migrated to a different node, the panel updates the managed A record to point to the destination node's IP automatically. **Custom domains are not updated.** The user's A/CNAME still points at the old node's IP until they update it manually. Players using the custom hostname will be routed to the old node until the user updates their DNS. This is a user responsibility — the panel cannot touch user-owned DNS zones.

### mc-router auto-discovery labels

mc-router runs with `IN_DOCKER=true`, `DYNAMIC_PROXY_PROTOCOL=true` and `LOG_LEVEL=warn` (configurable via `MCROUTER_LOG_LEVEL`) so it subscribes to the Docker event stream and routes by these container labels (set by the agent at container creation):

| Label | Value | Purpose |
|---|---|---|
| `mc-router.host` | the public hostname(s) | routing hostname; comma-separated for multiple hostnames |
| `mc-router.port` | `25565` | container-internal Minecraft port |
| `mc-router.network` | the container's own server network | which Docker network mc-router dials the backend on |

The label key is `mc-router.host` (not `hostname`) and `IN_DOCKER=true` is required — without it the mounted Docker socket is unused and labels are ignored. `DYNAMIC_PROXY_PROTOCOL=true` makes mc-router accept connections with or without the HAProxy PROXY protocol and forward the header to the backend when one is present. `LOG_LEVEL=warn` (override via `MCROUTER_LOG_LEVEL`) keeps the router's per-connection info chatter out of the node logs.

!!! note "Backends must opt in"
    A backend that receives a forwarded PROXY header (a Velocity/BungeeCord proxy behind mc-router) must be configured to read it, or the connection is rejected. Managed proxies expose a **PROXY Protocol** toggle in their Configuration tab that writes Velocity's `haproxy-protocol` / Bungee's `listeners[0].proxy_protocol`. Enable it only when a PROXY-protocol source (an L4 load balancer) sits in front of mc-router — enabling it without one can break direct player connections. See [Proxy Configuration](../servers/configuration.md#proxy-protocol).

When expose is disabled, no public DNS record exists. The server is reachable only within its Docker network or by node IP + port (used for cross-node proxy easy-mode configuration).

## Internal Hostname

Whether or not a server is externally exposed, each server has an **internal hostname** shown on its detail page. This is the address used when configuring a proxy in easy mode:

- Same node as proxy → Docker container hostname (e.g. `craftpanel-abc123`)
- Different node → `node-private-ip:port`

## DNS Providers

Master uses a pluggable `DnsProvider` interface. The active provider is a **System Setting** (`dns_provider`), editable in the UI under Settings — not an environment variable.

| Value            | Behaviour                                                                         |
|------------------|-----------------------------------------------------------------------------------|
| `none` (default) | DNS records are not created. Subdomains are still stored for mc-router label use. |
| `cloudflare`     | A records are managed via the Cloudflare API. Requires the `cf_api_token` setting. |

The zone ID and domain suffix are configured once globally, in System Settings — not per Server Network. There is only ever one Cloudflare API token for the whole install, so per-network DNS configuration would be redundant.

### DNS Provider Configuration (Cloudflare)

Set `dns_provider` to `cloudflare` and store the token under **Settings → DNS (Cloudflare) → Cloudflare API Token**. The token is stored encrypted at rest (AES-256-GCM, keyed by `FORWARDING_KEY`) and is never returned by the API — only a `cf_api_token_set` flag.

`dns_zone_id` and `dns_domain_suffix` must also be set via `PATCH /api/system/settings` (or the Settings page in the UI). Master will return `422` if exposure is enabled on a server while no DNS
zone is configured. See [Enabling Public Hostnames](../usage/enabling-public-hostnames.md) for the one-time setup walkthrough.

### Planned DNS Enhancements

- **Route53 and other providers** — the `DnsProvider` interface is ready; adding a provider requires implementing three methods (`createARecord`, `updateARecord`, `deleteARecord`) and registering it
  in the factory.

## DNS on Migration

When a server is migrated to a different node, master updates the **managed** A record to point to the destination node's IP after the new container is running. With a 60-second TTL, players experience at most a short retry window before resolving the new address. See [Migration](../migration/index.md) for the full sequence.

**Custom domains are not updated on migration.** The `custom_hostname` column travels with the server row so mc-router on the new node picks it up automatically. However, the user's own A/CNAME record still points at the old node's IP until the user updates it manually in their DNS provider. See the caveat in [Custom domains](#custom-domains-bring-your-own-dns) above.
