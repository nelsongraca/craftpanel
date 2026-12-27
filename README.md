# CraftPanel

Self-hosted Minecraft server management platform. Manage servers across multiple nodes from a single web UI, with role-based access control, live console streaming, backups, migration, and Modrinth
mod integration.

[![codecov](https://codecov.io/gh/nelsongraca/craftpanel/graph/badge.svg?token=JZSEWQAJCH)](https://codecov.io/gh/nelsongraca/craftpanel)

## Agentic Development Experiment

CraftPanel is also an experiment in agentic software development. The goal is to build the project as close to **zero human-authored code** as practically achievable, using [Claude Code](https://claude.ai/code) as the primary development agent throughout the entire lifecycle - architecture, scaffolding, implementation, and iteration.

Human involvement is intentionally limited to:

- **Specification and direction** - defining requirements, reviewing designs, and course-correcting the agent
- **Code review** - agent-produced code is periodically reviewed by a human; not exhaustively, but enough to catch structural drift
- **Judgement calls** - security decisions, architectural trade-offs, and anything the agent flags as ambiguous

The codebase is therefore a living record of what agentic development can produce on a non-trivial, production-scoped project. Shortcuts were not taken in the spec to make the agent's job easier ? the full requirements, data model, API surface, and UI are designed to the same standard as a human-built product.

> This README is itself agent-written, guided by human direction, consistent with the experiment's own rules.

## Overview

```
Browser
  │  HTTPS + WSS
  ▼
Master Backend  (Kotlin + Ktor, PostgreSQL)
  │  gRPC over TLS
  ├──▶ Node Agent 1  ──▶  Docker  ──▶  [mc-router] [traefik] [server] [server] [proxy]
  └──▶ Node Agent 2  ──▶  Docker  ──▶  [mc-router] [traefik] [server] [server]

Java players ──▶ mc-router (port 25565, per node) ──▶ containers
Bedrock signalling ──▶ managed Traefik (HTTP port 19132, per node) ──▶ Geyser containers
```

- **Master** — central backend; REST API, WebSocket broker, gRPC server, JWT auth, PostgreSQL
- **Agent** — lightweight service on each node; executes commands from master, streams metrics, manages Docker containers
- **Frontend** — Next.js 16 single-page app with typed API client generated from OpenAPI spec

Game traffic never passes through master. Agents initiate outbound gRPC connections, so nodes behind NAT require no inbound firewall rules.

## Features

- Multi-node server distribution across physical or virtual nodes
- Full server lifecycle: create, configure, start, stop, restart, delete
- Live console streaming and file explorer over WebSocket
- Backup scheduling with configurable retention
- Live rsync-based server migration between nodes
- Modrinth mod integration
- Permission-node access control with group assignments scoped to global, network, or individual server
- Cloudflare DNS integration for per-server hostnames
- Node registration with admin approval workflow

## Stack

| Layer          | Technology                                                            |
|----------------|-----------------------------------------------------------------------|
| Frontend       | Next.js 16, Tailwind CSS v4, shadcn/ui                                |
| Backend        | Kotlin 2.3, Ktor 3.4, PostgreSQL, Exposed ORM 1.2                     |
| Auth           | JWT (HS256, 15 min) + HttpOnly refresh tokens                         |
| Agent ↔ Master | gRPC 1.75 over TLS, bidirectional streaming                           |
| Containers     | Docker via `itzg/minecraft-server`, `itzg/mc-proxy`, `itzg/mc-router`, `traefik` |
| Build          | Gradle (no Makefile, no multi-stage Dockerfiles)                      |

## Project Structure

```
craftpanel/
├── master/     # Ktor REST/WebSocket backend + gRPC server
├── agent/      # Kotlin gRPC client, manages Docker on remote nodes
├── frontend/   # Next.js 16 frontend
├── proto/      # Shared protobuf definitions
└── docs/       # MkDocs documentation
```

## Building

Prerequisites: JDK 25, Node 22, Docker.

```bash
# Build all modules
./gradlew :master:installDist
./gradlew :frontend:assembleFrontend   # also runs OpenAPI codegen

# Build Docker images
./gradlew dockerBuildAll

# Version defaults to craftpanel_version in gradle.properties; override per build
./gradlew dockerBuildAll -PimageVersion=1.2.0
./gradlew dockerPushAll  -PimageVersion=1.2.0
```

### API codegen

The frontend uses a typed client generated from the backend's OpenAPI spec.

```bash
./gradlew :master:generateOpenApiSpec   # writes openapi.json at repo root
./gradlew :frontend:generateApiTypes    # generates frontend/lib/generated/
```

Both run automatically as part of `:frontend:assembleFrontend`.

## Releasing

Releases are cut locally with a Gradle task. Pushing the tag triggers
`.github/workflows/publish.yml`, which builds and pushes the images (`<version>` and `latest`) and
creates the GitHub Release.

```bash
# First release (no prior tag to derive the version from)
./gradlew release -PreleaseVersion=1.0.0

# Later releases: version derived from Conventional Commits (minor bump only)
./gradlew release

# Preview the version and CHANGELOG.md changes without committing, tagging, or pushing
./gradlew release -PreleaseDryRun=true
```

The task computes the next version from Conventional Commits (always a minor bump), prepends the
new section to `CHANGELOG.md`, commits it, creates an annotated tag, and pushes the branch and tag.
It uses the native `git` CLI, so your commit-signing configuration applies. Add
`-PreleasePrepareNext=false` to skip the follow-up `<next-minor>.0-SNAPSHOT` commit.

## Running

### Docker Compose (recommended)

`docker-compose.yml` at the repo root deploys master, frontend, agent, PostgreSQL, and Traefik on a single machine with automatic HTTPS via Let's Encrypt.

```bash
# 1. Copy and fill in required values
cp .env.example .env
$EDITOR .env

# 2. Create the server data directory (must exist before agent starts)
mkdir -p /opt/craftpanel/data   # or whatever HOST_DATA_PATH is set to

# 3. Start
docker compose up -d
```

Open `https://$DOMAIN` once Traefik has provisioned the certificate (usually under a minute).

**What the compose file includes:**

| Service | Role |
|---------|------|
| `traefik` | Reverse proxy — HTTPS with Let's Encrypt, HTTP→HTTPS redirect |
| `db` | PostgreSQL 17 with health check |
| `master` | REST/WebSocket backend + gRPC server, behind Traefik for `/api` |
| `frontend` | Next.js UI, behind Traefik for `/` |
| `agent` | Node agent on the same host; connects to master internally |

The agent reads master's CA certificate directly from a shared Docker volume — no manual cert copying needed for a single-node setup. Port `50051` (gRPC) is exposed on the host; remove it from the compose file if you are not connecting agents from external nodes.

### First-time admin user

On a fresh database, set these env vars on `master` to seed the initial Super Admin account at startup:

```yaml
environment:
  CRAFTPANEL_ADMIN_EMAIL: admin@example.com
  CRAFTPANEL_ADMIN_PASSWORD: "change-me-immediately"
  CRAFTPANEL_ADMIN_USERNAME: admin   # optional, defaults to "admin"
```

The seed runs **only when the users table is empty**. Once any user exists, these variables are ignored — safe to leave set across restarts. Remove them from the compose file after first login.

### TLS setup — distributing the CA certificate

Master generates a self-signed CA and server certificate on first boot. Before connecting agents you need to copy the CA certificate to each agent node:

```bash
# Copy the CA cert from the running master container
docker compose cp master:/app/certs/grpc-ca.crt ./grpc-ca.crt

# Then copy grpc-ca.crt to each node machine and mount it into the agent container (see below)
```

The CA certificate is public — it contains no secret material. Once you have it on the node machine, agents use it to verify master's TLS certificate on every connection.

If you replace or regenerate the CA cert on master, copy the new `grpc-ca.crt` to all nodes and restart agents.

### Agent on additional nodes

The `docker-compose.yml` already runs an agent on the master host for single-node setups. To add more nodes, run one agent container per extra machine. It needs access to the Docker socket and must be able to reach master's gRPC port (default `50051`).

```yaml
# docker-compose.agent.yml
services:
  agent:
    image: ghcr.io/nelsongraca/craftpanel/agent:latest
    environment:
      MASTER_HOST: "master.example.com"
      MASTER_GRPC_PORT: "50051"
      NODE_BOOTSTRAP_TOKEN: "replace-with-a-secret-token"   # must match master
      NODE_KEY_FILE: /etc/craftpanel/node.key               # persisted across restarts
      DATA_PATH: /srv/craftpanel                            # container-internal mount path — agent reads/writes files here
      HOST_DATA_PATH: /srv/craftpanel                       # host path Docker uses for server container bind-mounts — see note below
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
      - node_data:/etc/craftpanel
      # CA cert copied from master — see TLS setup section above
      - ./grpc-ca.crt:/etc/craftpanel/grpc-ca.crt:ro
      # Server data directory — must be a host bind-mount, NOT a named volume.
      # Docker containers launched by the agent use HOST_DATA_PATH on the host directly.
      - /srv/craftpanel:/srv/craftpanel

volumes:
  node_data:
```

On first start the agent registers itself with master using the bootstrap token. A Super Admin must approve the node in the UI before it can host servers.

> **Data path alignment:** Two separate env vars control how the agent accesses server data:
> - `DATA_PATH` — the path the agent process uses **inside its container** to read/write files (file browser, backups, migrations). Set this to the container-internal mount point (e.g. `/srv/craftpanel`).
> - `HOST_DATA_PATH` — the **host path** Docker receives when creating server containers as a bind-mount source (`{HOST_DATA_PATH}/servers/{server-id}` → `/data` inside the Minecraft container). Must match what the host actually has on disk. Defaults to `DATA_PATH` if not set (works when the agent is not containerised or when the container path equals the host path).
>
> In a typical Docker Compose setup where `/srv/craftpanel` on the host is mounted at `/srv/craftpanel` in the agent container, both can be `/srv/craftpanel`. If they differ (e.g. host path is `/mnt/data`, container mount is `/srv/craftpanel`), set `DATA_PATH=/srv/craftpanel` and `HOST_DATA_PATH=/mnt/data`.
>
> `HOST_DATA_PATH` must also match the node's **Data Path** field in the CraftPanel UI. The data directory must exist on the host before starting the agent.

> **Bring your own certificate:** If you prefer to manage TLS certs externally (e.g. from a corporate CA), set `GRPC_TLS_CERT` and `GRPC_TLS_KEY` on master and mount `GRPC_TLS_CERT` on agents as before. Explicit cert paths take priority over auto-gen.

### Environment variable reference

**Master**

| Variable                     | Default                                       | Description                                                                       |
|------------------------------|-----------------------------------------------|-----------------------------------------------------------------------------------|
| `DATABASE_URL`               | `jdbc:postgresql://localhost:5432/craftpanel` | PostgreSQL JDBC URL                                                               |
| `DATABASE_USERNAME`          | `craftpanel`                                  | Database user                                                                     |
| `DATABASE_PASSWORD`          | _(empty)_                                     | Database password                                                                 |
| `JWT_SECRET`                 | `changeme-at-least-32-characters-long`        | HMAC secret for JWT signing                                                       |
| `NODE_BOOTSTRAP_TOKEN`       | `changeme`                                    | Shared secret for initial node registration                                       |
| `HTTP_PORT`                  | `8080`                                        | REST/WebSocket listen port                                                        |
| `GRPC_PORT`                  | `50051`                                       | gRPC listen port                                                                  |
| `GRPC_CERT_STORE_PATH`       | `/app/certs`                                  | Directory for auto-generated CA + server certs (mount a volume here)             |
| `GRPC_TLS_SANS`              | _(empty)_                                     | Comma-separated extra SANs for auto-generated cert (add your server hostname/IP) |
| `GRPC_TLS_CERT`              | _(empty)_                                     | Path to TLS server cert — overrides auto-gen when set (BYOC mode)                |
| `GRPC_TLS_KEY`               | _(empty)_                                     | Path to TLS private key — required when `GRPC_TLS_CERT` is set                   |
| `CRAFTPANEL_ADMIN_EMAIL`     | _(empty)_                                     | Seed initial Super Admin email — only used when users table is empty              |
| `CRAFTPANEL_ADMIN_PASSWORD`  | _(empty)_                                     | Seed initial Super Admin password (Argon2id-hashed at startup)                   |
| `CRAFTPANEL_ADMIN_USERNAME`  | `admin`                                       | Seed initial Super Admin username                                                 |
| `CRAFTPANEL_ADMIN_RESET_PASSWORD` | `false`                                   | Force-reset the admin password on startup (see below)                            |

#### Resetting the admin password

Set `CRAFTPANEL_ADMIN_RESET_PASSWORD=true` together with a new `CRAFTPANEL_ADMIN_PASSWORD`, then restart master. The admin's password is re-hashed, their sessions are revoked, and `must_change_password` is set so they must pick a new password on next login. Remove the reset flag after the restart.

**Agent**

| Variable               | Default                          | Description                                                                       |
|------------------------|----------------------------------|-----------------------------------------------------------------------------------|
| `MASTER_HOST`          | `localhost`                      | Master hostname or IP                                                             |
| `MASTER_GRPC_PORT`     | `50051`                          | Master gRPC port                                                                  |
| `NODE_BOOTSTRAP_TOKEN` | `changeme`                       | Must match master's `NODE_BOOTSTRAP_TOKEN`                                        |
| `NODE_KEY_FILE`        | `/app/config/node.key`           | Where the node key is persisted after registration                                |
| `GRPC_CA_CERT_FILE`    | `/app/config/grpc-ca.crt`        | Path to master's CA cert PEM (copy from master's `GRPC_CERT_STORE_PATH`)         |
| `GRPC_TLS_CERT`        | _(empty)_                        | Explicit CA cert path — overrides `GRPC_CA_CERT_FILE` when set (BYOC mode)       |
| `DOCKER_SOCKET`        | `unix:///var/run/docker.sock`    | Docker socket path                                                                |
| `DATA_PATH`            | `/data`                          | Container-internal path the agent uses to read/write server files. Must be the mount point of the server data bind-mount inside the agent container. |
| `HOST_DATA_PATH`       | _(value of `DATA_PATH`)_         | Host path Docker uses as the bind-mount source when creating server containers. Must match the node's **Data Path** in the UI. Defaults to `DATA_PATH` (use when host path equals container path). |

## Running Tests

```bash
./gradlew :master:test
./gradlew :master:koverHtmlReport   # coverage report
```

## Documentation

Full requirements, data model, API reference, and architecture docs are in `/docs`. Build with:

```bash
cd docs && pip install mkdocs-material && mkdocs serve
```

## License

See [LICENSE](LICENSE).
