# Build & Packaging

All build, packaging, and publish workflows are expressed as Gradle tasks. There is no Makefile. Docker is used exclusively for packaging pre-built artifacts — no toolchain runs inside Docker.

## Monorepo structure

```
craftpanel/
├── proto/
│   └── craftpanel/agent/v1/
│       └── craftpanel.proto
├── master/
│   ├── build.gradle.kts
│   ├── Dockerfile
│   └── src/
├── agent/
│   ├── build.gradle.kts
│   ├── Dockerfile
│   └── src/
├── frontend/
│   ├── build.gradle.kts
│   ├── Dockerfile
│   └── ...
├── docs/
├── build.gradle.kts        ← root — aggregation tasks, docker plugin
└── settings.gradle.kts
```

The `proto/` directory sits at the repo root and is consumed by both `master` and `agent` as a shared source set. Generated Kotlin stubs land in `build/generated/source/proto/` in each module and are
never committed. See [gRPC](../grpc/schema.md) for the Protobuf Gradle plugin configuration.

---

## Build on host, package with Docker

The principle applied consistently across all three components:

> **Gradle builds the artifact. Docker only copies the result into a minimal runtime image.**

Single-stage Dockerfiles contain no build tooling. They `COPY` the output of a prior Gradle task and set an entrypoint. This keeps images small, keeps the build environment consistent with the
developer's IDE, and avoids the complexity of multi-stage builds that re-invoke Gradle inside Docker.

---

## Master

### Build

```bash
./gradlew :master:installDist
```

Produces a self-contained distribution at `master/build/install/master/` — a `bin/` launcher and a `lib/` directory of JARs.

### Dockerfile

```dockerfile
FROM eclipse-temurin:25-jdk-alpine
WORKDIR /app
COPY master/build/install/master/ .
EXPOSE 8080 50051
ENTRYPOINT ["bin/master"]
```

