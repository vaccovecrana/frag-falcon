# PLAN.md — frag-falcon → libkrun 2.0 migration

Migrate the micro-VM management framework to use **libkrun 2.0** as the VM backplane, so that OCI/Docker container images run
as microVMs with **host directories shared as virtiofs volumes** instead of raw disk
images. Then restructure the UI to follow a stack-dashboard UX/element layout while
keeping our own Java (murmux/ronove/shax) backend.

Incremental migration: keep what is still useful, leave behind what libkrun now
provides, and track progress with the milestones below.

---

## 0. Progress

| Milestone                      | Status | Notes                                                                                                                                                                                                                |
|--------------------------------|--------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| M0 — Branch & skeleton         | ✅ Done | Branch emptied; Gradle 9.2.1 / Java 25 toolchain; smoke test green.                                                                                                                                                  |
| M1 — "Hello VM"                | ✅ Done | First via Java/FFM; later superseded by the native C launcher (see M3).                                                                                                                                              |
| M2 — Container as microVM      | ✅ Done | OCI client + persistent blob cache (later folded into `ff-api` under `io.vacco.ff.oci`) + child-process boot; Alpine prints to console.                                                                    |
| M3 — Host volumes              | ✅ Done | Native C launcher in `ff-jni`; host-dir volumes via bind mounts; `ff-krun`/`ff-vmm` retired.                                                                                                                         |
| M4 — Networking (TAP + bridge) | ✅ Done | Launcher `--tap`/`--mac` + DHCP; host tap lifecycle via `--tap-up`/`--tap-down`; libkrun DHCP retry and lease renewal enabled via `dhcp_renew` (see `CAVEATS.md`).                                                    |
| M5 — Supervisor + REST API     | ✅ Done | M5a VM lifecycle + M5b stacks/topo/REST/supervisor; launcher-owned bounded log ring implemented (`CAVEATS.md` §12); tests green.                                                                                  |
| M6 — stack-dashboard UI      | ✅ Done | Preact SPA (`ff-ui`) with the ff-* design system: master/detail stack list, stack detail (status/services/logs/provision progress), YAML↔form two-way editor, deploy/save/start/stop/update/delete; served by `flc`. |
| M7 — Packaging, tests, docs    | ✅ Done | Flat `tar.gz`: GraalVM native `flc` + `fg_vmm` + `fg_usermap` + `fg_jni.so` + libkrun libs; ronove Graal reflect config; README + systemd deployment. Release workflow `.github/workflows/main.yml` publishes immutable versioned tarball + `.sha256`. |

### Progress log

- **M0** (`f3dd0d0`): repo skeleton, vendored `libkrun.so.2` / `libkrun_init.so` /
  `libkrunfw.so.6`, FFM smoke test.
- **Naming convention** (`6584993`): all Java classes use the `Fg` prefix.
- **M1/M2** (`8ce215c`): `ff-oci` (later folded into `ff-api` as
  `io.vacco.ff.oci`), Java/FFM builder bindings, `ff-vmm`, centralized `ff-test`,
  Alpine boot integration test.
- **M3** (uncommitted): retired `ff-krun`/`ff-vmm`; reinstated the native `ff-jni`
  module; rewrote the launcher in C (`ff-jni/src/vmm/fg_vmm.c`); host-directory
  volumes via bind mounts; `FgProc` spawns/tags/re-discovers VMs.
- **M4**: bridged TAP + in-guest DHCP. libkrun's DHCP client retries the initial
  exchange and renews leases at T1/T2 via upstream PR #917 (`dhcp_renew`),
  built/vendored from
  [`libkrun-build`](https://github.com/vaccovecrana/libkrun-build); tab/VM
  re-discovery now matches `/proc/<pid>/comm` because cap'd launchers are
  non-dumpable. See `CAVEATS.md` §1.

### Key discoveries (folded into implementation)

- **`krun_vmm_run_and_exit` never returns.** libkrun calls `libc::_exit(exit_code)`
  when the guest shuts down (`src/libkrun/src/vmm/mod.rs:409`, `api/vmm_builder.rs:282`).
  This makes process-per-VM (D1) **mandatory**; a VM must never share the
  hypervisor's (or a test runner's) JVM.
