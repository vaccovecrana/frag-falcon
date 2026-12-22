package io.vacco.ff.service;

import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.nio.file.Path;

import static j8spec.J8Spec.it;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgNetAdminGuidanceTest {

  static {
    it("recommends production capabilities without advising setcap on a deployed launcher", () -> {
      var launcher = Path.of("/opt/flc/fg_vmm");
      var message = FgContext.missingNetAdminMessage(launcher);

      assertTrue(message, message.contains(launcher.toString()));
      assertTrue(message, message.contains("AmbientCapabilities=CAP_NET_ADMIN"));
      assertTrue(message, message.contains("deploy/flc.service"));
      assertTrue(message, message.contains("deploy/setup.sh"));
      assertTrue(message, message.contains("as root"));
      assertTrue(message, message.contains("Development/tests only"));
      assertTrue(message, message.contains("sudo bash ff-jni/setup-caps.sh"));
      assertTrue(message, message.contains("never setcap a deployed fg_vmm"));
      assertTrue(message, message.contains("CAVEATS.md §4"));
      assertFalse(message, message.contains("sudo setcap cap_net_admin+ep"));
    });
  }
}
