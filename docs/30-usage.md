# Using `flc`

Everything `flc` does is **stack-oriented**: a stack is a compose-style set of
services, stored as JSON on disk. The bundled web UI edits it as YAML (converted
to JSON client-side), and the same operations are available over the REST API.

## Build from source

Toolchain: **Java 25** (with GraalVM native-image) and **Gradle** on `PATH`.

```bash
gradle build                 # compile + tests
gradle :flc:distNativeTar    # build the release distribution
```

The distribution lands in `ff-app/build/distributions/frag-falcon-<version>.tar.gz`.

## CLI

```
--vm-dir=PATH        VM storage directory (required)
--oci-dir=PATH       OCI blob cache directory (required)
--api-host=HOST      API bind address (default 127.0.0.1)
--api-port=PORT      API port (default 7070)
--log-format=FORMAT  text|json (default text)
--log-level=LEVEL    error|warning|info|debug|trace (default info)
--token-registries=LIST
                     registries allowed to request anonymous Bearer tokens
                     (comma-separated, repeatable; default none)
```

Anonymous Bearer token authentication is challenge-driven: on a `401` response
`flc` follows the registry's `WWW-Authenticate: Bearer` challenge and retries
with the issued token. The registry must be listed in `--token-registries`; the
shipped systemd unit passes `docker.io,ghcr.io` by default (add more, e.g.
`codefloe.com`, by extending that comma-separated list). Private registry
credentials are not supported yet (issue #10).

`--vm-dir` holds the working set (extracted rootfs, stack definitions, logs);
`--oci-dir` holds the downloaded layer blob cache. They can live on different
disks — the blob cache is read-mostly bulk storage and may sit on slower media.
The transient extraction temp lives under `<vm-dir>/oci-tmp`.

Each `flc` instance owns its `--oci-dir`; sharing one OCI cache directory between
multiple `flc` instances is unsupported and has undefined behavior. Cached layer
blobs are verified against the manifest size and digest before use, and corrupted
or truncated entries are discarded and redownloaded automatically.

## REST API

```
GET    /api/v1/stack            list stacks with derived state (corrupt definitions appear as failed)
GET    /api/v1/stack/{id}       fetch a stack definition
POST   /api/v1/stack            create/update a stack
DELETE /api/v1/stack/{id}       stop and delete a stack
POST   /api/v1/stack/start      start a stack (topological order)
POST   /api/v1/stack/stop       stop a stack (reverse order)
POST   /api/v1/stack/logs       per-service log tails
GET    /api/v1/br               list Linux bridges
GET    /api/v1/host             hypervisor host name (browser tab title)
```

## Service semantics

- **Image expansion limits**: pulls and extractions fail closed on malformed or
  truncated tar layers, and layer expansion (gzip and zstd) is bounded by
  default (128 layers, 4 GiB uncompressed per layer, 16 GiB cumulative expanded
  bytes, 100:1 compression ratio). Limit failures report the violated bound and
  remove partial expanded output. See
  [CAVEATS §22](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md).
- **Image**: every image reference must include an explicit registry host. Docker
  Hub short names are not expanded automatically, so official images must be
  written fully qualified as `docker.io/library/<name>:<tag>` (for example
  `docker.io/library/alpine:latest`). Other registries use their host directly,
  including ports, IPv4, `localhost`, and bracketed IPv6 literals (for example
  `ghcr.io/org/img:tag`, `localhost:5000/repo:tag`, or `[::1]:5000/repo`).
  Unqualified references such as `alpine`, `alpine:latest`,
  `library/alpine`, or `excalidraw/excalidraw:latest` are rejected during
  validation. Schemes, userinfo, query/fragment characters, and digest
  references (`@sha256:...`) are also rejected; a missing tag defaults to
  `:latest` internally while the entered string is stored unchanged.
- **Resources**: `resources: { vcpus, ramMib }` is a frag-falcon extension. When
  omitted, a service gets 1 vCPU / 512 MiB.
- **Volumes** are host-directory bind mounts — no disk images. The launcher
  bind-mounts each host dir into the rootfs dir at its guest path. Host
  ownership must match the guest UID/GID mapping; see
  [Volume ownership and UID mapping](20-deployment.md#volume-ownership-and-uid-mapping).
- **working_dir**: optional per-service working directory override. It must be
  an absolute path and takes precedence over the image's `WorkingDir`; omitted
  or blank values inherit the image `WorkingDir`, and if neither is set the
  launcher runs in `/`. The
  resolved directory must already exist in the image rootfs or be provided by a
  volume mount; otherwise the service fails to start with an error asking you to
  create that directory.
- **Environment** follows Docker semantics: image `ENV` is inherited and service
  entries override per key (service wins). A bare `KEY` is emitted as `KEY=`
  (empty value); it is **not** a host-environment passthrough.
- **entrypoint / command** follow Docker semantics: a service `entrypoint`
  replaces the image `Entrypoint`; a service `command` replaces the image `Cmd`
  while keeping the image `Entrypoint`. Entries are passed verbatim as argv, so
  empty and whitespace-only arguments are valid and preserved; null or
  NUL-containing entries are rejected.
- **restart**: `always | unless-stopped | on-failure | no`. When omitted or blank,
  the service is not restarted automatically (same as `no`); the UI's new-stack
  template preselects `unless-stopped`, which is saved explicitly. `on-failure` is
  treated as `always` — the supervisor has no exit code, only process liveness.
- **Start failure and rollback**: if the launcher cannot be spawned or does
  not publish its process name before discovery times out, start throws an
  actionable error naming the VM and log path, removes any TAP it created for
  the attempt, and records the service as `failed` with the error message.
- **Corrupt stack definitions**: a malformed, unreadable, or invalid
  `stack.json` is isolated per stack. `GET /api/v1/stack` still returns HTTP 200
  and reports that stack with `state: failed` and an `error` message while
  other stacks remain usable; the UI shows the failure and disables Start,
  Stop, Update, and Edit for that stack. Lifecycle operations (`start`, `stop`,
  `update`, `delete`) reject corrupt definitions with an actionable error and
  leave the stack directory in place for repair.
- **Image self-heal**: a missing, malformed, or invalid per-service
  `image.json` is treated as unprovisioned; the next start logs a warning and
  re-extracts the image before booting. Rebuilds delete stale `image.json`
  metadata first, so a failed extraction cannot leave old metadata behind and
  the next start retries cleanly.

`ports` and `networks` are ignored: each VM gets its own bridge IP, so it owns its
port space. See [CAVEATS §11](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md)
for the exact compose subset.

## VM lifecycle & restart survival

Each service runs as an independent launcher process (one process per VM). The
launcher is **daemonized** (double-forked, `setsid`, reparented to init), and the
installed `flc.service` sets `KillMode=process`, so `systemctl stop flc` and
`systemctl restart flc` leave running VMs alive. A restarted `flc` re-adopts
still-running VMs, reports them as `running`, keeps their `vm-dir` logs intact,
and resumes their `restart:` policies.

Stopping a stack stops every service and removes every service's TAP device,
even when a VM is already stopped or its launcher exited concurrently. Cleanup
failures are collected across all services and returned as an aggregate error;
the failed service is marked `failed` with the error message. Deleting a stack
stops it first and aborts if stop/TAP cleanup fails, leaving the stack definition
in place so the stop can be retried.

Re-adoption only discovers VMs whose processes are still alive: if a guest exits
while `flc` is stopped, the service is reported `stopped` and is not restarted
automatically until the stack is started again. `systemctl kill flc` signals the
whole service cgroup by default and therefore kills the VMs too; host
shutdown/reboot also kills them. On upgrades, the installer stages and renames
binaries into place, but the first upgrade from a pre-`KillMode=process` unit can
still kill running stacks once because that old unit uses systemd's default
`control-group` kill.

> Development note: when the backend is launched via `gradle run`, Ctrl-C tears
> down the app JVM's process tree. Use the installed `flc` (or systemd) to
> exercise restart survival. See
> [CAVEATS §19](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md).

Next: [Networking & Logs](40-networking-and-logs.md).
