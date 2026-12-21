package io.vacco.ff;

import com.google.gson.Gson;
import io.vacco.ff.net.FgJni;
import io.vacco.ff.net.FgTap;
import io.vacco.ff.service.FgStackSvc;
import io.vacco.ff.service.FgVmId;
import io.vacco.ff.service.FgVmSvc;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import static io.vacco.ff.FgTest.log;
import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgTapLifecycleTest {

  private static final Gson G = new Gson();

  private static String uniqueTap(String prefix) {
    return prefix + Integer.toHexString((int) (ProcessHandle.current().pid() & 0xffff))
      + Integer.toHexString((int) (System.nanoTime() & 0xff));
  }

  static {
    it("creates, deletes, and idempotently re-deletes a persistent TAP", () -> {
      if (!FgTest.hasNetCap()) {
        log.info("libkrun: skipping TAP lifecycle test (no cap_net_admin)");
        return;
      }
      var bridges = FgJni.getLinuxBridgeInterfaces();
      if (bridges.isEmpty()) {
        log.info("libkrun: skipping TAP lifecycle test (no Linux bridge)");
        return;
      }
      var bridge = bridges.get(0);
      var tap = uniqueTap("fft");
      try {
        FgTap.up(tap, bridge);
        assertTrue("expected TAP " + tap + " to exist", FgTap.exists(tap));
        FgTap.up(tap, bridge);
        assertTrue(FgTap.exists(tap));
        FgTap.down(tap);
        assertFalse("expected TAP " + tap + " to be removed", FgTap.exists(tap));
        FgTap.down(tap);
        assertFalse(FgTap.exists(tap));
      } finally {
        try {
          FgTap.down(tap);
        } catch (Exception ignored) {
        }
      }
    });

    it("cleans up a persistent TAP when bridge attachment fails", () -> {
      if (!FgTest.hasNetCap()) {
        log.info("libkrun: skipping TAP attach-failure test (no cap_net_admin)");
        return;
      }
      var tap = uniqueTap("ffb");
      assertThrows(IllegalStateException.class, () -> FgTap.up(tap, "ff-no-such-bridge"));
      assertFalse("expected partially created TAP " + tap + " to be cleaned up", FgTap.exists(tap));
    });

    it("removes stale stack TAPs on stop even when no launcher is running", () -> {
      if (!FgTest.hasNetCap()) {
        log.info("libkrun: skipping stack TAP stop test (no cap_net_admin)");
        return;
      }
      var bridges = FgJni.getLinuxBridgeInterfaces();
      if (bridges.isEmpty()) {
        log.info("libkrun: skipping stack TAP stop test (no Linux bridge)");
        return;
      }
      var bridge = bridges.get(0);
      var vmDir = FgTest.freshDir("tap-stop");
      var ociDir = FgTest.freshDir("tap-stop-oci");
      var id = "tapstop";
      var vmid = FgVmId.of(id, "app");
      var tap = FgVmId.tapName(vmid);
      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        var stack = FgTest.stack(id, "app").bridge(bridge);
        svc.save(stack);
        FgTap.up(tap, bridge);
        assertTrue(FgTap.exists(tap));
        svc.stop(id);
        assertFalse("expected stack TAP " + tap + " to be removed", FgTap.exists(tap));

        FgTap.up(tap, bridge);
        assertTrue(FgTap.exists(tap));
        FgVmSvc.stop(vmid, tap);
        assertFalse("expected low-level stop to remove TAP " + tap, FgTap.exists(tap));
      } finally {
        try {
          FgTap.down(tap);
        } catch (Exception ignored) {
        }
        io.vacco.ff.util.FgIo.delete(vmDir);
        io.vacco.ff.util.FgIo.delete(ociDir);
      }
    });
  }
}
