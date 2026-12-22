package io.vacco.ff;

import com.google.gson.Gson;
import io.vacco.ff.oci.FgEnvVar;
import io.vacco.ff.oci.FgImage;
import io.vacco.ff.schema.FgResources;
import io.vacco.ff.schema.FgService;
import io.vacco.ff.schema.FgStack;
import io.vacco.ff.schema.FgVolume;
import io.vacco.ff.service.*;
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
public class FgValidationGapsTest {

  private static final Gson G = new Gson();

  private static FgService svc(String image) {
    var s = new FgService();
    s.image = image;
    return s;
  }

  private static FgStack stack(String id, FgService... services) {
    var s = new FgStack().id(id);
    for (int i = 0; i < services.length; i++) {
      s.services.put("svc" + i, services[i]);
    }
    return s;
  }

  private static List<String> keys(FgStack s) {
    return FgStackValid.validate(s).stream().map(v -> v.key).toList();
  }

  private static FgImage image(File rootDir) {
    var img = FgImage.of(rootDir.getAbsolutePath(), new String[]{"/bin/app"}, null,
      List.of(FgEnvVar.of("PATH", "/bin")), null);
    img.source = "docker.io/library/alpine:latest";
    return img;
  }

  private static List<String> imageKeys(FgImage img) {
    return FgImageValid.validate(img).stream().map(v -> v.key).toList();
  }

  private static List<String> volumeKeys(FgVolume v) {
    var out = FgErrors.create();
    FgVolumeValid.validate(v, "vol", out);
    return out.list().stream().map(x -> x.key).toList();
  }

