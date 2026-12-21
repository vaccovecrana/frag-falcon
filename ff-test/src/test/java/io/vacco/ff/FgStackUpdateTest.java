package io.vacco.ff;

import com.google.gson.Gson;
import io.vacco.ff.api.FgApiHdl;
import io.vacco.ff.schema.FgProvision;
import io.vacco.ff.schema.FgServiceStatus;
import io.vacco.ff.schema.FgStackState;
import io.vacco.ff.schema.FgVmState;
import io.vacco.ff.service.FgConflictException;
import io.vacco.ff.service.FgStackSvc;
import io.vacco.ff.service.FgVmId;
import io.vacco.ff.service.FgVmSvc;
import io.vacco.ff.util.FgIo;
import jakarta.ws.rs.core.Response;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;

import static io.vacco.ff.FgTest.log;
import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgStackUpdateTest {

  private static final Gson G = new Gson();

  static {
    it("propagates deletion failures through FgIo.delete", () -> {
      var missingParent = FgTest.freshDir("delete-missing");
      var missing = new File(missingParent, "absent") {
        @Override
        public boolean exists() {
          return true;
        }
      };
      var missingEx = assertThrows(IllegalStateException.class, () -> FgIo.delete(missing));
      assertNotNull(missingEx.getCause());

      var locked = FgTest.freshDir("delete-locked");
      var kept = new File(locked, "keep.txt");
      Files.writeString(kept.toPath(), "keep");
      if (!locked.setWritable(false, false) || locked.canWrite()) {
        try {
          var procEx = assertThrows(IllegalStateException.class, () -> FgIo.delete(new File("/proc/self/status")));
          assertNotNull(procEx.getCause());
        } finally {
          locked.setWritable(true, true);
          FgIo.delete(locked);
        }
      } else {
        try {
          var ex = assertThrows(IllegalStateException.class, () -> FgIo.delete(locked));
          assertNotNull(ex.getCause());
          assertTrue(kept.isFile());
        } finally {
          locked.setWritable(true, true);
          FgIo.delete(locked);
        }
      }
    });

    it("rejects PATCH against a running stack without deleting its files", () -> {
      var vmDir = FgTest.freshDir("update-running");
      var ociDir = FgTest.freshDir("update-running-oci");
      var id = "updrun";
      Process fake = null;
      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        svc.save(FgTest.stack(id, "app", "worker"));
        var appDir = svc.serviceDir(id, "app");
        var rootfs = FgVmSvc.rootfsOf(appDir);
        var image = FgVmSvc.imageOf(appDir);
        FgIo.mkDirs(rootfs);
        var rootFile = new File(rootfs, "keep.txt");
        Files.writeString(rootFile.toPath(), "keep");
        Files.writeString(image.toPath(), "{}");
        fake = FgTest.fakeRunningVm(FgVmId.of(id, "app"));
        try {
          var ex = assertThrows(FgConflictException.class, () -> svc.update(id));
          assertTrue(ex.validations.stream().anyMatch(v -> v.key.equals("ff.stack.running")));
          assertTrue(rootFile.isFile());
          assertTrue(image.isFile());
          assertTrue(FgTest.activeKeys(svc).isEmpty());

          var resp = new FgApiHdl(svc).apiV1StackIdPatch(id);
          assertEquals(Response.Status.CONFLICT, resp.status);
          assertNotNull(resp.body.error);
          assertTrue(resp.body.validations.stream().anyMatch(v -> v.key.equals("ff.stack.running")));
        } finally {
          fake.destroy();
          fake.waitFor();
          fake = null;
        }
        var status = svc.update(id);
        assertEquals(FgStackState.stopped, status.state);
        assertFalse(rootfs.exists());
        assertFalse(image.exists());
        assertTrue(FgTest.activeKeys(svc).isEmpty());
      } finally {
        if (fake != null) {
          fake.destroyForcibly();
        }
      }
    });

    it("clears stale live state on update", () -> {
      var vmDir = FgTest.freshDir("update-stale");
      var ociDir = FgTest.freshDir("update-stale-oci");
      var id = "stale";
      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        svc.save(FgTest.stack(id, "app"));
        var stale = FgServiceStatus.of("app", FgVmId.of(id, "app"), FgVmState.failed, -1)
          .withError("old failure");
        stale.provision = new FgProvision();
        stale.provision.layersDone = 1;
        stale.provision.layersTotal = 2;
        FgTest.liveStates(svc).put(id + "/app", stale);

        var before = svc.status(id).services.get("app");
        assertEquals(FgVmState.failed, before.state);
        assertEquals("old failure", before.error);
        assertNotNull(before.provision);

        var status = svc.update(id);
        assertEquals(FgStackState.stopped, status.state);
        var after = status.services.get("app");
        assertEquals(FgVmState.stopped, after.state);
        assertNull(after.error);
        assertNull(after.provision);
        assertFalse(FgTest.liveStates(svc).containsKey(id + "/app"));
      }
    });

    it("propagates update deletion failures and releases all claims", () -> {
      var vmDir = FgTest.freshDir("update-delete-fail");
      var ociDir = FgTest.freshDir("update-delete-fail-oci");
      var id = "delfail";
      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        svc.save(FgTest.stack(id, "app"));
        var dir = svc.serviceDir(id, "app");
        FgIo.mkDirs(dir);
        var image = FgVmSvc.imageOf(dir);
        Files.writeString(image.toPath(), "{}");
        assertTrue(dir.setWritable(false, false));
        try {
          if (dir.canWrite()) {
            log.info("libkrun: running as root; permission-based update deletion failure is not enforced");
          } else {
            assertThrows(IllegalStateException.class, () -> svc.update(id));
            assertTrue(image.isFile());
            assertTrue(FgTest.activeKeys(svc).isEmpty());
          }
        } finally {
          dir.setWritable(true, true);
        }
        svc.update(id);
        assertFalse(image.exists());
        assertTrue(FgTest.activeKeys(svc).isEmpty());
      }
    });
  }
}