- **libkrun's built-in init only applies `tmpfs` mounts.** It does not mount extra
  virtiofs devices (`init/init-binary/src/config.rs`), so volumes are handled
  host-side (see §5).
- **virtiofs follows host submounts.** libkrun's passthrough tracks `mnt_id`/`dev`
  and emits `ATTR_SUBMOUNT` (`devices/src/virtio/fs/linux/passthrough.rs`), so
  bind-mounting a host dir into the shared rootfs dir makes it visible in the guest.
- **Rootless volumes work via user namespaces.** The launcher uses
  `unshare(CLONE_NEWUSER|CLONE_NEWNS)` when unprivileged, `CLONE_NEWNS` when root.
- **Console wiring.** Guest workload stdio only reaches the host through ports named
  exactly `krun-stdin` / `krun-stdout` / `krun-stderr`, created by
  `krun_console_builder_add_default_console`.
- **Python `fork`/`exec` gotcha (C side):** the `OutputStream` used to extract the
  launcher must be closed before `execve`, or it fails with `ETXTBSY`.

---

## 1. Architecture shift

The old framework treated Firecracker as an external daemon: `fork` a binary, talk
its REST API over a UNIX socket, build a cpio initramfs, boot a host kernel, attach
TAP/block devices. libkrun 2.0 is an **in-process C library with a builder API**.

Consequences:

- HTTP-over-UNIX transport, `fc.sock`, `FgFirecracker`, and the entire
  `io.vacco.ff.firecracker.*` schema tree are deleted; a **native C launcher**
  (`ff-jni`) drives the libkrun builder API instead.
- The guest kernel is embedded in `libkrunfw.so` (`krun_payload_load_krunfw`) —
  no `--krn-dir`, no vmlinux.
- Storage flips **block-drive → virtiofs**: the rootfs is a host directory shared
  via the `/dev/root` virtiofs device; host volumes are bind-mounted into that
  rootfs inside the launcher's mount namespace. This is the whole point of the
  migration.
- libkrun ships its **own guest init** (`libkrun_init.so`): hand it an OCI
  `config.json`, and it injects `/init.krun` + `/.krun_config.json` as an in-memory
  overlay and appends `init=/init.krun` to the kernel cmdline. The Go `ffrt` init
  and the cpio pipeline go away.

---

## 2. Locked decisions

| #  | Decision                                                                                                                                                                                                                                           |
|----|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| D1 | **Process-per-VM with `/proc` re-discovery, no IPC.** The hypervisor spawns each VM via `posix_spawn`; the launcher self-daemonizes (`setsid` + double-fork) and sets `/proc/<pid>/comm` to the VM id. On restart it re-adopts running VMs by scanning `/proc`. Deployment is rootless: service user owns storage, systemd `AmbientCapabilities` grants `CAP_NET_ADMIN`, and `fg_usermap` maps subuid/subgid ranges. |
| D2 | **virtio-net + TAP + bridge** networking. Keep persistent TAP lifecycle via `--tap-up`/`--tap-down`; guest DHCP uses libkrun's in-guest DHCP with retry/renew (`dhcp_renew`).                                                                         |
| D3 | **Use libkrun's built-in init; drop the Go `ffrt` runtime and `FgCpio`.**                                                                                                                                                                          |
| D4 | **Keep the Preact UI**; restructure it to a stack-dashboard element layout; adopt the `ff-*` design system.                                                                     |
| D5 | **Empty the feature branch** (commit the current deletions), then populate; **vendor the native `.so` files into the repo**.                                                                                                                       |

---

## 3. Keep / drop / rewrite

**Keep (retarget)**

- `FgDockerIo`, `FgTarIo`, `FgTarEntry` — OCI pull/extract, now into a persistent
  **rootfs dir** instead of a cpio.
