package io.vacco.ff.net;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Manages the host lifecycle of a VM's TAP device by invoking the native
 * launcher's privileged utility modes ({@code --tap-up}/{@code --tap-down}).
 *
 * <p>A TAP can be attached by only one process, so the device is created
 * persistent here (fd closed) and later opened by the VM launcher.
 */
public final class FgTap {

  private FgTap() {
  }

  private static final long COMMAND_TIMEOUT_MS = 5000;

  public static void up(String tapName, String bridge) {
    var args = new ArrayList<String>();
    args.add("--tap-up");
    args.add("--tap");
    args.add(tapName);
    if (bridge != null) {
      args.add("--bridge");
      args.add(bridge);
    }
    run(args);
  }

  public static void down(String tapName) {
    run(List.of("--tap-down", "--tap", tapName));
  }

  public static boolean exists(String tapName) {
    return Files.exists(Path.of("/sys/class/net", tapName));
  }

  private static void run(List<String> args) {
    var pb = new ProcessBuilder();
    pb.command().add(FgProc.launcherPath().toAbsolutePath().toString());
    pb.command().addAll(args);
    pb.environment().put("LD_LIBRARY_PATH", FgProc.launcherLibDir().toAbsolutePath().toString());
    pb.redirectErrorStream(true);
    Process p = null;
    try {
      p = pb.start();
      if (!p.waitFor(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
        p.destroyForcibly();
        throw FgTapValid.commandTimedOut(args, COMMAND_TIMEOUT_MS);
      }
      int code = p.exitValue();
      var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      if (code != 0) {
        throw FgTapValid.commandFailed(args, code, out);
      }
    } catch (InterruptedException e) {
      if (p != null) {
        p.destroyForcibly();
      }
      Thread.currentThread().interrupt();
      throw FgTapValid.commandInterrupted(args, e);
    } catch (IOException e) {
      throw FgTapValid.commandStartFailed(args, e);
    }
  }
}
