## [1.7.0] - 2026-12-27

### Features

- allow editing alert thresholds (d98a285cbb0113b)
- manage global notification channels with direct threshold links (219543205162f74)
- split alert permissions into scoped server and node grants (9a20e8234f4adcc)
- deliver alerts via web push and network channels (fe75133a42ebc87)
- crash-loop alert through server_health state thresholds (7c3b925ac11f2ed)

### Bug Fixes

- include resolved client IP in request and error logs (c83daa3a97afe67)
- keep current session on logout-all without a cookie (548f3b77e967a6d)
- harden recovery codes, MFA re-auth and proxy trust (b9ae4557aeb3dda)
- enforce password-change gate, session revocation and per-client rate limits (9417d708c6edc18)
- require job action permission on scheduled-job updates (1a52ca9aefb1250)
- authenticate control streams with the node key (7f19b452c9f4f98)
- require server permissions for import and export (c4b1931f5fcacd7)
- enforce TOTP token type and harden refresh rotation (584d4a8c8b08bfb)
- pin standalone root for container entrypoint (bd1a86e8780629d)
- serialize server removal with desired-state convergence (4f64cb9ee789c26)
- make notification channel migration idempotent on upgrade (d64fec066b61668)
- accept explicit null channel_ids from generated clients (e190f9d308a62c2)
- clear alert-notification transitive vulnerabilities (5543edd1d53cb2e)
- detect crash loops with a stability-anchored restart budget (f6ff2c41f83a7ff)

### Performance

- derive alert and channel access from shared visible targets (6e809712bcaf55b)

### Refactoring

- inject an AccessResolver over cached GrantIndex (ca478ac92776362)
- distinguish unavailable docker observations from absent containers (00fb49e729da558)
- route edit sections through useConfigSection (129a487e74aa48f)
- deepen metrics tab and notification seams (7dbe316e391bd9a)
- make desired-state delivery acknowledgement atomic (b5e492dcc54579c)
- share RsyncTransferSession between migration and clone (53508f25dc30477)

## [1.6.1] - 2026-12-01

### Bug Fixes

- tag image pulls and stop swallowing pull failures (fa2e4ab657e64bc)

## [1.6.0] - 2026-12-01

### Features

- log how long a data-directory size calculation takes (02c836e2a3ef623)
- make disk usage sampling intervals configurable (dac09ebd586c892)
- report per-server data directory size (2935168f56e0f0f)
- add rsync filter patterns and host-network loopback support (f2eb1f02b53a715)
- clone data copy form, progress and badges (eb297cd8d187f69)
- copy server data as a background job (219179b5a02faf2)

### Bug Fixes

- walk the container data path when sizing a server directory (19b7b42e65aa519)
- create rsync bind directories as the agent user (0db694e9cafa52c)

## [1.5.0] - 2026-11-07

### Features

- add join-list toggle for proxy backends (d052ab268cdb302)
- keep search open after adding and add clear button (6d5b0e73650b8c4)
- client modpack export (.mrpack) (5f32e802bd218ad)

## [1.4.1] - 2026-10-29

### Features

- clickable log links and Ctrl+V paste (9e48b11c3de7c48)

### Bug Fixes

- resolve node→agent deterministically (965eb38b9cd40bf)
- purge backup archives from disk (106a4206100e984)

## [1.4.0] - 2026-10-24

### Features

- move files and folders by dragging in the Files tab (52e10804f80808c)
- compact mobile server view and add touch-friendly find (77de14ed5b53c59)
- support TCP + UDP (BOTH) port mappings (00e4c9fc04a52aa)

### Bug Fixes

- dedupe CodeMirror packages so Ctrl+F opens the find panel (a0283dff6b30962)
- keep the editor find panel open on Ctrl+F (c58861cb41a10dd)

## [1.4.0] - 2026-10-24

### Features

- move files and folders by dragging in the Files tab (52e10804f80808c)
- compact mobile server view and add touch-friendly find (77de14ed5b53c59)
- support TCP + UDP (BOTH) port mappings (00e4c9fc04a52aa)

### Bug Fixes

- dedupe CodeMirror packages so Ctrl+F opens the find panel (a0283dff6b30962)
- keep the editor find panel open on Ctrl+F (c58861cb41a10dd)

## [1.3.1] - 2026-10-20

### Features

- view and edit custom server settings (339c2eba82f806f)
- upload multiple files, folders and drops in one batch (2cd8a33d485c9d3)
- stream batch uploads through one bulk transfer (da9cab1d0eebc04)

### Bug Fixes

- use Barlow for UI chrome, keep condensed for display (6766dc517d9a569)

### Documentation

- document the batch file upload endpoint (3c09ab67ff75b2b)

## [1.3.0] - 2026-10-19

### Features

- per-path syntax highlighting overrides (d5792b9823c260d)
- add light/system theme with theme-following chrome (dea77c883a56c78)

### Bug Fixes

- compile only JVM sources in the CodeQL java-kotlin job (059ce50101048b7)
- stop CodeQL building the Playwright suite it cannot run (9794a6fd7464e78)
- bump codecov-action to v6 to drop nested node20 github-script (9de436c27fba10b)
- run all workflow actions on Node 24 runtimes (d9388c9a6099242)

### Documentation

- consolidate agent instructions into AGENTS.md (d2b75161ea4e81d)

## [1.2.0] - 2026-10-18

### Features

- allow changing a server's type (1f44b307ee5e00f)