  static {
    it("rejects file and relative volume host paths as directories", () -> {
      var dir = FgTest.freshDir("gaps-host");
      var file = new File(dir, "not-a-dir");
      Files.writeString(file.toPath(), "x");
      assertTrue(volumeKeys(FgVolume.of(file.getAbsolutePath(), "/data", false))
        .contains("ff.volume.host.notDirectory"));
      assertTrue(volumeKeys(FgVolume.of("relative/host", "/data", false))
        .contains("ff.volume.host.invalid"));
      assertTrue(volumeKeys(FgVolume.of("/does/not/exist-gap", "/data", false))
        .contains("ff.volume.host.missing"));

      var s = stack("gaps-svc-host", svc("docker.io/library/alpine:latest"));
      s.services.get("svc0").volumes = List.of(
        file.getAbsolutePath() + ":/data",
        "relative/host:/other",
        dir.getAbsolutePath() + ":/ok"
      );
      var k = keys(s);
      assertTrue(k.toString(), k.contains("ff.stack.service.volumes.hostNotDirectory"));
      assertTrue(k.toString(), k.contains("ff.stack.service.volumes.hostInvalid"));
      assertFalse(k.toString(), k.contains("ff.stack.service.volumes.hostMissing"));
    });

    it("rejects guest path traversal, control characters and root", () -> {
      var dir = FgTest.freshDir("gaps-guest");
      assertTrue(volumeKeys(FgVolume.of(dir.getAbsolutePath(), "/data/../etc", false))
        .contains("ff.volume.guest.invalid"));
      assertTrue(volumeKeys(FgVolume.of(dir.getAbsolutePath(), "/data\n", false))
        .contains("ff.volume.guest.invalid"));
      assertTrue(volumeKeys(FgVolume.of(dir.getAbsolutePath(), "/", false))
        .contains("ff.volume.guest.root"));
      assertTrue(volumeKeys(FgVolume.of(dir.getAbsolutePath(), "data", false))
        .contains("ff.volume.guest.absolute"));

      var s = stack("gaps-svc-guest", svc("docker.io/library/alpine:latest"));
      s.services.get("svc0").volumes = List.of(
        dir.getAbsolutePath() + ":/data/../etc",
        dir.getAbsolutePath() + ":/",
        dir.getAbsolutePath() + ":/data\n",
        dir.getAbsolutePath() + ":data"
      );
      var k = keys(s);
      assertTrue(k.toString(), k.contains("ff.stack.service.volumes.guestInvalid"));
      assertTrue(k.toString(), k.contains("ff.stack.service.volumes.guestRoot"));
      assertTrue(k.toString(), k.contains("ff.stack.service.volumes.guestAbsolute"));
    });

    it("detects duplicate guest paths after normalization", () -> {
      var dir = FgTest.freshDir("gaps-dup");
      var s = stack("gaps-dup", svc("docker.io/library/alpine:latest"));
      s.services.get("svc0").volumes = List.of(
        dir.getAbsolutePath() + ":/data",
        dir.getAbsolutePath() + ":/data/"
      );
      assertTrue(keys(s).contains("ff.stack.service.volumes.duplicateGuest"));
    });

    it("rejects traversal and control characters in service and image working directories", () -> {
      for (var bad : List.of("/work/../etc", "/work\n", "/bad\t")) {
        var s = stack("gaps-wd", svc("docker.io/library/alpine:latest"));
        s.services.get("svc0").working_dir = bad;
        assertTrue(bad, keys(s).contains("ff.stack.service.workingDir.invalid"));
        var img = image(FgTest.freshDir("gaps-img-wd"));
        img.workingDir = bad;
        assertTrue(bad, imageKeys(img).contains("ff.image.workingDir.invalid"));
      }
      var root = FgTest.freshDir("gaps-img-wd-ok");
      var ok = image(root);
      ok.workingDir = "/srv/app";
      assertTrue(imageKeys(ok).isEmpty());
    });

    it("enforces resource lower and upper bounds", () -> {
      var ok = stack("gaps-res-ok", svc("docker.io/library/alpine:latest"));
      ok.services.get("svc0").resources = new FgResources();
      ok.services.get("svc0").resources.vcpus = FgResourcesValid.MAX_VCPUS;
      ok.services.get("svc0").resources.ramMib = FgResourcesValid.MAX_RAM_MIB;
      assertTrue(keys(ok).toString(), keys(ok).isEmpty());

      var bad = stack("gaps-res-bad", svc("docker.io/library/alpine:latest"));
      bad.services.get("svc0").resources = new FgResources();
      bad.services.get("svc0").resources.vcpus = FgResourcesValid.MAX_VCPUS + 1;
      bad.services.get("svc0").resources.ramMib = FgResourcesValid.MAX_RAM_MIB + 1;
      var k = keys(bad);
      assertTrue(k.contains("ff.stack.resources.vcpus"));
      assertTrue(k.contains("ff.stack.resources.ramMib"));

      var low = stack("gaps-res-low", svc("docker.io/library/alpine:latest"));
      low.services.get("svc0").resources = new FgResources();
      low.services.get("svc0").resources.vcpus = FgResourcesValid.MIN_VCPUS - 1;
      low.services.get("svc0").resources.ramMib = FgResourcesValid.MIN_RAM_MIB - 1;
      var lk = keys(low);
      assertTrue(lk.contains("ff.stack.resources.vcpus"));
      assertTrue(lk.contains("ff.stack.resources.ramMib"));
    });

    it("validates exposed port range and rootDir param", () -> {
      var root = FgTest.freshDir("gaps-img-ports");
      var bad = image(root);
      bad.exposedPorts = List.of("0/tcp", "65536/tcp", "99999/udp", "70");
      assertTrue(imageKeys(bad).contains("ff.image.exposedPorts.invalid"));
      var ok = image(root);
      ok.exposedPorts = List.of("1/tcp", "65535/udp");
      assertTrue(imageKeys(ok).toString(), imageKeys(ok).isEmpty());

      var missing = image(root);
      missing.rootDir = "";
      var vs = FgImageValid.validate(missing);
      var rootErr = vs.stream().filter(v -> v.key.equals("ff.image.rootDir.missing")).findFirst().orElseThrow();
      assertNotNull(rootErr.params);
      assertTrue(rootErr.params.containsKey("0"));
    });

    it("uses one volume spec grammar for parse and validation", () -> {
      var host = FgTest.freshDir("gaps-volume-parse").getAbsolutePath();
      assertTrue(FgVolume.parse(host + ":/data:ro").readOnly);
      assertFalse(FgVolume.parse(host + ":/data").readOnly);
      assertThrows(IllegalArgumentException.class, () -> FgVolume.parse(host + ":/data:rw"));
      assertThrows(IllegalArgumentException.class, () -> FgVolume.parse(host + ":/data:ro:extra"));
      assertThrows(IllegalArgumentException.class, () -> FgVolume.parse("onlyhost"));

      var errors = FgErrors.create();
      FgVolumeValid.validateSpec(host + ":/data:rw", "volumes[0]", errors);
      assertTrue(errors.list().stream().anyMatch(v -> v.key.equals("ff.stack.service.volumes.mode")));
      var bad = FgErrors.create();
      FgVolumeValid.validateSpec("onlyhost", "volumes[0]", bad);
      assertTrue(bad.list().stream().anyMatch(v -> v.key.equals("ff.stack.service.volumes.invalid")));
    });

    it("rejects unknown bridges on save and start and reports dependencies consistently", () -> {
      var vmDir = FgTest.freshDir("gaps-bridge-vm");
      var ociDir = FgTest.freshDir("gaps-bridge-oci");
      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        var badBridge = FgTest.stack("gaps-bridge", "app").bridge("no-such-bridge");
        var ex = assertThrows(FgValidationException.class, () -> svc.save(badBridge));
        assertTrue(ex.validations.stream().anyMatch(v -> v.key.equals("ff.stack.unknownBridge")));

        var tampered = FgTest.stack("gaps-bridge-tampered", "app").bridge("no-such-bridge");
        FgIo.mkDirs(new File(vmDir, "gaps-bridge-tampered"));
        FgIo.toJson(tampered, new File(new File(vmDir, "gaps-bridge-tampered"), "stack.json"), G);
        var startEx = assertThrows(FgValidationException.class, () -> svc.start("gaps-bridge-tampered"));
        assertTrue(startEx.validations.stream().anyMatch(v -> v.key.equals("ff.stack.unknownBridge")));
      }

      var unknown = stack("gaps-dep", svc("docker.io/library/alpine:latest"));
      unknown.services.get("svc0").depends_on = List.of("ghost");
      var k = keys(unknown);
      assertTrue(k.contains("ff.stack.service.dependsOn.unknown"));
      assertFalse(k.toString(), k.contains("ff.stack.services.cyclic"));
    });

