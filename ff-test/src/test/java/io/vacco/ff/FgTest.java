package io.vacco.ff;

import io.vacco.ff.net.FgProc;
import io.vacco.ff.oci.FgDockerIo;
import io.vacco.ff.oci.FgOciProgress;
import io.vacco.ff.oci.FgOciStore;
import io.vacco.ff.oci.FgRegistryAuthPolicy;
import io.vacco.ff.schema.FgService;
import io.vacco.ff.schema.FgServiceStatus;
import io.vacco.ff.schema.FgStack;
import io.vacco.ff.service.FgStackSvc;
import io.vacco.shax.logging.ShOption;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

  public static FgRegistryAuthPolicy registryAuthPolicy(String... registries) {
    return FgRegistryAuthPolicy.of(List.of(registries));
  }

  public static synchronized File rootfs() {
    try {
      Files.createDirectories(WORK.toPath());
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    if (rootfs == null) {
      var r = new File(WORK, "rootfs");
      FgDockerIo.extract("docker.io/library/alpine:latest", r, new FgOciStore(new File(WORK, "oci"), new File(WORK, "oci")),
        FgOciProgress.NOOP, registryAuthPolicy("docker.io"));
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
      FgDockerIo.extract("docker.io/grycap/cowsay:latest", r, new FgOciStore(new File(WORK, "oci"), new File(WORK, "oci")),
        FgOciProgress.NOOP, registryAuthPolicy("docker.io"));
      cowsayRootfs = r;
    }
    return cowsayRootfs;
  }

  public static List<String> baseArgs() {
    return baseArgs(rootfs());
  }

  public static List<String> baseArgs(File rootfsDir) {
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
      Files.deleteIfExists(logFile.toPath());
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

  public static FgStack stack(String id, String... serviceNames) {
    var stack = new FgStack().id(id);
    for (var name : serviceNames) {
      var svc = new FgService();
      svc.image = "docker.io/library/alpine:latest";
      svc.restart = "no";
      stack.services.put(name, svc);
    }
    return stack;
  }

  @SuppressWarnings("unchecked")
  public static Set<String> activeKeys(FgStackSvc svc) {
    try {
      var f = FgStackSvc.class.getDeclaredField("active");
      f.setAccessible(true);
      return (Set<String>) f.get(svc);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("unable to inspect active claims", e);
    }
  }

  @SuppressWarnings("unchecked")
  public static Map<String, FgServiceStatus> liveStates(FgStackSvc svc) {
    try {
      var f = FgStackSvc.class.getDeclaredField("live");
      f.setAccessible(true);
      return (Map<String, FgServiceStatus>) f.get(svc);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("unable to inspect live states", e);
    }
  }

  public static Process fakeRunningVm(String vmId) throws Exception {
    var dir = freshDir("fake-vm-" + vmId);
    var sleep = Files.isExecutable(Path.of("/bin/sleep")) ? Path.of("/bin/sleep") : Path.of("/usr/bin/sleep");
    if (!Files.isExecutable(sleep)) {
      throw new IllegalStateException("sleep binary not available");
    }
    var exe = dir.toPath().resolve(vmId);
    Files.copy(sleep, exe);
    if (!exe.toFile().setExecutable(true)) {
      throw new IllegalStateException("unable to make fake VM executable: " + exe);
    }
    var p = new ProcessBuilder(exe.toString(), "60").redirectErrorStream(true).start();
    var deadline = System.currentTimeMillis() + 2000;
    while (FgProc.pidOf(vmId) <= 0) {
      if (System.currentTimeMillis() >= deadline) {
        p.destroyForcibly();
        throw new IllegalStateException("fake VM process did not appear: " + vmId);
      }
      Thread.sleep(25);
    }
    return p;
  }

  public static Path repoRoot() {
    var dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
    while (dir != null && !(Files.isDirectory(dir.resolve("deploy")) && Files.isDirectory(dir.resolve("ff-jni")))) {
      dir = dir.getParent();
    }
    if (dir == null) {
      throw new IllegalStateException("expected repository root containing deploy/ and ff-jni/");
    }
    return dir;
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
