# AGENTS.md — frag-falcon-libkrun

## Org governance

Cross-cutting rules: https://raw.githubusercontent.com/vaccovecrana/org-config/main/AGENTS.md
Safety review checks: https://raw.githubusercontent.com/vaccovecrana/org-config/main/CODE_SAFETY.md

Fetch before starting work:

    curl -fsSL https://raw.githubusercontent.com/vaccovecrana/org-config/main/AGENTS.md
    curl -fsSL https://raw.githubusercontent.com/vaccovecrana/org-config/main/CODE_SAFETY.md

If either fetch fails, stop and report; do not proceed from memory.

Guidance for agents working in this repository. Read `PLAN.md` for the migration
roadmap and current progress; this file covers conventions and how to work here.

## What this project is

A micro-VM manager built on **libkrun 2.0**. OCI/Docker images are pulled and run
as microVMs whose rootfs is a **host directory shared via virtiofs** (no raw disk
images), with a stack-oriented Java (murmux/ronove/shax) backend and Preact UI.

Reference material (read-only, outside this repo):

- `../libkrun-build/out/include/{libkrun.h,libkrun_init.h}` — C headers (source of truth).
- `../libkrun-build/out/lib/x86_64-linux-gnu` — native libs.
- `../libkrun-build/src/libkrun/` — libkrun C sources; `examples/chroot_vm.c` is the canonical builder-API example.

## Build & test

Toolchain: **Java 25** (`JAVA_HOME` already set) and **Gradle 9.2.1** on PATH. No
wrapper is committed (Gradle is invoked as `gradle`).

```bash
gradle build                 # compile + j8spec tests, all modules
gradle :ff-jni:compileJava    # fast compile of one module
gradle :ff-test:test         # integration tests
gradle :ff-test:test --rerun-tasks   # force re-run (boot test is not cheap)
```

- Tests use **j8spec**: annotate classes with `@DefinedOrder` +
  `@RunWith(J8SpecRunner.class)` and declare examples in a `static { it("...", () -> {...}); }` block.
- The Alpine boot test requires **`/dev/kvm`** access and **network** (it pulls the image).
  Volume tests need a mount namespace: the launcher uses an unprivileged user
  namespace, so no root is required (see CAVEATS §14).
- Build-only CI (no KVM/caps/network): `gradle :ff-test:test -PskipPrivilegedTests`
  (or `FF_SKIP_PRIVILEGED_TESTS=1`) excludes the boot/DHCP/E2E/image-pull tests.
- **UI visual audit**: `npm --prefix ff-ui run visual` (or `gradle :ff-ui:visual`)
  captures each screen/state at desktop + mobile viewports to
  `ff-ui/build/test-artifacts/visual/`. Opt-in; requires a running hypervisor
  (use a fresh `--vm-dir` for a deterministic empty landing shot). When inspecting screenshots, do so in batches of 10.
- **UI E2E**: `ff-test/e2e.sh` builds, starts a throwaway backend (fresh
  `--vm-dir` + `--oci-dir`, launcher caps applied), runs `npm run test:e2e`, and
  tears it down. Overrides: `FF_E2E_PORT`, `FF_E2E_VM_DIR`, `FF_E2E_OCI_DIR`,
  `FF_E2E_BRIDGE`, `SUDOPW`, `SHOW_LOG=1`, `KEEP_VM_DIR=1`.
  **Run the UI E2E tests whenever a PR modifies UI code** (anything under
  `ff-ui/`); UI changes must not merge without a passing E2E run.
- **`flc` takes two required dirs**: `--vm-dir` (working set: rootfs, stacks,
  logs, `<vm-dir>/oci-tmp` extraction temp) and `--oci-dir` (the `FgOciStore`
  blob cache, may be slower storage). Both required; only `--vm-dir` needs
  `nosuid,nodev,noexec`. See CAVEATS §20.
- `ff-jni`'s native code is built by `make` (invoked from Gradle's `nativeBuild` task);
  it needs `cc` and `JAVA_HOME` (set). Rebuild directly with `make -C ff-jni`.
- The **network test** needs `cap_net_admin` on the launcher: run
  `sudo bash ff-jni/setup-caps.sh` (again after any launcher rebuild). Without it the
  test no-ops.
- CI/GitHub Actions is intentionally **out of scope for now** — do not build it out yet.

## Module layout

```
ff-jni    Host primitives (JNI) + the native C VM launcher; vendors the libkrun
          shared objects. Built by a Makefile (invoked from Gradle) with `cc`.
ff-oci    OCI registry client + kernel-confined tar extraction (via ff-jni's
          openat2 RESOLVE_IN_ROOT extractor) to a rootfs dir, with a persistent
          content-addressable blob cache (gson + slf4j-api). → ff-jni.
ff-test   Centralized tests for all modules.
ff-api    Domain model, VM lifecycle services, stack model + topo, supervisor, and
          the stack-oriented ronove REST API. Generates TS types (`build/rpc.ts`).
ff-app    Thin packaging module (application, mainClass `io.vacco.ff.FgMain`).
ff-ui     Preact SPA (vf-* design system) — stack list/detail/edit; built with
          rspack+sass via the Gradle node plugin; bundled into `flc`.
```

