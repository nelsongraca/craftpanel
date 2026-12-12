# Declarative desired-state control with agent-owned crash restart

## Status

accepted

## Context

Master previously drove every container transition with one-shot commands
(`StartContainerCommand`/`StopContainerCommand`/`RestartContainerCommand`) and owned crash
restart: the agent reported a `die` event, master decided whether to restart, bounded by an
in-memory `ServerRestartManager`, and flipped `servers.status` through `STARTING`/`STOPPING`.
Two problems fell out of this:

- **The `STOPPING` wedge.** Master wrote `STOPPING`, sent a stop, and waited for the agent to
  report `STOPPED`. If that report never arrived (agent restarted, timeout, dropped event), the
  row was stranded in `STOPPING` and subsequent API calls 409'd. This caused recurring CI flakes.
- **Crash restart was chatty and racy.** Several status events describe one death (die watcher,
  console teardown, state snapshot); master de-duplicated them with in-memory sets, and the
  counter lived only in master's heap.

## Decision

Move to a **declarative desired-state** model. Master states intent plus the full runtime spec
and a restart budget; the agent converges and owns container mechanics, including crash restart.

- `servers.desired_status` (`RUNNING`/`STOPPED`, nullable) is master's intent. `servers.status`
  is **agent-reported only**; `STARTING`/`STOPPING` are synthesized at read time by
  `synthesizeStatus(desired, reported)` and never persisted — the wedge class disappears.
- Master sends a `ServerDesiredState` envelope `{desired, spec = StartContainerCommand,
  restart_budget, force_restart?, force?, no_restart?}`. It is idempotent; re-sending an
  already-satisfied envelope is a no-op.
- The agent keeps a per-server **in-memory** desired-state store, a pure `ConvergenceMachine`
  (next-state function, table-testable), and a `ConvergenceLoop` that serializes per-server work
  behind a mutex. Crash restart happens in the agent, bounded by the restart budget; exhaustion
  reports `CRASH_LOOPED`. *(Delivery note, later revision: the budget is install-wide, so it now
  rides the `AgentRuntimeSettings` snapshot pushed on connect and on settings change rather than
  being re-serialised into every envelope. The envelope fields remain populated as a
  backwards-compatible mirror for one release.)*
- **`needs_recreate` is retired.** The agent decides recreate by comparing the pushed spec to the
  spec the container was last applied with (`spec != appliedSpec`), or container-absent. A spec
  change while running is stored but does not touch the container — it applies at the next
  start/restart.
- The restart budget (`restart_max_attempts`, `restart_window_seconds`) is read from system
  settings and pushed to agents live in the `AgentRuntimeSettings` snapshot, so a settings change
  takes effect immediately without a master restart. *(Later revision: the budget counts
  **consecutive** failed starts/crashes. A run lasting at least `restart_window_seconds` clears the
  count, as does a user (re)start; a start that merely launches the container does not. The first
  implementation anchored a window at the server's first crash and never re-anchored it, so once
  that window lapsed every crash counted as the first attempt and a later crash loop restarted
  forever without ever reporting `CRASH_LOOPED`. Uptime is now measured from Docker's
  `FinishedAt - StartedAt` — the duration of the completed run — so a container that has been dead
  for hours cannot look like a long stable run. A container absent after a failed start attempt is
  budgeted like a crash; only a server's first provisioning is uncapped.)*
- The agent store is in-memory; master re-pushes all envelopes on agent reconnect and on master
  boot (`DesiredStateSyncService`), so nothing needs to be persisted on the agent.
- During live migration master guards the source with `no_restart=true` so a crash mid-rsync
  cannot bring the fingerprinted container back and mutate the data set.

Rejected alternatives:
- **Keep master-owned restart, just fix the wedge** (e.g. unconditionally write `STOPPED` on the
  report). Papering over the symptom leaves the command/event de-duplication race and does not
  simplify the surface.
- **Docker restart policy** — cannot distinguish a graceful self-exit from a crash, and cannot be
  budget-capped per server.
- **Persist desired state on the agent** — master already re-pushes on reconnect and boot; a disk
  file buys durability we don't need and adds versioning concerns.

## Consequences

- Status-related API/DB behavior changes: the DB no longer holds transient transitions, and the
  API surfaces a synthesized status. `CRASH_LOOPED` is a first-class status (red in the UI).
- Legacy one-shot proto messages and their agent handlers are deleted; `StartContainerCommand`
  remains only as the spec carrier inside `ServerDesiredState`.
- Crash-restart correctness now depends on the agent's `die` watcher and the watcher gate
  suppressing authored deaths (stop/remove/recreate). The gate is exercised by the desired-state
  path. Ownership is seeded from every envelope (`applyDesired`), not only from an actual
  container start, so an agent process restart does not empty the gate and silence detection.
- Restart is decided by desired state, never by the Docker exit code — an unexpected self-exit
  that returns 0 is restarted while desired stays `RUNNING`. Two backstops cover a lost `die`
  event: the watcher re-subscribes with exponential backoff, and a periodic reconcile sweep
  re-converges intent that is not running (`agent_reconcile_interval_seconds` system setting, default 30; `0` disables; pushed to agents live).
- Migration sets `no_restart` on the source for the sync window and clears it on completion or
  failure.

## Resolved questions

Two questions left open when this ADR was accepted are now decided:

- **`desired_status` is not exposed via the API.** It stays an internal reconciliation input; the
  API surfaces only the synthesized `status`. Rationale: the raw intent is an implementation
  detail of the convergence loop, and exposing it would widen the client contract and leak the
  state machine. If the "stuck STARTING because the node is down" case needs surfacing, expose a
  *derived* admin-only condition grounded in node health rather than the raw enum.
- **`no_restart` stays a transient, per-envelope flag.** It remains migration-only (set for the
  live-sync window, cleared on completion/failure) and is not a server column. A user-facing
  "disable auto-restart"/maintenance toggle, if ever added, should be a **separate durable server
  attribute** that master folds into the `no_restart` field of the envelopes it emits — it must not
  turn this transient migration flag into a column (the clear-on-next-push semantics are wrong for
  durable user intent).
