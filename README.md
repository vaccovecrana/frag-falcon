# frag-falcon

A libkrun-based microVM hypervisor. It pulls OCI/Docker images and runs them as
microVMs whose root filesystem is a host directory shared over virtiofs, so
containers can be given host directories as volumes without raw disk images.

- **Frameworks**: `murmux` (HTTP), `ronove` (REST + TS codegen), `shax` (logging).
- **VM backplane**: libkrun 2.0 (with a bounded-log launcher and kernel-confined
  OCI layer extraction).
- **Packaging**: a single GraalVM native executable plus the native launcher,
  `fg_usermap` helper, JNI shim and libkrun shared objects, shipped as a flat `tar.gz`.

## Build

Toolchain: **Java 25** (with GraalVM native-image) and **Gradle** on `PATH`.

```bash
gradle build                 # compile + tests
gradle :flc:distNativeTar    # build the release distribution
```

The distribution lands in `ff-app/build/distributions/frag-falcon-<version>.tar.gz`
and unpacks to a flat directory:

```
frag-falcon-<version>/
  flc                 # the hypervisor (GraalVM native executable)
  fg_vmm              # per-VM native launcher
  fg_usermap          # subuid/subgid -> user-namespace mapping helper
  fg_jni.so           # host primitives (JNI)
  libkrun.so.2
  libkrun_init.so.0
  libkrunfw.so.6
```

Run it from that directory: the executable finds `fg_vmm`, `fg_usermap`,
`fg_jni.so` and the libkrun libraries beside itself.

### Rootless deployment

frag-falcon is designed to run **unprivileged**. Privilege is delegated to the
OS once, not reimplemented in the hypervisor:

- a dedicated service user owns the VM storage dir (`--vm-dir`) and OCI cache dir
  (`--oci-dir`);
- the `fg_vmm` launcher receives `cap_net_admin` (for TAP devices) from the
  systemd unit's `AmbientCapabilities=CAP_NET_ADMIN`; persistent TAPs are created
  with the service user as owner so the launcher can attach them from inside its
  user namespace;
- every unprivileged VM enters a user + mount namespace; the `fg_usermap` helper
  carries `cap_setuid,cap_setgid` (root-owned, mode `0750`) and maps the service
  user's `/etc/subuid`/`/etc/subgid` range into it, so guest images can run as
  arbitrary uids and `chown` at runtime even without volumes;
- the service user is in the **`kvm`** group (for `/dev/kvm`);
- the VM storage dir is mounted **`nosuid,nodev,noexec`** (host-wide, e.g. via
  fstab) so files a guest plants in its rootfs (setuid binaries, device nodes,
  executables) are inert to host-side processes. The hypervisor audits this at
  startup and logs a warning if it is missing.

`deploy/setup.sh` is a standalone installer/upgrader: it downloads the latest
release, verifies its SHA-256 digest before stopping the service or extracting
it, provisions the user and dirs, installs the binaries with their capabilities,
hardens the vm-dir, and installs a customized `flc.service`. Releases publish
immutable versioned `frag-falcon-<tag>.tar.gz` assets with a matching `.sha256`
sidecar. `deploy/flc.service` mirrors the generated unit for reference. The
hypervisor never needs root.

`flc` **refuses to start** if it lacks `CAP_NET_ADMIN`, since it could not create
the per-VM TAP devices a stack needs. Production grants it through the systemd
unit's `AmbientCapabilities=CAP_NET_ADMIN` (see `deploy/flc.service` and
`deploy/setup.sh`) or by running as root. Development and tests only: run
`sudo bash ff-jni/setup-caps.sh` to apply the capability to build-tree launchers.
Do **not** `setcap` the deployed `fg_vmm`: a file-capped binary runs in the
loader's secure-execution mode and cannot resolve the `libkrun*.so` files beside
it. Rootfs and stack cleanup runs through `fg_vmm --rm-tree`, which enters the
same user-namespace mapping so mapped subuid-owned files chowned by a guest are
removed cleanly.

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

`--token-registries` enables anonymous pull-token requests for registries that
return a standard `401` `WWW-Authenticate: Bearer` challenge. There is no
hard-coded registry allowlist in `flc`; the deployed systemd unit passes
`--token-registries=docker.io,ghcr.io` by default, and operators can append
other registries such as `codefloe.com`. Private registry credentials remain
unsupported.