Dependency direction: `ff-api` → `ff-jni`, `ff-ui`; `ff-test → ff-jni, ff-api`.
Do not introduce cycles. `ff-krun` and `ff-vmm` were retired
in M3 (the C launcher owns libkrun).

## Conventions

- **Code commits**: *never* commit code automatically. Human review is a crucial step
  to code quality. This is achieved by having the human reviewer go through the code
  diff, asking for changes, or agreeing to commit.
- **Docs**: the user-facing guide lives in `docs/` (a static site published to
  GitHub Pages by the built-in legacy Jekyll build; `docs/index.html` renders the
  numbered `docs/NN-*.md` chapters at runtime). Keep it in sync when `README.md`
  or `CAVEATS.md` change — the guide summarizes and links to CAVEATS for depth.
- **Class naming: every Java class MUST use the `Fg` prefix** (e.g. `FgJni`,
  `FgProc`, `FgDockerIo`, `FgVmBootTest`). C files use the `fg_` prefix
  (e.g. `fg_proc.c`, `fg_vmm.c`). This mirrors the old codebase.
- **Tests live in `ff-test`**, not in the modules under test. Move/centralize any
  test code there.
- **REST responses use `RvResult` envelopes.** Every controller endpoint returns
  an `RvResponse<<X>Result>` whose body is an `RvResult` subclass (under
  `ff-api/.../api/result/`) — set on **both** success and failure (failure:
  `withError`, plus `validations` from `FgValidationException`). Never return an
  empty error body. See CAVEATS §16.
- **Incremental migration**: keep what is still useful, drop what libkrun now
  provides. Prefer porting/adapting old code over rewriting from scratch.
- **Do not add comments** unless asked.
- **If you are confused, stop and ask for direction** — do not guess.

## Critical runtime rules (learned the hard way)

1. **Process-per-VM is mandatory.** libkrun calls `libc::_exit()` when the guest
   exits, so `krun_vmm_run_and_exit` never returns on success and terminates its
   host process. Never host a VM (or call `krun_vmm_run_and_exit`) in the
   hypervisor's JVM or a JUnit test JVM.
   The native launcher `ff-jni/src/vmm/fg_vmm.c` is one process per VM; `FgProc`
   spawns it and `ff-test` waits on it.
2. **Every unprivileged VM uses user + mount namespaces.** The launcher `unshare`s
   a mount namespace (`CLONE_NEWNS` as root) and, when unprivileged, a user
   namespace (`CLONE_NEWUSER|CLONE_NEWNS`) for **every** VM, not just volume-bearing
   ones; this is what lets guest-root runtime `chown` work on volume-less images.
   Host-directory volumes are bind-mounted into the rootfs dir at their guest path;
   libkrun's virtiofs follows submounts, so the guest needs no mount step. libkrun's
   built-in init only applies `tmpfs` mounts — do not expect it to mount virtiofs
   devices. The namespace is entered **before any thread is spawned**
   (`setup_namespaces()` runs before the log-ring thread): `unshare(CLONE_NEWUSER)`
   fails in a multithreaded process, which used to break `--volume` + `--log-file`.
   The launcher maps the service user's `/etc/subuid`/`/etc/subgid` range via the
   `fg_usermap` helper (`cap_setuid,cap_setgid`, root-owned `0750`) so guest images
   can run as arbitrary uids; without a configured range it falls back to a
   single-uid map and logs a warning. Persistent TAPs are created with the service
   user as owner (`TUNSETOWNER`) so the launcher can attach them from inside the
   user namespace; the TAP cleanup watcher is forked before `setup_namespaces()`.
   Guest-writable trees are removed via `fg_vmm --rm-tree <path>`, which enters the
   same namespace mapping and deletes with fd-based no-follow operations. See
   `CAVEATS.md` §6.
3. **Console ports must be named** `krun-stdin` / `krun-stdout` / `krun-stderr` —
   use `krun_console_builder_add_default_console`. Custom-named inout ports yield no
   workload stdout.
4. **Keep the launcher's `LD_LIBRARY_PATH`** pointing at the extracted libkrun libs;
   libkrun `dlopen`s `libkrunfw.so.6` by soname (no env override inside libkrun).
5. **OCI extraction must be idempotent**: clear the rootfs dir before extraction and
   delete existing entries before recreating symlinks/hardlinks.
6. **Close the extraction `OutputStream` before `execve`** — an unclosed stream makes
   the launcher fail with `ETXTBSY` ("Text file busy").
