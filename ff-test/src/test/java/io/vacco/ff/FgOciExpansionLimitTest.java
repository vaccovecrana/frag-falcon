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
import java.nio.charset.StandardCharsets;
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

  private static byte[] fixture(String name) throws IOException {
    try (var in = FgOciExpansionLimitTest.class.getResourceAsStream("/io/vacco/ff/oci/" + name)) {
      if (in == null) {
        throw new IOException("missing fixture " + name);
      }
      return in.readAllBytes();
    }
  }

  private static File write(File dir, String name, byte[] data) throws IOException {
    var file = new File(dir, name);
    Files.write(file.toPath(), data);
    return file;
  }

  private static File zstd(File dir, String name, String resource) throws IOException {
    return write(dir, name, fixture(resource));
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

    it("expands a valid zstd layer with a recognized media type", () -> {
      var work = dir("oci-zstd-ok");
      var in = zstd(work, "layer.tar.zst", "zstd-pattern.bin.zst");
      var out = new File(work, "layer.tar");
      var expansion = new FgOciExpansion(FgOciLimits.defaults());

      assertEquals(4096, expansion.expandLayer(
        in, out, "layer-0", "application/vnd.oci.image.layer.v1.tar+zstd"
      ));
      assertArrayEquals(pattern(4096), Files.readAllBytes(out.toPath()));
    });

    it("sniffs zstd when the layer media type is absent or unknown", () -> {
      var work = dir("oci-zstd-sniff");
      var in = zstd(work, "layer.bin", "zstd-pattern.bin.zst");
      var out = new File(work, "layer.tar");
      var expansion = new FgOciExpansion(FgOciLimits.defaults());

      assertEquals(4096, expansion.expandLayer(in, out, "layer-0"));
      assertArrayEquals(pattern(4096), Files.readAllBytes(out.toPath()));
      assertEquals(4096, expansion.expandLayer(
        in, out, "layer-1", "application/octet-stream"
      ));
    });

    it("rejects a zstd layer exceeding the per-layer limit", () -> {
      var work = dir("oci-zstd-layer-limit");
      var in = zstd(work, "layer.tar.zst", "zstd-pattern.bin.zst");
      var out = new File(work, "layer.tar");
      var limits = new FgOciLimits(8, 1024, 1024 * 1024, NO_RATIO_LIMIT);
      var expansion = new FgOciExpansion(limits);

      assertExpansionFails(() -> expansion.expandLayer(in, out, "layer-0"), "per-layer limit");
      assertFalse("partial expanded output must be removed", out.exists());
      assertEquals(0, expansion.totalBytes());
    });

    it("rejects a zstd layer exceeding the compression ratio limit", () -> {
      var work = dir("oci-zstd-ratio-limit");
      var in = zstd(work, "bomb.tar.zst", "zstd-bomb.bin.zst");
      var out = new File(work, "bomb.tar");
      var limits = new FgOciLimits(8, 4L * 1024 * 1024, 16L * 1024 * 1024, 2L);
      var expansion = new FgOciExpansion(limits);

      assertExpansionFails(() -> expansion.expandLayer(in, out, "bomb"), "compression ratio");
      assertFalse("partial expanded output must be removed", out.exists());
      assertEquals(0, expansion.totalBytes());
    });

    it("rejects a zstd layer exceeding the cumulative rootfs quota", () -> {
      var work = dir("oci-zstd-total-limit");
      var first = zstd(work, "first.tar.zst", "zstd-pattern.bin.zst");
      var second = zstd(work, "second.tar.zst", "zstd-pattern.bin.zst");
      var out1 = new File(work, "first.tar");
      var out2 = new File(work, "second.tar");
      var limits = new FgOciLimits(8, 8192, 5000, NO_RATIO_LIMIT);
      var expansion = new FgOciExpansion(limits);

      assertEquals(4096, expansion.expandLayer(first, out1, "layer-0"));
      assertEquals(4096, expansion.totalBytes());
      assertExpansionFails(() -> expansion.expandLayer(second, out2, "layer-1"), "rootfs quota");
      assertTrue("first layer output must remain", out1.exists());
      assertFalse("partial second layer output must be removed", out2.exists());
      assertEquals(4096, expansion.totalBytes());
    });

    it("accepts zstd output exactly at the per-layer and total limits", () -> {
      var work = dir("oci-zstd-boundary");
      var in = zstd(work, "layer.tar.zst", "zstd-pattern.bin.zst");
      var out = new File(work, "layer.tar");
      var limits = new FgOciLimits(8, 4096, 4096, NO_RATIO_LIMIT);
      var expansion = new FgOciExpansion(limits);

      assertEquals(4096, expansion.expandLayer(in, out, "layer-0"));
      assertEquals(4096, expansion.totalBytes());
      assertEquals(4096, out.length());
    });

    it("removes partial output and reports the decoder reason for malformed zstd", () -> {
      var work = dir("oci-zstd-malformed");
      var malformed = zstd(work, "malformed.tar.zst", "zstd-malformed.bin.zst");
      var truncated = zstd(work, "truncated.tar.zst", "zstd-truncated.bin.zst");
      var expansion = new FgOciExpansion(FgOciLimits.defaults());

      for (var in : java.util.List.of(malformed, truncated)) {
        var out = new File(work, in.getName() + ".tar");
        var error = assertThrows(IllegalStateException.class, () ->
          expansion.expandLayer(in, out, "layer-0"));
        assertTrue(error.getMessage(), error.getMessage().contains("Unable to expand"));
        assertTrue(error.getMessage(), error.getMessage().contains(": "));
        assertFalse("partial expanded output must be removed", out.exists());
      }
      assertEquals(0, expansion.totalBytes());
    });

    it("rejects recognized media-type versus magic mismatches", () -> {
      var work = dir("oci-media-mismatch");
      var gzipIn = gzip(work, "layer.gz", pattern(1024));
      var zstdIn = zstd(work, "layer.zst", "zstd-pattern.bin.zst");
      var expansion = new FgOciExpansion(FgOciLimits.defaults());

      var out1 = new File(work, "out1.tar");
      assertExpansionFails(() -> expansion.expandLayer(
        gzipIn, out1, "layer-0", "application/vnd.oci.image.layer.v1.tar+zstd"
      ), "declares media type");
      assertFalse(out1.exists());

      var out2 = new File(work, "out2.tar");
      assertExpansionFails(() -> expansion.expandLayer(
        zstdIn, out2, "layer-1", "application/vnd.oci.image.layer.v1.tar+gzip"
      ), "declares media type");
      assertFalse(out2.exists());
      assertEquals(0, expansion.totalBytes());
    });

    it("rejects unsupported and uncompressed layer formats clearly", () -> {
      var work = dir("oci-unsupported");
      var plain = write(work, "layer.bin", "not a compressed layer".getBytes(StandardCharsets.UTF_8));
      var empty = write(work, "empty.bin", new byte[0]);
      var uncompressed = zstd(work, "layer.tar.zst", "zstd-pattern.bin.zst");
      var expansion = new FgOciExpansion(FgOciLimits.defaults());

      var out1 = new File(work, "out1.tar");
      assertExpansionFails(() -> expansion.expandLayer(plain, out1, "layer-0"), "Unsupported OCI layer format");
      assertFalse(out1.exists());

      var out2 = new File(work, "out2.tar");
      assertExpansionFails(() -> expansion.expandLayer(empty, out2, "layer-1"), "Unsupported OCI layer format");
      assertFalse(out2.exists());

      var out3 = new File(work, "out3.tar");
      assertExpansionFails(() -> expansion.expandLayer(
        uncompressed, out3, "layer-2", "application/vnd.oci.image.layer.v1.tar"
      ), "Unsupported OCI layer format");
      assertFalse(out3.exists());
    });

    it("accepts a recognized gzip media type and still sniffs unknown gzip layers", () -> {
      var work = dir("oci-gzip-media");
      var in = gzip(work, "layer.bin.gz", pattern(2048));
      var out = new File(work, "layer.tar");
      var expansion = new FgOciExpansion(FgOciLimits.defaults());

      assertEquals(2048, expansion.expandLayer(
        in, out, "layer-0", "application/vnd.docker.image.rootfs.diff.tar.gzip"
      ));
      assertArrayEquals(pattern(2048), Files.readAllBytes(out.toPath()));
      assertEquals(2048, expansion.expandLayer(
        in, out, "layer-1", "application/octet-stream"
      ));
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
      var unsupported = FgOciExpansionValid.unsupportedLayerFormat("layer-0", "00");
      assertTrue(unsupported.getMessage().contains("Unsupported OCI layer format"));
      var mismatch = FgOciExpansionValid.layerMediaTypeMismatch("layer-0", "application/test", "zstd");
      assertTrue(mismatch.getMessage().contains("declares media type"));
    });
  }
}
