# CAVEATS.md — libkrun integration caveats & local patches

Non-obvious behaviours we had to work around while wiring frag-falcon to
libkrun 2.0. Each entry says what the constraint is, why it exists, and what we
do about it.

> The **user-facing guide** lives in `docs/` (published to GitHub Pages). It
> summarizes and links here for depth — keep it in sync when this file or
> `README.md` changes.

---

## 1. libkrun's guest DHCP retry and lease renewal (upstream PR #917)

**Problem.** The in-guest init (`init/init-binary/src/dhcp.rs` in libkrun) sent
**one** `DHCPDISCOVER`, set `SO_RCVTIMEO = 100 ms`, and on timeout returned
success without an address. With a raw TAP on a bridge, the tap only gains
carrier when libkrun opens it at VM start, and the bridge needs a moment
(~1 s for a plain bridge, up to ~4 s with STP) before it forwards — so that one
packet is reliably lost. Once acquired, the lease was never renewed, so a router's
DHCP server could drop the VM from its active-client list after expiry.

**Fix.** Upstream libkrun
[PR #917](https://github.com/libkrun/libkrun/pull/917) adds retransmission of the
initial `DISCOVER`/`REQUEST` exchange and RFC 2131 T1/T2 lease renewal/rebind.
Both are opt-in behind the `dhcp_renew` init builder setting. `fg_vmm` enables
both with:

```c
krun_init_builder_dhcp(&init_builder, true);
krun_init_builder_dhcp_renew(&init_builder, true);
```

**Apply / rebuild / re-vendor.**

```bash
# 1. Build libkrun (libkrun-build pins the merge commit for PR #917)
cd ../libkrun-build
./build-libkrun.sh --skip-fw --no-apt

# 2. Copy the rebuilt libraries and headers into this repo
cp out/lib/x86_64-linux-gnu/libkrun_init.so.0.1.0 \
   /path/to/frag-falcon/ff-jni/src/main/resources/io/vacco/ff/libkrun_init.so.0
cp out/lib/x86_64-linux-gnu/libkrun.so.2.0.0 \
   /path/to/frag-falcon/ff-jni/src/main/resources/io/vacco/ff/libkrun.so.2
cp out/include/libkrun_init.h /path/to/frag-falcon/ff-jni/src/vmm/include/libkrun_init.h
cp out/include/libkrun.h /path/to/frag-falcon/ff-jni/src/vmm/include/libkrun.h
```

**Consequence.** If no DHCP server answers, the guest waits up to 8 s before
booting the workload. Acceptable for interactive/bridged VMs; revisit if boot
latency matters. Once a lease is acquired, the guest renews it at T1 and rebinds
at T2 for as long as the workload runs.

---

## 2. `krun_vmm_run_and_exit` never returns — one process per VM

libkrun calls `libc::_exit(exit_code)` when the guest shuts down
(`src/libkrun/src/vmm/mod.rs`), so the launcher process terminates on guest exit.
A VM must never run in the hypervisor's JVM. `ff-jni`'s native `fg_vmm` hosts
exactly one VM per process; the hypervisor spawns/supervises it.

---

## 3. A TAP can only be attached by one process (`EBUSY`)

libkrun opens the TAP by name with `TUNSETIFF`. If the launcher also holds the
tap open (e.g. to keep carrier up), libkrun gets `EBUSY`. The tap must be
created **persistent** by a separate privileged step, with its fd closed, before
the VM starts. That's why the launcher has `--tap-up`/`--tap-down` utility modes
and production lets the service hypervisor (running as the unprivileged service
user with systemd `AmbientCapabilities=CAP_NET_ADMIN`) own the tap lifecycle.

The launcher also cleans up its own TAP on exit, because it cannot otherwise:
libkrun `_exit()`s the process on guest exit (§2), so no `atexit` handler runs.
Before `setup_namespaces()` (while it still holds host-netns `CAP_NET_ADMIN`)
`fg_vmm` forks a **TAP watcher** that holds a pipe whose write end stays open in
the launcher; when the launcher dies for any reason — guest exit, SIGTERM,
crash — the pipe hits EOF and the watcher deletes **exactly that TAP by ifindex**.
Scoping by ifindex means a TAP recreated for a restarted VM (new ifindex) is
never deleted by a stale watcher. `--tap-up` is idempotent (it clears any stale
device before creating), so a restart never trips over a lingering TAP.

The watcher is a fork (no exec) of the launcher, so it shares the launcher's
command line; it sets its own process name to `<vmid>-watch` (`prctl(PR_SET_NAME)`)
so `ps` does not show two identical `fg_vmm` entries. VM discovery still matches
the launcher's exact `comm` (the VM id), so the watcher is ignored.

**Deletion and stop semantics.** `fg_tap.c` deletes with `RTM_DELLINK` and waits
for the netlink ACK with a bounded 2 s timeout instead of fire-and-forget; it
treats `ENODEV`/`ENOENT` (already absent) as success and verifies the interface
name is gone before returning. `--tap-up` clears any stale device first and
deletes the newly created persistent TAP if bridge attachment fails;
`create_tap_device` also cleans up a partially configured persistent TAP if
socket/flag setup fails. Java `FgVmSvc.stop(vmid, tapName)` always attempts TAP
cleanup even when the launcher is already stopped, retries bounded for the
launcher/watcher race, and surfaces failures. `FgStackSvc.stop` attempts every
service, collects failures into one aggregate error, and still releases its
locks in `finally`; on failure the service is marked `failed` with the error.
`FgStackSvc.delete` stops before removing files, so a failed stop/TAP cleanup
aborts the delete and leaves the stack definition in place for retry.

---

## 4. File capabilities break `LD_LIBRARY_PATH` and `$ORIGIN`

A binary with file capabilities (e.g. `cap_net_admin+ep` on `fg_vmm`) runs in the
loader's **secure-execution mode**, where `LD_LIBRARY_PATH`/`LD_PRELOAD` are
ignored **and `$ORIGIN` in `RPATH`/`RUNPATH` is ignored too**. The launcher:

- links `libkrunfw.so.6` **directly** (a `DT_NEEDED` entry, via
  `-Wl,--no-as-needed`) so libkrun's `dlopen("libkrunfw.so.6")` finds the
  already-loaded soname, and
- builds with **both** an absolute `RUNPATH` to the vendored lib dir
  (`$(abspath $(LIBDIR))`) **and** `$ORIGIN`.

The absolute entry only helps where that path exists — i.e. the build machine, for
the dev/test flow. It does **not** make a file-capped binary relocatable:

- **Production** (systemd, rootless): the unit grants the capability via
  `AmbientCapabilities=CAP_NET_ADMIN`, which does **not** trigger secure-execution
  mode. `$ORIGIN` then resolves the sibling `libkrun*.so` files, so the flat
  distribution works from any directory. **Never `setcap` the deployed `fg_vmm`**:
  the file cap forces secure mode and the launcher fails to load `libkrun.so.2`.
  (Running as root also works: no capabilities are involved, so `$ORIGIN` is used.)
- **Development/tests** (`gradle run`, `gradle :ff-test:test`, `npm run
  test:e2e`): the launcher is `setcap`'d and run from the build tree, so secure
  mode ignores `$ORIGIN` and the absolute vendored-lib `RUNPATH` is what resolves
  the libs.

**Gradle copies silently drop the capability.** Any `Sync`/`copy` (e.g.
`installNative`, `processResources`) overwrites `fg_vmm` and strips its caps, so
unprivileged runs then fail with `Operation not permitted` on tap creation.
Re-apply with `sudo bash ff-jni/setup-caps.sh` after every launcher rebuild (it
caps every known copy); `gradle :ff-jni:setupCaps` does the same when the
invoking shell already has root/passwordless sudo.


---

## 5. File capabilities make the launcher non-dumpable (`/proc/environ`)

A process that gains file capabilities has `dumpable=0`, so
`/proc/<pid>/environ` is root-only. Our `/proc` VM re-discovery can't read it as
a normal user. The launcher sets its process name to the VM id
(`prctl(PR_SET_NAME)`), and `FgProc.pidOf` matches on `/proc/<pid>/comm`
only; `FgProc.matchesVm` reads only `comm` (no environment fallback).

---

## 6. Every unprivileged VM uses user + mount namespaces

Every VM enters a private mount namespace (`CLONE_NEWNS` as root,
`CLONE_NEWUSER|CLONE_NEWNS` unprivileged), whether or not it has host-directory
volumes. Host-directory volumes are bind-mounted into the rootfs dir inside that
namespace; libkrun's virtiofs passthrough follows host submounts, so the guest
sees them with no guest-side mount. The unprivileged user namespace is also what
gives the virtiofs server the credentials/capabilities needed for guest-root
runtime `chown` (even on volume-less images such as nginx-based services). Root
already has `CAP_CHOWN`, so the root path only enters a mount namespace. Notes:

- `unshare(CLONE_NEWUSER)` discards host-namespace capabilities. Persistent TAPs
  are therefore created with the service user as owner via `TUNSETOWNER`
  (`ff-jni/src/fg/fg_tap.c`), allowing the launcher to attach them from inside
  its user namespace without host-netns `CAP_NET_ADMIN`. TAPs are recreated by
  `--tap-up` before each VM start. The TAP cleanup watcher is forked before
  `setup_namespaces()` so it keeps host-netns `CAP_NET_ADMIN`.
- Read-only volumes are remounted RO at the top level; nested submounts inside a
  volume stay writable (would need `mount_setattr(2)`/`AT_RECURSIVE`).
- libkrun's virtiofs switches its effective uid/gid to the guest's per request,
  so an image that `chown`s to a non-root uid (most Docker images) needs a
  **subuid/subgid range** mapped into the launcher's user namespace. The launcher
  does this with `fg_usermap` — a small helper carrying `cap_setuid,cap_setgid`
  (installed `root:<service-user>`, mode `0750`) that reads the user's range from
  `/etc/subuid`/`/etc/subgid` and writes the launcher's `uid_map`/`gid_map`. Both
  files are looked up by the caller's username or numeric **UID** (never primary
  GID), so a user whose UID and GID differ gets only their own ranges. An
  unprivileged process cannot write a *range* itself (the kernel requires
  `CAP_SETUID` in the parent user namespace), which is why the helper exists.
  Map writes (`setgroups`, `uid_map`, `gid_map`) are full-write/EINTR/close
  checked; a parse/I/O/map-write failure makes `fg_usermap` exit with a distinct
  nonzero status and `fg_vmm` aborts with exit `125` and the failing path/errno.
  Only a missing helper or a genuinely absent/matching-empty range falls back to
  a **single-uid map** (guest uid 0 only) with a warning; images running as
  non-root uids then fail with `chown: Invalid argument`. See `deploy/setup.sh`.
