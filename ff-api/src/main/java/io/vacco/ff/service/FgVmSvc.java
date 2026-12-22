package io.vacco.ff.service;

import com.google.gson.Gson;
import io.vacco.ff.net.FgProc;
import io.vacco.ff.net.FgTap;
import io.vacco.ff.oci.FgDockerIo;
import io.vacco.ff.oci.FgImage;
import io.vacco.ff.oci.FgImageRef;
import io.vacco.ff.oci.FgOciProgress;
import io.vacco.ff.oci.FgOciStore;
import io.vacco.ff.schema.FgVm;
import io.vacco.ff.schema.FgVmState;
import io.vacco.ff.schema.FgVmStatus;
import io.vacco.ff.util.FgIo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static io.vacco.shax.logging.ShArgument.kv;

/**
 * Low-level VM lifecycle services. Stack orchestration (M5b) resolves the VM
 * and its directory; these methods operate on an explicit {@code vmRoot}.
 */
public class FgVmSvc {

  private static final Gson GSON = new Gson();
  private static final Logger log = LoggerFactory.getLogger(FgVmSvc.class);

  private static final long SPAWN_DISCOVERY_TIMEOUT_MS = 2000;
  private static final long SPAWN_DISCOVERY_POLL_MS = 50;
  private static final int TAP_DOWN_ATTEMPTS = 5;
  private static final long TAP_DOWN_RETRY_MS = 100;

  /**
   * Serializes provisioning per image reference. Two services pulling the same
   * image (or a double-launch of the same service) share the blob store and can
   * otherwise expand/extract concurrently, racing on the shared layer cache.
   */
  private static final ConcurrentHashMap<String, ReentrantLock> provisioningLocks = new ConcurrentHashMap<>();

  private static String imageKey(String imageRef) {
    return FgImageRef.parse(imageRef).identity;
  }

  private static ReentrantLock lockFor(String imageRef) {
    return provisioningLocks.computeIfAbsent(imageKey(imageRef), _ -> new ReentrantLock());
  }

  public static IllegalStateException rebuildFailed(FgVm vm, RuntimeException cause) {
    return new IllegalStateException(
      "Failed to rebuild image [" + vm.image.source + "] for VM [" + vm.tag.id + "]: " + cause.getMessage(), cause
    );
  }

  public static IllegalStateException spawnFailed(String vmid, int rc) {
    return new IllegalStateException(
      "failed to spawn launcher for " + vmid + " (spawn returned " + rc + ")"
    );
  }

  public static IllegalStateException launcherDiscoveryTimeout(String vmid, long timeoutMs, File log) {
    return new IllegalStateException(
      "launcher for VM [" + vmid + "] did not publish its process name within " + timeoutMs
        + " ms; check launcher log [" + log + "] for startup errors"
    );
  }

  public static IllegalStateException launcherDiscoveryInterrupted(String vmid, InterruptedException cause) {
    return new IllegalStateException(
      "interrupted while waiting for launcher of VM [" + vmid + "] to appear", cause
    );
  }

  public static IllegalStateException terminateFailed(String vmid, int pid, int rc) {
    return new IllegalStateException(
      "Unable to terminate launcher for VM [" + vmid + "] pid " + pid + " (rc=" + rc + ")"
    );
  }

  public static IllegalStateException terminateError(String vmid, int pid, Exception cause) {
    return new IllegalStateException(
      "Unable to terminate launcher for VM [" + vmid + "] pid " + pid, cause
    );
  }

  public static IllegalStateException tapRemoveFailed(String tapName, String vmid, Exception cause) {
    return new IllegalStateException(
      "Unable to remove TAP [" + tapName + "] for VM [" + vmid + "]: " + FgErrors.describe(cause), cause
    );
  }

  public static IllegalStateException stopFailed(String vmid, List<IllegalStateException> failures) {
    var parts = new ArrayList<String>();
    for (var f : failures) {
      parts.add(f.getMessage());
    }
    var ex = new IllegalStateException("Failed to stop VM [" + vmid + "]: " + String.join("; ", parts));
    for (var f : failures) {
      ex.addSuppressed(f);
    }
    return ex;
  }

  public static IllegalStateException tapStillExists(String tapName) {
    return new IllegalStateException("TAP [" + tapName + "] still exists after --tap-down");
  }

  public static IllegalStateException tapDownInterrupted(String tapName, InterruptedException cause) {
    return new IllegalStateException("Interrupted while removing TAP [" + tapName + "]", cause);
  }

