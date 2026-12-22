package io.vacco.ff;

import com.google.gson.Gson;
import io.vacco.ff.api.FgApiHdl;
import io.vacco.ff.schema.FgService;
import io.vacco.ff.schema.FgStack;
import io.vacco.ff.schema.FgStackRef;
import io.vacco.ff.service.FgStackLifecycleValid;
import io.vacco.ff.service.FgStackSvc;
import jakarta.ws.rs.core.Response;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgApiErrorMappingTest {

  private static final Gson G = new Gson();

  static {
    it("maps validation failures to 400 with validations and non-validation failures without them", () -> {
      var vmDir = FgTest.freshDir("api-map-vm");
      var ociDir = FgTest.freshDir("api-map-oci");
      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        var hdl = new FgApiHdl(svc);
        var bad = new FgStack().id("bad-stack");
        var s = new FgService();
        s.image = "Not An Image";
        bad.services.put("app", s);
        var validationResp = hdl.apiV1StackPost(bad);
        assertEquals(Response.Status.BAD_REQUEST, validationResp.status);
        assertNotNull(validationResp.body.error);
        assertTrue(validationResp.body.validations.stream()
          .anyMatch(v -> v.key.equals("ff.stack.service.image.invalid")));

        var missingResp = hdl.apiV1StackIdGet("missing-stack");
        assertEquals(Response.Status.BAD_REQUEST, missingResp.status);
        assertTrue(missingResp.body.error.contains("No such stack"));
        assertTrue(missingResp.body.validations == null || missingResp.body.validations.isEmpty());
      }
    });

    it("maps busy operations to 409 with an error body and no validation keys", () -> {
      var vmDir = FgTest.freshDir("api-map-busy-vm");
      var ociDir = FgTest.freshDir("api-map-busy-oci");
      var id = "busy-map";
      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        svc.save(FgTest.stack(id, "app"));
        var active = FgTest.activeKeys(svc);
        active.add(id + "/app");
        try {
          var resp = new FgApiHdl(svc).apiV1StackStartPost(FgStackRef.of(id));
          assertEquals(Response.Status.CONFLICT, resp.status);
          assertTrue(resp.body.error.contains("Operation already in progress for " + id + "/app"));
          assertTrue(resp.body.validations == null || resp.body.validations.isEmpty());
        } finally {
          active.remove(id + "/app");
        }
      }
    });

    it("builds stack lifecycle exceptions with existing fields, messages and suppressed causes", () -> {
      var busy = FgStackLifecycleValid.busy("stack-1", "worker");
      assertEquals("stack-1", busy.stackId);
      assertEquals("worker", busy.service);
      assertEquals("Operation already in progress for stack-1/worker", busy.getMessage());
      var cause = new IllegalStateException("boom");
      var serviceFailed = FgStackLifecycleValid.stopServiceFailed("stack-1", "worker", cause);
      assertEquals("Failed to stop service [stack-1/worker]: boom", serviceFailed.getMessage());
      assertEquals(cause, serviceFailed.getCause());
      var failed = FgStackLifecycleValid.stopFailed("stack-1", java.util.List.of(serviceFailed));
      assertEquals("Failed to stop stack [stack-1]: Failed to stop service [stack-1/worker]: boom", failed.getMessage());
      assertEquals(1, failed.getSuppressed().length);
      assertEquals(serviceFailed, failed.getSuppressed()[0]);
    });
  }
}
