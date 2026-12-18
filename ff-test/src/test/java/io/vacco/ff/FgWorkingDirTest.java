package io.vacco.ff;

import com.google.gson.Gson;
import io.vacco.ff.oci.FgImage;
import io.vacco.ff.schema.*;
import io.vacco.ff.service.FgStackSvc;
import io.vacco.ff.service.FgVmSvc;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgWorkingDirTest {

  private static FgVm vm() {
    var vm = new FgVm();
    vm.tag.id = "wd";
    vm.image = new FgImage();
    vm.image.source = "docker.io/library/alpine:latest";
    return vm;
  }

  private static File tempVmRoot() throws Exception {
    var vmRoot = Files.createTempDirectory("ff-working-dir").toFile();
    Files.createDirectories(new File(vmRoot, "rootfs").toPath());
    return vmRoot;
  }

  static {
    it("accepts an unset working directory and delegates the default to fg_vmm", () -> {
      var vmRoot = tempVmRoot();
      FgVmSvc.validateWorkingDir(vm(), vmRoot);
    });

    it("accepts an existing working directory in the rootfs", () -> {
      var vmRoot = tempVmRoot();
      Files.createDirectories(new File(vmRoot, "rootfs/srv/app").toPath());
      var vm = vm();
      vm.workingDir = "/srv/app";
      FgVmSvc.validateWorkingDir(vm, vmRoot);
    });

    it("fails fast with an actionable message when working dir is missing", () -> {
      var vmRoot = tempVmRoot();
      var vm = vm();
      vm.workingDir = "/workspace";
      var e = assertThrows(IllegalStateException.class, () -> FgVmSvc.validateWorkingDir(vm, vmRoot));
      assertTrue(e.getMessage().contains("/workspace"));
      assertTrue(e.getMessage().contains("does not exist in the guest rootfs"));
      assertTrue(e.getMessage().contains("create it in the image or mount it as a volume"));
    });

    it("accepts a working directory provided by a volume", () -> {
      var vmRoot = tempVmRoot();
      var host = Files.createTempDirectory("ff-working-dir-host").toFile();
      Files.createDirectories(new File(host, "sub").toPath());
      var vm = vm();
      vm.workingDir = "/data/sub";
      vm.volumes.add(FgVolume.of(host.getAbsolutePath(), "/data", false));
      FgVmSvc.validateWorkingDir(vm, vmRoot);
    });

    it("rejects a missing subdirectory under a volume", () -> {
      var vmRoot = tempVmRoot();
      var host = Files.createTempDirectory("ff-working-dir-host").toFile();
      var vm = vm();
      vm.workingDir = "/data/missing";
      vm.volumes.add(FgVolume.of(host.getAbsolutePath(), "/data", false));
      assertThrows(IllegalStateException.class, () -> FgVmSvc.validateWorkingDir(vm, vmRoot));
    });

    it("accepts a working directory that is an ancestor of a volume mount target", () -> {
      var vmRoot = tempVmRoot();
      var host = Files.createTempDirectory("ff-working-dir-host").toFile();
      var vm = vm();
      vm.workingDir = "/work";
      vm.volumes.add(FgVolume.of(host.getAbsolutePath(), "/work/sub", false));
      FgVmSvc.validateWorkingDir(vm, vmRoot);
    });

    it("carries service working_dir to FgVm without modifying image metadata", () -> {
      var vmDir = Files.createTempDirectory("ff-stack-vm").toFile();
      var ociDir = Files.createTempDirectory("ff-stack-oci").toFile();
      try (var svc = new FgStackSvc(vmDir, ociDir, new Gson())) {
        var service = new FgService();
        service.image = "docker.io/library/alpine:latest";
        service.working_dir = "/workspace";
        var stack = new FgStack().id("wd-stack");
        stack.services.put("app", service);
        var vm = svc.toVm(stack, "app");
        assertEquals("/workspace", vm.workingDir);
        assertNull(vm.image.workingDir);

        service.working_dir = null;
        var plain = svc.toVm(stack, "app");
        assertNull(plain.workingDir);
      }
    });
  }
}