  public static IllegalStateException tapDownFailed(String tapName, int attempts, Exception last) {
    return new IllegalStateException(
      "Unable to remove TAP [" + tapName + "] after " + attempts + " attempts: " + FgErrors.describe(last),
      last
    );
  }

  public static File rootfsOf(File vmRoot) {
    return new File(vmRoot, "rootfs");
  }

  public static File logOf(File vmRoot) {
    return new File(vmRoot, "vm.log");
  }

  /**
   * Persisted, enriched image metadata (entrypoint/cmd/env/workingDir/ports).
   */
  public static File imageOf(File vmRoot) {
    return new File(vmRoot, "image.json");
  }

  /**
   * Provisions the rootfs from the VM's OCI image (image layers pulled lazily here).
   * Fails hard if the extracted metadata is invalid, so a corrupt image never
   * reaches boot or gets persisted.
   */
  public static FgVm build(FgVm vm, File vmRoot, FgOciStore store, FgOciProgress progress) {
    FgIo.delete(imageOf(vmRoot));
    FgImage extracted;
    try {
      extracted = FgDockerIo.extract(vm.image.source, rootfsOf(vmRoot), store, progress);
    } catch (RuntimeException e) {
      throw rebuildFailed(vm, e);
    }
    vm.image = extracted;
    FgImageValid.requireValid(vm.image);
    FgIo.toJson(vm.image, imageOf(vmRoot), GSON);
    return vm;
  }

  public static boolean isProvisioned(FgVm vm, File vmRoot) {
    return rootfsOf(vmRoot).isDirectory() && imageOf(vmRoot).isFile();
  }

  /**
   * Loads the persisted image metadata, or {@code null} if it is missing or
   * invalid. Invalid metadata is treated as "not provisioned" so the next start
   * re-extracts, self-healing a corrupt/empty {@code image.json}.
   */
  public static FgImage loadImage(File vmRoot) {
    var f = imageOf(vmRoot);
    if (!f.exists()) {
      if (rootfsOf(vmRoot).exists()) {
        log.warn("image metadata [{}] is missing; will re-provision", kv("image", f));
      }
      return null;
    }
    if (!f.isFile()) {
      log.warn("image metadata [{}] is not a regular file; will re-provision", kv("image", f));
      return null;
    }
    FgImage img;
    try {
      img = FgIo.fromJson(f, FgImage.class, GSON);
    } catch (RuntimeException e) {
      log.warn(
        "image metadata [{}] is malformed or unreadable ({}); will re-provision: {}",
        kv("image", f), e.getClass().getSimpleName(), kv("reason", String.valueOf(e.getMessage()))
      );
      return null;
    }
    if (img == null) {
      log.warn("image metadata [{}] is empty; will re-provision", kv("image", f));
      return null;
    }
    var violations = FgImageValid.validate(img);
    if (!violations.isEmpty()) {
      log.warn(
        "image metadata [{}] is invalid ({}); will re-provision: {}",
        kv("image", f), violations.size(), kv("violations", violations)
      );
      return null;
    }
    return img;
  }

  public static void validateWorkingDir(FgVm vm, File vmRoot) {
    FgWorkingDirValid.requireExists(vm, vmRoot);
  }

  /**
   * Starts the VM, provisioning first if needed. Idempotent when already running.
   *
   * @return the launcher pid
   */
  interface FgStartOps {
    int spawn(String vmid, List<String> args, Path log);

    int pidOf(String vmid);

    void tapUp(String tapName, String bridge);

    void tapDown(String tapName);

    long timeoutMs();

    long pollMs();
  }

  private static final FgStartOps START_OPS = new FgStartOps() {
    @Override
    public int spawn(String vmid, List<String> args, Path log) {
      return FgProc.spawn(vmid, args, log);
    }

    @Override
    public int pidOf(String vmid) {
      return FgProc.pidOf(vmid);
    }

    @Override
    public void tapUp(String tapName, String bridge) {
      FgTap.up(tapName, bridge);
    }

    @Override
    public void tapDown(String tapName) {
      FgTap.down(tapName);
    }

    @Override
    public long timeoutMs() {
      return SPAWN_DISCOVERY_TIMEOUT_MS;
    }

    @Override
    public long pollMs() {
      return SPAWN_DISCOVERY_POLL_MS;
    }
  };

  public static int start(FgVm vm, File vmRoot, FgOciStore store, FgOciProgress progress) {
    var vmid = vm.tag.id;
    var running = FgProc.pidOf(vmid);
    if (running > 0) {
      return running;
    }
    FgIo.mkDirs(vmRoot);
    provision(vm, vmRoot, store, progress);
    validateWorkingDir(vm, vmRoot);
    return launch(vm, vmRoot, START_OPS);
  }

