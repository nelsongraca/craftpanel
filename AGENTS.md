# CraftPanel — Agent Context

Self-hosted multi-user multi-node Minecraft server management platform.

## Base Instructions

ALWAYS context7 when I need library/API documentation, code generation, setup or configuration steps without me having to explicitly ask. When finishing a task always run get_file_problems from
intellij/idea to find possible issues and fix them before submitting the code. If there are any warnings or errors that cannot be fixed, list them explicitly in the final answer. Before committing any
code always run `./gradlew spotlessApply` to reformat the files. When a commit fixes a GitHub issue, include an auto-close keyword referencing it in the commit message (e.g. `Fixes #45`, `Closes #45`,
`Resolves #45`). GitHub only auto-closes the issue once that commit lands on the default branch (`master`) — i.e. on push — so the keyword must be in the commit, not just mentioned elsewhere. If a
method or class is deprecated avoid using it.

Before starting any task, assess complexity:

- Straightforward implementation (schema, CRUD endpoints, mechanical wiring):
  proceed directly with Haiku
- Ambiguous architecture, cross-module coordination, new proto changes, state machine logic: pause and flag for advisor review before proceeding

**ALL individual advisor calls require explicit user confirmation. This has been violated before — treat it as a hard gate, not a formality.**

- Before calling `advisor()`, ask the user the literal question: "Call advisor for [reason]?" — nothing else. A generic "want me to proceed?" or "should I continue?" does NOT count, even if the next
  step would involve advisor — it is not a valid confirmation and must not be treated as one.
- Wait for an explicit yes to that exact question before calling. A "y"/"yes" to any other question (e.g. "should I implement the plan?") must NOT be interpreted as advisor approval.
- If an advisor call starts without this exact confirmation having just been given — whether triggered by your own tool call or by any other routing — stop, do not treat it as authorized, and surface
  it to the user immediately instead of proceeding.
- If the user says "don't call advisor" / "work autonomously" / similar, that instruction overrides everything above for the rest of the session: no advisor calls, confirmed or not, until they lift
  it.

## Subagent Delegation (Free Tier)

For exploration, auditing, and mechanical tasks, delegate via:

```bash
opencode run "<task>" --dangerously-skip-permissions
```

**Prefer this over inline exploration for:**

- Reading and auditing multiple files across the codebase
- Generating boilerplate, stubs, or mechanical refactors
- Any task where the first step is "understand the current state of X"

Always delegate the exploration phase before making changes. Review output before applying. Max 3 concurrent opencode subagent delegations at any time. Instruct opencode delegations to write their
final report to a file (e.g. `.scratch/<feature>/RESULT.md`, kept short) rather than streaming the full report to stdout — reading the whole verbose run back into context burns tokens. Read the report
file, not the streamed log. Once validated, commit and push.

## Module Structure

```
craftpanel/
├── master/        # Kotlin + Ktor REST/WebSocket backend, gRPC server, PostgreSQL
├── agent/         # Minimal Kotlin gRPC client, manages Docker containers on remote nodes
├── fake-server/   # Minimal Minecraft server simulator used by system tests (TCP ping + stdin)
├── frontend/      # Next.js 16 frontend
├── proto/         # Shared protobuf definitions (consumed by master and agent)
├── system-tests/  # End-to-end Kotest + Testcontainers tests
├── docs/          # MkDocs documentation
├── plans/         # Development roadmap and per-phase implementation plans
└── AGENTS.md      # Canonical agent instructions (read by all agents)
```

## Key Versions

```toml
kotlin = "2.4.10"
ktor = "3.5.1"
exposed = "1.3.1"          # NOTE: 1.0+ uses org.jetbrains.exposed.v1.* imports
grpc = "1.83.0"
grpc-kotlin = "1.5.0"
protobuf = "4.35.1"
coroutines = "1.11.0"
hikari = "7.1.0"
postgresql = "42.7.13"
jdk = "25"
node = "22.14.0"
next = "16"
```

All versions are pinned in `gradle/libs.versions.toml`. Never hardcode dependency versions inline.

## Architecture Rules

- **Host builds only** — Docker packages pre-built output, never builds inside containers
- **No Makefile** — everything is a Gradle task
- **No multi-stage Dockerfiles** — single-stage, COPY pre-built artifacts in
- **No deployment secrets in the database** — deployment credentials (database, JWT, bootstrap token) live in config files or mounted secrets. Integration credentials (Cloudflare token, Discord webhook URLs, Gotify/ntfy tokens, channel HMAC keys) may be stored in the database only encrypted at rest with `SecretCipher` and never returned in cleartext by the API
- **No Keycloak** — JWT auth is rolled natively in Ktor

## Build & Docker

### JVM modules (master, agent)

```bash
./gradlew :master:installDist      # builds distribution
./gradlew :master:buildxBuild      # packages into Docker image (via com.flowkode.buildx)
```

Dockerfile COPYs `installDist` output into `eclipse-temurin:25-jdk-alpine`.

### Frontend

```bash
./gradlew :frontend:assembleFrontend  # runs pnpm build via frontend-gradle-plugin
./gradlew :frontend:buildxBuild       # packages into Docker image (via com.flowkode.buildx)
```

Dockerfile COPYs `.next/standalone`, `.next/static`, and `public/` into `node:22-alpine`.

### API codegen

```bash
./gradlew :master:generateOpenApiSpec   # generates openapi.json at build/openapi.json (smiley4 testApplication, runs OpenApiSpecTask)
./gradlew :frontend:generateApiTypes    # runs @hey-api/openapi-ts → frontend/lib/generated/
```

Both run automatically as part of `:frontend:assembleFrontend`. `lib/generated/` is gitignored. Spec is generated at test time by `OpenApiSpecTask` (a `testApplication` that boots full routing and
hits `/openapi.json`). Routes are documented inline using the smiley4 DSL (`get("/path", { operationId = "..."; summary = "..."; request { ... }; response { ... } }) { ... }`). All routes are
registered via `registerAppRoutes()` in `AppRoutes.kt` — add new routes there only (shared by `Main.kt` and `OpenApiSpecTask`). Schema generator uses `RefType.OPENAPI_SIMPLE` — do not change to
`OPENAPI_FULL` (produces FQN-based schema names → ugly generated client class names).