- `ff-jni` native host primitives that still apply: `fg_tap.c` (TAP
  create/attach/delete/MAC), `fg_proc.c` (detached fork + env tagging), `fg_raw.c`
  plus the Java DHCP classes (`FgDhcp*`, `FgEthFrame`) for the bridge and lease
  acquisition.
- `FgIo` (`toJson`, `pidOf` — the core of re-discovery), the `FgOptions`/`FgContext`
  shape, `FgValid`, murmux/ronove/shax, and the Preact app shell.

**Drop**

- `io.vacco.ff.firecracker.**` (~40 classes), `FgFirecracker`, `FcApiResponse`,
  `FgNetIo`, `FgJni.httpRequest`, `FgVmFiles.fc.sock`.
- `ff-api/src/main/go/**` (`ffrt`), `FgCpio`, `FgConstants` initramfs bits.
- `fg_vsock.c` (libkrun owns vsock/TSI), `fg_unix.c` (was Firecracker transport).
- `--fc-path`, `--krn-dir`, `BootSource`, `Drive`, and all disk/block config.

**Rewrite**

- VM lifecycle (`FgVmSvcBuild/Control/Status`), the VM spec model (`FgVm`/`FgConfig`),
  `FgApiHdl`/`FgRoute`, the `FgVmFiles` layout, and the `ff-ui` screens.

---

## 4. Current module layout

```
ff-jni    Host primitives (JNI) + native C VM launcher; vendors libkrun libs.
ff-api    Domain model, VM lifecycle/stack services, supervisor, ronove REST API,
          and OCI registry client/extraction/blob cache (io.vacco.ff.oci).
ff-app    Packaging project (Gradle name `flc`; mainClass io.vacco.ff.FgMain).
ff-ui     Preact SPA (ff-* design system), bundled into `flc`.
ff-test   Centralized Java/j8spec tests (UI browser tests live in ff-ui/test).
```

Dependency direction: `ff-api` → `ff-jni`, `ff-ui`; `ff-app` → `ff-api`;
`ff-test` → `ff-api`. Do not introduce cycles.
`ff-krun` and `ff-vmm` were **retired** in M3 (the C launcher owns libkrun);
`ff-oci` was folded into `ff-api` under `io.vacco.ff.oci`.

---

## 5. Runtime architecture — process-per-VM + `/proc` re-discovery