`--vm-dir` holds the extracted rootfs, stack definitions and logs (the working
set, on fast storage). `--oci-dir` holds the downloaded layer blob cache
(read-mostly bulk storage — a slower disk is fine); the transient extraction temp
lives under `<vm-dir>/oci-tmp`. Only `--vm-dir` needs the `nosuid,nodev,noexec`
hardening. Each `flc` instance owns its `--oci-dir`; sharing one cache directory
between multiple instances is unsupported. Cached layer blobs are verified against
manifest size and digest, with corrupt entries automatically redownloaded.
Layer expansion (gzip and zstd) is fail-closed and bounded (defaults: 128
layers, 4 GiB per expanded layer, 16 GiB cumulative expanded bytes, 100:1
compression ratio); see [CAVEATS §22](CAVEATS.md) for details.

The hypervisor is **not meant to be exposed publicly**: it has no authentication
and manages privileged networking. Keep it on a private LAN segment or behind a
VPN.

## API

All operations are stack-oriented (a stack is a compose-style set of services,
stored as JSON). The UI converts YAML to JSON client-side.

```
GET    /api/v1/stack            list stacks with derived state
GET    /api/v1/stack/{id}       fetch a stack definition
POST   /api/v1/stack            create/update a stack
DELETE /api/v1/stack/{id}       stop and delete a stack
POST   /api/v1/stack/start      start a stack (topological order)
POST   /api/v1/stack/stop       stop a stack (reverse order)
POST   /api/v1/stack/logs       per-service log tails
GET    /api/v1/br               list Linux bridges
GET    /api/v1/host             hypervisor host name (browser tab title)
```

## systemd

Install with the standalone installer (it downloads the latest release and
prompts for the service user, dirs and API host, then writes
`/etc/systemd/system/flc.service`):

```bash
curl -fsSL https://raw.githubusercontent.com/vaccovecrana/frag-falcon/main/deploy/setup.sh -o /tmp/ff-setup.sh
sudo bash /tmp/ff-setup.sh
sudo systemctl enable --now flc
```

Re-run it to upgrade; it reuses the settings from the installed unit and stages
and renames the new binaries into place. See
[docs/20-deployment.md](docs/20-deployment.md) for the flags and defaults.

Note: the unit sets `KillMode=process`, so `systemctl stop flc` /
`systemctl restart flc` leave running VMs alive; they are independent launcher
processes and a restarted `flc` re-adopts them. The first upgrade from an older
unit without that setting can kill running stacks once. `systemctl kill flc` and
host shutdown still kill VMs, and only VMs still alive at restart are re-adopted
(see [CAVEATS §19](CAVEATS.md)).

## UI

The Preact SPA is bundled into `flc` (see `ff-ui/`). Browser E2E tests and a
visual-audit capture run against a live hypervisor:

```bash
# one-shot: builds, starts a throwaway backend, runs the suite, tears down
ff-test/e2e.sh

# or, with a hypervisor already running on 127.0.0.1:7070
npm --prefix ff-ui run test:e2e   # assertions (or: gradle :ff-ui:e2eTest)
npm --prefix ff-ui run visual     # per-screen screenshots (or: gradle :ff-ui:visual)
```

The visual capture walks each screen/state at desktop (1440×950) and mobile
(390×844) viewports and writes full-page PNGs to
`ff-ui/build/test-artifacts/visual/<state>-<viewport>.png`. For a deterministic
*empty* landing shot, run the hypervisor with a fresh `--vm-dir`. `FF_UI_URL`
overrides the target.

Build-only CI can skip the KVM/caps/network tests:
`gradle :ff-test:test -PskipPrivilegedTests` (or `FF_SKIP_PRIVILEGED_TESTS=1`).

## Layout

```
ff-jni    Host primitives (JNI): process spawn, kernel-confined tar extraction,
          bridge discovery; the C VM launcher; vendored libkrun libs.
ff-api    Domain model, VM lifecycle, stack model + supervisor, the ronove REST
          API, and the OCI client.
ff-app    Packaging: the GraalVM native executable and the release distribution.
ff-ui     Preact SPA (the ff-* design system), bundled into `flc`.
ff-test   Integration and security tests.
```

See `PLAN.md` for the migration roadmap and `CAVEATS.md` for integration caveats
(host-directory volumes, bounded logs, kernel-confined extraction, and more).

## License

Apache License 2.0 — see [LICENSE](LICENSE).
