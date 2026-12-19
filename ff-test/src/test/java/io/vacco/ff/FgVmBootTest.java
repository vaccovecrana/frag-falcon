package io.vacco.ff;

import io.vacco.ff.net.FgProc;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;
import java.util.List;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

/**
 * Boots OCI images as microVMs in a native launcher process (ff-jni/fg_vmm)
 * spawned through FgProc, and verifies host-directory volumes.
 */
@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgVmBootTest {

  static {
    it("boots Alpine in a native launcher process", () -> {
      var args = FgTest.baseArgs("it-basic");
      args.addAll(List.of("--", "/bin/sh", "-c", "echo hi"));
      var r = FgTest.runVm("it-basic", args);
      assertEquals(0, r.exitCode());
      assertTrue("expected 'hi' in console: " + r.console(), r.console().contains("hi"));
    });

    it("enables a user namespace for volume-less VMs", () -> {
      var probe = "ff-userns-" + System.nanoTime();
      var guest = "/tmp/" + probe;
      var host = new File(FgTest.rootfs(), "tmp/" + probe);
      var args = FgTest.baseArgs("it-userns");
      args.addAll(List.of("--", "/bin/sh", "-c",
        "mkdir -p /tmp && touch " + guest
          + " && chown 0:0 " + guest + " && echo USERNS-OK"));
      try {
        var r = FgTest.runVm("it-userns", args);
        assertEquals("expected guest chown to succeed: " + r.console(), 0, r.exitCode());
        assertTrue("expected USERNS-OK in console: " + r.console(), r.console().contains("USERNS-OK"));
      } finally {
        Files.deleteIfExists(host.toPath());
      }
    });

    it("maps non-root guest uids for volume-less VMs", () -> {
      if (!FgTest.hasUsermapCap() || !FgTest.hasSubIdRange()) {
        FgTest.log.info("libkrun: skipping non-root uid mapping test "
          + "(requires fg_usermap caps, run: sudo bash ff-jni/setup-caps.sh, and subuid/subgid range)");
        return;
      }
      var probe = "ff-userns-101-" + System.nanoTime();
      var guest = "/tmp/" + probe;
      var host = new File(FgTest.rootfs(), "tmp/" + probe);
      var args = FgTest.baseArgs("it-userns-101");
      args.addAll(List.of("--", "/bin/sh", "-c",
        "mkdir -p /tmp && touch " + guest
          + " && chown 101:101 " + guest + " && echo CHOWN101-OK"));
      try {
        var r = FgTest.runVm("it-userns-101", args);
        assertEquals("expected guest chown 101 to succeed: " + r.console(), 0, r.exitCode());
        assertTrue("expected CHOWN101-OK in console: " + r.console(), r.console().contains("CHOWN101-OK"));
        var uid = ((Number) Files.getAttribute(host.toPath(), "unix:uid")).longValue();
        assertEquals(FgTest.subUidStart() + 100, uid);
      } finally {
        Files.deleteIfExists(host.toPath());
      }
    });

    it("removes a rootfs tree containing subuid-owned entries", () -> {
      if (!FgTest.hasUsermapCap() || !FgTest.hasSubIdRange()) {
        FgTest.log.info("libkrun: skipping rootfs cleanup test "
          + "(requires fg_usermap caps and subuid/subgid range)");
        return;
      }
      var probe = "ff-cleanup-" + System.nanoTime();
      var guestDir = "/tmp/" + probe;
      var hostDir = new File(FgTest.rootfs(), "tmp/" + probe);
      var args = FgTest.baseArgs("it-userns-cleanup");
      args.addAll(List.of("--", "/bin/sh", "-c",
        "mkdir -p " + guestDir + "/locked && "
          + "touch " + guestDir + "/file " + guestDir + "/locked/nested && "
          + "chown 101:101 " + guestDir + " " + guestDir + "/file "
          + guestDir + "/locked " + guestDir + "/locked/nested && "
          + "chmod 0555 " + guestDir + "/locked && echo CLEANUP-READY"));
      try {
        var r = FgTest.runVm("it-userns-cleanup", args);
        assertEquals("expected guest setup to succeed: " + r.console(), 0, r.exitCode());
        assertTrue("expected CLEANUP-READY in console: " + r.console(), r.console().contains("CLEANUP-READY"));
        assertTrue("expected chowned rootfs entry", hostDir.isDirectory());
        var uid = ((Number) Files.getAttribute(
          new File(hostDir, "locked/nested").toPath(), "unix:uid")).longValue();
        assertEquals(FgTest.subUidStart() + 100, uid);
        FgProc.rmTree(hostDir);
        assertFalse("expected rootfs tree to be removed", hostDir.exists());
      } finally {
        if (hostDir.exists()) {
          FgProc.rmTree(hostDir);
        }
      }
    });

    it("removes symlinks without following them and ignores missing targets", () -> {
      var victim = FgTest.freshDir("rmtree-victim");
      Files.writeString(new File(victim, "keep.txt").toPath(), "keep");
      var target = FgTest.freshDir("rmtree-target");
      Files.writeString(new File(target, "inside.txt").toPath(), "x");
      Files.createSymbolicLink(new File(target, "link").toPath(), victim.toPath());

      FgProc.rmTree(target);
      FgProc.rmTree(new File(
        new File(FgTest.WORK, "rmtree-missing-" + System.nanoTime()), "nested"));

      assertFalse("expected target tree to be removed", target.exists());
      assertEquals("keep", Files.readString(new File(victim, "keep.txt").toPath()).trim());
    });

    it("shares a host directory read-write", () -> {
      var host = FgTest.freshDir("vol-rw");
      Files.writeString(new File(host, "host.txt").toPath(), "from-host");

      var args = FgTest.baseArgs("it-rw");
      args.add("--volume");
      args.add(host.getAbsolutePath() + ":/data");
      args.addAll(List.of("--", "/bin/sh", "-c", "cat /data/host.txt; echo guest-wrote > /data/out.txt"));
      var r = FgTest.runVm("it-rw", args);

      assertEquals(0, r.exitCode());
      assertTrue("expected host file contents: " + r.console(), r.console().contains("from-host"));
      assertEquals("guest-wrote", Files.readString(new File(host, "out.txt").toPath()).trim());
    });

    it("enforces read-only volumes", () -> {
      var host = FgTest.freshDir("vol-ro");
      Files.writeString(new File(host, "host.txt").toPath(), "from-host");

      var args = FgTest.baseArgs("it-ro");
      args.add("--volume");
      args.add(host.getAbsolutePath() + ":/data:ro");
      args.addAll(List.of("--", "/bin/sh", "-c", "echo nope > /data/out.txt"));
      var r = FgTest.runVm("it-ro", args);

      assertNotEquals("write to a read-only volume should fail", 0, r.exitCode());
      assertFalse("no file should have been written", new File(host, "out.txt").exists());
    });

    it("defaults to / when --workdir is omitted", () -> {
      var args = FgTest.baseArgs("it-default-workdir");
      args.remove(args.indexOf("--workdir") + 1);
      args.remove("--workdir");
      args.addAll(List.of("--", "/bin/sh", "-c", "test \"$(pwd)\" = / && echo root-ok"));
      var r = FgTest.runVm("it-default-workdir", args);
      assertEquals(0, r.exitCode());
      assertTrue("expected / as default working dir: " + r.console(), r.console().contains("root-ok"));
    });

    it("boots with an explicit working directory", () -> {
      var args = FgTest.baseArgs("it-workdir");
      args.set(args.indexOf("--workdir") + 1, "/tmp");
      args.addAll(List.of("--", "/bin/sh", "-c", "pwd"));
      var r = FgTest.runVm("it-workdir", args);
      assertEquals(0, r.exitCode());
      assertTrue("expected /tmp in console: " + r.console(), r.console().contains("/tmp"));
    });

    it("fails fast when the working directory is missing", () -> {
      var args = FgTest.baseArgs("it-missing-workdir");
      args.set(args.indexOf("--workdir") + 1, "/does-not-exist");
      args.addAll(List.of("--", "/bin/sh", "-c", "echo should-not-run"));
      var r = FgTest.runVm("it-missing-workdir", args);
      assertNotEquals(0, r.exitCode());
      assertTrue("expected actionable workdir error: " + r.console(),
        r.console().contains("working directory '/does-not-exist' does not exist in the guest rootfs"));
    });

    it("re-discovers a running VM by FF_VMID", () -> {
      var args = FgTest.baseArgs("it-disc");
      args.addAll(List.of("--", "/bin/sh", "-c", "sleep 3; echo done"));

      var log = new File(FgTest.WORK, "it-disc.log");
      // Launch directly (foreground) so this process stays the parent and can
      // waitFor(); --foreground disables the launcher's self-daemonization.
      var pb = new ProcessBuilder();
      pb.command().add(FgProc.launcherPath().toAbsolutePath().toString());
      pb.command().add("--foreground");
      pb.command().add("--vm-id");
      pb.command().add("it-disc");
      pb.command().addAll(args);
      pb.environment().put("LD_LIBRARY_PATH", FgProc.launcherLibDir().toAbsolutePath().toString());
      pb.redirectErrorStream(true);
      pb.redirectOutput(ProcessBuilder.Redirect.to(log));
      var p = pb.start();
      try {
        var pid = (int) p.pid();
        var found = -1;
        for (int i = 0; i < 100 && found < 0; i++) {
          found = FgProc.pidOf("it-disc");
          Thread.sleep(100);
        }
        assertEquals("FF_VMID discovery should find the running VM", pid, found);
      } finally {
        p.waitFor();
      }
    });
  }
}