  static int launch(FgVm vm, File vmRoot, FgStartOps ops) {
    var vmid = vm.tag.id;
    var tapName = vm.network == null ? null : vm.network.tapName;
    try {
      if (tapName != null) {
        ops.tapUp(tapName, vm.network.brIf);
      }
      var rc = ops.spawn(vmid, FgVmLaunch.args(vm, vmRoot), logOf(vmRoot).toPath());
      if (rc != 0) {
        throw spawnFailed(vmid, rc);
      }
      return awaitPid(vmid, vmRoot, ops);
    } catch (RuntimeException e) {
      if (tapName != null) {
        try {
          ops.tapDown(tapName);
        } catch (Exception cleanup) {
          e.addSuppressed(cleanup);
        }
      }
      throw e;
    }
  }

  private static void provision(FgVm vm, File vmRoot, FgOciStore store, FgOciProgress progress) {
    var img = loadImage(vmRoot);
    if (img != null) {
      vm.image = img;
      return;
    }
    var lock = lockFor(vm.image.source);
    lock.lock();
    try {
      img = loadImage(vmRoot);
      if (img == null) {
        build(vm, vmRoot, store, progress);
      } else {
        vm.image = img;
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Waits for the reparented launcher to publish its process name so {@link FgProc#pidOf}
   * can discover it. The launcher double-forks and only sets {@code /proc/<pid>/comm}
   * after entering its namespaces and log ring, so discovery is not instantaneous.
   */
  private static int awaitPid(String vmid, File vmRoot, FgStartOps ops) {
    var timeoutMs = ops.timeoutMs();
    var pollMs = ops.pollMs();
    var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    while (true) {
      var pid = ops.pidOf(vmid);
      if (pid > 0) {
        return pid;
      }
      if (System.nanoTime() >= deadline) {
        throw launcherDiscoveryTimeout(vmid, timeoutMs, logOf(vmRoot));
      }
      try {
        Thread.sleep(pollMs);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw launcherDiscoveryInterrupted(vmid, e);
      }
    }
  }

  /**
   * Stops the VM (SIGTERM) and removes its TAP.
   */
  public static int stop(FgVm vm) {
    return stop(vm.tag.id, vm.network == null ? null : vm.network.tapName);
  }

  /**
   * Stops a VM by id without parsing a stack definition, always attempting TAP
   * cleanup (even when the launcher is already gone) and surfacing failures.
   */
  public static int stop(String vmid, String tapName) {
    var pid = FgProc.pidOf(vmid);
    var failures = new ArrayList<IllegalStateException>();
    if (pid > 0) {
      try {
        int rc = FgProc.terminate(pid);
        if (rc != 0 && FgProc.pidOf(vmid) > 0) {
          failures.add(terminateFailed(vmid, pid, rc));
        }
      } catch (Exception e) {
        if (FgProc.pidOf(vmid) > 0) {
          failures.add(terminateError(vmid, pid, e));
        }
      }
    }
    if (tapName != null) {
      try {
        tapDown(tapName);
      } catch (Exception e) {
        failures.add(tapRemoveFailed(tapName, vmid, e));
      }
    }
    if (!failures.isEmpty()) {
      throw stopFailed(vmid, failures);
    }
    return pid;
  }

  private static void tapDown(String tapName) {
    Exception last = null;
    for (int attempt = 1; attempt <= TAP_DOWN_ATTEMPTS; attempt++) {
      try {
        FgTap.down(tapName);
        if (!FgTap.exists(tapName)) {
          return;
        }
        last = tapStillExists(tapName);
      } catch (Exception e) {
        last = e;
      }
      if (attempt < TAP_DOWN_ATTEMPTS) {
        try {
          Thread.sleep(TAP_DOWN_RETRY_MS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw tapDownInterrupted(tapName, e);
        }
      }
    }
    throw tapDownFailed(tapName, TAP_DOWN_ATTEMPTS, last);
  }

  public static FgVmStatus statusOf(FgVm vm) {
    var pid = FgProc.pidOf(vm.tag.id);
    var state = pid > 0 ? FgVmState.running : FgVmState.stopped;
    return FgVmStatus.of(vm, pid, state);
  }

  public static String logs(File vmRoot) {
    var log = logOf(vmRoot);
    return log.exists() ? FgIo.readFile(log) : "";
  }

  public static void logsDelete(File vmRoot) {
    FgIo.truncateFile(logOf(vmRoot));
  }
}
