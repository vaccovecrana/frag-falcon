package io.vacco.ff;

import io.vacco.ff.oci.FgDockerIo;
import io.vacco.ff.oci.FgOciExpansion;
import io.vacco.ff.oci.FgOciExpansionValid;
import io.vacco.ff.oci.FgOciLimits;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.zip.GZIPOutputStream;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

/**
 * OCI layer decompression must be bounded by explicit uncompressed-byte,
 * compression-ratio, layer-count and cumulative-rootfs limits, and must clean
 * up partial output on failure.
 */
@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgOciExpansionLimitTest {

  private static final long NO_RATIO_LIMIT = 1_000_000L;

  private static byte[] pattern(int size) {
    var data = new byte[size];
    for (int i = 0; i < size; i++) {
      data[i] = (byte) ((i * 31 + 7) & 0xff);
    }
    return data;
  }

  private static File gzip(File dir, String name, byte[] data) throws IOException {
    var file = new File(dir, name);
    try (var fos = new FileOutputStream(file);
         var gz = new GZIPOutputStream(fos)) {
      gz.write(data);
    }
    return file;
  }

  private static File dir(String name) throws IOException {
    try {
      return FgTest.freshDir(name);
    } catch (Exception e) {
      throw new IOException(e);
    }
  }

  private static void assertExpansionFails(Runnable action, String expected) {
    try {
      action.run();
      fail("expected expansion to fail");
    } catch (IllegalStateException e) {
      assertTrue("expected [" + expected + "] in: " + e.getMessage(),
        e.getMessage().contains(expected));
    }
  }

  static {
    it("expands a valid gzip layer within the default limits", () -> {
      var work = dir("oci-expand-ok");
      var data = pattern(4096);
      var in = gzip(work, "layer.bin.gz", data);
      var out = new File(work, "layer.tar");

      FgDockerIo.expand(in, out);

      assertArrayEquals(data, Files.readAllBytes(out.toPath()));
    });

    it("rejects a layer exceeding the uncompressed byte limit", () -> {
      var work = dir("oci-expand-layer-limit");
      var data = pattern(2048);
      var in = gzip(work, "layer.bin.gz", data);
      var out = new File(work, "layer.tar");
      var limits = new FgOciLimits(8, 1024, 1024 * 1024, NO_RATIO_LIMIT);
      var expansion = new FgOciExpansion(limits);

      assertExpansionFails(() -> expansion.expandLayer(in, out, "layer-0"), "per-layer limit");
      assertFalse("partial expanded output must be removed", out.exists());
      assertEquals(0, expansion.totalBytes());
    });

    it("accepts output exactly at the per-layer and total limits", () -> {
      var work = dir("oci-expand-boundary");
      var in = gzip(work, "layer.bin.gz", pattern(1024));
      var out = new File(work, "layer.tar");
      var limits = new FgOciLimits(8, 1024, 1024, NO_RATIO_LIMIT);
      var expansion = new FgOciExpansion(limits);

      assertEquals(1024, expansion.expandLayer(in, out, "layer-0"));
      assertEquals(1024, expansion.totalBytes());
      assertEquals(1024, out.length());
    });

    it("rejects a layer exceeding the compression ratio limit", () -> {
      var work = dir("oci-expand-ratio-limit");
      var data = new byte[1024 * 1024];
      Arrays.fill(data, (byte) 'a');
      var in = gzip(work, "bomb.bin.gz", data);
      var out = new File(work, "bomb.tar");
      var limits = new FgOciLimits(8, 4L * 1024 * 1024, 16L * 1024 * 1024, 2L);
      var expansion = new FgOciExpansion(limits);

      assertExpansionFails(() -> expansion.expandLayer(in, out, "bomb"), "compression ratio");
      assertFalse("partial expanded output must be removed", out.exists());
      assertEquals(0, expansion.totalBytes());
    });

    it("rejects a layer exceeding the cumulative rootfs quota", () -> {
      var work = dir("oci-expand-total-limit");
      var first = gzip(work, "first.bin.gz", pattern(600));
      var second = gzip(work, "second.bin.gz", pattern(600));
      var out1 = new File(work, "first.tar");
      var out2 = new File(work, "second.tar");
      var limits = new FgOciLimits(8, 1024, 1000, NO_RATIO_LIMIT);
      var expansion = new FgOciExpansion(limits);

      assertEquals(600, expansion.expandLayer(first, out1, "layer-0"));
      assertEquals(600, expansion.totalBytes());
      assertExpansionFails(() -> expansion.expandLayer(second, out2, "layer-1"), "rootfs quota");
      assertTrue("first layer output must remain", out1.exists());
      assertFalse("partial second layer output must be removed", out2.exists());
      assertEquals(600, expansion.totalBytes());
    });

    it("accepts the layer count at the limit and rejects one above it", () -> {
      var expansion = new FgOciExpansion(new FgOciLimits(2, 1024, 4096, NO_RATIO_LIMIT));

      expansion.checkLayerCount(2);
      assertExpansionFails(() -> expansion.checkLayerCount(3), "layers");
    });

    it("removes partial output when gzip expansion fails", () -> {
      var work = dir("oci-expand-corrupt");
      var valid = gzip(work, "valid.bin.gz", pattern(4096));
      var bytes = Files.readAllBytes(valid.toPath());
      var in = new File(work, "corrupt.bin.gz");
      Files.write(in.toPath(), Arrays.copyOf(bytes, bytes.length - 8));
      var out = new File(work, "corrupt.tar");
      var expansion = new FgOciExpansion(FgOciLimits.defaults());

      assertExpansionFails(() -> expansion.expandLayer(in, out, "corrupt"), "Unable to expand");
      assertFalse(out.exists());
    });

    it("enforces limits through the FgDockerIo.expand overload", () -> {
      var work = dir("oci-expand-overload");
      var in = gzip(work, "layer.bin.gz", pattern(2048));
      var out = new File(work, "layer.tar");
      var limits = new FgOciLimits(8, 1024, 1024 * 1024, NO_RATIO_LIMIT);

      assertExpansionFails(() -> FgDockerIo.expand(in, out, limits), "per-layer limit");
      assertFalse(out.exists());
    });

    it("rejects non-positive limits", () -> {
      assertThrows(IllegalArgumentException.class, () -> new FgOciLimits(0, 1, 1, 1));
      assertThrows(IllegalArgumentException.class, () -> new FgOciLimits(1, 0, 1, 1));
      assertThrows(IllegalArgumentException.class, () -> new FgOciLimits(1, 1, 0, 1));
      assertThrows(IllegalArgumentException.class, () -> new FgOciLimits(1, 1, 1, 0));
    });

    it("builds expansion and limit exceptions through named factories", () -> {
      var count = FgOciExpansionValid.layerCountExceeded(3, 2);
      assertEquals("OCI image has 3 layers, limit 2", count.getMessage());
      var layer = FgOciExpansionValid.layerBytesExceeded("layer-0", 5, 4);
      assertTrue(layer.getMessage().contains("per-layer limit"));
      assertEquals("Missing OCI limits", FgOciExpansionValid.missingLimits().getMessage());
      assertEquals("OCI maxLayers must be positive: 0", FgOciExpansionValid.invalidMaxLayers(0).getMessage());
    });
  }
}
