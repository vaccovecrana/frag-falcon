package io.vacco.ff;

import io.vacco.ff.oci.FgDockerIo;
import io.vacco.ff.oci.FgImage;
import io.vacco.ff.oci.FgImageRef;
import io.vacco.ff.oci.FgOciProgress;
import io.vacco.ff.oci.FgOciStore;
import io.vacco.ff.oci.FgRegistryAuthPolicy;
import io.vacco.ff.service.FgImageValid;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.List;

import static io.vacco.ff.FgTest.log;
import static j8spec.J8Spec.it;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertTrue;

/**
 * Raw OCI image expansion tests.
 *
 * <p>{@link #PROBLEMATIC_IMAGES} is a manually-maintained catalog of image
 * references that are known to be awkward to pull/expand; add to it as new
 * problem images are found. Each entry is pulled, expanded into a rootfs and
 * checked for basic content. This exercises the registry client and the
 * kernel-confined tar extractor without booting a VM (no KVM / no cap needed).
 */
@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgImageExpandTest {

  private static final List<String> PROBLEMATIC_IMAGES = List.of(
    "ghcr.io/siderolabs/installer:v1.4.0",
    "docker.io/hashicorp/http-echo:latest",
    "docker.io/louislam/uptime-kuma:latest",
    "quay.io/argoproj/argocd:latest",
    "docker.io/library/nats:latest",
    "docker.io/library/postgres:latest",
    "docker.io/cockroachdb/cockroach",
    "docker.io/library/busybox:latest",
    "docker.io/drone/drone-runner-docker:linux-amd64",
    "docker.io/grycap/cowsay:latest",
    "docker.io/dullage/flatnotes:v5.5.5",
    "codefloe.com/crowci/crow-server:v7.6.0",
    "codefloe.com/crowci/crow-agent:v7.6.0"
    // add more known-problematic image refs here
  );

  private static String safeName(String ref) {
    return ref.replaceAll("[^A-Za-z0-9]+", "-");
  }

  static {
    it("expands every image in the problematic catalog", () -> {
      var store = new FgOciStore(new File(FgTest.WORK, "oci"), new File(FgTest.WORK, "oci"));
      var policy = FgRegistryAuthPolicy.of(
        PROBLEMATIC_IMAGES.stream().map(ref -> FgImageRef.parse(ref).registryKey).distinct().toList()
      );
      for (var ref : PROBLEMATIC_IMAGES) {
        var rootfs = FgTest.freshDir("expand-" + safeName(ref));
        FgImage image;
        String[] entries;
        try {
          image = FgDockerIo.extract(ref, rootfs, store, FgOciProgress.NOOP, policy);
          entries = rootfs.list();
        } catch (Throwable t) {
          throw new AssertionError("[" + ref + "] expansion failed: " + t, t);
        }
        assertTrue(
          "[" + ref + "] expansion produced no rootfs content",
          entries != null && entries.length > 0
        );
        log.info("libkrun: expanded {} -> {}", ref, image);
      }
    });

    it("extracts the stock CrowCI agent entrypoint with its empty argument intact", () -> {
      var ref = "codefloe.com/crowci/crow-agent:v7.6.0";
      var store = new FgOciStore(new File(FgTest.WORK, "oci"), new File(FgTest.WORK, "oci"));
      var rootfs = FgTest.freshDir("expand-crowci-agent-entrypoint");
      var image = FgDockerIo.extract(
        ref, rootfs, store, FgOciProgress.NOOP, FgTest.registryAuthPolicy("codefloe.com")
      );
      assertArrayEquals(
        new String[]{"/sbin/tini", "--", "/usr/local/bin/crow-entrypoint.sh", "", "/bin/crow-agent"},
        image.entryPoint
      );
      assertTrue(FgImageValid.validate(image).toString(), FgImageValid.validate(image).isEmpty());
    });
  }
}