- Host-volume ownership must match that mapping: guest `0` maps to the service
  user's UID/GID, and guest `N >= 1` maps to `subuid/subgid start + (N - 1)`.
  Existing host data owned by unrelated UIDs (for example `root` or a legacy
  container user) must be remapped before migrating. See
  [docs/20-deployment.md](docs/20-deployment.md#volume-ownership-and-uid-mapping).
- Guest `chown` can create rootfs entries owned by mapped subuids, which the host
  service user cannot delete directly. Rootfs/stack cleanup therefore runs
  through `fg_vmm --rm-tree <path>`: it enters the same user/mount namespace and
  mapping, then recursively removes entries with fd-based `openat`/`unlinkat`
  operations without following symlinks. `FgDockerIo` extraction,
  `FgStackSvc.update()` and `FgStackSvc.delete()` use this helper and propagate
  failures. Ordinary temp/blob cleanup still uses `FgIo.delete`.

---

## 7. `ETXTBSY` when spawning an extracted launcher (historical)

Earlier builds extracted the launcher resource to disk; writing it with an
unclosed `OutputStream` left the file open for writing, so `execve` failed with
`Text file busy`. Current builds ship native artifacts flat beside `flc` and
resolve them through `FgNative` without resource extraction, so this is no longer
part of the launch path. The general rule still applies to any executable written
at runtime: close the output stream before executing it.

---

## 8. Test-bridge specifics (`virbr0`)

`virbr0` (libvirt's default network) has **STP enabled**, adding ~4 s before a
newly attached port forwards — covered by the 8 s DHCP retry window above. It
runs `dnsmasq` on `:67`, so no extra DHCP server is needed. `docker0` has **no**
DHCP server and is unsuitable. Tests require `cap_net_admin` on the launcher
(`sudo bash ff-jni/setup-caps.sh`); the boot/network tests hard-require the full
platform and fail when it is missing (see §17). Build-only runs exclude
privileged tests with `-PskipPrivilegedTests`.

---

## 9. VM discovery is by process name; the spawn intermediate is reaped

The hypervisor spawns each VM launcher via `posix_spawn`; the launcher then
**detaches itself** (see §19), so it is reparented to init/subreaper and is
**never** a child of the JVM. Because it is reparented, the host cannot
`waitpid()` on the launcher and needs no reaping loop for it.

There is, however, a short-lived **posix_spawn intermediate** that *is* a child
of the JVM: the process that execs `fg_vmm`, then double-forks and `_exit()`s.
The JDK sets `SIGCHLD` to `SIG_DFL` and only `waitpid()`s the pids it tracks via
`ProcessHandleImpl`, so this intermediate would otherwise linger as a zombie for
the JVM's lifetime. `spawn_process` reaps it on a **detached native thread**
(`waitpid(pid)`), leaving the JDK's own children untouched. (The old
`waitpid(-1)`-based `FgProc.reap()`/`reapChildren()` was removed because it could
steal the JDK's children.)

The child also closes every inherited fd ≥ 3
(`posix_spawn_file_actions_addclosefrom_np`), so a detached launcher never holds
host sockets — notably the API listening port — after the JVM exits.

VM discovery uses **only** the process name: the launcher sets
`/proc/<pid>/comm` to exactly the VM id (passed as `--vm-id`); there is no
environment-based fallback. `FgProc.pidOf` still filters zombie entries
defensively (reads `/proc/<pid>/stat`), so a transient zombie of *any* origin
is not mistaken for a running VM.

`FgVmSvc.start` waits a bounded 2 s (50 ms poll) for discovery and throws an
actionable `IllegalStateException` naming the VM id and log path on timeout (it
never returns `-1` as an apparent pid). If TAP setup, `spawn`, or discovery
fails, `start` rolls back the TAP it attempted to create; a rollback failure is
attached as a suppressed exception so the primary error is preserved.
`FgStackSvc.start` records the failure in its per-service live state as
`failed` with the error message and releases its claims.

---

## 10. Not intended to be a public service

frag-falcon has **no authentication** and manages privileged VM networking. It
must never be exposed publicly; run it behind a private LAN segment or a VPN.

---

## 11. Stack model is a compose subset (with extensions)

- `resources: { vcpus, ramMib }` is a **frag-falcon extension**, not standard
  docker compose. When omitted, a service gets **1 vCPU / 512 MiB**.
- `ports` and `networks` are **ignored**. Each VM gets its own bridge IP, so it
  owns its port space; the UI renders the ports the OCI image declares
  (`ExposedPorts`). Publishing/NAT is the operator's concern.
- `restart` omitted or blank means no automatic restart (same as `no`). The UI's
  new-stack template explicitly selects `unless-stopped`; it is stored only when
  set.
- `restart: on-failure` is treated as `always`: the supervisor polls `/proc`
  (single mechanism for fresh and re-adopted VMs) and has no exit code.
- A VM's id is `toHex((stackId + serviceId).hashCode())` (no bookkeeping);
  unlike a random id, a cross-service collision is theoretically possible.
- **`entrypoint`/`command` follow Docker semantics**, resolved in one place
  (`FgVmLaunch.command`): a service `entrypoint` replaces the image
  `Entrypoint`; a service `command` replaces the image `Cmd` **while keeping the
  image `Entrypoint`**. Both unset → image `Entrypoint` + image `Cmd`; image
  `Cmd` only (no entrypoint) → the command is `argv[0]`. The stack service
  overrides are carried through `FgVm` unmerged so the resolver has both the
  image metadata (`image.json`)   and the overrides. Without this, a compose file
  that sets only `command` (as some Compose exporters do) would drop the image entrypoint
  and fail to run the workload. `Entrypoint`/`Cmd` elements are opaque argv
  strings: empty and whitespace-only values are preserved verbatim (for example
  `crow-entrypoint.sh "" /bin/crow-agent`); only null and NUL-containing entries
  are rejected as malformed.
- **`environment` also follows Docker semantics**, resolved in `FgVmLaunch.env`:
  image `ENV` is inherited and service `environment:` entries override per key.
  The merged list is **de-duplicated** (service wins) because the guest init
  keeps the *first* occurrence of a key — without dedupe a pre-baked `PATH`/
  `LD_LIBRARY_PATH` would silently ignore the user's override. A bare key
  (no `=`, e.g. `- FOO`) is emitted as `FOO=` (empty value, present) with a
  warning; it is **not** a host-environment passthrough.
- **Image references require an explicit registry host** (validated by
  `FgImageRef` before save/start and before any registry request). Docker Hub
  short names are **not** normalized: use `docker.io/library/<name>:<tag>` for
  official images (for example `docker.io/library/alpine:latest`), and include
  the registry for other images (for example `ghcr.io/org/img:tag`). The host
  must be host-like (contains `.` or `:`, is `localhost`, or is a bracketed IPv6
  literal); explicit ports, IPv4, `localhost`, and bracketed IPv6 are supported.
  Short/unqualified references (`alpine`, `alpine:latest`, `library/alpine`,
  `excalidraw/excalidraw:latest`, `myregistry/repo`) are rejected, as are
  schemes, userinfo, query/fragment characters, and digest references
  (`@sha256:...`, unsupported for now). The entered reference string is
  preserved verbatim in stack metadata and `image.source`; a missing tag still
  defaults to `:latest` internally for the pull, and no `library/` namespace is
  inserted automatically. Host case is preserved in stored references and
  matched case-insensitively for auth/identity.
- **`working_dir`** is resolved in `FgVmLaunch.workingDir`: a non-blank service
  `working_dir` overrides the image `WorkingDir`; otherwise the image value is
  inherited. When neither is set, `--workdir` is omitted and `fg_vmm` defaults to
  `/`. Non-blank values must be absolute. Unlike
  Docker, missing directories are not created automatically: the resolved
  working directory must exist in the image rootfs or volume mount path, or
  service start fails with an explicit error. This validation runs in
  `FgVmSvc.validateWorkingDir` and in `fg_vmm` before boot.
- **Stack definitions are validated before they are saved or started** in Java
  by `FgValid`. The rules enforce: a valid stack id; a non-empty
  service map; per service a non-blank valid image reference with an explicit
  registry host (see above), a
  known `restart` policy, absolute non-blank `working_dir`, well-formed volumes
  (`HOST:GUEST[:ro]`, absolute guest path, existing host dir, unique guest paths),
  well-formed environment entries (unique keys), non-blank
  `entrypoint`/`command`/`depends_on`, and sane `resources` (vCPUs ≥ 1, RAM ≥ 128
  MiB); plus cross-service rules (every
  `depends_on` target exists; no dependency cycles). Failures are bridged to
  `RvValidation`s (our `ff.stack.*` keys, positional `params`) and returned as a
  **400** with the `RvResult` envelope, so the UI renders them via its i18n
  templates. This catches malformed definitions at the edge, before any
  provisioning/boot work.

---

## 13. Image extraction is kernel-confined (host-escape defense)

OCI layers arrive as tar archives from untrusted registries. The old cpio
model did **not** make extraction safer — the risk is host-side extraction, not
the image format. libkrun's virtiofs is already symlink-safe at runtime
(`readlinkat` returns the target string; `lookup` is `O_NOFOLLOW`), so the
boundary is **extraction**.

`ff-jni`'s extractor (`fg_extract.c`, with tar parsing in `fg_tar.c` and removal
in `fg_remove.c`) extracts each layer with **`openat2(RESOLVE_IN_ROOT |
RESOLVE_NO_MAGICLINKS)`**: every path is resolved as if chrooted into the rootfs,
so `..` and absolute targets can never leave it. Extraction is also fail-closed
on the tar structure itself:

- Tar headers are checksum-verified (unsigned sum with the checksum field as
  spaces, plus a signed-sum fallback for legacy writers) and numeric fields
  (octal or positive base-256) are parsed with overflow/bounds checks. Invalid
  octal digits, negative/overflowing values, oversized PAX metadata and
  header-declared sizes outside the structural limit fail provisioning.
- Truncated archives fail instead of being treated as clean EOF: a short
  header/data/padding block, a missing end-of-archive marker, or a single
  zero block is rejected (`EIO`/`EINVAL`). A complete archive carries the
  standard two 512-byte zero end blocks.
- PAX (`x`) and global (`g`) extended headers are parsed strictly: record
  lengths, trailing newlines and `key=value` syntax must be valid, keys and
  interpreted string values (`path`, `linkpath`) must not contain NUL bytes,
  and PAX `size` must be a non-negative decimal value within bounds.
  Binary/NUL values for ignored keys (such as `SCHILY.xattr.*` file
  capabilities) are accepted and ignored; extended attributes are not applied.
  PAX metadata payloads are capped before allocation, and metadata is read in
  full rather than silently truncated.
- Entry paths: relative, no `..`, no leading `/`, and at most 4095 bytes —
  otherwise provisioning fails (overlong paths return `ENAMETOOLONG`). Path
  validation runs before whiteout handling.
- Symlink **targets** are stored verbatim (e.g. Alpine's `etc/mtab -> ../proc/mounts`
  and `/sbin/blkid -> /bin/busybox`), because a target is just data the guest
  resolves inside its own root.
- Hardlink sources must resolve inside the root; absolute hardlink targets are
  rejected.
- Device/FIFO entries are skipped (no `mknod`); any declared data bytes for
  skipped or whiteout entries are still consumed to keep the stream aligned.
- Directory entries require an existing directory or create one; a
  directory-over-file/symlink collision fails with `ENOTDIR` instead of
  treating `EEXIST` as success. File/symlink/hardlink entries replace existing
  non-directory entries after a checked `unlinkat` (only `ENOENT` is ignored),
  and directory collisions fail with `EISDIR`/the underlying error.
- Whiteout and opaque-directory cleanup removes entries through
  fd-relative, no-follow operations with dynamically grown entry lists (no
  fixed 4096-entry cap), checks allocation/read/unlink errors, treats only
  `ENOENT` as a successful no-op, and bounds recursive removal depth (256).
  Any other removal/read/open failure fails provisioning.
- Any violation fails provisioning (no silent skip).
- Volume mount points created by the launcher use the same confined `mkdir`
  (no traversal through a host symlinked ancestor).

---

## 12. Bounded log ring (launcher-owned)

The launcher redirects the guest console to a pipe; a reader thread keeps the
last `--log-lines` (default 4096) lines in memory and rewrites `vm.log`
**atomically** (temp + rename) every ~500 ms and every 64 new lines. The file is
therefore bounded, and it survives hypervisor restarts (the launcher owns it).
`FgVmLaunch` passes `--log-file <service>/vm.log --log-lines 4096`.

**Flush on exit.** libkrun ends the launcher with `libc::_exit()` (`vmm/mod.rs`),
which runs no atexit handlers/destructors, so the ring used to miss the final
lines — a fast-exiting workload (e.g. `cowsay` printing and quitting) could log
nothing at all. The launcher now **interposes `_exit`** (its own definition,
linked with `-rdynamic` so it wins over libkrun's `_exit@GLIBC_2.2.5`
reference): the hook drains whatever is still buffered in the console pipe,
folds the last partial line into the ring, flushes it, then calls
`exit_group(2)`. Only messages still inside libkrun's virtqueue at shutdown can
be lost.

Trade-off: messages beyond the last N are dropped (acceptable given the intent —
containers ship their own telemetry).



---

## 14. Packaging: flat layout, rootless by design

The release is a flat `tar.gz`: the GraalVM native `flc` plus `fg_vmm`,
`fg_usermap`, `fg_jni.so` and the libkrun shared objects in the same directory.
At runtime the executable resolves that directory via `/proc/self/exe` (override
with `FF_NATIVE_DIR`); there is no resource extraction.

The hypervisor runs **unprivileged**. Privilege is delegated to the OS once
(see `deploy/setup.sh` and `deploy/flc.service`):

- the `fg_vmm` launcher receives `cap_net_admin` for TAP create/attach/open from
  the systemd unit's `AmbientCapabilities=CAP_NET_ADMIN` — never `setcap`, which
  forces the loader's secure-execution mode and breaks `$ORIGIN` (see §4);
- the `fg_usermap` helper carries `cap_setuid,cap_setgid` (root-owned, mode
  `0750`) and maps the service user's `/etc/subuid`/`/etc/subgid` range into each
  launcher's user namespace so guest images can run as arbitrary uids (§6);
- the service user is in the **`kvm`** group (`/dev/kvm`);
- the systemd unit sets `KillMode=process` so stopping/restarting `flc` leaves
  daemonized VM launchers running (see §19);
- the VM storage dir is mounted `nosuid,nodev,noexec` host-wide (fstab/.mount).

**The hypervisor refuses to start without it.** `FgContext.init()` checks
`CAP_NET_ADMIN` up front (via `FgNetCap`: the process effective set from systemd
`AmbientCapabilities` or root, or the development/test `cap_net_admin` file
capability on `fg_vmm`) and aborts with an actionable error if absent — a launcher
that cannot create TAPs cannot run any stack. This replaces the previous behavior
where a missing capability caused the supervisor to retry a doomed start in a loop.
A failed start now also clears the service's monitor, so `restart:` governs
post-success exits only.

**Namespaces + KVM.** Every unprivileged VM launcher enters a user+mount
namespace (`unshare(CLONE_NEWUSER|CLONE_NEWNS)`) and immediately maps the service
user's subuid/subgid range via `fg_usermap` so the guest can run as arbitrary
uids (see §6). This works with KVM and with persistent TAP devices (created with
the service user as TAP owner), provided the namespace is created **before any
threads** — the log-ring thread starts after `setup_namespaces()` for exactly
this reason (previously `--volume` together with `--log-file` failed with
`EPERM`). Root launchers enter only a mount namespace. Cleanup of guest-writable
trees likewise runs inside the same namespace mapping via `fg_vmm --rm-tree`.

**Development** uses the same unprivileged model: run
`sudo bash ff-jni/setup-caps.sh` after each launcher rebuild to re-apply
`cap_net_admin` to `fg_vmm` and `cap_setuid,cap_setgid` to `fg_usermap` (Gradle
copies strip file capabilities).

## 15. Container rootfs is writable but "eventually ephemeral"

The guest's rootfs is a host directory shared over virtiofs. Guests can write it
(creation, overwrite, system paths) — but writes land in the shared directory and
**persist across restarts**; they are discarded only when the image reference is
upgraded (`update` re-extracts). Only explicitly mounted volumes are durable.
Treat image-relative state as "eventually ephemeral".

The model has three consequences:

- **Read-only files.** The launcher is unprivileged, so guest-root writes are
  checked against the service user's host DAC; files an image ships `0444`
  (e.g. `/etc/resolv.conf`) could not be overwritten. The extractor now adds
  owner bits (`S_IWUSR` on files, `S_IRWXU` on dirs) so containers can rewrite
  read-only files and initialize system paths at boot. Group/other mode bits
  are unchanged.
- **Rootless ownership policy.** Host-side OCI extraction runs in the
  unprivileged hypervisor JVM without `CAP_CHOWN`. In that rootless path the
  extractor deliberately does **not** attempt `fchown`: every extracted file,
  directory and symlink is owned by the service user's UID/GID, which maps to
  guest `0:0` (guest root). Image-declared tar UID/GID ownership is therefore
  not preserved; images that expect pre-owned non-root paths must `chown` them
  at runtime (the launcher's user namespace maps guest UIDs/GIDs via
  `/etc/subuid`/`/etc/subgid`, so guest-root runtime `chown` works) or use
  volume ownership mapping (see `docs/20-deployment.md`). When the extractor
  runs as root (for example a privileged test), it preserves tar-declared
  ownership with checked `fchown`/`fchownat` calls and fails extraction on
  error. Hardlinks share their target inode's ownership; all `fchmod`/
  `fchown`/`unlinkat` errors are checked and fail extraction.
- **Persistence threat model.** A guest can plant setuid binaries, device nodes
  (via `mknod`) and executables in the shared dir; because the virtiofs
  passthrough runs as the service user, host-side processes touching that dir
  could weaponize them. Mounting the vm dir `nosuid,nodev,noexec` (host-wide)
  neutralizes that. The hypervisor only *audits* the flags at startup and warns;
  it never mounts. Planted **symlinks** are not affected by mount flags —
  treat the vm dir as hostile (don't run symlink-following tools over it).

## 16. API error contract: `RvResult` envelopes

Every REST endpoint returns a **JSON body on both success and failure** — an
`RvResult` subclass defined in package `io.vacco.ff.dto` at
`ff-api/src/main/java/io/vacco/ff/dto/` (e.g.
`FgStackListResult { List<FgStackStatus> stacks }`). On failure the same DTO is
returned with `error` set and, for validation failures, `validations` populated
(`RvValidation`: `key` + `params` + optional `name`). This is why there is no
`fail(status, e)` helper that returns an empty body.

Services signal validation failures with `FgValidationException` (carrying
`RvValidation`s); the API layer maps them onto the result DTO. The frontend
bundle carries sentence templates per `key` (`ff-ui/src/i18n.ts`), so the
backend stays locale-agnostic. Note: the generated TypeScript types `params` as
a `Map`, but the wire format is a plain JSON object — read it defensively
(`ff-ui/src/i18n.ts`).

The frontend unwraps envelopes in `ff-ui/src/api.ts` and raises any `error`/
`validations` as an error **toast** (background polls stay silent).

## 17. Test platform requirements (reproducing the suite)

The E2E (`ff-ui/test/*.test.mjs`) and integration (`ff-test`) suites now
**hard-require** the full platform — they fail rather than skip when it is
missing:

- a Linux bridge, default **`virbr0`** (libvirt's default network; `docker0` has
  no DHCP server). Override with `FF_E2E_BRIDGE`;
- **`/dev/kvm`** access (be in the `kvm` group);
- **`cap_net_admin`** on `fg_vmm` (`sudo bash ff-jni/setup-caps.sh`, re-run after
  any launcher rebuild);
- network access (image pulls).

Build-only CI (no KVM/caps/bridge) can exclude the privileged tests with
`gradle :ff-test:test -PskipPrivilegedTests` (or `FF_SKIP_PRIVILEGED_TESTS=1`).

`ff-test/e2e.sh` automates the browser suite: it builds the bundle + app,
applies the launcher capability, starts a backend on a throwaway `--vm-dir`,
runs `npm run test:e2e`, and tears the backend down on exit. Override the port,
vm-dir or bridge via `FF_E2E_PORT`, `FF_E2E_VM_DIR`, `FF_E2E_BRIDGE`; set
`SUDOPW` to auto-apply caps, `SHOW_LOG=1` to follow the backend log, and
`KEEP_VM_DIR=1` to inspect the run's storage.

## 18. Operation locking and concurrent provisioning

Mutating a stack service is serialized by a **per stack-service lock**
(`FgStackSvc.active`, a `ConcurrentHashMap.newKeySet()`): `start`, `stop`,
`update`, `delete`, and the supervisor's restart all claim the key
`stackId/service` before doing work. A second concurrent request is rejected
with **HTTP 409** (`FgStackSvc.FgBusyException` → `RvResult` body), so UI
double-clicks and rapid API calls can't race. `status()` reflects an in-flight
operation as `provisioning` so the UI can disable its actions.

Provisioning is additionally serialized **per image reference**
(`FgVmSvc.provisioningLocks`): two services pulling the same image share the
blob store, so their extractions must not overlap. Each extraction also uses a
**unique** temp dir under the shared `oci/tmp` (`FgOciStore.newTmpDir`), removed
in a `finally`; `FgIo.delete` is race-tolerant (`deleteIfExists`), so a
concurrent delete never logs a stack trace.

Before this, `start()` (stack-op worker) and the supervisor's `tick()` could
both launch the same service, and the two extractions clobbered the shared
`tmp/unzipped` dir (`NoSuchFileException`). See
`FgOciConcurrencyTest`, `FgImageExpandTest`.

## 19. VM launchers are daemonized (survive a hypervisor restart)

The launcher **daemonizes itself inside `fg_vmm`'s `main()`**: it `setsid()`s and
**double-forks** there, while the process is still **single-threaded**. The
intermediate and original processes `_exit(0)`, so the real launcher is
reparented to init/subreaper and is **not** a descendant of the hypervisor. This
is what lets VMs survive the hypervisor going away: a restarted `flc` re-adopts
running VMs from `/proc` by process name (`/proc/<pid>/comm` == the VM id; see
`FgProc.pidOf`) in `FgStackSvc.reconcile()`, and reports them `running`. Logs in
the VM directory remain intact, and the supervisor continues applying each
service's `restart:` policy to the re-adopted VM.

**Re-adoption only adopts VMs still alive.** `reconcile()` matches live
`/proc/<pid>/comm` entries; if a guest exits while `flc` is stopped, there is no
launcher process left to discover, so the service is reported `stopped` and its
`restart:` policy is not resumed automatically until the stack is started again.

**systemd cgroup behavior and `KillMode=process`.** Being reparented (and in its
own session) does not escape systemd's service cgroup. systemd's default
`KillMode=control-group` sends SIGTERM/SIGKILL to **every** process in
`flc.service`'s cgroup on stop/restart — including the daemonized `fg_vmm`
launchers (and their TAP cleanup watchers) — which is why a restart used to take
down every running stack. Both `deploy/flc.service` and the unit generated by
`deploy/setup.sh` therefore set `KillMode=process`, so only the main `flc`
process is signalled and the VM launchers survive to be re-adopted by the next
`flc`. Do **not** use `KillMode=none`: it is deprecated and disables unit
process cleanup; `process` is the intended setting. `Type=simple`,
`AmbientCapabilities`, `CapabilityBoundingSet` and `Restart=on-failure` are
unchanged.

With `KillMode=process`, `systemctl stop flc` and `systemctl restart flc` leave
running VMs alive; systemd may log warnings about leftover processes remaining in
the unit's cgroup after the main process exits — those are the expected running
`fg_vmm` processes. `systemctl kill flc` signals the **whole cgroup** by default
and therefore kills the VMs too; use `systemctl kill --kill-whom=main flc` (or
stop stacks through the API) to signal only the hypervisor. Host shutdown/reboot
kills all processes regardless; VMs are not durable across a host reboot.

**Upgrades and atomic binary install.** `deploy/setup.sh` stages the extracted
release in a temporary directory on the same filesystem as `--install-dir` and
renames each file into place instead of extracting directly over `/opt/flc`. That
keeps running `fg_vmm`/`libkrun*.so` mappings on their old inodes (avoiding
`ETXTBSY`/`SIGBUS` from overwriting a busy executable or library) and preserves
`fg_usermap` ownership, mode and file capabilities. Already-running VMs keep
using the old binary image until restarted; new VMs use the new files. Before
stopping the service or extracting, the installer verifies the tarball's SHA-256
digest (explicit `--sha256`, the published `.sha256` asset, or the GitHub release
API asset digest for legacy releases) and aborts on a mismatch or missing digest;
release assets are immutable versioned `frag-falcon-<tag>.tar.gz` files. The
installer still stops a running `flc` before installing: on the first upgrade
from a unit that predates `KillMode=process`, that old unit's default
`control-group` kill can terminate running stacks once. Subsequent upgrades and
restarts use the new unit and preserve them. Existing manual installs should add
`KillMode=process` to their unit (or re-run the installer) and
`systemctl daemon-reload`.

The host JVM only **spawns** the launcher (`posix_spawn` via
`FgProc.spawn`/`FgJni.spawnProcess`); it never forks and never daemonizes.
It does not learn the launcher pid from the spawn call (there is no pid
handshake) — discovery is always `/proc` by name. `FgVmSvc.start` waits (bounded
poll) for `FgProc.pidOf(vmid)` to appear, since `/proc` is not populated until
the launcher has entered its namespaces and set its `comm`.

Because the launcher is reparented, the host **cannot `waitpid()` on it** — guest
exit is observed only through `comm` discovery. There is no `waitProcess` for the
launcher; a supervisor tick sees the process gone and restarts per `restart:`
policy. The posix_spawn *intermediate* is a JVM child and is reaped on a detached
native thread — see §9.

**Never `fork()` the JVM.** A raw `fork()` in a multithreaded process may only be
followed by async-signal-safe calls before `exec()`, and forking a running JVM
(JIT/GC/JVMCI) can corrupt JVM-internal state and crash **unrelated** threads.
This was observed for real: a former `spawn_process` double-forked from the JVM;
a concurrent launcher spawn during OCI layer expansion produced a `SIGSEGV` in
`FgJni.reapChildren` on the `ff-supervisor` thread (`RIP` in low memory, no
native frame — JVM native-entry corruption). The fix is architectural: the JVM
uses `posix_spawn` (`vfork`/`clone`-based, safe) and the daemonizing fork lives
in single-threaded `fg_vmm`.

**Development caveat — `gradle run`.** When the backend is launched via
`gradle run` and stopped with Ctrl-C, the **Gradle daemon tears down the app
JVM's process tree** (`ProcessHandle.descendants()`-style reaping on
cancellation) rather than just the JVM. The launcher's self-daemonization
reparents it out of that tree, so it **should** survive — but a build tool is not
a VM supervisor and its teardown semantics are not a supported VM lifecycle.
**Use `flc` (the installed launcher) or systemd with `KillMode=process` to verify
restart survival**, not `gradle run`. Treat child VMs under `gradle run` as tied
to the build session.

The Java boot tests (`FgTest.runVm`, `FgVmBootTest`) launch `fg_vmm` directly via
`ProcessBuilder` with `--foreground`, so it does **not** daemonize: the test
process stays the parent and can `waitFor()` the guest exit code.

## 20. OCI blob cache is split from the VM storage dir

The OCI layer blob cache (`blobs/`, keyed by registry digest, reused across VM
builds) is a **read-mostly bulk store** and can sit on slower media, while the
working set — the extracted rootfs, stack definitions, logs, and the transient
extraction temp — belongs on fast storage. `flc` therefore takes two required
paths: `--oci-dir` (the `FgOciStore` cache root, holding `blobs/`) and `--vm-dir`
(the working set, holding `<vm-dir>/oci-tmp/` for transient expanded layers).

Both are required and validated at startup. Only `--vm-dir` needs the
`nosuid,nodev,noexec` hardening (§14); the blob cache holds nothing executable and
is never exposed to guests. Extraction temp dirs are removed in a `finally`, and
`FgOciStore.sweepTmp()` clears any orphaned ones at startup.

**Cache ownership.** Each `flc` instance owns its `--oci-dir`. Sharing one OCI
cache directory between multiple `flc` instances is unsupported and has undefined
behavior; the per-digest download lock is in-process only and there are no
cross-process file locks.

**Blob integrity.** Cached layer blobs are validated before use: the entry must be
a regular file, match the manifest layer `size` when present, and match the
manifest digest computed over the raw compressed blob bytes (`sha256` or `sha512`;
malformed digests, unsafe path components, and unsupported algorithms fail closed).
Invalid cached entries are logged, deleted, and redownloaded automatically. Layer
downloads are serialized in-process per digest and write directly to the final
`blobs/<digest>` path; failed or partial downloads are deleted before retry. Each
blob gets one initial attempt plus up to three retries (four total) for network/IO
errors, truncated streams, and size or digest mismatches; non-retryable HTTP
responses (such as 401/404) fail immediately. All registry GETs require a 2xx HTTP
status, and the downloaded image config bytes are validated against the manifest
`config.digest` and optional `config.size` before parsing JSON. Expanded layer
output is separately bounded by the quotas in §22.

**Registry HTTP and JSON hardening.** The registry client uses explicit connect
and per-request timeouts, follows redirects iteratively with a bounded hop count,
resolves relative `Location` headers, rejects non-HTTP(S) schemes and HTTPS to
HTTP downgrades, and closes response bodies on every redirect/error path.
`Authorization` is forwarded only while redirects stay on the original origin;
cross-origin redirects (for example a registry blob redirect to a CDN) strip it.
Manifest, index, image-config, and auth-token JSON are shape-validated with
actionable errors naming the source/field: required `config`/layers/digests must
be present and well-typed, descriptor sizes must be non-negative integers, and
auth tokens must be non-blank strings. Optional/nullable OCI fields remain
accepted (`platform` on index descriptors, nullable image-config fields, older
`fsLayers`/`blobSum` manifests). Response JSON bodies are bounded in size.

**Anonymous Bearer token auth.** `FgDockerIo` has no built-in registry auth
allowlist. Registries are enabled through `--token-registries` (comma-separated
and repeatable; the Java default is none). On a `401` response with
`WWW-Authenticate: Bearer`, the client parses `realm`, `service`, and `scope`
and requests an anonymous token from the realm, accepting either `token` or
`access_token` in the token JSON. The realm must be an absolute HTTP(S) URL
with HTTPS required from an HTTPS registry (no downgrade), no userinfo or
fragment, and a host equal to or a subdomain of the allowlisted registry host.
That same host check applies to token-endpoint redirects. Tokens are cached in
memory per extraction keyed by registry, repository, service, and scope; a
cached token that receives `401` is refreshed once, while a fresh token that
still receives `401` fails without looping. `403` remains non-retryable.
Challenge/realm/token errors are actionable and never include token values.
The generated systemd unit passes `--token-registries=docker.io,ghcr.io` by
default; add entries such as `codefloe.com` to that list. Private registry
credentials remain out of scope (issue #10).


## 21. Docker-in-VM bridge networking

The bundled libkrun guest kernel does not support iptables `MASQUERADE`/NAT
rules, so `dockerd` fails to create its default Docker bridge network inside a
microVM:

```
failed to start daemon: Error initializing network controller: error creating default "bridge" network: Failed to Setup IP tables: Unable to enable NAT rule
```

**Workaround.** Run `dockerd` inside the guest with `vfs` storage and bridge/
iptables disabled, and run nested containers with host networking:

```bash
dockerd --storage-driver=vfs --iptables=false --ip6tables=false --bridge=none
docker run --network host ...
```

`vfs` is required because the guest rootfs is a virtiofs share. `bridge=none`
and host networking avoid the missing NAT support; nested containers remain
isolated from the host by the microVM boundary. See
[docs/40-networking-and-logs.md](docs/40-networking-and-logs.md#docker-in-vm-networking).

## 22. OCI layer expansion is bounded (decompression and rootfs quotas)

`FgDockerIo` expands downloaded gzip or zstd layers into a temporary tar and
extracts that tar into the rootfs. Both stages are bounded so a hostile or
corrupted image cannot exhaust memory or disk:

- **Limits authority.** `FgOciLimits` holds explicit caps, enforced per image
  by `FgOciExpansion`: `maxLayers` (default **128**), `maxLayerBytes`
  (uncompressed bytes per expanded layer, default **4 GiB**), `maxTotalBytes`
  (cumulative expanded bytes across all layers, the rootfs quota, default
  **16 GiB**) and `maxCompressionRatio` (uncompressed/compressed output ratio,
  default **100:1**).
- **Where enforced.** `FgDockerIo.processManifest` constructs an
  `FgOciExpansion` budget and checks the layer count before removing the old
  rootfs. `FgDockerIo.expand`/`FgOciExpansion.expandLayer` detects gzip
  (`1f 8b`) and zstd (`28 b5 2f fd`) by magic bytes, validates any recognized
  manifest layer `mediaType` against the content, and streams decoded output
  through a 64 KiB buffer, checking each write against the per-layer,
  cumulative-total and ratio caps. Limit failures are not retried.
- **Actionable errors.** Failures name the violated limit, the observed and
  allowed values, and the layer label/digest; they surface through the service
  provisioning error like other extraction failures. Partial expanded output is
  deleted on any failure.
- **Metric defined.** "Rootfs quota" counts cumulative expanded tar bytes
  (tar headers and padding included), not the final post-whiteout `du` of the
  rootfs. It is deterministic and enforces an upper bound on bytes written by
  extraction, including overwritten/whiteouts; it does not account for
  filesystem metadata or sparse files.
- **Compatibility/configurability.** Existing `extract`/`expand` overloads use
  the defaults; callers may pass custom `FgOciLimits` via the additive
  `FgDockerIo.extract(..., FgOciLimits)` / `FgDockerIo.expand(..., FgOciLimits)`
  overloads. There are no CLI flags for limits yet. Compressed layers use gzip
  (`GZIPInputStream`) or pure-Java zstd (`io.airlift.compress.v3.zstd.ZstdJavaInputStream`,
  Apache-2.0; no native library or runtime extraction). The zstd decoder caps
  its window at **8 MiB** and rejects custom dictionaries and big-endian
  platforms; layers that exceed the window or use unsupported zstd features
  fail with an actionable expansion error. Uncompressed OCI layer media types
  are still rejected clearly. The byte/total/layer limits apply identically to
  gzip and zstd, and ratio applies to both compressed formats.

## 23. Guest DHCP MTU fallback (upstream PR #1105)

**Problem.** libkrun's guest init defaulted the interface MTU to **65520** when
the DHCP server did not advertise option 26 (Interface MTU). On a normal
1500-byte bridge, guests therefore advertised a ~65 KB MSS and emitted TCP
segments larger than the bridge MTU; those frames were dropped and transfers
larger than one MSS between VMs on the same bridge stalled. OpenWrt/dnsmasq does
not send option 26 unless configured, so this affected the standard bridged
deployment.

**Fix.** Upstream libkrun
[PR #1105](https://github.com/libkrun/libkrun/pull/1105) defaults the MTU to
**1500** when option 26 is absent, while still honoring an advertised value
clamped to `1280..=65520`. The vendored `libkrun.so.2` and `libkrun_init.so.0`
include this patch.

**Apply / rebuild / re-vendor.**

```bash
# 1. Build libkrun from the pinned branch/commit
cd ../libkrun
make NET=1

# 2. Copy the rebuilt libraries and headers into this repo
cp target/release/libkrun.so.2.0.0 \
   /path/to/frag-falcon/ff-jni/src/main/resources/io/vacco/ff/libkrun.so.2
cp target/release/libkrun_init.so.0.1.0 \
   /path/to/frag-falcon/ff-jni/src/main/resources/io/vacco/ff/libkrun_init.so.0
cp include/libkrun.h /path/to/frag-falcon/ff-jni/src/vmm/include/libkrun.h
cp include/libkrun_init.h /path/to/frag-falcon/ff-jni/src/vmm/include/libkrun_init.h
```

The bundled filename matches the library's SONAME (`libkrun_init.so.0`), so the
flat distribution needs no symlink; `ff-jni/Makefile` links against that exact
filename.

**Workaround without this patch.** Advertise DHCP option 26 = 1500 on the
bridge's DHCP scope (on OpenWrt/dnsmasq: `list dhcp_option '26,1500'`).