7. **TAP/bridge networking** needs `cap_net_admin`. The tap must be pre-created
   persistent (a tap can only be attached by one process). `fg_vmm` cleans up its
   TAP on exit via a forked watcher (deletes by ifindex), and `--tap-up` is
   idempotent. libkrun's DHCP retry and lease renewal are enabled via
   `krun_init_builder_dhcp_renew` (upstream PR #917), built and vendored from
   [`libkrun-build`](https://github.com/vaccovecrana/libkrun-build). See
   `CAVEATS.md` §1 and §3.
8. **A cap'd launcher is non-dumpable**, so `/proc/<pid>/environ` is root-only;
   discovery matches `/proc/<pid>/comm` (`<vmid>`, passed to the launcher as
   `--vm-id`) — the only discovery mechanism. File caps also force the loader's
   secure-execution mode (ignoring `$ORIGIN`/`LD_LIBRARY_PATH`), so **never
   `setcap` the deployed launcher**: production grants the cap via systemd
   `AmbientCapabilities` (no secure mode, so `$ORIGIN` resolves the sibling
   libs). The launcher links `libkrunfw` directly (`DT_NEEDED`) and the dev build
   carries an absolute `RUNPATH` for the `setcap`'d dev/test flow. See CAVEATS §4.
9. **Logs are bounded by the launcher.** The launcher keeps the last `--log-lines`
   (default 4096) console lines and rewrites `vm.log` atomically; `FgVmLaunch` passes
   `--log-file`/`--log-lines`. The API returns (at most) that tail.
10. **The launcher daemonizes itself; never `fork()` the JVM.** `fg_vmm`'s
    single-threaded `main()` `setsid()`s and double-forks (reparented to
    init/subreaper), so a launcher is not a descendant of the hypervisor and
    survives a restart when systemd lets it: the unit templates set
    `KillMode=process` because systemd's default `control-group` kills every
    process in the service cgroup (including daemonized launchers) on
    stop/restart. A new `flc` re-adopts only still-alive launchers via
    `/proc/<pid>/comm` in `reconcile()`. The host JVM only `posix_spawn`s it
    (`FgProc.spawn`) — it must **never** `fork()` (a fork in the multithreaded JVM can corrupt JVM state and
    crash unrelated threads; this caused a real `SIGSEGV`). The host therefore
    **can't `waitpid()`** on a launcher; liveness is `pidOf`, and `FgVmSvc.start`
    waits (bounded poll) for `pidOf(vmid)` to appear. The posix_spawn *intermediate*
    is a JVM child and is reaped on a detached native thread. When launching
    via `gradle run`, Ctrl-C tears down the app JVM's process tree (dev-only); use
    `flc`/systemd to test restart survival. Java boot tests launch `fg_vmm` with
    `--foreground` so it stays in the foreground and they can `waitFor()` the exit
    code. See `CAVEATS.md` §19.
11. Read `CAVEATS.md` before touching libkrun integration, the launcher, or networking.

## Technology choices

- Backend frameworks: **murmux** (HTTP), **ronove** (REST + TS codegen), **shax**
  (slf4j backend). Use **ronove plugin `3.0.0`** and dependency
  `io.vacco.ronove:rv-kit-murmux:3.0.0` (includes murmux and building blocks).
- Build plugin: **`io.vacco.oss.gitflow` 1.9.0** (org config `vacco-oss-java-25`).
- Logging: `io.vacco.shax:shax:2.0.18.1`; JSON: `com.google.code.gson:gson:2.11.0`.
- FFM bindings are **not used** (retired in M3). libkrun is driven from C by the
  native launcher `ff-jni/src/vmm/fg_vmm.c`, compiled by `ff-jni/Makefile` with `cc`
  and linked against the vendored libs via `-l:libkrun.so.2 -l:libkrun_init.so.0`.
  Host primitives (TAP/raw/proc) are exposed through the JNI shim `fg_jni.c` +
  `FgJni.java`.

## Packaging

Release = a flat `tar.gz` (`gradle :flc:distNativeTar`) containing the GraalVM
native `ff-app`, `fg_vmm`, and the libkrun `.so`s. At runtime `FgNative` resolves
their directory from `/proc/self/exe` (override `FF_NATIVE_DIR`; no resource
extraction).

The deployment is **rootless**: a service user owns the vm dir and runs `ff-app`;
the systemd unit grants `fg_vmm` `cap_net_admin` via `AmbientCapabilities`
(**never `setcap`** — a file cap forces secure-execution mode and breaks
`$ORIGIN`), sets `KillMode=process` so service restarts leave VM launchers
running for re-adoption, and `deploy/setup.sh` stages release binaries on the
install filesystem and renames them into place (preserving running mappings and
`fg_usermap` ownership/mode/caps); the user is in the `kvm` group; the vm dir is
mounted `nosuid,nodev,noexec` host-wide. See `deploy/setup.sh`,
`deploy/flc.service`, and CAVEATS §4, §14–§15 and §19.

## UI direction (when the UI milestone starts)

- Keep the **Preact** codebase; structure it as a master/detail stack dashboard
  (stack list, status pills, action button groups, streaming terminal).
- Follow the `vf-*` design system and add widget classes as needed.
- Networking target is **virtio-net + TAP + bridge** (reuse the native TAP/DHCP code).

## Memory (Engram)

The parent directory contains multiple git repos, so Engram may report an
`ambiguous_project`. This project is `frag-falcon-libkrun`. Adding
`.engram/config.json` here would make detection deterministic.