- **Spawn:** the hypervisor spawns one native launcher (`ff-jni`'s `fg_vmm`) per VM
  via `FgProc.spawn` → `FgJni.spawnProcess` → `fg_proc.c` `posix_spawn` (never a
  JVM `fork`). The launcher self-daemonizes (`setsid` + double-fork while
  single-threaded) unless `--foreground`, then owns a bounded log ring for `vm.log`
  and builds the libkrun VMM. `krun_vmm_run_and_exit` **never returns** on success
  — libkrun `_exit()`s the process when the guest exits (see §0).
- **Volumes (M3):** the launcher `unshare`s a mount namespace and **bind-mounts each
  host directory into the rootfs directory** at its guest path, then shares that one
  rootfs directory via virtiofs. Because libkrun's passthrough follows submounts, the
  guest sees the volumes with no guest-side mount. Unprivileged runs use
  `CLONE_NEWUSER|CLONE_NEWNS` with `fg_usermap` mapping subuid/subgid ranges; root
  uses `CLONE_NEWNS`. Mounts vanish with the namespace.
- **Identity:** the VM id is passed to the launcher as `--vm-id`; the launcher sets
  its process name (`/proc/<pid>/comm`) to exactly that id.
- **Re-discovery:** `FgProc.pidOf(vmId)` matches `/proc/<pid>/comm` (the only
  mechanism — no environment fallback). On hypervisor start, `FgStackSvc.reconcile()`
  re-adopts live VMs against the on-disk stack specs.
- **Control without IPC:** status = pid liveness + on-disk spec; logs = API tail of
  the launcher-owned bounded `vm.log`; **stop = SIGTERM via `FgJni.terminate` plus
  TAP cleanup**. Because the rootfs is a host directory (virtiofs), an abrupt kill
  does not corrupt a block device, so hard-stop is acceptable. Graceful guest
  shutdown is unavailable on Linux (`krun_vmm_handle_shutdown` is macOS-only).
- **Limitation:** re-adopted VMs cannot later attach an interactive console (libkrun
  console needs an fd at build time). v1 = log streaming; an optional per-VM console
  socket can be added later if required.

---

## 6. New VM spec (replaces `FgConfig`)

```
FgVm: id, label, description, state
  image:   { ref, rootfsDir (extracted), entrypoint[], cmd[], env[], workingDir }
  machine: { vcpus, ramMib }
  volumes: [ { hostPath, guestPath, readOnly } ]   // host dirs bind-mounted into the rootfs
  net:     { mode: tap, bridge, tapName, guestMac, ipConfig }
  log:     { path }
```

No boot source, no drives, no kernel path, no socket path.

---

## 7. Milestones

### M0 — Empty the branch & stand up the skeleton

- Commit the existing working-tree deletions so `feature/libkrun` is truly empty.
- Copy the module skeleton + Gradle 9 / Java 25 toolchain; port `settings.gradle.kts`,
  gitflow/ronove plugins.
- Verify `io.vacco.oss.gitflow` v1.0.1 and ronove 1.2.6 resolve/run under Gradle 9
  (rebuild/publish the local siblings `murmux`/`ronove`/`shax` if not).
- Vendor `libkrun.so.2`, `libkrun_init.so`, `libkrunfw.so.6` into `ff-krun` resources.
- **Exit:** `gradle build` succeeds; a trivial FFM test calls `krun_check_nested_virt()`
  and `krun_init_log()`.

### M1 — "Hello VM"  (superseded by M3's C launcher)

- First implemented with Java/FFM bindings; retired in M3 in favour of C.
- **Exit (met):** a guest ran `/bin/sh -c 'echo hi'` over a rootfs dir.

### M2 — Container as microVM

- `FgDockerIo` extracts OCI images into a host rootfs dir (persistent blob cache).
- libkrun's init is driven with the image's `Entrypoint`/`Cmd`/`Env`/`WorkingDir`.
- **Exit (met):** a real image (`docker.io/library/alpine:latest`) boots and prints its output.

### M3 — Host volumes ✅

- Native C launcher (`ff-jni/src/vmm/fg_vmm.c`) using the libkrun builder API.
- Volumes are host directories **bind-mounted into the rootfs dir** inside a private
  mount namespace, then shared via the single rootfs virtiofs device (§5).
- `FgProc` spawns the launcher; discovery later moved to `/proc/<pid>/comm` via
  `--vm-id` (no `FF_VMID` environment tagging).
- Retired `ff-krun` and `ff-vmm`; vendored libs moved into `ff-jni`.
- **Exit (met):** RW volume is readable/writable from the guest and reflected on the
  host; RO volume rejects writes; `/proc/<pid>/comm` discovery finds a running VM.

### M4 — Networking (TAP + bridge)

- `krun_net_device_new_tap(id, tapName, mac, features)`; `fg_tap.c` handles
  create/attach/teardown; guest DHCP uses libkrun's in-guest client with
  `krun_init_builder_dhcp` and `krun_init_builder_dhcp_renew`.
- **Exit:** the guest gets a LAN IP and reaches the network.

### M5 — Process supervisor + API

- Hypervisor (`ff-app`) spawns/supervises `ff-jni` launchers via `FgProc`; re-adopts
  running VMs via `FgProc.pidOf` (`/proc`).
- New `FgApiHdl`: list/create/start/stop/status/logs (+ console tail), backed by
  the new lifecycle. Keep ronove TS codegen.
- **Exit:** create/start a VM via REST; kill the hypervisor, restart it, and the VM
  is re-discovered and still stoppable.

### M6 — stack-dashboard UI

- Keep Preact + the generated `ff-ui/src/rpc.ts`. Implemented with `ff-*` classes:
  `ff-detail`/master-detail (stack list + detail), `ff-pill` status badges,
  `ff-card` panels, `ff-panel`, `ff-progress`, `ff-empty`, `ff-lock` overlay,
  `ff-toast`, `ff-error`, `ff-stats`.
- `main.scss`/`fonts.scss` live under `ff-ui/res/`; add widget classes as needed.
- **Exit:** VM list + detail/edit + logs follow a stack-dashboard layout on our backend.

### M7 — Packaging, tests, docs

- Package `ff-app` as GraalVM native `flc`; ship `fg_vmm`, `fg_usermap`, `fg_jni.so`
  and libkrun libs flat beside it in the release `tar.gz`.
- Tests: image pull, rootfs build, boot, volumes, TAP/DHCP, process re-discovery.
- Rewrite README/docs; CI via `.github/workflows`.

---

## 8. Risks & gotchas

1. `krun_vmm_run_and_exit` **never returns on success**: libkrun `_exit()`s its
   host process on guest shutdown, so there is no in-process stop. This is why VMs
   run process-per-VM; plan for SIGKILL.
2. `libkrunfw.so.6` is `dlopen`'d **by soname** inside libkrun. The launcher links
   `libkrunfw.so.6` directly (`DT_NEEDED`) and resolves sibling libs through
   `$ORIGIN` in production (systemd `AmbientCapabilities`, no secure-execution mode)
   or the dev build's absolute `RUNPATH` when development/test launchers are
   `setcap`'d. `LD_LIBRARY_PATH` is a development/test aid only.
3. **Volume mounts need a mount namespace**: `CLONE_NEWNS` as root,
   `CLONE_NEWUSER|CLONE_NEWNS` unprivileged. Deployment is rootless: the service
   user enters a user namespace and `fg_usermap` maps its `/etc/subuid`/`/etc/subgid`
   range. Hosts that disable unprivileged user namespaces cannot run the rootless
   deployment.
4. **Which filesystem the guest sees**: bind mounts only expose *directories* on the
   host; file-level volume targets are not supported yet. Recursive read-only needs
   `mount_setattr(2)`.
5. Gradle 9 / Java 25 toolchain — verified in M0.
6. `/proc/<pid>/environ` is not usable for discovery: a cap'd launcher is
   non-dumpable, so `/proc/<pid>/environ` is root-only. Discovery uses
   `/proc/<pid>/comm` only (VM id passed as `--vm-id`).
7. **`ETXTBSY`**: executables written at runtime must have their output stream
   closed before `execve`. Current builds ship native artifacts flat beside `flc`
   with no resource extraction, so this is no longer on the launcher spawn path.

---

## 9. Open sub-decisions (not blocking M3)

- **M4 DHCP (resolved):** the guest uses libkrun's in-guest DHCP client with retry
  and lease renewal (`dhcp_renew`, see `CAVEATS.md` §1 and §23); the earlier
  host-side DHCP-client plan is retired.
- **Recursive RO volumes:** use `mount_setattr(2)`/`AT_RECURSIVE` if nested submounts
  within a volume must also be read-only.
- **Vendored `.so` size:** ~27.5 MB total (`libkrunfw.so.6.1.1` is ~21 MB). Plain git
  is fine; Git LFS if repo size becomes a concern.

---

## 10. Reference artifacts

- libkrun headers: `libkrun-build/out/include/{libkrun.h,libkrun_init.h}`
- libkrun libs: `libkrun-build/out/lib64/{libkrun.so.2,libkrun_init.so}`,
  `libkrun-build/out/lib/x86_64-linux-gnu/libkrunfw.so.6`
- libkrun examples: `libkrun-build/src/libkrun/examples/chroot_vm.c`,
  `.../tests/test_cases/src/{common.rs,rootfs.rs}`
