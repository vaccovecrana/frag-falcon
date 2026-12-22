# Deployment

`frag-falcon` (the `flc` executable) ships as a flat `tar.gz`: the GraalVM native
hypervisor plus the native launcher and libkrun shared objects, all in one
directory.

```
frag-falcon-{{gsVersion}}/
  flc                 # the hypervisor (GraalVM native executable)
  fg_vmm              # per-VM native launcher
  fg_usermap          # subuid/subgid -> user-namespace mapping helper
  fg_jni.so           # host primitives (JNI)
  libkrun.so.2
  libkrun_init.so.0
  libkrunfw.so.6
```

Unpack it and run the executable from that directory — it finds `fg_vmm` and the
libkrun libraries beside itself. Download the latest archive from the
[releases page](https://github.com/vaccovecrana/frag-falcon/releases).

## Rootless by design

`flc` is designed to run **unprivileged**. Privilege is delegated to the OS once,
not reimplemented in the hypervisor:

- a dedicated service user owns the VM storage dir (`--vm-dir`) and the OCI cache
  dir (`--oci-dir`);
- the `fg_vmm` launcher receives `cap_net_admin` (for TAP devices) from the
  systemd unit's `AmbientCapabilities=CAP_NET_ADMIN`; every TAP is created with
  the service user as owner so the launcher can attach it from inside its user
  namespace;
- the `fg_usermap` helper carries `cap_setuid,cap_setgid` (root-owned, mode
  `0750`) and maps the service user's `/etc/subuid`/`/etc/subgid` range
  (matched by username/UID) into every unprivileged VM's user namespace, so
  guest images can run as arbitrary uids (not just root). Map writes are
  checked; a write failure aborts the launcher instead of silently continuing
  unmapped;
- the service user is in the **`kvm`** group (for `/dev/kvm`);
- the VM storage dir is mounted **`nosuid,nodev,noexec`** (host-wide, e.g. via
  fstab) so files a guest plants in its rootfs — setuid binaries, device nodes,
  executables — are inert to host-side processes. The hypervisor audits this at
  startup and logs a warning if it is missing. (The `--oci-dir` blob cache holds
  only downloaded layers and needs no such hardening.)

`deploy/setup.sh` is a standalone installer/upgrader: it downloads the latest
release tarball, verifies its SHA-256 digest before stopping the service or
extracting it, provisions the service user and directories, installs the
binaries and their capabilities, hardens the vm-dir, and installs a customized
`flc.service`. Re-run it to upgrade. The hypervisor never needs root.

Releases are published as immutable versioned assets: `frag-falcon-<tag>.tar.gz`
and its matching `.sha256` sidecar. The installer verifies the tarball against
the published sidecar, GitHub's release asset digest (legacy releases such as
1.1.3), or an explicit `--sha256 HEX`; a mismatch or missing digest aborts before
any service change or extraction.

The installed unit sets `KillMode=process`, so `systemctl stop flc` and
`systemctl restart flc` leave running VM launchers alive for the next `flc` to
re-adopt (see [CAVEATS §19](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md)).
The installer also stages the release on the install filesystem and renames
files into place, so running `fg_vmm`/`libkrun*.so` mappings are not overwritten
in place.

`flc` **refuses to start** if it lacks `CAP_NET_ADMIN`, since it could not create
the per-VM TAP devices a stack needs. Production grants it through the systemd
unit's `AmbientCapabilities=CAP_NET_ADMIN` (see `deploy/flc.service` and
`deploy/setup.sh`) or by running as root.

> **Do not `setcap` the deployed `fg_vmm`.** A file-capped binary runs in the
> loader's secure-execution mode, which ignores `$ORIGIN`; the launcher would then
> fail to find the `libkrun*.so` files sitting beside it. `AmbientCapabilities`
> grants the same capability without triggering secure mode, so the flat
> distribution stays relocatable. For development and tests only, run
> `sudo bash ff-jni/setup-caps.sh`; that flow relies on the dev build's absolute
> `RUNPATH`. See
> [CAVEATS §4](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md).

## Quick start (Debian/systemd)

```bash
# 1. Download and run the installer as root (sudo or su). It prompts for the
#    service user, vm-dir, oci-dir and API host; press Enter to accept the
#    defaults.
curl -fsSL https://raw.githubusercontent.com/vaccovecrana/frag-falcon/main/deploy/setup.sh -o /tmp/ff-setup.sh
sudo bash /tmp/ff-setup.sh

# 2. Apply the vm-dir hardening the installer added to /etc/fstab
sudo systemctl daemon-reload && sudo mount -a

# 3. Enable and start the service
sudo systemctl enable --now flc
```

Defaults: user `flc`, `--vm-dir=/var/lib/flc/vm`, `--oci-dir=/var/lib/flc/oci`,
`--install-dir=/opt/flc`, `--api-host=127.0.0.1`, `--api-port=7070`,
`--token-registries=docker.io,ghcr.io`.

