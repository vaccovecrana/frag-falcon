# Security

`frag-falcon` is **not meant to be exposed publicly**. It has no authentication
and manages privileged networking. Keep it on a private LAN segment or behind a
VPN.

## Design

- **Rootless.** The hypervisor runs unprivileged, with privilege delegated to the
  OS once (see [Deployment](20-deployment.md)). The privileged runtime pieces are:
  the `CAP_NET_ADMIN` capability for TAP create/attach/open, granted in production
  through the systemd unit's `AmbientCapabilities=CAP_NET_ADMIN` (file capabilities
  on `fg_vmm` are development/test-only and must never be applied to the deployed
  launcher); the root-owned `fg_usermap` helper (`0750`, file capabilities
  `cap_setuid,cap_setgid`) that maps the service user's subuid/subgid range
  (keyed by username/UID, with checked map writes that abort on failure) into each
  unprivileged VM user namespace; and membership in the `kvm` group for
  `/dev/kvm`. `deploy/setup.sh` runs once as root to provision these pieces.
  Every unprivileged VM launcher enters a private user + mount namespace, and
  persistent TAPs are created owned by the service user so they can be attached
  from inside that namespace.
- **Safe cleanup of guest-writable trees.** Guest `chown` can create rootfs
  entries owned by mapped subuids. Image-update and stack-delete cleanup uses
  `fg_vmm --rm-tree`, which enters the same namespace mapping and removes entries
  with fd-based `openat`/`unlinkat` operations without following symlinks.
- **Fail-closed, kernel-confined image extraction.** OCI layers are extracted
  with `openat2(RESOLVE_IN_ROOT)`-style operations, so a malicious layer cannot
  escape the target directory via symlinks or `..` traversal. Tar headers are
  checksum-validated, truncated archives and malformed PAX/extended headers are
  rejected (binary values for ignored keys such as `SCHILY.xattr.*` are ignored,
  not applied), declared sizes are bounded and checked for overflow, directory/
  file/symlink type collisions fail fast, and whiteout/opaque removal checks
  allocation/read/unlink failures with a bounded recursion depth. Rootless
  extraction deliberately assigns ownership to the service user (guest root);
  when extraction runs as root, checked `fchown` calls preserve tar-declared
  ownership and fail on error. See [CAVEATS §15](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md).
- **Bounded layer expansion.** Gzip and zstd (pure-Java, 8 MiB decoder window)
  layer expansion is capped per image by explicit limits (`FgOciLimits`: 128
  layers, 4 GiB per expanded layer, 16 GiB cumulative expanded bytes, 100:1
  compression ratio by default), with actionable errors and partial-output
  cleanup. See
  [CAVEATS §22](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md).
- **Verified release installs.** `deploy/setup.sh` verifies the release tarball's
  SHA-256 digest (explicit `--sha256`, published `.sha256` asset, or the GitHub
  release API asset digest for legacy releases) before stopping `flc` or
  extracting it, and fails closed on a mismatch or missing digest. Release assets
  are versioned and immutable, `--version TAG` resolves only that tag, and the
  systemd unit inputs are validated and safely quoted.
- **Hardened VM storage.** The `--vm-dir` must be mounted `nosuid,nodev,noexec`
  host-wide, so files a guest plants in its rootfs (setuid binaries, device nodes,
  executables) are inert to host-side processes. The hypervisor audits this at
  startup and warns if it is missing. The `--oci-dir` holds only downloaded blobs
  and needs no such hardening. Cached layer blobs are verified against the
  manifest size and digest before extraction, and registry downloads reject
  non-2xx HTTP responses. The registry HTTP client has bounded connect/request
  timeouts and redirect hops, strips `Authorization` on cross-origin redirects,
  rejects protocol downgrades, and validates manifest/index/config JSON
  structure with actionable errors before dereferencing fields. Anonymous Bearer
  token requests are opt-in per registry via `--token-registries`; challenge
  realms must use HTTPS (no downgrade), must not include userinfo or fragments,
  and their host must match or be a subdomain of the allowlisted registry host
  (including on token-endpoint redirects). Tokens stay in memory per extraction
  and are never logged.
- **Writable but ephemeral rootfs.** The extracted rootfs is writable, so a guest
  can modify its own filesystem — but it is *eventually ephemeral*: deleting and
  re-provisioning a service discards it.

For depth, see
[CAVEATS §10 (not a public service)](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md),
[§13 (kernel-confined extraction)](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md),
[§22 (bounded layer expansion)](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md),
and [§15 (ephemeral rootfs)](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md).

Next: [Development & API](80-development.md).
