package io.vacco.ff.service;

import java.util.ArrayList;
import java.util.List;

public final class FgStackLifecycleValid {

  public static FgStackSvc.FgBusyException busy(String stackId, String service) {
    return new FgStackSvc.FgBusyException(stackId, service);
  }

  public static IllegalStateException stopServiceFailed(String id, String service, Exception cause) {
    return new IllegalStateException(
      "Failed to stop service [" + id + "/" + service + "]: " + cause.getMessage(), cause
    );
  }

  public static IllegalStateException stopFailed(String id, List<IllegalStateException> failures) {
    var parts = new ArrayList<String>();
    for (var f : failures) {
      parts.add(f.getMessage());
    }
    var ex = new IllegalStateException(
      "Failed to stop stack [" + id + "]: " + String.join("; ", parts)
    );
    for (var f : failures) {
      ex.addSuppressed(f);
    }
    return ex;
  }

  private FgStackLifecycleValid() {
  }
}
