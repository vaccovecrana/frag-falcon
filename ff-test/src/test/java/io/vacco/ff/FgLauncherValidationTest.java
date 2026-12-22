package io.vacco.ff;

import io.vacco.ff.net.FgProc;
import io.vacco.ff.net.FgProcValid;
import io.vacco.ff.net.FgTap;
import io.vacco.ff.net.FgTapValid;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgLauncherValidationTest {

  private static String runAndExpectRejection(List<String> args, String expected) throws Exception {
    var pb = new ProcessBuilder();
    pb.command().add(FgProc.launcherPath().toAbsolutePath().toString());
    pb.command().addAll(args);
    pb.environment().put("LD_LIBRARY_PATH", FgProc.launcherLibDir().toAbsolutePath().toString());
    pb.redirectErrorStream(true);
    var p = pb.start();
    try (var in = p.getInputStream()) {
      var out = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      assertTrue("launcher timed out", p.waitFor(5, TimeUnit.SECONDS));
      assertEquals("expected rejection for " + args + ":\n" + out, 125, p.exitValue());
      assertTrue("expected [" + expected + "] for " + args + ":\n" + out, out.contains(expected));
      return out;
    }
  }

  private static List<String> baseArgs(String... extra) {
    var args = new ArrayList<String>();
    args.add("--foreground");
    args.add("--rootfs");
    args.add(FgTest.WORK.getAbsolutePath());
    args.addAll(List.of(extra));
    args.add("--");
    args.add("/bin/sh");
    return args;
  }

  static {
    it("rejects out-of-range numeric launcher arguments", () -> {
      runAndExpectRejection(baseArgs("--vcpus", "0"), "invalid --vcpus");
      runAndExpectRejection(baseArgs("--vcpus", "65"), "invalid --vcpus");
      runAndExpectRejection(baseArgs("--vcpus", "abc"), "invalid --vcpus");
      runAndExpectRejection(baseArgs("--ram", "127"), "invalid --ram");
      runAndExpectRejection(baseArgs("--ram", "65537"), "invalid --ram");
      runAndExpectRejection(baseArgs("--log-lines", "0"), "invalid --log-lines");
      runAndExpectRejection(baseArgs("--log-lines", "1048577"), "invalid --log-lines");
    });

    it("rejects traversal, relative and control-character paths", () -> {
      runAndExpectRejection(baseArgs("--workdir", "relative"), "invalid --workdir");
      runAndExpectRejection(baseArgs("--workdir", "/a/../b"), "invalid --workdir");
      runAndExpectRejection(baseArgs("--workdir", "/bad\npath"), "invalid --workdir");

      var dir = FgTest.freshDir("launcher-path-host");
      var file = new File(dir, "file");
      Files.writeString(file.toPath(), "x");
      runAndExpectRejection(baseArgs("--volume", "relative:/data"), "invalid --volume host path");
      runAndExpectRejection(baseArgs("--volume", file.getAbsolutePath() + ":/data"), "not a directory");
      runAndExpectRejection(baseArgs("--volume", dir.getAbsolutePath() + ":/data/../etc"), "invalid --volume guest");
      runAndExpectRejection(baseArgs("--volume", dir.getAbsolutePath() + ":/"), "invalid --volume guest");
      runAndExpectRejection(baseArgs("--volume", dir.getAbsolutePath() + ":/data\n"), "invalid --volume guest");
      runAndExpectRejection(baseArgs("--volume", dir.getAbsolutePath() + ":/data:rw"), "invalid --volume mode");
      runAndExpectRejection(baseArgs("--volume", dir.getAbsolutePath() + ":/data:ro:extra"), "invalid --volume mode");
    });

    it("rejects empty and too-long TAP names", () -> {
      assertThrows(IllegalStateException.class, () -> FgTap.up("a".repeat(16), "virbr0"));
      assertThrows(IllegalStateException.class, () -> FgTap.down(""));
    });

    it("builds tap and process-tree exceptions through named factories", () -> {
      var args = List.of("--tap-up", "--tap", "ff123");
      var timeout = FgTapValid.commandTimedOut(args, 5000);
      assertTrue(timeout instanceof IllegalStateException);
      assertEquals("tap command " + args + " timed out after 5000 ms", timeout.getMessage());
      var failed = FgTapValid.commandFailed(args, 125, "invalid --tap");
      assertEquals("tap command " + args + " failed (125):\ninvalid --tap", failed.getMessage());
      var rm = FgProcValid.rmTreeFailed(new File("/tmp/x"), 3, "busy");
      assertEquals("Unable to remove tree [/tmp/x] (rm-tree exited 3):\nbusy", rm.getMessage());
      var rmStart = FgProcValid.rmTreeStartFailed(new File("/tmp/x"), new java.io.IOException("boom"));
      assertTrue(rmStart.getMessage().contains("Unable to run rm-tree"));
      assertEquals("boom", rmStart.getCause().getMessage());
    });
  }
}
