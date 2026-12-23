package io.vacco.ff;

import io.vacco.ff.oci.FgEnvVar;
import io.vacco.ff.oci.FgImage;
import io.vacco.ff.schema.FgVolume;
import io.vacco.ff.service.FgErrors;
import io.vacco.ff.service.FgImageValid;
import io.vacco.ff.service.FgVolumeValid;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.List;

import static j8spec.J8Spec.it;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Validation of extracted image metadata ({@code image.json}) and parsed
 * volumes. Runs at the build boundary (hard fail) and the load boundary
 * (invalid -> re-provision).
 */
@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgImageValidTest {

  private static FgImage valid(File rootDir) {
    var img = FgImage.of(rootDir.getAbsolutePath(), new String[]{"/bin/app"}, null,
      List.of(FgEnvVar.of("PATH", "/bin")), null);
    img.source = "docker.io/library/alpine:latest";
    img.exposedPorts = List.of("7070/tcp");
    return img;
  }

  private static List<String> keys(FgImage img) {
    return FgImageValid.validate(img).stream().map(v -> v.key).toList();
  }

  static {
    it("accepts a well-formed image", () -> {
      var root = FgTest.freshDir("img-ok");
      assertTrue(keys(valid(root)).toString(), FgImageValid.validate(valid(root)).isEmpty());
    });

    it("rejects a missing source and rootDir (the corrupted image.json case)", () -> {
      var k = keys(new FgImage());
      assertTrue(k.contains("ff.image.source.missing"));
      assertTrue(k.contains("ff.image.rootDir.missing"));
    });

    it("rejects a syntactically invalid source", () -> {
      var root = FgTest.freshDir("img-bad-src");
      var img = valid(root);
      img.source = "Not An Image";
      assertTrue(keys(img).contains("ff.image.source.invalid"));
    });

    it("rejects an unqualified source", () -> {
      var root = FgTest.freshDir("img-short-src");
      var img = valid(root);
      img.source = "alpine:latest";
      assertTrue(keys(img).contains("ff.image.source.invalid"));
    });

    it("rejects a rootDir that does not exist", () -> {
      var img = valid(new File("/tmp/does-not-exist-img"));
      assertTrue(keys(img).contains("ff.image.rootDir.missing"));
    });

    it("rejects a relative workingDir", () -> {
      var root = FgTest.freshDir("img-rel-wd");
      var img = valid(root);
      img.workingDir = "srv/app";
      assertTrue(keys(img).contains("ff.image.workingDir.relative"));
    });

    it("accepts empty and whitespace command arguments verbatim", () -> {
      var root = FgTest.freshDir("img-empty-cmd");
      var img = valid(root);
      img.entryPoint = new String[]{
        "/sbin/tini", "--", "/usr/local/bin/crow-entrypoint.sh", "", "/bin/crow-agent"
      };
      img.cmd = new String[]{"-c", " "};
      assertTrue(keys(img).toString(), keys(img).isEmpty());
    });

    it("rejects null and NUL command entries", () -> {
      var root = FgTest.freshDir("img-invalid-cmd");
      var img = valid(root);
      img.cmd = new String[]{"-c", null};
      assertTrue(keys(img).contains("ff.image.command.invalid"));
      var nul = valid(root);
      nul.entryPoint = new String[]{"/bin/app", "bad\0arg"};
      assertTrue(keys(nul).contains("ff.image.command.invalid"));
    });

    it("rejects an invalid env key and duplicates", () -> {
      var root = FgTest.freshDir("img-env");
      var img = valid(root);
      img.env = List.of(FgEnvVar.of("1BAD", "x"), FgEnvVar.of("FOO", "a"), FgEnvVar.of("FOO", "b"));
      var k = keys(img);
      assertTrue(k.contains("ff.image.env.invalid"));
      assertTrue(k.contains("ff.image.env.duplicate"));
    });

    it("rejects a malformed exposed port", () -> {
      var root = FgTest.freshDir("img-ports");
      var img = valid(root);
      img.exposedPorts = List.of("7070", "abc/udp");
      assertTrue(keys(img).contains("ff.image.exposedPorts.invalid"));
    });

    it("validates a parsed volume", () -> {
      var out = FgErrors.create();
      FgVolumeValid.validate(new FgVolume(), "vol", out);
      var k = out.list().stream().map(v -> v.key).toList();
      assertTrue(k.contains("ff.volume.host.missing"));
      assertTrue(k.contains("ff.volume.guest.absolute"));
    });

    it("builds invalid metadata exceptions with source, count and error ordering", () -> {
      var img = new FgImage();
      img.source = "bad ref";
      var errors = FgErrors.create();
      errors.add(FgImageValid.KEY_SOURCE_INVALID, "image.source", "bad ref");
      errors.add(FgImageValid.KEY_ROOT_DIR_MISSING, "image.rootDir", "");
      var ex = FgImageValid.invalidMetadata(img, errors);
      assertEquals("Invalid image metadata for bad ref: 2 error(s)", ex.getMessage());
      assertEquals(List.of("ff.image.source.invalid", "ff.image.rootDir.missing"),
        ex.validations.stream().map(v -> v.key).toList());
      assertEquals("bad ref", ex.validations.get(0).params.get("0"));
      assertEquals("", ex.validations.get(1).params.get("0"));
    });
  }
}
