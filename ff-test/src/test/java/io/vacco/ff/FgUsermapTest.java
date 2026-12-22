package io.vacco.ff;

import io.vacco.ff.net.FgProc;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgUsermapTest {

  private record Run(int code, String output) {
  }

  private static Path repoRoot() {
    var dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
    while (dir != null && !Files.isDirectory(dir.resolve("ff-jni"))) {
      dir = dir.getParent();
    }
    assertNotNull("expected repository root containing ff-jni", dir);
    return dir;
  }

  private static synchronized File fixtureBinary() {
    try {
      var outDir = FgTest.freshDir("usermap-fixture");
      var source = repoRoot().resolve("ff-test/src/test/resources/io/vacco/ff/fg_usermap_fixture.c");
      var nsmap = repoRoot().resolve("ff-jni/src/fg/fg_nsmap.c");
      var include = repoRoot().resolve("ff-jni/src/fg");
      var binary = new File(outDir, "fg_usermap_fixture");
      if (binary.isFile()) {
        return binary;
      }
      var pb = new ProcessBuilder(
        "cc", "-Wall", "-O2", "-I" + include, source.toString(), nsmap.toString(),
        "-o", binary.getAbsolutePath()
      );
      pb.redirectErrorStream(true);
      var p = pb.start();
      var output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      int code = p.waitFor();
      assertEquals("fixture compilation failed:\n" + output, 0, code);
      return binary;
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static Run run(List<String> command) {
    try {
      var pb = new ProcessBuilder(command);
      pb.redirectErrorStream(true);
      var p = pb.start();
      var output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      int code = p.waitFor();
      return new Run(code, output);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static Run fixture(String... args) {
    var command = new ArrayList<String>();
    command.add(fixtureBinary().getAbsolutePath());
    command.addAll(List.of(args));
    return run(command);
  }

  private static File write(File dir, String name, String content) throws Exception {
    var f = new File(dir, name);
    Files.writeString(f.toPath(), content, StandardCharsets.UTF_8);
    return f;
  }

  private static long ownUid(File f) throws Exception {
    return ((Number) Files.getAttribute(f.toPath(), "unix:uid")).longValue();
  }

  private static Run runVmmWithFakeHelper(int helperExit, File vmm, File target) throws Exception {
    var script = new File(vmm.getParentFile(), "fg_usermap");
    Files.writeString(script.toPath(), "#!/bin/sh\nexit " + helperExit + "\n", StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(script.toPath(), Set.of(
      PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
      PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE,
      PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE
    ));
    var pb = new ProcessBuilder(vmm.getAbsolutePath(), "--rm-tree", target.getAbsolutePath());
    pb.environment().put("LD_LIBRARY_PATH", FgProc.launcherLibDir().toAbsolutePath().toString());
    pb.redirectErrorStream(true);
    var p = pb.start();
    var output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    int code = p.waitFor();
    return new Run(code, output);
  }

  static {
    it("looks up both subuid and subgid by username/UID and ignores a decoy GID entry", () -> {
      var data = FgTest.freshDir("usermap-data-uid-gid");
      var subuid = write(data, "subuid", "# comment\nalice:100000:65536\n");
      var subgid = write(data, "subgid", "alice:200000:65536\n2000:900000:65536\n");
      var r = fixture("dump", subuid.getAbsolutePath(), subgid.getAbsolutePath(),
        "1000", "2000", "alice");
      assertEquals(r.output(), 0, r.code());
      assertTrue(r.output(), r.output().contains("UMAP\n0 1000 1\n1 100000 65536\n"));
      assertTrue(r.output(), r.output().contains("GMAP\n0 2000 1\n1 200000 65536\n"));
      assertFalse("must not map another user's GID-keyed range", r.output().contains("900000"));
    });

    it("matches numeric UID entries for both subuid and subgid when UID differs from GID", () -> {
      var data = FgTest.freshDir("usermap-data-numeric");
      var subuid = write(data, "subuid", "1000:110000:100\n");
      var subgid = write(data, "subgid", "1000:220000:50\n2000:990000:50\n");
      var r = fixture("dump", subuid.getAbsolutePath(), subgid.getAbsolutePath(),
        "1000", "2000", "-");
      assertEquals(r.output(), 0, r.code());
      assertTrue(r.output(), r.output().contains("1 110000 100"));
      assertTrue(r.output(), r.output().contains("1 220000 50"));
      assertFalse("must not match the primary GID's numeric entry", r.output().contains("990000"));

      var rNamed = fixture("dump", subuid.getAbsolutePath(), subgid.getAbsolutePath(),
        "1000", "2000", "other");
      assertEquals(rNamed.output(), 0, rNamed.code());
      assertTrue(rNamed.output(), rNamed.output().contains("1 220000 50"));
    });

    it("rejects malformed ranges and maps only valid entries", () -> {
      var data = FgTest.freshDir("usermap-data-malformed");
      var subuidBad = write(data, "subuid-bad",
        "alice:-1:10\nalice:+5:10\nalice:abc:10\nalice:1000:0\nalice:4294967295:2\n");
      var subgidBad = write(data, "subgid-bad", "alice:200000:65536\n");
      var bad = fixture("dump", subuidBad.getAbsolutePath(), subgidBad.getAbsolutePath(),
        "1000", "2000", "alice");
      assertEquals(5, bad.code());
      assertTrue(bad.output(), bad.output().contains("ERR 5"));

      var subuidGood = write(data, "subuid-good",
        "alice:-1:10\nalice:abc:10\nalice:4294967295:2\nalice:100000:65536\n");
      var good = fixture("dump", subuidGood.getAbsolutePath(), subgidBad.getAbsolutePath(),
        "1000", "2000", "alice");
      assertEquals(good.output(), 0, good.code());
      assertTrue(good.output(), good.output().contains("1 100000 65536"));
      assertFalse(good.output(), good.output().contains("-1"));
      assertFalse(good.output(), good.output().contains("4294967295"));
    });

    it("writes single-line maps fully and reports path-specific write failures", () -> {
      var dir = FgTest.freshDir("usermap-proc-ok");
      write(dir, "setgroups", "");
      write(dir, "uid_map", "");
      write(dir, "gid_map", "");
      var ok = fixture("write-single", dir.getAbsolutePath(), "1234", "5678");
      assertEquals(ok.output(), 0, ok.code());
      assertEquals("deny", Files.readString(new File(dir, "setgroups").toPath()));
      assertEquals("0 1234 1\n", Files.readString(new File(dir, "uid_map").toPath()));
      assertEquals("0 5678 1\n", Files.readString(new File(dir, "gid_map").toPath()));

      var fullDir = FgTest.freshDir("usermap-proc-full");
      write(fullDir, "setgroups", "");
      write(fullDir, "uid_map", "");
      Files.createSymbolicLink(new File(fullDir, "gid_map").toPath(), Path.of("/dev/full"));
      var full = fixture("write-single", fullDir.getAbsolutePath(), "1234", "5678");
      assertNotEquals(0, full.code());
      assertTrue(full.output(), full.output().contains("gid_map"));
      assertTrue(full.output(), full.output().contains("ERR"));

      var missingDir = FgTest.freshDir("usermap-proc-missing");
      write(missingDir, "setgroups", "");
      var missing = fixture("write-single", missingDir.getAbsolutePath(), "1234", "5678");
      assertNotEquals(0, missing.code());
      assertTrue(missing.output(), missing.output().contains("uid_map"));

      var fileOut = new File(dir, "not-a-dir");
      var fileFail = fixture("write-file", fileOut.getAbsolutePath(), "data");
      assertNotEquals(0, fileFail.code());
      assertTrue(fileFail.output(), fileFail.output().contains("ERR"));
    });

    it("fails with path-specific errors when writing maps to a non-userns target", () -> {
      var sleep = new ProcessBuilder("/bin/sleep", "5").start();
      try {
        var r = fixture("write-target", Long.toString(sleep.pid()));
        assertNotEquals("normal target process must reject namespace map writes", 0, r.code());
        assertTrue(r.output(), r.output().contains("/proc/" + sleep.pid() + "/"));
        assertTrue(r.output(), r.output().contains("writing"));
      } finally {
        sleep.destroyForcibly();
        sleep.waitFor(5, TimeUnit.SECONDS);
      }
    });

    it("falls back to single-line mapping when fg_usermap reports no range", () -> {
      var dir = FgTest.freshDir("usermap-vmm-norange");
      var vmm = new File(dir, "fg_vmm");
      Files.copy(FgProc.launcherPath(), vmm.toPath());
      assertTrue(vmm.setExecutable(true));
      if (ownUid(dir) == 0) {
        FgTest.log.info("libkrun: skipping unprivileged fg_vmm fallback fixture when running as root");
        return;
      }
      var target = new File(dir, "target-tree");
      assertTrue(target.mkdirs());
      write(target, "keep.txt", "v");
      var r = runVmmWithFakeHelper(5, vmm, target);
      assertEquals(r.output(), 0, r.code());
      assertTrue(r.output(), r.output().contains("WARNING"));
      assertFalse("fallback must remove target tree", target.exists());
    });

    it("aborts the launcher on helper map-write failures instead of falling back", () -> {
      var dir = FgTest.freshDir("usermap-vmm-fail");
      var vmm = new File(dir, "fg_vmm");
      Files.copy(FgProc.launcherPath(), vmm.toPath());
      assertTrue(vmm.setExecutable(true));
      if (ownUid(dir) == 0) {
        FgTest.log.info("libkrun: skipping unprivileged fg_vmm failure fixture when running as root");
        return;
      }
      var target = new File(dir, "target-tree");
      assertTrue(target.mkdirs());
      write(target, "keep.txt", "v");
      var r = runVmmWithFakeHelper(8, vmm, target);
      assertEquals(r.output(), 125, r.code());
      assertTrue(r.output(), r.output().contains("user namespace mapping failed"));
      assertTrue(r.output(), r.output().contains("exit 8"));
      assertTrue("failed mapping must not proceed to remove tree", target.isDirectory());
      assertTrue(new File(target, "keep.txt").isFile());
    });
  }
}
