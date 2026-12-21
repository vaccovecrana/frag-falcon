# Networking & Logs

## Networking

Each VM gets a **virtio-net interface backed by a TAP device** attached to a Linux
bridge. You choose the bridge per stack (`bridge:` field); the guest obtains its
address over DHCP. Its MTU follows DHCP option 26 when the server advertises it,
and otherwise defaults to 1500 (matching a standard Ethernet bridge); see
[CAVEATS §23](../CAVEATS.md#23-guest-dhcp-mtu-fallback-upstream-pr-1105).

Requirements and constraints:

- Creating/attaching TAP devices needs **`CAP_NET_ADMIN`**. `flc` refuses to start
  without it (see [Deployment](20-deployment.md)).
- A TAP can be **attached by one process only** (`EBUSY`). `flc` creates the tap
  persistently, sets its owner to the service user, and hands it to the launcher;
  the owner lets the launcher attach it from inside its unprivileged user
  namespace without host-netns `CAP_NET_ADMIN`.
- TAPs are cleaned up automatically: the launcher forks a watcher that deletes
  exactly its own TAP (by ifindex) when the launcher exits, and `--tap-up` clears
  any stale device first. A stopped or exited VM therefore leaves no `ff*`
  interface behind, even if `flc` was down when the guest exited. Stopping a stack
  explicitly removes every service's TAP even when its VM is already stopped;
  deletion waits for a netlink ACK, treats an already-absent device as success,
  and verifies the interface disappeared. Creating a TAP with a failed bridge
  attach cleans up the partial device. TAP cleanup failures are reported: stop
  attempts all services and returns an aggregate error, and delete aborts
  leaving the stack definition in place so stop can be retried.
- The bridge must forward traffic; on a plain bridge the tap only gains carrier
  when the VM starts, so DHCP may take a moment. libkrun's guest DHCP client
  retries the initial exchange and renews leases at T1/T2 (see
  [CAVEATS §1](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md)).
- `ports`/`networks` are ignored — each VM owns its bridge IP and its own port
  space. Publishing/NAT is the operator's concern.
- No authentication: keep `flc` on a private LAN segment or behind a VPN
  ([Security](50-security.md)).

See [CAVEATS §3 and §8](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md)
for the TAP/bridge details.

### Docker-in-VM networking

Running `dockerd` inside an `flc` microVM with default Docker bridge networking
fails because the bundled guest kernel does not support iptables
`MASQUERADE`/NAT rules. A `docker:27-dind` workload can still run nested
containers using host networking and the `vfs` storage driver:

```bash
dockerd --storage-driver=vfs --iptables=false --ip6tables=false --bridge=none
docker run --network host ...
```

Use `--storage-driver=vfs` because the guest rootfs is a virtiofs share rather
than a local overlay filesystem. Containers use the guest's network namespace
with host networking; the microVM boundary still isolates nested containers from
the host. Default Docker bridge networking remains unavailable until the bundled
guest kernel includes the required netfilter/NAT support. See
[CAVEATS §21](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md).

## Logs

Each VM's console output is captured by the launcher into a **bounded log ring**:
the launcher keeps the last `--log-lines` lines (default 4096) and rewrites
`vm.log` atomically. The API returns at most that tail, and the launcher flushes
the ring on exit so fast-exiting workloads are not truncated.

The UI polls logs automatically while a stack is running — there is no "Logs"
button to press; the log pane populates and updates on its own. When the stack
stops, the last captured output remains visible.

See [CAVEATS §12](https://github.com/vaccovecrana/frag-falcon/blob/main/CAVEATS.md)
for the log-ring design.

Next: [Security](50-security.md).
