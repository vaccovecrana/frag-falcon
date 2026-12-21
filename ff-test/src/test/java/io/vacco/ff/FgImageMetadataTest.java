package io.vacco.ff;

import com.google.gson.Gson;
import io.vacco.ff.oci.FgEnvVar;
import io.vacco.ff.oci.FgImage;
import io.vacco.ff.oci.FgOciProgress;
import io.vacco.ff.oci.FgOciStore;
import io.vacco.ff.schema.FgVm;
import io.vacco.ff.service.FgVmSvc;
import io.vacco.ff.util.FgIo;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;
import java.util.List;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgImageMetadataTest {

  private static final Gson G = new Gson();

  private static FgImage validImage(File vmRoot) throws Exception {
    var rootfs = FgVmSvc.rootfsOf(vmRoot);
    Files.createDirectories(rootfs.toPath());
    var img = FgImage.of(rootfs.getAbsolutePath(), new String[]{"/bin/sh"}, null,
      List.of(FgEnvVar.of("PATH", "/bin")), null);
    img.source = "docker.io/library/alpine:latest";
    return img;
  }

  static {
    it("loads valid image metadata", () -> {
      var vmRoot = FgTest.freshDir("img-load-ok");
      var img = validImage(vmRoot);
      FgIo.toJson(img, FgVmSvc.imageOf(vmRoot), G);
      var loaded = FgVmSvc.loadImage(vmRoot);
      assertNotNull(loaded);
      assertEquals(img.source, loaded.source);
      assertEquals(img.rootDir, loaded.rootDir);
    });

    it("returns null for missing metadata without creating files", () -> {
      var vmRoot = FgTest.freshDir("img-load-missing");
      assertNull(FgVmSvc.loadImage(vmRoot));
      assertFalse(FgVmSvc.imageOf(vmRoot).exists());
    });

    it("returns null when image metadata is not a regular file", () -> {
      var vmRoot = FgTest.freshDir("img-load-dir");
      var image = FgVmSvc.imageOf(vmRoot);
      Files.createDirectories(image.toPath());
      assertNull(FgVmSvc.loadImage(vmRoot));
      assertTrue(image.isDirectory());
    });

    it("returns null for malformed JSON without mutating the file", () -> {
      var vmRoot = FgTest.freshDir("img-load-malformed");
      var image = FgVmSvc.imageOf(vmRoot);
      Files.writeString(image.toPath(), "{not valid json");
      assertNull(FgVmSvc.loadImage(vmRoot));
      assertEquals("{not valid json", Files.readString(image.toPath()));
    });

    it("returns null for invalid fields without mutating the file", () -> {
      var vmRoot = FgTest.freshDir("img-load-invalid");
      var image = FgVmSvc.imageOf(vmRoot);
      Files.writeString(image.toPath(), "{}");
      assertNull(FgVmSvc.loadImage(vmRoot));
      assertEquals("{}", Files.readString(image.toPath()));
    });

    it("deletes stale metadata before rebuilding and preserves the failure cause", () -> {
      var vmRoot = FgTest.freshDir("img-build-stale");
      validImage(vmRoot);
      var stale = FgVmSvc.imageOf(vmRoot);
      Files.writeString(stale.toPath(), "{\"stale\":true}");
      var vm = new FgVm();
      vm.tag.id = "img-build-stale";
      vm.image = new FgImage();
      vm.image.source = "not a valid image reference";
      var store = new FgOciStore(FgTest.freshDir("img-build-stale-oci"), FgTest.freshDir("img-build-stale-work"));
      var ex = assertThrows(IllegalStateException.class,
        () -> FgVmSvc.build(vm, vmRoot, store, FgOciProgress.NOOP));
      assertTrue(ex.getMessage().contains("Failed to rebuild image"));
      assertTrue(ex.getMessage().contains(vm.image.source));
      assertNotNull(ex.getCause());
      assertFalse(stale.exists());
    });
  }
}
