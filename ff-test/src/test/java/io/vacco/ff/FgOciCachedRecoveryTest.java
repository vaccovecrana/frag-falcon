package io.vacco.ff;

import io.vacco.ff.oci.FgDockerIo;
import io.vacco.ff.oci.FgOciProgress;
import io.vacco.ff.oci.FgOciStore;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Comparator;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgOciCachedRecoveryTest {

  private static final String IMAGE = "docker.io/hashicorp/http-echo:latest";

  static {
    it("recovers from truncated and corrupted cached layer blobs", () -> {
      var store = new FgOciStore(FgTest.freshDir("oci-recovery-cache"), FgTest.freshDir("oci-recovery-work"));
      var rootA = FgTest.freshDir("oci-recovery-a");
      FgDockerIo.extract(IMAGE, rootA, store, FgOciProgress.NOOP, FgTest.registryAuthPolicy("docker.io"));

      var blobs = store.blobsDir().listFiles(File::isFile);
      assertNotNull(blobs);
      var blob = Arrays.stream(blobs)
        .filter(f -> f.length() > 1)
        .min(Comparator.comparingLong(File::length))
        .orElseThrow();
      var digest = blob.getName();
      var original = Files.readAllBytes(blob.toPath());
      var originalSize = original.length;
      assertNull(FgDockerIo.verifyBlob(blob, digest, originalSize));

      Files.write(blob.toPath(), Arrays.copyOf(original, originalSize / 2));
      var rootB = FgTest.freshDir("oci-recovery-b");
      FgDockerIo.extract(IMAGE, rootB, store, FgOciProgress.NOOP, FgTest.registryAuthPolicy("docker.io"));
      assertTrue("expected extracted content after truncated blob recovery",
        new File(rootB, "bin").exists() || new File(rootB, "usr").exists());
      assertEquals(originalSize, blob.length());
      assertNull(FgDockerIo.verifyBlob(blob, digest, originalSize));

      var corrupted = Arrays.copyOf(original, originalSize);
      corrupted[0] ^= 0x01;
      Files.write(blob.toPath(), corrupted);
      var rootC = FgTest.freshDir("oci-recovery-c");
      FgDockerIo.extract(IMAGE, rootC, store, FgOciProgress.NOOP, FgTest.registryAuthPolicy("docker.io"));
      assertTrue("expected extracted content after corrupted blob recovery",
        new File(rootC, "bin").exists() || new File(rootC, "usr").exists());
      assertEquals(originalSize, blob.length());
      assertNull(FgDockerIo.verifyBlob(blob, digest, originalSize));
    });
  }
}
