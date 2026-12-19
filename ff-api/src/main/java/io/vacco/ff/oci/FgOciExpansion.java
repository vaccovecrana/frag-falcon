package io.vacco.ff.oci;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.zip.GZIPInputStream;

import static java.lang.String.format;

/**
 * Bounded expansion of compressed OCI layers. Tracks the cumulative
 * uncompressed bytes written for one image and enforces per-layer size,
 * compression-ratio, layer-count and rootfs/quota limits while streaming.
 */
public final class FgOciExpansion {

  private static final int BUFFER_SIZE = 64 * 1024;
  private static final String
    MSG_LAYER_COUNT = "OCI image has %d layers, limit %d",
    MSG_LAYER_BYTES = "OCI layer%s uncompressed size %d exceeds per-layer limit %d bytes",
    MSG_TOTAL_BYTES = "OCI image%s uncompressed size %d exceeds rootfs quota %d bytes",
    MSG_RATIO = "OCI layer%s compression ratio exceeds limit %d (compressed=%d, uncompressed=%d)",
    MSG_IO = "Unable to expand [%s -> %s]%s";

  private final FgOciLimits limits;
  private long totalBytes;

  public FgOciExpansion(FgOciLimits limits) {
    if (limits == null) {
      throw new IllegalArgumentException("Missing OCI limits");
    }
    this.limits = limits;
  }

  public FgOciLimits limits() {
    return limits;
  }

  public long totalBytes() {
    return totalBytes;
  }

  public void checkLayerCount(int totalLayers) {
    if (totalLayers < 0 || totalLayers > limits.maxLayers()) {
      throw new IllegalStateException(format(MSG_LAYER_COUNT, totalLayers, limits.maxLayers()));
    }
  }

  public long expandLayer(File in, File out, String label) {
    long layerLimit = limits.maxLayerBytes();
    long remainingTotal = limits.maxTotalBytes() - totalBytes;
    long maxByRatio = ratioLimit(in.length(), limits.maxCompressionRatio());
    long produced = 0;
    try (var fis = new FileInputStream(in);
         var zis = new GZIPInputStream(new BufferedInputStream(fis));
         var fos = new FileOutputStream(out);
         var bos = new BufferedOutputStream(fos)) {
      var buffer = new byte[BUFFER_SIZE];
      int len;
      while ((len = zis.read(buffer)) != -1) {
        if (len == 0) {
          continue;
        }
        if (len > layerLimit - produced) {
          throw new IllegalStateException(format(
            MSG_LAYER_BYTES, layerLabel(label), cappedAdd(produced, len), layerLimit
          ));
        }
        if (len > remainingTotal - produced) {
          throw new IllegalStateException(format(
            MSG_TOTAL_BYTES, layerLabel(label), cappedAdd(produced, len), limits.maxTotalBytes()
          ));
        }
        if (len > maxByRatio - produced) {
          throw new IllegalStateException(format(
            MSG_RATIO, layerLabel(label), limits.maxCompressionRatio(), in.length(),
            cappedAdd(produced, len)
          ));
        }
        bos.write(buffer, 0, len);
        produced += len;
      }
      totalBytes += produced;
      return produced;
    } catch (IOException e) {
      deletePartial(out, e);
      throw new IllegalStateException(format(MSG_IO, in, out, layerLabel(label)), e);
    } catch (RuntimeException e) {
      deletePartial(out, e);
      throw e;
    }
  }

  private static long ratioLimit(long compressedBytes, long maxRatio) {
    if (compressedBytes <= 0) {
      return 0;
    }
    if (compressedBytes > Long.MAX_VALUE / maxRatio) {
      return Long.MAX_VALUE;
    }
    return compressedBytes * maxRatio;
  }

  private static long cappedAdd(long value, int delta) {
    return value > Long.MAX_VALUE - delta ? Long.MAX_VALUE : value + delta;
  }

  private static String layerLabel(String label) {
    return label == null || label.isBlank() ? "" : " [" + label + "]";
  }

  private static void deletePartial(File out, Throwable primary) {
    try {
      Files.deleteIfExists(out.toPath());
    } catch (IOException cleanupError) {
      primary.addSuppressed(cleanupError);
    }
  }
}