The installer writes `/etc/systemd/system/flc.service` with the values you chose,
grants `fg_vmm` `CAP_NET_ADMIN` via `AmbientCapabilities`, and sets
`KillMode=process` so running VMs survive service restarts. `deploy/flc.service`
mirrors that template for reference.

Non-interactive / multi-host (e.g. Ansible):

```bash
sudo bash /tmp/ff-setup.sh --yes \
  --user flc --vm-dir /var/lib/flc/vm --oci-dir /var/lib/flc/oci \
  --api-host 127.0.0.1 --api-port 7070
```

To allow anonymous Bearer pull tokens from additional OCI registries, pass
`--token-registries` to the installer. It adds entries to the default
`docker.io,ghcr.io` list (and on upgrade keeps the existing unit's list and adds
any new entries):

```bash
sudo bash /tmp/ff-setup.sh --yes --token-registries codefloe.com
```

You can also edit `--token-registries=...` directly in the generated unit, for
example `--token-registries=docker.io,ghcr.io,codefloe.com`. The Java `flc`
default is no token registries unless supplied at startup; `deploy/flc.service`
lists `docker.io,ghcr.io` explicitly for reference.

Re-running the script upgrades in place: it reuses the user/dirs/API settings
from the installed unit, stops a running `flc`, stages the release on the install
filesystem and renames the binaries into place (preserving `fg_usermap`
ownership/mode/capabilities and running launcher mappings), and re-applies the
unit settings. It does **not** start the service after upgrading — that is left
to the operator. With `KillMode=process`, running VMs survive the stop and are
re-adopted when `flc` starts again; the first upgrade from an older unit without
`KillMode=process` can terminate running stacks once because the old unit's
default `control-group` kill applies to that stop. To install a specific release,
pass `--version TAG`; it resolves that tag explicitly and fails if the tag or its
tarball asset is missing instead of falling back to latest. To install a local or
custom tarball, pass `--url URL` (http(s):// or file://); it requires an explicit
`--sha256 HEX` or an adjacent `URL.sha256` sidecar (use HTTPS where possible).
See [CAVEATS §19](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md)
for `systemctl kill` and host-shutdown caveats.

## Volume ownership and UID mapping

Host-directory volumes are shared through virtiofs. Every unprivileged VM
launcher enters a user namespace — even when no volumes are configured — and
`fg_usermap` maps the service user's `/etc/subuid`/`/etc/subgid` range into it.
That enables images that change ownership at runtime (for example nginx
`chown`ing its cache directories) to work without a workaround volume. Guest
filesystem access is translated to host credentials, so host data must be owned
by the host UID/GID that corresponds to the UID/GID the workload uses inside the
guest:

| Guest UID/GID | Host UID/GID |
|---|---|
| `0` | service user's UID/GID (see `id <service-user>`) |
| `N >= 1` | subuid/subgid range start + `(N - 1)` |

For example, with service user `flc` having UID/GID `995:994` (check with
`id flc`) and `/etc/subuid` / `/etc/subgid` entry `flc:165536:65536`:

- root-running image (guest `0`) → host `995:994` (`chown -R flc:flc DIR`)
- image running as guest UID/GID `1000` → host `166535:166535`
- image running as guest UID/GID `1001` → host `166536:166536`

Guest IDs outside the mapped range appear as overflow/nobody in the guest and
cannot reliably read or write host data. This is common when migrating existing
state from Docker or Podman, where host directories are often owned by `root` or
another host user.

OCI extraction itself is host-side and unprivileged: extracted image files are
owned by the service user and appear as guest root (`0:0`), regardless of the
image tar's declared owners. Images that need writable non-root paths must
`chown` them at runtime (guest `chown` is mapped into the namespace) or use a
volume with the mapped host ownership above.

Guest `chown` operations can also create rootfs entries owned by mapped host
subuids. During image updates and stack deletion, `flc` removes these trees
through the launcher's `--rm-tree` utility, which enters the same user-namespace
mapping so mapped subuid-owned directories and files are cleaned up without
leaving stale data behind.

To prepare existing data before migrating:

1. Stop the old container/stack and back up the data directory.
2. Determine the runtime UID/GID used by the image (`USER` in the image or
   equivalent service configuration).
3. Inspect current ownership with `stat -c '%u:%g %a %n' PATH` or `ls -ln`.
4. Inspect the service user's IDs with `id <service-user>` and its ranges with
   `grep '^<service-user>:' /etc/subuid /etc/subgid`.
5. Recursively `chown` the data directory to the mapped host UID/GID.
6. Ensure parent directories are traversable (search/execute permission) by the
   service user so the launcher can bind-mount the volume path.

See [CAVEATS §6](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md)
for the user-namespace and `fg_usermap` implementation details.

## Command-line options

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

For the full packaging and hardening rationale, see
[CAVEATS §14 and §15](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md).

Next: [Using `flc`](30-usage.md).
