package io.vacco.ff;

import io.vacco.ff.net.FgProc;
import io.vacco.ff.oci.FgDockerIo;
import io.vacco.ff.oci.FgOciStore;
import io.vacco.shax.logging.ShOption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

public class FgTest {

  static {
    ShOption.setSysProp(ShOption.IO_VACCO_SHAX_DEVMODE, "true");
    ShOption.setSysProp(ShOption.IO_VACCO_SHAX_PRETTYPRINT, "true");
  }

  public static final Logger log = LoggerFactory.getLogger(FgTest.class);

  public record RunResult(int exitCode, String console) {
  }

  public static final File WORK = new File("./build/it");

  private static File rootfs;
  private static File cowsayRootfs;

  public static synchronized File rootfs() {
    try {
      Files.createDirectories(WORK.toPath());
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    if (rootfs == null) {
      var r = new File(WORK, "rootfs");
      FgDockerIo.extract("docker.io/library/alpine:latest", r, new FgOciStore(new File(WORK, "oci"), new File(WORK, "oci")));
      rootfs = r;
    }
    return rootfs;
  }

  /**
   * Cached rootfs for the grycap/cowsay image, shared by the expansion and boot
   * tests so the image is pulled once.
   */
  public static synchronized File cowsayRootfs() {
    try {
      Files.createDirectories(WORK.toPath());
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    if (cowsayRootfs == null) {
      var r = new File(WORK, "cowsay-rootfs");
      FgDockerIo.extract("docker.io/grycap/cowsay:latest", r, new FgOciStore(new File(WORK, "oci"), new File(WORK, "oci")));
      cowsayRootfs = r;
    }
    return cowsayRootfs;
  }

  public static List<String> baseArgs(String vmId) {
    return baseArgs(vmId, rootfs());
  }

  public static List<String> baseArgs(String vmId, File rootfsDir) {
    var args = new ArrayList<String>();
    args.add("--rootfs");
    args.add(rootfsDir.getAbsolutePath());
    args.add("--vcpus");
    args.add("2");
    args.add("--ram");
    args.add("256");
    args.add("--workdir");
    args.add("/");
    args.add("--env");
    args.add("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
    return args;
  }

  public static RunResult runVm(String vmId, List<String> args) throws Exception {
    var logFile = new File(WORK, vmId + ".log");
    if (logFile.exists()) {
      logFile.delete();
    }
    // Launch the launcher directly (not through FgProc.spawn) so this test process
    // stays its parent and can waitFor() the guest exit code. Production uses the
    // daemonizing spawn; tests deliberately keep a controllable child.
    var pb = new ProcessBuilder();
    pb.command().add(FgProc.launcherPath().toAbsolutePath().toString());
    pb.command().add("--foreground");
    pb.command().add("--vm-id");
    pb.command().add(vmId);
    pb.command().addAll(args);
    pb.environment().put("LD_LIBRARY_PATH", FgProc.launcherLibDir().toAbsolutePath().toString());
    pb.redirectErrorStream(true);
    pb.redirectOutput(ProcessBuilder.Redirect.to(logFile));
    var p = pb.start();
    int code = p.waitFor();
    var out = logFile.exists() ? Files.readString(logFile.toPath()) : "";
    log.info("libkrun: vm={} exit={} console:\n{}", vmId, code, out);
    return new RunResult(code, out);
  }

  /**
   * Runs the launcher in a privileged utility mode (e.g. --tap-up / --tap-down).
   */
  public static void runLauncherTool(List<String> args) throws Exception {
    var bin = io.vacco.ff.net.FgProc.launcherPath();
    var pb = new ProcessBuilder();
    pb.command().add(bin.toAbsolutePath().toString());
    pb.command().addAll(args);
    pb.environment().put("LD_LIBRARY_PATH",
      io.vacco.ff.net.FgProc.launcherLibDir().toAbsolutePath().toString());
    pb.redirectErrorStream(true);
    var p = pb.start();
    var out = new String(p.getInputStream().readAllBytes());
    int code = p.waitFor();
    if (code != 0) {
      throw new IllegalStateException("launcher tool failed (" + code + ") for " + args + ":\n" + out);
    }
    log.info("libkrun: {} -> {}", args, out.trim());
  }

  private static String fileCaps(File bin) {
    if (bin == null) {
      return "";
    }
    var getcap = new File("/sbin/getcap");
    if (!getcap.exists()) {
      getcap = new File("/usr/sbin/getcap");
    }
    if (!getcap.exists()) {
      return "";
    }
    try {
      var p = new ProcessBuilder(getcap.getAbsolutePath(), bin.getAbsolutePath())
        .redirectErrorStream(true).start();
      var out = new String(p.getInputStream().readAllBytes());
      p.waitFor();
      return out;
    } catch (Exception e) {
      return "";
    }
  }

  /**
   * True when the configured launcher carries the cap_net_admin file capability.
   */
  public static boolean hasNetCap() {
    return fileCaps(io.vacco.ff.net.FgProc.launcherPath().toFile()).contains("cap_net_admin");
  }

  public static boolean hasUsermapCap() {
    var caps = fileCaps(io.vacco.ff.net.FgNative.path("fg_usermap").toFile());
    return caps.contains("cap_setuid") && caps.contains("cap_setgid");
  }

  private static String currentUid() {
    try {
      for (var line : Files.readAllLines(new File("/proc/self/status").toPath())) {
        if (line.startsWith("Uid:")) {
          return line.substring(4).trim().split("\\s+")[0];
        }
      }
    } catch (Exception ignored) {
    }
    return "";
  }

  public static long subUidStart() {
    var user = System.getProperty("user.name", "");
    var uid = currentUid();
    try {
      for (var line : Files.readAllLines(new File("/etc/subuid").toPath())) {
        if (line.isBlank() || line.startsWith("#")) {
          continue;
        }
        var parts = line.split(":");
        if (parts.length >= 3 && (parts[0].equals(uid) || parts[0].equals(user))) {
          try {
            if (Long.parseLong(parts[2]) > 0) {
              return Long.parseLong(parts[1]);
            }
          } catch (NumberFormatException ignored) {
          }
        }
      }
    } catch (Exception ignored) {
    }
    return -1;
  }

  public static boolean hasSubIdRange() {
    var user = System.getProperty("user.name", "");
    var uid = currentUid();
    return subUidStart() >= 0 && hasSubIdEntry("/etc/subgid", user, uid);
  }

  private static boolean hasSubIdEntry(String file, String user, String uid) {
    try {
      for (var line : Files.readAllLines(new File(file).toPath())) {
        if (line.isBlank() || line.startsWith("#")) {
          continue;
        }
        var parts = line.split(":");
        if (parts.length >= 3 && (parts[0].equals(uid) || parts[0].equals(user))) {
          try {
            return Long.parseLong(parts[2]) > 0;
          } catch (NumberFormatException ignored) {
          }
        }
      }
    } catch (Exception ignored) {
    }
    return false;
  }

  public static File freshDir(String name) throws Exception {
    var dir = new File(WORK, name);
    if (dir.exists()) {
      deleteRecursively(dir);
    }
    Files.createDirectories(dir.toPath());
    return dir;
  }

  private static void deleteRecursively(File f) throws Exception {
    try (var paths = Files.walk(f.toPath())) {
      paths.sorted((a, b) -> b.getNameCount() - a.getNameCount())
        .forEach(p -> {
          try {
            Files.deleteIfExists(p);
          } catch (Exception e) {
            throw new RuntimeException(e);
          }
        });
    }
  }
}