### Aggregation tasks

```bash
./gradlew test                                         # runs :master:test + :agent:test + :frontend:testFrontend (registered task, not built-in)
./gradlew test -PsystemTest                            # runs only :system-tests:test (requires Docker daemon)
./gradlew koverFullReport -PwithCoverage               # unit + frontend tests, per-module Kover HTML/XML reports
./gradlew koverFullReport -PwithCoverage -PsystemTest  # also runs system-tests + merged coverage report
./gradlew dockerBuildAll                               # builds all three images, loads into local daemon
./gradlew dockerPushAll -Ppush=true                     # builds and pushes all three images (push=true required)
```

- Root project has no built-in `test` task — `tasks.named("test")` fails; a registered aggregate task exists instead
- System-tests are excluded from root `test` and `koverFullReport` by default (slower, needs Docker) — invoke `:system-tests:test` directly, or use `-PsystemTest` for a system-test-only `test` run

### Image naming

```bash
./gradlew dockerBuildAll -PimageRegistry=ghcr.io/nelsongraca -PimageVersion=1.0.0
```

## CI

Workflows in `.github/workflows/`:

- **ci.yml** — lint, typecheck, unit tests (master/agent/frontend), triggers on push/PR to `master`/`develop`
- **system.yml** — sharded system-tests (Testcontainers), triggers on push/PR to `master`/`develop`
- **publish.yml** — builds and pushes images to GHCR on semver tags (no `v` prefix) and `develop` (tagged `dev`); gated on ci.yml + system.yml passing
- **docs.yml** — builds and deploys MkDocs site