    it("builds volume and working-directory exceptions with exact messages", () -> {
      var spec = FgVolumeValid.invalidSpec("onlyhost");
      assertTrue(spec instanceof IllegalArgumentException);
      assertEquals("Invalid volume spec (expected HOST:GUEST[:ro]): onlyhost", spec.getMessage());
      var missing = FgWorkingDirValid.missing("/workspace");
      assertTrue(missing instanceof IllegalStateException);
      assertTrue(missing.getMessage().contains("/workspace"));
      assertTrue(missing.getMessage().contains("does not exist in the guest rootfs"));
      assertTrue(missing.getMessage().contains("create it in the image or mount it as a volume"));
    });

    it("suppresses cycle reporting when an unknown dependency is present", () -> {
      var s = new FgStack().id("mixed");
      var a = svc("docker.io/library/alpine:latest");
      var b = svc("docker.io/library/alpine:latest");
      a.depends_on = List.of("svc1", "ghost");
      b.depends_on = List.of("svc0");
      s.services.put("svc0", a);
      s.services.put("svc1", b);
      var k = keys(s);
      assertTrue(k.toString(), k.contains("ff.stack.service.dependsOn.unknown"));
      assertFalse(k.toString(), k.contains("ff.stack.services.cyclic"));
    });
  }
}
