package io.vacco.ff.service;

import io.vacco.ff.schema.FgVm;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

public final class FgVmValid {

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

  private FgVmValid() {
  }
}
