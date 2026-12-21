package io.vacco.ff;

import com.google.gson.Gson;
import io.vacco.ff.net.FgJni;
import io.vacco.ff.net.FgTap;
import io.vacco.ff.oci.FgEnvVar;
import io.vacco.ff.oci.FgImage;
import io.vacco.ff.oci.FgOciProgress;
import io.vacco.ff.oci.FgOciStore;
import io.vacco.ff.schema.FgNetConfig;
import io.vacco.ff.schema.FgVm;
import io.vacco.ff.service.FgVmId;
import io.vacco.ff.service.FgVmSvc;
import io.vacco.ff.util.FgIo;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.nio.file.Files;
import java.util.List;

import static io.vacco.ff.FgTest.log;
import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgVmTapRollbackTest {

  private static final Gson G = new Gson();
  private static final String BRIDGE = "virbr0";

  static {
    it("removes a real TAP when the launcher spawn fails", () -> {
      if (!FgTest.hasNetCap()) {
        log.info("libkrun: skipping real TAP rollback test (no cap_net_admin)");
        return;
      }
      if (!FgJni.getLinuxBridgeInterfaces().contains(BRIDGE)) {
        log.info("libkrun: skipping real TAP rollback test (no {} bridge)", BRIDGE);
        return;
      }
      var vmid = "troll" + Integer.toHexString((int) (ProcessHandle.current().pid() & 0xffff));
      var tap = FgVmId.tapName(vmid);
      var vmRoot = FgTest.freshDir("tap-rollback-" + vmid);
      var rootfs = FgVmSvc.rootfsOf(vmRoot);
      Files.createDirectories(rootfs.toPath());
      var img = FgImage.of(rootfs.getAbsolutePath(), new String[]{"/bin/sh"}, null,
        List.of(FgEnvVar.of("PATH", "/bin")), null);
      img.source = "docker.io/library/alpine:latest";
      FgIo.toJson(img, FgVmSvc.imageOf(vmRoot), G);
      Files.createDirectories(FgVmSvc.logOf(vmRoot).toPath());

      var vm = new FgVm();
      vm.tag.id = vmid;
      vm.image = new FgImage();
      vm.image.source = img.source;
      vm.network = FgNetConfig.of(BRIDGE, tap, FgVmId.macString(vmid));
      var store = new FgOciStore(FgTest.freshDir("tap-rollback-oci"), FgTest.freshDir("tap-rollback-work"));
      try {
        var ex = assertThrows(IllegalStateException.class,
          () -> FgVmSvc.start(vm, vmRoot, store, FgOciProgress.NOOP));
        assertTrue(ex.getMessage(), ex.getMessage().contains("failed to spawn launcher"));
        assertTrue(ex.getMessage(), ex.getMessage().contains(vmid));
        assertFalse("expected real TAP [" + tap + "] to be removed after spawn failure", FgTap.exists(tap));
        assertEquals(0, ex.getSuppressed().length);
      } finally {
        try {
          FgTap.down(tap);
        } catch (Exception ignored) {
        }
        FgIo.delete(vmRoot);
        FgIo.delete(store.cacheRoot());
        FgIo.delete(store.workRoot());
      }
    });
  }
}
