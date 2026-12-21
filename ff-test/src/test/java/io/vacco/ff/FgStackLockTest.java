package io.vacco.ff;

import com.google.gson.Gson;
import io.vacco.ff.service.FgStackSvc;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgStackLockTest {

  private static final Gson G = new Gson();

  static {
    it("rolls back partial claims on busy service and releases claims after operations", () -> {
      var vmDir = FgTest.freshDir("lock-busy");
      var ociDir = FgTest.freshDir("lock-busy-oci");
      var id = "busy";
      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        svc.save(FgTest.stack(id, "app", "worker"));
        var active = FgTest.activeKeys(svc);
        active.add(id + "/worker");
        try {
          assertThrows(FgStackSvc.FgBusyException.class, () -> svc.start(id));
          assertEquals(1, active.size());
          assertTrue(active.contains(id + "/worker"));
          assertFalse(active.contains(id + "/app"));

          assertThrows(FgStackSvc.FgBusyException.class, () -> svc.stop(id));
          assertEquals(1, active.size());
          assertTrue(active.contains(id + "/worker"));
          assertFalse(active.contains(id + "/app"));

          assertThrows(FgStackSvc.FgBusyException.class, () -> svc.update(id));
          assertEquals(1, active.size());
          assertTrue(active.contains(id + "/worker"));
          assertFalse(active.contains(id + "/app"));
        } finally {
          active.remove(id + "/worker");
        }
        assertTrue(active.isEmpty());

        svc.update(id);
        assertTrue(active.isEmpty());
        svc.stop(id);
        assertTrue(active.isEmpty());
      }
    });
  }
}