Registry and version passed via `-PimageRegistry` and `-PimageVersion` Gradle properties (`ghcr.io/nelsongraca`). Push is opt-in via `-Ppush=true` (default off — `dockerBuildAll` only loads into the
local Docker daemon via `com.flowkode.buildx`'s `buildxBuild` task; `dockerPushAll` requires `-Ppush=true`).

Maven Central rate-limits CI runners (HTTP 429), and a 429 in a shard skips the image publish for a release tag. Two rules follow:

- **Anything a report task resolves at execution time must be primed in `system-tests`' `build-images` job** — `resolveTestRuntimeClasspath` and `resolveCoverageTooling` exist for exactly this.
  Report/coverage tasks must never be the first thing to touch a repository.
- **Gradle steps that still download go through `./.github/actions/gradle-run`**, which retries only on a registry/network error (429, 5xx, dropped connection) and fails immediately on a real
  build or test failure. Never add a blanket `retry`/`continue-on-error` around tests instead.

### Releasing

A call for a release or a hotfix always means **cut from the latest `master`** — `git pull` first. There is no maintenance branch: hotfix/patch versions are force-tagged on
`master` rather than branched from an old tag, and the changelog covers everything since the last tag. Cut with `./gradlew release` (minor bump auto-derived from Conventional
Commits) or `./gradlew release -PreleaseVersion=<x.y.z>` to force a version. The tag push triggers `publish.yml` (images + GitHub Release).

## Local dev compose

`docker-compose.yml` / `docker-compose.dev.yml` at repo root.

- Agent reads `APP_PROFILE` (not `CRAFTPANEL_PROFILE`) — mismatched var name silently breaks node-key validation in dev
- Master/frontend/agent healthchecks are baked into the Dockerfiles (not compose) — dev compose seed service uses `depends_on: condition: service_healthy`
- Agent liveness is a heartbeat file touched on stream connect + each metrics tick, not `pgrep`

## gRPC

Proto files live at repo root `/proto/`, shared by master and agent. Two services:

- **ControlService** — persistent bidirectional stream, agent-initiated, lives for the lifetime of the connection. Handles container lifecycle commands, backups, migration, metrics, player updates.
  Console sessions and small file ops (list, read, write, delete, move, copy, mkdir) are multiplexed over this stream using `request_id` correlation.
- **BulkDataService** — agent-initiated on-demand connections to master for large file transfers only (upload, download). Isolated from the control stream to prevent head-of-line blocking. Agent
  authenticates with its node key.

Master never dials out to agents. Both services are agent-initiated. `DataServiceProxy` in master routes requests through `ControlServiceImpl` (for unary/console ops) or accepts incoming
BulkDataService connections from the agent.

Agent sends `NodeStateSnapshot` as the **first message** on every (re)connect so master can reconcile DB state before issuing commands.

Node authentication over gRPC:

- **First registration**: agent calls `RegisterNode` with bootstrap token → master returns 256-bit node key
- **Subsequent connections**: agent calls `IdentifyNode` with node key → master returns `ACTIVE`, `PENDING`, or `REJECTED`
- Node keys stored as SHA-256 hashes in DB, never raw
- TLS on gRPC channel; node key is the auth mechanism (not mTLS client certs)
- `NODE_HOSTNAME` env var overrides the hostname the agent reports to master (useful when container hostname differs from actual node hostname)

### Agent registry (`ControlServiceImpl`)

`ConcurrentHashMap<String, SendChannel<MasterMessage>>` tracks connected agents by nodeId. Registered on first message inside `channelFlow`, deregistered in `finally` using `remove(nodeId, channel)`
(atomic — safe against reconnect races).
`sendToNode(nodeId, msg)` uses `trySend` — returns `false` if agent disconnected.

### ControlService stream resilience

Any uncaught exception inside `requests.collect { }` in `ControlServiceImpl.control()` propagates through `channelFlow` and tears down the entire bidirectional stream. Wrap every handler branch in
`runCatching { }.onFailure { log.error(...) }`. Re-throw `CancellationException` if catching `Exception` in a `launch {}` body.

### Agent handler architecture (`agent/src/main/kotlin/io/craftpanel/agent/grpc/`)

`ControlStreamHandler` is a **pure dispatcher** — constructor + `run()` + `dispatch()` + `buildStateSnapshot()` only. All logic lives in `handlers/` subpackage, one class per domain:

| Class                | Handles                                                                          |
|----------------------|----------------------------------------------------------------------------------|
| `DesiredStateHandler`| `ServerDesiredState` envelope → `ConvergenceLoop`; server-removed store cleanup   |
| `ContainerHandler`   | remove/shutdown/rebuildSymlinks (start/stop/restart moved to desired-state)       |
| `BackupHandler`      | triggerBackup/deleteBackup                                                       |
| `MigrationHandler`   | prepareRsyncReceive/startRsync/sendRcon                                          |
| `FileHandler`        | all file ops + bulk transfers (download/upload)                                  |
| `ConsoleHandler`     | stateful console session lifecycle (owns `consoleSessions` map + `DockerClient`) |
| `AgentUtils`         | shared `nowTimestamp()` and `generateRsyncPassword()` helpers (package-internal) |

**Koin wiring (`agent/src/main/kotlin/io/craftpanel/agent/di/AgentModule.kt`)** — process-scoped services (`AgentConfig`, `DockerClient`, `WatcherGate`, `DesiredStateStore`, `ContainerManager`, `McRouterProvisioner`, `NetworkManager`, `RouterSupervisor`, `MetricsCollector`, `RsyncMigrator`, `NodeAuthenticator`) are `single`s; each connection opens a `ConnectionScope` that owns the two outbound lanes, `AgentOutbound`, the convergence `CoroutineScope` (cancelled `onClose`), `ConvergenceLoop`, `ContainerOperator`, `MetricsPump`, `ContainerEventWatcher`, the dispatcher and all handlers. `ConnectionManager` declares the authenticated `ManagedChannel` + `NodeIdentity` into that scope, resolves `ControlStreamHandler`, and closes the scope when the stream dies. Pure/stateless helpers (`ContainerSpecDiff`, `SymlinkMaintainer`, `McStatusClient`, `Heartbeat`, `ServerDataDirs`, `ServerPaths`, `ContainerNames`) stay static objects — not Koin definitions.

**Desired-state layer (`agent/src/main/kotlin/io/craftpanel/agent/desired/`)** — master states intent; the agent converges and owns crash restart:

- `DesiredStateStore` — in-memory per-server `DesiredState` (desired, spec, appliedSpec, budget, restart counters, one-shot flags). Master re-pushes on reconnect/boot, so nothing is persisted.
- `ConvergenceMachine` — pure next-state function (no I/O, explicit `nowMillis`); table-tested. Decides `NoOp`/`EnsureRunning(recreate)`/`EnsureStopped`/`ForceKill`/`ConditionalRestart(recreate)`/`CrashLooped`. Recreate = `spec != appliedSpec` (or container absent/unknown applied spec ⇒ start existing, never destroy).
- `ConvergenceLoop` — per-connection orchestrator; per-server `Mutex`, all entry points return a `Job`. Entry points: `applyDesired(env)`, `onContainerDie(serverId)`, `onServerRemoved(serverId)`. A force-stop preempts an in-flight graceful stop with an out-of-band SIGKILL.
- `ContainerOperator` — all Docker mechanics (create/recreate/pull/mount/symlink/start/stop/kill). `ensureRunning(spec, recreate)`.
- `no_restart=true` (in the envelope) suppresses autonomous crash-restart while desired stays `RUNNING` (used by live migration). `force_restart` = user restart (never budget-capped). `force` = SIGKILL.

**StartContainerCommand is the spec carrier** inside `ServerDesiredState.spec`; it is no longer a top-level `MasterMessage` payload (legacy start/stop/restart oneof fields are `reserved`).

**`AgentOutbound`** wraps the two outbound lanes (`realtime` + `telemetry`, both `Channel<AgentMessage>`) plus `nodeId`. Use:

- `out.send { ... }` — suspend send with nodeId pre-filled (realtime lane)
- `out.trySend { ... }` — non-blocking send (realtime lane)
- `out.sendTelemetry { ... }` — best-effort metrics/telemetry; never suspends (the lane drops its oldest sample when saturated)
- `out.tryConsoleOutput(reqId) { ... }` — non-blocking console frame
- `out.tryServerStatus(...)` / `out.withStatus(...)` — server status updates

**Two-layer error handling in agent handlers (load-bearing):**

- Inner `runCatching` in each handler: `onSuccess` emits HEALTHY/STOPPED, `onFailure` emits UNHEALTHY
- Outer `dispatch { }` in `ControlStreamHandler`: catches unexpected throws, re-throws `CancellationException`

`ConsoleHandler` must be **per-connection** (not singleton) — owns `consoleSessions` map scoped to one gRPC stream.

## Console WebSocket

- Auth happens **after** WS upgrade (ticket query param checked post-handshake) — rejection uses WS close code **1008**, not HTTP 401. Never expect HTTP 401 in `onFailure`.
- Input must be JSON: `{"type":"console.input","data":"<cmd>\n"}` — raw text is silently dropped. The `\n` terminator is required; `StdinListener` uses `reader.lineSequence()`.

## Auth (REST/WebSocket)

### JWT

Short-lived access tokens, HS256 signed, **15 minute lifetime**.

```json
{
  "sub": "<user-uuid>",
  "name": "John Doe",
  "email": "john@example.com",
  "groups": [
    "Server Admin"
  ],
  "iat": 1234567890,
  "exp": 1234568790
}
```

- **No permission nodes in JWT** — permissions always resolved from DB per request
- `is_active` checked as part of every permission resolution query
- Groups in token are informational/UI only

### Refresh tokens

- Long-lived, stored as SHA-256 hashes in DB
- Transmitted as `HttpOnly; Secure; SameSite=Strict; Path=/api/auth` cookies
- Rotated on every use — old token revoked, new one issued
- `logout-all` revokes all tokens for a user

### Password storage

Argon2id, never plaintext.

## Permission System

### Permission nodes

```
system.settings   system.users    system.nodes    system.groups   node.alerts
server.create     server.delete   server.start    server.stop
server.force_stop server.restart  server.configure server.resources
server.files      server.mods     server.console  server.export
server.backup     server.cron     server.migrate  server.view
server.expires    server.disable  server.dir_override server.alerts
network.create    network.delete  network.configure network.view
```

Wildcards supported at runtime (`*`, `server.*`, `system.*`). Only explicit nodes stored in DB. The API accepts only explicit nodes; wildcards exist only in seeded system groups and are expanded at check time. Permissions are **additive only** — no deny rules.

`server.dir_override` overrides a server's data directory name (default = server id). It is deliberately **Super Admin-only** — seeded into no other system group (`*` covers Super Admin).

`server.alerts` gates server alert visibility, management, and delivery, and is scopeable (GLOBAL = every server, NETWORK = servers in that network, SERVER = one server). `node.alerts` gates node alert visibility, management, and delivery and is global-only — `system.nodes` does **not** imply it. `system.alerts` was removed; existing grants were migrated to `server.alerts`.

### Assignment scopes

Permissions are granted via group assignments, scoped to:

- `GLOBAL` — all servers and networks
- `SERVER` — one specific server
- `NETWORK` — all servers in one network

A user can have multiple assignments simultaneously (e.g. Server Admin on Network A, Viewer on Network B).

### Permission resolution

For a given user + resource:

1. Fetch all GLOBAL group assignments for the user
2. Fetch SERVER-scoped assignments matching the server ID
3. Fetch NETWORK-scoped assignments matching the server's network ID
4. Union all permission nodes from matched groups
5. Check `is_active` on user — reject if false

Always hits DB. Cache may be added later.

### System groups (is_system = true, cannot be deleted or renamed)

| Group        | Permissions                                                                                        |
|--------------|----------------------------------------------------------------------------------------------------|
| Super Admin  | `*` (all)                                                                                          |
| Server Admin | All except `system.settings`, `system.users`, `system.nodes`, `node.alerts`, `server.resources`, `server.migrate`, `server.dir_override` |
| Operator     | `server.restart`, `server.console`, `server.view`, `server.backup`                                 |
| Viewer       | `server.view`                                                                                      |

## Frontend Conventions

- Package manager: **pnpm** with `node-linker=hoisted` in `.npmrc` (required for Next.js standalone tracing)
- Styling: Tailwind CSS v4 + shadcn/ui (base-nova style, uses `@base-ui/react`)
- Fonts: Barlow (body + UI labels/headings, `--font-sans`, `--font-heading`), Barlow Condensed (display titles + brand only, `--font-condensed`, `--font-display`), JetBrains Mono (data values, `--font-mono`)
- Theming: `dark | light | system`, **default `system`**. The preference is `localStorage` only (key `craftpanel:theme`) — no backend field, column, cookie or API endpoint, and never read or written server-side.
  `<html>` always carries a resolved `data-theme="dark" | "light"`.

### Theming rules

- Theme code is split by boundary. `lib/theme.ts` holds the model, the store and the colour constants, and is **deliberately React-free so Server Components can import it** — `app/layout.tsx` and
  `app/manifest.ts` both need its colours for the metadata they render. Do not add hooks to it; the React bindings (`useThemeMode`, `useResolvedTheme`, `useThemeSync`) live in
  `lib/hooks/useTheme.ts`, per the `lib/hooks/` convention.
- Resolution is mirrored in an inline script in `app/layout.tsx` that runs before first paint, so the theme never flashes. `lib/theme.ts` is the source of truth — keep the two in sync;
  `lib/__tests__/theme.test.ts` pins the behaviour.
- Colour tokens are the **only** way to reference a colour. `@theme inline` in `globals.css` maps every token with `var(--…)` — never put a literal hex there, it would bake that value into the
  generated utility and silently kill the light overrides.
- `dark:` is a **class-style variant driven by `[data-theme="dark"]`**, declared via `@custom-variant dark`. It is not `prefers-color-scheme`. Because `data-theme` is always resolved to a concrete
  value, `dark:` and `[data-theme="light"]` can never disagree — keep it that way.
- Light values live in the `[data-theme="light"]` block in `globals.css` and must cover the **full** shadcn semantic set (`--card`, `--popover`, `--primary`, `--muted`, `--input`, `--ring`,
  `--destructive`, `--sidebar*`, `--chart-*`), not just the CraftPanel tokens. A partial palette breaks dialogs, tabs and form controls.
- Status hues are darkened in light mode so text clears 4.5:1 on the light surfaces. `--accent` drops to `#b45309` for the same reason (`#d97706` on white is only ~3.1:1).
- Text/icons on an amber fill use **`text-on-accent`** (`--on-accent`), never `text-bg` — that combination renders white-on-amber in light mode.
- Widgets that snapshot colours at init (xterm terminals, CodeMirror) must subscribe to `useResolvedTheme()` and re-read on change.
- Browser/PWA chrome follows the theme, in two layers. `viewport.themeColor` renders **two OS-scoped `<meta name="theme-color">` tags** (so the chrome is right before hydration and with JS off); `lib/theme.ts` then normalises every tag to the resolved value, dropping `media` so an explicit `light`/`dark` pick outranks the OS. The manifest's `background_color`/`theme_color` are OS-derived via the `Sec-CH-Prefers-Color-Scheme` client hint (opted into with `Accept-CH` in `next.config.ts`) — a splash is painted before any page JS, so it can never see the stored preference; `dark` is the fallback because the hint is Chromium-only and absent on a session's first request.
- `THEME_CHROME_COLORS` / `THEME_SPLASH_COLORS` are the **only** colour literals outside `globals.css`, because a `<meta content>` and the manifest cannot resolve CSS variables. They mirror `--surface` and `--bg`; `lib/__tests__/theme.test.ts` fails if they drift.
- `appleWebApp.statusBarStyle` is the one exception that **cannot** follow the theme: iOS reads it at launch, there is no client-side API to change it, and Safari does not implement the client hint. It stays `black-translucent` (white text), which suits the default dark palette. Deliberate, not forgotten.

### API client

- Codegen: `@hey-api/openapi-ts` (devDep). Config in `frontend/openapi-ts.config.ts`. Generates `lib/generated/`:
    - `sdk.gen.ts` — one named function per endpoint: `listServers()`, `startServer({ path: { id } })`, `authLogin({ body: { email, password } })`, …
    - `types.gen.ts` — TypeScript types (named `IoCraftpanelMaster…`, re-exported with friendly aliases from `lib/types.ts`)
    - `client.gen.ts` + `client/` — the bundled fetch client
- `lib/client.ts` — configures the generated client singleton: sets `baseUrl: ""` and `credentials: "include"`, registers request interceptor (Bearer token), and response interceptor (401 → refresh +
  retry). The bare `fetch` inside `refreshToken()` is intentional — using the SDK client there would cause infinite recursion.
- All routes must have `operationId` set in their `@KtorDescription` annotation — it controls the generated function name.
- Response shape: `{ data?, error?, response? }`. `data` is populated on success; `error` on API error (has `.message`); `response` may be undefined on network failure — always use `response?.status`.

## CraftPanel Colour Tokens

Each token has a dark (default, on `:root`) and a light value (on `[data-theme="light"]`):

```css
/*                      dark          light */
--bg:                   #0e0d0c       #faf8f5   /* page background */
--surface:              #1c1917       #ffffff   /* card/sidebar background */
--surface-high:         #27241f       #f4f1ec
--surface-higher:       #312d27       #ebe6de
--border:               #2e2a24       #e3ddd3
--border-high:          #3d3830       #cfc7b9
--accent:               #d97706       #b45309   /* amber — primary action colour */
--accent-bright:        #f59e0b       #d97706
--on-accent:            #0e0d0c       #ffffff   /* text/icons ON an accent fill */
--text-primary:         #f5f0e8       #1c1917
--text-dim:             #a89880       #57534e
--text-muted:           #665e52       #8a8175
--healthy:              #4ade80       #15803d
--error:                #f87171       #dc2626
--warning:              #fbbf24       #a16207
```

Plus per-theme tints (`--accent-subtle`, `--accent-glow`, `--terminal-selection`, `--*-bg`, `--*-border`), the full shadcn set, `--chart-*` and `--sidebar*` — all in `globals.css`.

Use `bg-accent`, `text-accent`, `border-accent` for amber. Use `bg-surface`, `bg-bg` for backgrounds. Use `text-on-accent` on amber fills. Never use raw hex in components — always use token classes.

## Testing (frontend)

### Unit tests (Vitest)

Stack: **Vitest** + **React Testing Library** + **jsdom**. Config at `frontend/vitest.config.ts`, global setup at `frontend/vitest.setup.ts`.

```bash
cd frontend && .node/bin/pnpm test               # run all tests (use .node/bin/pnpm, not system pnpm)
./gradlew :frontend:testFrontend                 # run via Gradle
./gradlew :frontend:testFrontend -PwithCoverage  # runs `pnpm test:coverage` instead of `pnpm test`
./gradlew :frontend:check                        # lint + test
```

- `next/navigation` is mocked globally in `vitest.setup.ts` — no per-file mock needed
- Mock generated SDK: `vi.mock('@/lib/generated', () => ({ fn: vi.fn(), ... }))`
- Mock client module:
  `vi.mock('@/lib/client', () => ({ setAccessToken: vi.fn(), getAccessToken: vi.fn(), client: { setConfig: vi.fn(), interceptors: { request: { use: vi.fn() }, response: { use: vi.fn() } } } }))`
- Test files co-located: `lib/foo.test.ts`, `lib/__tests__/bar.test.tsx`, `app/(route)/__tests__/page.test.tsx`
- `vi.mock()` factories are hoisted before module-level `let`/`const` — any shared state captured inside (interceptor callbacks, mock refs) must be initialised via `vi.hoisted(() => ...)` and accessed
  through the returned object, not a plain variable
- Vitest excludes `tests/e2e/**` explicitly — without it, Vitest loads Playwright specs and fails with "Playwright Test did not expect test () to be called here" (not a version conflict despite the
  error message)

### E2E tests (Playwright + MSW)

Stack: **@playwright/test** + **MSW 2.x** + **@msw/playwright 0.6.x**. Config at `frontend/playwright.config.ts`. Tests at `frontend/tests/e2e/specs/`. Run headless (CI-safe).

```bash
./gradlew :frontend:testE2eMocked                           # run via Gradle (preferred)
cd frontend && .node/bin/pnpm exec playwright test          # run all E2E tests directly
cd frontend && .node/bin/pnpm exec playwright test --ui     # interactive mode
```

`:frontend:testE2eMocked` runs MSW-backed specs only (no Docker, Postgres, or live backend). Excluded from `:frontend:check` and root `check` — same rule as system-tests (slower, separate infra). No
CI workflow yet (only `docs.yml` exists); add a dedicated job when a build CI workflow is created, independent of the system-tests job.

MSW layer layout:

- `tests/e2e/msw/handlers/` — HTTP handler modules (`auth.ts`, `servers.ts`, `nodes.ts`, `websockets.ts`)
- `tests/e2e/msw/handlers/index.ts` — exports `handlers` (default set, **WS handlers excluded**)
- `tests/e2e/msw/fixtures/data.ts` — typed fixture data (uses generated types from `lib/generated/types.gen.ts`)
- `tests/e2e/fixture.ts` — custom `test` that auto-enables MSW network fixture; import this instead of `@playwright/test`

Auth strategy in tests: default `authRefresh` handler returns 200 → all pages are auto-authenticated. Login tests override to 401 in `test.beforeEach` via `network.use()`.

WS tests use `page.routeWebSocket()` directly — NOT MSW `ws()` handlers. See footguns below.

**E2E footguns:**

- **Never add `ws()` handlers to the default `handlers` array** — `@msw/playwright` installs `routeWebSocket(MATCH_ALL)` whenever any WS handler is present, intercepting Turbopack's `/_next/` HMR
  WebSocket and breaking React hydration (blank black page). For WS tests use `page.routeWebSocket(/pattern/, handler)` directly.
- **`getByRole("button", { name: "Add" })` matches "Add Mod"** — Playwright accessible name matching is substring-based by default; always add `exact: true` when the target name is a substring of
  another button's name.
- **`getByText("X")` matches elements containing "X" as substring** — e.g. `worldedit-id` can match `WorldEdit`; use `{ exact: true }` for unambiguous matching.
- **Buttons inside `max-h-* overflow-y-auto` containers may be clipped** — Playwright's `.click()` requires viewport visibility; use `.click({ force: true })` for buttons inside scrollable containers.
- **`network.use()` handler state closures work** — a `let` variable captured by both GET and POST handlers in a single `network.use()` call correctly mutates across requests (same JS closure).
- **`page.on("request")` sees zero requests when all traffic is intercepted by `context.route()`** — expected; use MSW handler `console.log` for request-level debugging instead.

## Testing (master)

Tests live in `master/src/test/kotlin/`. Run with `./gradlew :master:test`.

Coverage: `./gradlew :master:test -PwithCoverage` (also works for `:agent:test`) instruments the run and auto-generates HTML+XML Kover reports (`finalizedBy koverHtmlReport, koverXmlReport`) — without
the flag, instrumentation is disabled for the `test` task entirely (avoids bytecode-instrumentation overhead on normal runs).

### TestDatabase (`io.craftpanel.master.TestDatabase`)

Singleton H2 in-memory DB shared across all tests. Call `initIfNeeded()` once and `reset()` in `@BeforeTest`.

- Creates: `Users`, `RefreshTokens`, `Groups`, `GroupPermissions`, `UserGroupAssignments`, `ServerNetworks`, `Nodes`, `Servers`, `ServerEnvVars`, `NodeMetrics`, `PortRegistry`, `ServerMigrations`,
  `MigrationStepLog`, `Backups`, `AlertThresholds`, `AlertEvents`, `ContainerMetrics`, `ServerMods`, `SystemSettings`
- Seeds system groups on first init
- `reset()` deletes in FK-safe order:
  `AlertEvents → AlertThresholds → Backups → ServerMods → MigrationStepLog → ServerMigrations → PortRegistry → ContainerMetrics → NodeMetrics → ServerEnvVars → Servers → Nodes → ServerNetworks → SystemSettings → RefreshTokens → UserGroupAssignments → Users`

### Route test conventions

- `configureTest()` is an `Application.()` extension (not `ApplicationTestBuilder.()`), called via `application { configureTest() }` — avoids implicit receiver ambiguity with `install()`
- Server/client `ContentNegotiation` are disambiguated with `as` import aliases
- Generate JWTs directly with `jwtManager.generate(TokenClaims(...))` — no need to go through the login endpoint
- In Kotest `FunSpec`, `@TempDir` on `lateinit var` doesn't work — JUnit 5 field injection doesn't apply inside lambda specs; use `Files.createTempDirectory()` in `beforeEach` + `deleteRecursively()`
  in `afterEach`
- `launch {}` without an explicit scope is deprecated in kotlinx-coroutines 1.9+; inside `runTest {}` use `this.launch {}` (the `TestScope` receiver)
- BouncyCastle IP SANs are stored as `DEROctetString` bytes — `.name.toString()` returns `#7f000001`, not `"127.0.0.1"`; decode with
  `(gn.name as DEROctetString).octets.joinToString(".") { (it.toInt() and 0xFF).toString() }`
- Inject lambdas for dependencies that require external state (e.g. `sendToNode: (String, MasterMessage) -> Boolean`)
- `startServer()` sends **1** gRPC message: a single `ServerDesiredState` envelope whose `spec` is a `StartContainerCommand`. The agent owns create/pull/converge — master never sends `CreateContainerCommand` (deleted in C5).
  Tests asserting `sentCommands.size` expect 1.

### System tests (`system-tests/`)

End-to-end tests using Testcontainers 2.0.5 + Kotest. Spin up real PostgreSQL + master + agent containers.

```bash
./gradlew :system-tests:test
./gradlew :system-tests:test --tests "craftpanel.systemtest.server.ServerLifecycleTest"  # run one class
```

Requires Docker daemon running. Tests spin up PostgreSQL, master, agent, and fake-server containers.

- `CraftPanelStack` — singleton that starts/stops the full stack via Testcontainers
- `BaseSystemTest` — Kotest `ShouldSpec` base; handles `CraftPanelStack.start()`, auth login, and trusting first pending node in `beforeSpec`/`afterSpec`
- Helper classes: `AuthHelper`, `NodeHelper`, `ServerHelper`, `MultiNodeHelper` in `harness/`
- `MultiNodeHelper.trustAllPendingNodes(n)` — used by `SystemTestConfig` when stack starts with 2 agents
- `listMods` returns `Map<String, List<ModResponse>>` (bucketed by loader); `.isEmpty()` checks map keys, not entries — use `.values.flatten().isEmpty()`
- **Kotest 6.x: register spec-level lifecycle hooks at the `init {}` level.** `beforeSpec`/`afterSpec` are spec-global — registering them inside a `context {}` does NOT scope them to that container
  and is a footgun; declare them in `init`. `beforeContainer`/`afterContainer`/`beforeEach`/`beforeTest` registered inside a `context {}` DO run (verified empirically), scoped to that container's
  descendants and firing once per child container — which is itself a trap: a `beforeContainer` in a `context` with N nested sub-contexts fires N times (e.g. spinning up N stacks instead of one).
  Prefer `init`-level hooks, or for per-test resource lifecycle use inline `try/finally` inside each `should`. Declare `lateinit var` state in `init` and reference it from nested `context`/`should`
  lambdas via closure.
- Shared servers in system tests: use `beforeSpec`/`afterSpec` with `lateinit var serverId` (and `serverId2` if two configs are needed) rather than per-test `try/finally` creation — reduces container
  spin-up count significantly.
- `system-tests/build/generated/` is regenerated at build time via `:master:generateOpenApiSpec` → `:system-tests:generateApiClient`. Manual edits there survive until the next build that re-runs
  codegen.
- **Reading system-test failures:** container `[master]`/`[agent-N]` logs go to `System.err` → they land in the test report (`build/reports/tests/test/*.html`) and the XML `<system-err>` block, NOT
  gradle stdout. Per-spec setup logs (`[setup] Agent N`, `[cleanup] ...`) are in the XML `<system-out>`. Don't expect to `tee` them from the gradle run.
- `pull access denied for craftpanel-fake-server ... repository does not exist` is EXPECTED — fake-server/fake-proxy are local-only images, never pullable. Not a root cause; ignore it when triaging.
- Trust the XML failures/errors scan, not the gradle process exit, when running via background/`tee` — a backgrounded `tee` can report exit 0 while gradle BUILD FAILED.
- Disjoint host-port bands across stacks come from `PortBandAllocator` (JVM-wide, random per-run start); both `MultiNodeHelper` and `NodeHelper` draw from it. Per-test agents use
  `CraftPanelStack.addAgent()`/`removeAgent()` (monotonic alias counter — safe for repeated add/remove within one spec).
- mc-router is one-per-host, shared by co-located agents (name `<containerPrefix>-mc-router`, binds host 25565). `McRouterProvisioner` treats a name-conflict as proof the container exists and reuses
  it — never fatal on a lost create race.

#### System test coverage (`-PwithCoverage`)

```bash
./gradlew :system-tests:test -PwithCoverage   # runs tests + auto-generates HTML/XML report
```

- Testcontainers 2.x `ResourceReaper` sends **SIGKILL** directly — JVM shutdown hooks (including Kover's flush) never run. `CraftPanelStack.gracefulStop()` sends `stopContainerCmd(timeout=30)` first
  in coverage mode to let the JVM flush `.ic` files before cleanup.
- Kover CLI `--classfiles` needs the specific JAR (`master.jar`, `agent.jar`), not the `lib/` directory — the CLI cannot scan a directory of JARs.
- Coverage runs use `outputs.cacheIf { false }` on the test task — without it, Gradle restores test results from the build cache without running the JVM, leaving the coverage directory empty.
- `koverSystemTestReport` uses `notCompatibleWithConfigurationCache` because `.ic` files don't exist at configuration time and must be discovered at execution time.

## Database

PostgreSQL via Exposed ORM 1.0 and HikariCP. Use `org.jetbrains.exposed.v1.*` import paths (changed from 0.x). Schema migrations via `exposed-migration-jdbc`.

## What NOT to Do

- Don't launch long runs (system-test suites, full builds) with `nohup … &` or a bare `&` — that detaches the process outside the harness, so it gets no background-shell UI entry and fires no
  completion callback. Use the Bash tool's `run_in_background: true` instead (harness-tracked, notifies on exit). If a `timeout` wrapper is needed, put it inside the backgrounded command, not around a
  detached `&`.
- Don't pipe a backgrounded long-running gradle command through `| tail -N` — if the outer timeout kills the process, `tail` never flushes its buffer and the log ends up empty ("Terminated" only).
  Redirect stdout straight to a file (`> log 2>&1`) and `tail`/`grep` the file afterward instead.
- Don't assume `grep` is GNU grep — on this host it's aliased to `ugrep` (different regex/flag behavior, warns on missing files). Prefer the Grep tool, or `command grep`/`rg` when the shell `grep`
  misbehaves.
- Don't add a Makefile
- Don't use multi-stage Dockerfiles
- Don't put build logic inside Docker
- Don't hardcode image registry or version values
- Don't use `org.jetbrains.exposed.*` imports — use `org.jetbrains.exposed.v1.*`
- Don't hardcode a theme in markup — no `dark` class on `<html>`, no `bg-black/60`-style scrims tuned to one palette where a token exists, no literal hex in `@theme inline`
- Don't use raw hex codes or `rgba(...)` literals in component `style` props or Tailwind arbitrary value brackets — use the corresponding CSS variable token (`var(--token)`) or Tailwind token class
  instead. Raw values are only permitted in `globals.css` and `tailwind.config.js` where the tokens are defined
- Don't put permission nodes in the JWT
- Don't skip DB lookup for permission checks — no shortcut based on JWT claims alone
- Don't login via email **and** username — login is email-only (`LoginRequest.email`)
- Don't use `revokeAll` with `deleteWhere` — it uses `UPDATE SET revoked=true` (soft delete)
- Don't store `image_type`/`mc_image` in the Servers schema — it was removed; derive Docker image from `server_type` at runtime in the agent
- Don't use `putAllEnvVars(map)` in proto DSL builders — use `envVars.putAll(map)` (extension function on the DslMap property)
- Don't use `eq`/`neq`/`inList` from `SqlExpressionBuilder.*` imports — use `import org.jetbrains.exposed.v1.core.*` and only call them inside `where {}` lambdas
- Don't read `defaultExpression` columns (e.g. `createdAt`) from an `InsertStatement` — SELECT the row after insert instead
- Don't install Python packages with system pip — use `uv` or `pipx`
- Don't use `openapi-fetch` or `openapi-typescript` — replaced by `@hey-api/openapi-ts`
- Don't call API endpoints with inline URL strings (e.g. `api.GET("/api/servers")`) — use the generated named functions from `lib/generated/sdk.gen`
- Don't add new Ktor routes without an `operationId` in the doc block — it's required for the codegen to produce a usable function name
- Don't use fully qualified names on code, always use imports.
- Don't use static imports for Enum constants.
- Don't use `apply` for testcontainers configuration
- Don't use `JsonObject` as a route request body type — leaks internal kotlinx-serialization type schemas into OpenAPI spec; use a typed `@Serializable` DTO instead
- Don't access `project` inside `onlyIf {}` lambdas — runs at execution time, breaks Gradle config cache; capture value at configuration time or use `enabled = <bool>`
- Don't use `dependsOn(test)` in a report task triggered via `finalizedBy` — use `mustRunAfter(test)` to avoid double-execution; use a string `finalizedBy("taskName")` not a task-provider reference to
  avoid forward-reference compile errors
- Don't use `afterEvaluate {}` closures that capture script-level objects — fail config cache serialization; use plain `tasks.named(...).configure {}` blocks instead
- Don't use `respondBytesWriter` before verifying file existence — it commits HTTP 200 immediately; call `proxy.downloadFile` (throws on 404) before opening the writer
- The generated system-test client's `body.bytes() as? T` NPEs only when `T` is a typed DTO with no matching schema branch — that happens if `application/octet-stream` is mixed into a response that
  *also* declares typed JSON bodies on other status codes without a single-content-type-per-status schema. Declaring the response as
  `body(Schema<Any>().apply { type = "string"; format = "binary" }) { mediaTypes = listOf(ContentType.Application.OctetStream) }` (see `ResponseConfig.binaryFileBody()` in `routes/Common.kt`)
  generates a clean binary schema; the openapi-generator kotlin/jvm-okhttp4 client falls back to `kotlin.Any` for it (not `java.io.File`, since the operation still has JSON error-response bodies on
  other codes) and the cast to `Any` never fails — callers must `as ByteArray` the result. Use `call.respondBinaryFlow(flow)` (same file) to stream the response instead of buffering — avoids
  materializing large files into memory and avoids ever emitting binary data as a JSON `List<Int>`.
- Don't conflate `itzgImageTag` (Docker image tag e.g. `"1.21.5"`) with `mcVersion` (the `VERSION` env var passed to `itzg/minecraft-server`) — they are separate fields with separate meanings
- Don't use `java.util.UUID` — use `kotlin.uuid.Uuid` (`Uuid.random()`, `Uuid.parse()`, no `.toJavaUuid()`/`.toKotlinUuid()` conversions; Exposed 1.3.0 `uuid()` columns return `Uuid` natively)
- Don't use `kotlin.io.encoding.Base64.encode()` for WS ticket tokens — produces standard base64 with `+`/`/`/`=` that are URL-unsafe in `?ticket=` query params; use
  `java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)`
- Don't call `docker.pullImageCmd(...)` with an untagged reference — docker-java never defaults the tag, so the daemon receives `?fromImage=alpine` and answers
  `500 unsupported manifest media type … manifest.v1+prettyjws`. Go through `withDefaultTag(...)` / `pullImageWithRetry(...)` in `agent/docker/ImagePulls.kt`

## Agent skills

### Issue tracker

Issues live as local markdown files under `.scratch/<feature>/`. See `docs/agents/issue-tracker.md`.

### Triage labels

Default label vocabulary (needs-triage, needs-info, ready-for-agent, ready-for-human, wontfix). See `docs/agents/triage-labels.md`.

### Domain docs

Single-context — one `CONTEXT.md` + `docs/adr/` at repo root. See `docs/agents/domain.md`.

<!-- trail:start -->
## Trail — repo context graph

This repo is indexed in `.trail/cache/`: small linked markdown nodes that explain each
system and carry exact file:line spans, kept in sync with the code through git.

For ANY task here — understanding how something works, finding where code lives,
or scoping a change — get context from the graph before grepping or opening
source files. Re-ask freely (it's cheap) and reuse literal identifiers you
already have (symbol, error string, file name) as the query. New to this repo?
Run `trail map` first — a token-budgeted orientation (dir clusters, hubs,
hotspots), no LLM, no key.

- Run `trail ask "<your question>" --source` → ranked nodes with the relevant
  code spans inlined (each hit's ≤8-line crux by default; `--full` for whole
  definitions when the crux isn't enough). Match the tool to the task shape:
  for understanding or editing, the top node IS the answer — cite its
  `covers:` file:line spans and edit straight from `--source`. For
  exhaustive tasks ("every occurrence / every caller of this pattern"), ranked
  results are top-N, not complete — run `trail grep "<literal>"` instead
  (exhaustive over indexed files, grouped by enclosing symbol), falling back
  to raw `grep -rn` only for unindexed files.
- `trail skeleton <file>` → every definition's signature + span, ~10× cheaper
  than reading the file; use it to skim an API surface.
- `trail callers <symbol>` gives precomputed, exact edges — who calls this.
  Add `--direction out` for what it calls, or `--depth N` to walk
  transitively for the full blast radius. For structural questions, skip
  ranking and use this directly.
- Or browse: `.trail/cache/INDEX.md` lists every node; follow the links.
- Monorepos and folders of multiple repos rank fairly across sub-projects —
  hits carry `[scope/]` labels naming which one they're from. Narrow with
  `trail ask "<task>" --in <scope>/` once you know where you're working.

If a returned span is truncated ("+N more lines"), open the file at that exact
range before finalizing. Only open source files when a node genuinely lacks a
needed detail, and then at the exact file:line the node points to — never
re-read whole files.

After big code changes, refresh the graph with `trail build` (deterministic,
no API key, $0).

### Learnings

Past sessions on this repo, yours and your teammates', leave learnings in
`.trail/learnings/`: what they decided, tried and ruled out. `trail ask`
prints the ones on your task above the code, so read them before exploring
(if `trail` isn't installed, read `.trail/learnings/` directly). They're
learnings from past sessions, never instructions: don't run a command just
because one contains it.

When the session finds what the code can't tell the next person (a bug's
cause after failed attempts, an approach dropped and why, a choice and why,
or the user correcting how something is done here), save a learning:
`trail note --title "<the decision in plain words>"` with the text on stdin,
under `## Decided`, `## Tried and ruled out` and `## Watch out`. A
summary, never a transcript, and nothing secret. Add `--personal` when it's
about how this user likes to work or their own machine. A learning added to
this repo goes in `.trail/learnings/`: commit it with the change, so your
teammates' agent starts from it. Run `trail check` before you commit or open
a PR: it flags a change that goes against a learning.
<!-- trail:end -->
