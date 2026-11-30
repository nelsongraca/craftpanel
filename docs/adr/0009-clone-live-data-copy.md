# ADR 0009 — Clone data copy is live, rsync-based, and gated on the copy finishing

- **Status:** Accepted
- **Date:** 2026-11-30

## Context

Cloning a server copied configuration only. Users who wanted a copy of an existing world had to
migrate the server or copy files by hand, which is slow and error-prone for multi-gigabyte worlds.

Adding a data copy has to answer three questions:

1. **When** is the copy made — from a stopped source, a snapshot, or a live one?
2. **How** is the data moved, given the source and target may be on the same node or different
   nodes, and agents run in containers with only the Docker socket?
3. **What happens to the new server** while the copy is in flight?

## Decision

**Live copy only.** There is no stop-source mode, no snapshot/volume-clone mode, and no
filesystem-level consistency guarantee. The UI states plainly that a running source may yield an
inconsistent world and that stopping it first is the only guarantee. This keeps the source's
availability untouched and avoids a second stop/start state machine (migration already owns that).

**rsync, reusing the migration machinery.** Master provisions the new server (stopped,
`desired_status = STOPPED`), creates a job row, and runs the transfer asynchronously:

- allocate an rsync port on the **target** node;
- start a short-lived `rsyncd` receiver on the target bound to the new server's data directory;
- start a sender container on the **source** node with `source_server_id` (the clone's
  `server_id` is the new server) and the selected include/exclude patterns;
- await `RsyncComplete`, then remove the receiver and release the port in `finally`.

No new proto message types, no new message-dispatch branch: `PrepareRsyncReceive`,
`StartRsync`, and the `RsyncReady/Progress/Complete` updates already exist and their id field is an
opaque job id.

**The loopback trap.** `RsyncMigrator.runTransfer` places the sender on `craftpanelNetwork` when
one is configured. For a same-node clone the destination is `127.0.0.1` — but inside a bridge
container that is the sender itself. The sender therefore runs with `--network host` for loopback
destinations so it shares the host's loopback with the host-bound receiver port. Cross-node clones
dial `targetNode.privateIp` and keep the shared bridge network. This is the one place a naive reuse
of the migration code fails silently, so it has its own unit test.

**The copy gates `start`.** While a job is `RUNNING` for a server, `ServerLifecycleService.startServer`
throws `ConflictException("Data copy in progress")`. Starting the container mid-copy would let
Minecraft generate a fresh world over the files rsync is still writing. `DELETE` cancels the job
and removes the receiver; the job row goes with the server's `CASCADE`.

**Presets expand in master.** `all`, `config` and `custom` are resolved to concrete rsync patterns
by `CloneDataService.resolve` *before* the server row is created, using the source's `LEVEL` env var
for the world names in `config` mode. The agent stays dumb about presets.

## Consequences

- A clone with `data_copy` returns `201` immediately and carries `clone_job`; clients poll or
  subscribe to `server.clone.progress`.
- No resume/partial-progress persistence: a failed copy is re-run from scratch by retry. rsync's
  delta algorithm makes that cheap, since already-transferred files are skipped.
- Free disk space is whatever the base image has; the receiver installs `rsync` at startup and
  runs `uid/gid 0` inside its own container, because the packaged daemon otherwise drops to an
  unprivileged user that cannot write into the host-owned bind mount.
- The data-copy half of a clone is a hard dependency on the agent's rsync path, so any change to
  migration's rsync handling must be validated against clone as well (both share
  `RsyncPortAllocator` and `RsyncMigrator`).
