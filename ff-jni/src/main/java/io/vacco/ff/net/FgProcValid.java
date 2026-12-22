package io.vacco.ff.net;

import java.io.File;
import java.io.IOException;

public final class FgProcValid {

  public static IllegalStateException rmTreeFailed(File path, int code, String out) {
    return new IllegalStateException(
      "Unable to remove tree [" + path + "] (rm-tree exited " + code + "):\n" + out
    );
  }

  public static IllegalStateException rmTreeStartFailed(File path, IOException cause) {
    return new IllegalStateException("Unable to run rm-tree for [" + path + "]", cause);
  }

  public static IllegalStateException rmTreeInterrupted(File path, InterruptedException cause) {
    return new IllegalStateException("Interrupted while removing tree [" + path + "]", cause);
  }

  private FgProcValid() {
  }
}