`installDist` must be run before building the image. The Gradle Docker task (see [Image build & push](#image-build-push)) declares this as a dependency so it runs automatically.

---

## Agent

### Build

```bash
./gradlew :agent:installDist
```

Produces `agent/build/install/agent/` in the same layout as master.

### Dockerfile

```dockerfile
FROM eclipse-temurin:25-jdk-alpine
WORKDIR /app
COPY agent/build/install/agent/ .
EXPOSE 9091
ENTRYPOINT ["bin/agent"]
```

### Docker GID

The agent process needs access to the Docker socket on the host node (`/var/run/docker.sock`). The GID of the `docker` group varies between host distributions, so `docker-entrypoint.sh` detects it
at container startup — `stat -c %g` on the mounted socket — and adds the `craftpanel` user to that GID before `su-exec` drops privileges. No `group_add:` or build-time GID needed in compose files.

---

## Frontend

### Build

The frontend is built by Gradle via the `org.siouan.frontend-jdk17` plugin, which manages the Node.js and pnpm toolchains without requiring them to be installed globally on the host.

```bash
./gradlew :frontend:assembleFrontend
```

This invokes `pnpm install` followed by `pnpm build` (Next.js). The output is a standalone Next.js server at:

```
frontend/.next/standalone/
frontend/.next/static/
frontend/public/
```

Next.js is configured with `output: 'standalone'` in `next.config.js`, which produces a self-contained Node.js server with all dependencies inlined.

pnpm is configured with `node-linker=hoisted` in `.npmrc` so that dependencies are installed in a flat `node_modules` layout. This ensures Next.js can trace all required packages into the standalone
output; without it, pnpm's content-addressable store causes missing modules at runtime.

### Dockerfile

```dockerfile
FROM node:22-alpine
WORKDIR /app
COPY .next/standalone/ .
COPY .next/static/ .next/static/
COPY public/ public/
EXPOSE 3000
ENV NODE_ENV=production
ENTRYPOINT ["node", "server.js"]
```

Static assets are copied separately because `standalone/` does not include them — Next.js expects them to be served from `.next/static/` relative to the working directory.

---

## Image build & push

Docker image build and push are handled within Gradle using the `com.flowkode.buildx` plugin (v0.1.0), which wraps `docker buildx build`. Each module configures a `buildx { }` extension block and gets
a `buildxBuild` task. The root build defines aggregation tasks:

```bash
./gradlew dockerBuildAll               # builds master, agent, and frontend images, loads into local daemon
./gradlew dockerPushAll -Ppush=true    # builds and pushes all three images to the registry
```

Push is opt-in: the `push` flag on each module's `buildx { }` block is driven by the `-Ppush=true` Gradle property (default `false`, so `dockerBuildAll` only loads images locally).

### Image naming

Image names are driven by project properties — no hardcoded values:

| Property           | Description                          | Example                     |
|--------------------|--------------------------------------|-----------------------------|
| `imageRegistry`    | Registry prefix                      | `ghcr.io/your-org`          |
| `imageVersion`     | Image tag                            | `1.0.0`, `latest`           |
| `dockerPlatforms`  | Comma-separated target platforms     | `linux/amd64,linux/arm64`   |
| `pushByDigest`     | Push untagged, record digest (CI)    | `true`                      |

Pass them at invocation time:

```bash
./gradlew dockerPushAll \
  -PimageRegistry=ghcr.io/your-org \
  -PimageVersion=1.0.0 \
  -Ppush=true
```

Resulting image names (the suffix is appended to the registry prefix as-is):

```
ghcr.io/your-org/master:1.0.0
ghcr.io/your-org/agent:1.0.0
ghcr.io/your-org/frontend:1.0.0
```

`imageRegistry` defaults to `ghcr.io/nelsongraca/craftpanel` and `imageVersion` to `latest`.

### Multi-arch images

The published images are multi-arch: `linux/amd64` and `linux/arm64`, behind a single manifest list. Nothing is emulated — each architecture is built on a native runner and the two are merged, because the
build artifacts (JVM distribution, Next.js standalone bundle with its native `sharp`/`@next/swc` binaries) are produced on the host and copied into the image, so they must match the image architecture.

`dockerPlatforms` defaults to empty, meaning "host platform only" — that is what a local build wants. Targeting a foreign platform needs an emulated (QEMU) or remote builder, since the build itself is not
cross-compiled.

CI uses `-PpushByDigest=true` instead of tagging: each runner pushes an untagged image and records its digest in `<module>/build/docker-metadata.json`, and a merge job stitches the digests into one manifest
list with `docker buildx imagetools create`. This keeps per-architecture images out of the tag namespace entirely, and means the version tag and `latest` share the same digests rather than being rebuilt:

```bash
./gradlew dockerPushAll \
  -PpushByDigest=true \
  -PdockerPlatforms=linux/arm64 \
  -PimageRegistry=$IMAGE_REGISTRY
```

`push-by-digest` is not implemented by the `docker` driver, so digest publishing needs a `docker-container` builder (`docker buildx create --driver docker-container --use` locally, or
`docker/setup-buildx-action` in CI — still no QEMU, since nothing is emulated).

Note: `type=gha` layer caches are scoped per architecture (`scope=master-arm64`), otherwise the two parallel builds evict each other's cache.

### Task dependencies

The `dockerBuild*` tasks declare `installDist` (master, agent) and `assembleFrontend` (frontend) as dependencies, so a plain `./gradlew dockerBuildAll` runs the full build pipeline end to end without
manual sequencing.

---

## Documentation

Docs are built with MkDocs Material via the `ru.vyarus.mkdocs` Gradle plugin (which manages the Python environment internally):

```bash
./gradlew mkdocsBuild    # produces site/ output
./gradlew mkdocsServe   # live-reload dev server
```

The `mkdocs-print-site-plugin` is included for single-page HTML and PDF export.

---

## JDK

The project targets **JDK 25**. Runtime images use `eclipse-temurin:25-jdk-alpine`. Gradle itself is run with JDK 25 on the host. No other JDK version is supported or tested.