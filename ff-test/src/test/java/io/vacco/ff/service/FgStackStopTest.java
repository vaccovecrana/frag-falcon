package io.vacco.ff.service;

import com.google.gson.Gson;
import io.vacco.ff.FgTest;
import io.vacco.ff.schema.FgServiceStatus;
import io.vacco.ff.schema.FgStack;
import io.vacco.ff.schema.FgStackState;
import io.vacco.ff.schema.FgVmState;
import io.vacco.ff.util.FgIo;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgStackStopTest {

  private static final Gson G = new Gson();

  static {
    it("attempts every service, aggregates failures, and always releases locks", () -> {
      var vmDir = FgTest.freshDir("stop-aggregate");
      var ociDir = FgTest.freshDir("stop-aggregate-oci");
      var id = "stopagg";
      var stack = FgTest.stack(id, "app", "worker").bridge("virbr0");
      FgIo.mkDirs(new File(vmDir, id));
      FgIo.toJson(stack, new File(new File(vmDir, id), "stack.json"), G);
      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        var stopped = new ArrayList<String>();
        var taps = new ArrayList<String>();
        var ex = assertThrows(IllegalStateException.class, () -> svc.stop(id, (vmid, tapName) -> {
          stopped.add(vmid);
          taps.add(tapName);
          throw new IllegalStateException("boom-" + vmid);
        }));
        assertTrue(ex.getMessage().contains("Failed to stop stack [" + id + "]"));
        assertEquals(2, stopped.size());
        assertTrue(stopped.contains(FgVmId.of(id, "app")));
        assertTrue(stopped.contains(FgVmId.of(id, "worker")));
        assertTrue(taps.contains(FgVmId.tapName(FgVmId.of(id, "app"))));
        assertTrue(taps.contains(FgVmId.tapName(FgVmId.of(id, "worker"))));
        assertEquals(2, ex.getSuppressed().length);
        assertTrue(FgTest.activeKeys(svc).isEmpty());

        for (var service : List.of("app", "worker")) {
          FgServiceStatus ss = svc.status(id).services.get(service);
          assertEquals(FgVmState.failed, ss.state);
          assertTrue(ss.error, ss.error.contains("boom-"));
        }

        var ok = svc.stop(id, (vmid, tapName) -> 0);
        assertEquals(FgStackState.stopped, ok.state);
        assertTrue(FgTest.activeKeys(svc).isEmpty());
        for (var service : List.of("app", "worker")) {
          assertNull(ok.services.get(service).error);
          assertEquals(FgVmState.stopped, ok.services.get(service).state);
        }
      }
    });

    it("aborts delete on stop failure and leaves the definition for retry", () -> {
      var vmDir = FgTest.freshDir("delete-stop-fail");
      var ociDir = FgTest.freshDir("delete-stop-fail-oci");
      var id = "delfail";
      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        svc.save(FgTest.stack(id, "app"));
        var stackFile = new File(new File(vmDir, id), "stack.json");
        assertTrue(stackFile.isFile());

        var ex = assertThrows(IllegalStateException.class, () -> svc.delete(id, (vmid, tapName) -> {
          throw new IllegalStateException("tap cleanup failed for " + tapName);
        }));
        assertTrue(ex.getMessage(), ex.getMessage().contains("Failed to stop stack [" + id + "]"));
        assertTrue(stackFile.isFile());
        assertTrue(FgTest.activeKeys(svc).isEmpty());

        svc.delete(id, (vmid, tapName) -> 0);
        assertFalse(new File(vmDir, id).exists());
        assertTrue(FgTest.activeKeys(svc).isEmpty());
      }
    });
  }
}