### Bug Fixes

- cache pnpm store at its default global location (e132d062dae32e4)

### Documentation

- note releases and hotfixes are cut from latest master (f3f873cdd96a6fb)

## [1.1.1] - 2026-10-07

### Features

- allow resource, placement and expiry overrides when cloning (635857e49844d6d)
- shard Playwright suite and merge shard coverage (a6840874f9f14d2)
- player-aware restart confirmation and copyable ID (246d4632c2e9630)
- surface add failures and suggest channels, sort list (d874538f6b1b14b)

### Bug Fixes

- self-host fonts to drop the next/font/google dev-time fetch (83a44c626d7b336)
- offer start, stop and delete for a crash-looped server (d3deced26b8331e)
- dedupe CodeMirror state/view packages (4c1f1f6a06ed4b3)
- always recreate on restart; auto-push changed specs (508c3b8ae5c8f99)
- return 502 from API proxy when master is unreachable (4a860f9128411e1)

### Performance

- exclude mobile sweep and drop sharding for a single workers job (8b6a7acad597b77)

## [1.1.0] - 2026-10-04

### Features

- suggest pin changes for updateable-but-pinned mods (58d38eb7598950c)
- add per-server scheduled jobs (f6b5bc244a9ab47)
- improve mobile console and files tab UX (a1b6fd412c3acf9)
- detect image updates without restarting running services (93216ab62af60fb)
- make mc-router log level configurable (f5ee411d553088e)
- status history, metrics tab, and MeowIce flags by default (5df5edecfa0f676)
- move DNS config and agent runtime tuning to DB settings (e6c227071da8c73)
- add JVM heap/non-heap metrics per server (#53) (83814fb5e2ffff0)
- isolate game containers from the shared craftpanel network (6ebfa82168ee631)
- collect player count via mc-monitor exec (8569ff701913840)
- user-facing PROXY-protocol toggle for managed proxies (a126fb5b4af3448)
- ownership-aware, bounded DNS exposure with settings preflight (a2fb82e1791f729)
- override reported public IP via NODE_PUBLIC_IP (ed56fb1714a436e)
- allow enabling/disabling individual mods (3294d049a2cb8fa)
- sort server file tree by name and enlarge files UI (efb31db2fc90d7a)

### Bug Fixes

- honor pin strategy in Modrinth compatibility checks (7b0a501be69edc3)
- collapse duplicate "Anonymous Player" entries (ef54574d00c4a67)
- use valid Badge variant for router update indicator (90a6fa73fe3be50)
- tighten mobile tab padding and stack extra-vars rows (09083e457c135a0)
- mobile spacing, safe-area insets, and detail tab wrap (697ce1c02d5066a)
- replay cached WS snapshot to late subscribers (362d13f3a781f70)
- narrow snapshot metrics before the setState closure (bd64d5f69d472f1)
- keep last JVM heap sample between probes (4c170044c553855)
- derive mc-router routing label from ServerHostnames at the single source (5883b27e304ccc3)
- skip JVM probe quietly for images without jattach (f7ea922909d4bd1)
- show player count on the server list (f941660b9aa5120)
- correct Velocity PROXY-protocol path, emit $put not $set (32fc2ab387c9832)
- write velocity forwarding secret to proxy, own PATCH_DEFINITIONS, recreate on env removal (b9bb7190b7e26b7)
- include non-global group assignments in user list (4309d7dbec7d20b)
- canonical hostname, network links, list name weight (4d9acffa00ed88f)
- clear stock forced-hosts in managed proxy patch (1c704a804731953)
- log server errors at WARN/ERROR instead of silently (710cfd6f46df336)
- keep node port bands below the ephemeral range (31aeffe0c912af3)
- base node allocated views on allocatable capacity (14a4e8bcd8fb565)
- keep JVM options active in manual mode (9be06be0389a256)
- update shell app name live after settings save (1ba792d58c05e7a)

### Documentation

- game containers leave the shared craftpanel network (cfbb6f9181a1f2f)
- complete configuration reference and ops guides (e1aeade392ea3b8)

### Breaking Changes

- **DNS provider configuration moved to the database.** `DNS_PROVIDER`, `CF_API_TOKEN` and
  `CF_API_TOKEN_FILE` are removed from master's environment. Configure the provider and Cloudflare
  API token in *System Settings* (encrypted at rest). On the first start after upgrading, master
  migrates values still set via the old environment variables into the settings table automatically
  (temporary migration aid — remove the variables afterwards).
- **Agent runtime tuning moved to the database.** `METRICS_POLL_INTERVAL_SECONDS`,
  `METRICS_COLLECTION_CONCURRENCY` and `AGENT_RECONCILE_INTERVAL_SECONDS` are removed from the agent
  environment. They are install-wide *System Settings* now; master pushes them to every agent on
  connect and live when changed. `restart_max_attempts`, `restart_window_seconds` and
  `jvm_metrics_poll_interval_seconds` reach connected agents the same way instead of riding each
  per-server envelope.

## [1.0.2] - 2026-09-23

### Bug Fixes

- accept a Modrinth version number as a pinned version (52fce7dd513380b)
- preserve blank lines between changelog sections (fe6995084ecd60b)

## [1.0.1] - 2026-09-23

### Features

- folder-browser picker for file move/copy/upload (bb35655b4bf0d86)

## [1.0.0] - 2026-09-22

### Initial Release

First public release of CraftPanel.
