package io.vacco.ff;

import io.vacco.ff.service.FgVmId;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgVmIdTest {

  static {
    it("derives a deterministic, stable VM id", () -> {
      var a = FgVmId.of("stack-a", "service");
      var b = FgVmId.of("stack-a", "service");
      var c = FgVmId.of("stack-a", "worker-0");
      assertEquals(a, b);
      assertNotEquals(a, c);
      assertTrue(!a.isEmpty() && a.length() <= 8);
    });

    it("uses the shared TAP and MAC prefix constants", () -> {
      assertTrue(FgVmId.tapName("deadbeef").startsWith(FgVmId.TAP_PREFIX));
      assertTrue(FgVmId.macString("deadbeef").startsWith(FgVmId.MAC_PREFIX + ":"));
      assertTrue(FgVmId.tapName("deadbeef").length() <= FgVmId.MAX_INTERFACE_NAME_LEN);
    });

    it("produces tap names and vm ids within the 15-char limit", () -> {
      assertTrue(FgVmId.tapName("deadbeef").length() <= 15);
      assertTrue(FgVmId.tapName("deadbeef").startsWith("ff"));
      assertTrue(FgVmId.of("stack", "service").length() <= 15);
    });

    it("derives a locally-administered MAC address", () -> {
      var mac = FgVmId.macString("deadbeef");
      assertTrue(mac.matches("52:54:00:[0-9a-f]{2}:[0-9a-f]{2}:[0-9a-f]{2}"));
      assertEquals(mac, FgVmId.macString("deadbeef"));
    });
  }
}
