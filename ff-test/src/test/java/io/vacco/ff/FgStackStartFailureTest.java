package io.vacco.ff;

import com.google.gson.Gson;
import io.vacco.ff.oci.FgEnvVar;
import io.vacco.ff.oci.FgImage;
import io.vacco.ff.schema.FgVmState;
import io.vacco.ff.service.FgStackSvc;
import io.vacco.ff.service.FgVmSvc;
import io.vacco.ff.util.FgIo;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.nio.file.Files;
import java.util.List;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgStackStartFailureTest {

  private static final Gson G = new Gson();

  static {
    it("records a failed live state with the error when start fails", () -> {
      var vmDir = FgTest.freshDir("start-fail");
      var ociDir = FgTest.freshDir("start-fail-oci");
      var id = "startfail";
      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        var stack = FgTest.stack(id, "app");
        stack.services.get("app").working_dir = "/missing-dir";
        svc.save(stack);
        var dir = svc.serviceDir(id, "app");
        var rootfs = FgVmSvc.rootfsOf(dir);
        Files.createDirectories(rootfs.toPath());
        var img = FgImage.of(rootfs.getAbsolutePath(), new String[]{"/bin/sh"}, null,
          List.of(FgEnvVar.of("PATH", "/bin")), null);
        img.source = "docker.io/library/alpine:latest";
        FgIo.toJson(img, FgVmSvc.imageOf(dir), G);

        svc.start(id);
        var deadline = System.currentTimeMillis() + 5000;
        var failed = false;
        while (System.currentTimeMillis() < deadline) {
          var ss = svc.status(id).services.get("app");
          if (ss != null && ss.state == FgVmState.failed && ss.error != null) {
            failed = true;
            break;
          }
          Thread.sleep(25);
        }
        assertTrue("expected start failure to be recorded as failed live state", failed);
        var ss = svc.status(id).services.get("app");
        assertTrue(ss.error, ss.error.contains("/missing-dir"));
        assertTrue(FgTest.liveStates(svc).containsKey(id + "/app"));
        assertEquals(FgVmState.failed, FgTest.liveStates(svc).get(id + "/app").state);
        assertTrue(ss.error, ss.error.contains("does not exist in the guest rootfs"));
        for (int i = 0; i < 100 && !FgTest.activeKeys(svc).isEmpty(); i++) {
          Thread.sleep(25);
        }
        assertTrue("expected service claims to be released", FgTest.activeKeys(svc).isEmpty());
      }
    });
  }
}
