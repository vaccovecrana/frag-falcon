package io.vacco.ff.net;

import java.io.IOException;
import java.util.List;

public final class FgTapValid {

  public static IllegalStateException commandTimedOut(List<String> args, long timeoutMs) {
    return new IllegalStateException(
      "tap command " + args + " timed out after " + timeoutMs + " ms"
    );
  }

  public static IllegalStateException commandFailed(List<String> args, int code, String out) {
    return new IllegalStateException("tap command " + args + " failed (" + code + "):\n" + out);
  }

  public static IllegalStateException commandInterrupted(List<String> args, InterruptedException cause) {
    return new IllegalStateException("Interrupted while running tap command " + args, cause);
  }

  public static IllegalStateException commandStartFailed(List<String> args, IOException cause) {
    return new IllegalStateException("Unable to run tap command " + args, cause);
  }

  private FgTapValid() {
  }
}
