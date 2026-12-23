package io.vacco.ff.oci;

import io.airlift.compress.v3.zstd.ZstdJavaInputStream;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.HexFormat;
import java.util.zip.GZIPInputStream;

/**
 * Bounded expansion of compressed OCI layers. Tracks the cumulative
 * uncompressed bytes written for one image and enforces per-layer size,
 * compression-ratio, layer-count and rootfs/quota limits while streaming.
 */
public final class FgOciExpansion {

  private static final int BUFFER_SIZE = 64 * 1024;
  private static final int MAGIC_SIZE = 4;

  private enum FgCompression {
    gzip, zstd, uncompressed;

    static FgCompression fromMediaType(String mediaType) {
      if (mediaType == null || mediaType.isBlank()) {
        return null;
      }
      if (mediaType.endsWith(".tar")) {
        return uncompressed;
      }
      if (mediaType.endsWith("+gzip") || mediaType.endsWith(".gzip")) {
        return gzip;
      }
      if (mediaType.endsWith("+zstd") || mediaType.endsWith(".zstd")) {
        return zstd;
      }
      return null;
    }

    static FgCompression detect(byte[] header, String label) {
      if (header.length >= 2 && (header[0] & 0xff) == 0x1f && (header[1] & 0xff) == 0x8b) {
        return gzip;
      }
      if (header.length >= 4
        && (header[0] & 0xff) == 0x28 && (header[1] & 0xff) == 0xb5
        && (header[2] & 0xff) == 0x2f && (header[3] & 0xff) == 0xfd) {
        return zstd;
      }
      var detail = header.length == 0 ? "empty" : HexFormat.of().formatHex(header);
      throw FgOciExpansionValid.unsupportedLayerFormat(label, detail);
    }
  }

  private final FgOciLimits limits;
  private long totalBytes;

  public FgOciExpansion(FgOciLimits limits) {
    if (limits == null) {
      throw FgOciExpansionValid.missingLimits();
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
      throw FgOciExpansionValid.layerCountExceeded(totalLayers, limits.maxLayers());
    }
  }

  public long expandLayer(File in, File out, String label) {
    return expandLayer(in, out, label, null);
  }

  public long expandLayer(File in, File out, String label, String mediaType) {
    long layerLimit = limits.maxLayerBytes();
    long remainingTotal = limits.maxTotalBytes() - totalBytes;
    long maxByRatio = ratioLimit(in.length(), limits.maxCompressionRatio());
    long produced = 0;
    FgCompression compression = null;
    try (var fis = new FileInputStream(in);
         var bis = new BufferedInputStream(fis)) {
      var declared = FgCompression.fromMediaType(mediaType);
      if (declared == FgCompression.uncompressed) {
        throw FgOciExpansionValid.unsupportedLayerFormat(label, mediaType);
      }
      bis.mark(MAGIC_SIZE);
      var header = bis.readNBytes(MAGIC_SIZE);
      bis.reset();
      var detected = FgCompression.detect(header, label);
      if (declared != null && declared != detected) {
        throw FgOciExpansionValid.layerMediaTypeMismatch(label, mediaType, detected.name());
      }
      compression = detected;
      var decodedStream = compression == FgCompression.gzip
        ? new GZIPInputStream(bis)
        : new ZstdJavaInputStream(bis);
      try (var decoded = decodedStream;
           var fos = new FileOutputStream(out);
           var bos = new BufferedOutputStream(fos)) {
        var buffer = new byte[BUFFER_SIZE];
        int len;
        while (true) {
          try {
            len = decoded.read(buffer);
          } catch (RuntimeException e) {
            throw FgOciExpansionValid.expandFailed(in, out, label, e);
          }
          if (len == -1) {
            break;
          }
          if (len == 0) {
            continue;
          }
          if (len > layerLimit - produced) {
            throw FgOciExpansionValid.layerBytesExceeded(label, cappedAdd(produced, len), layerLimit);
          }
          if (len > remainingTotal - produced) {
            throw FgOciExpansionValid.totalBytesExceeded(label, cappedAdd(produced, len), limits.maxTotalBytes());
          }
          if (len > maxByRatio - produced) {
            throw FgOciExpansionValid.ratioExceeded(
              label, limits.maxCompressionRatio(), in.length(), cappedAdd(produced, len)
            );
          }
          bos.write(buffer, 0, len);
          produced += len;
        }
      }
      totalBytes += produced;
      return produced;
    } catch (IOException e) {
      deletePartial(out, e);
      throw FgOciExpansionValid.expandFailed(in, out, label, e);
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

  private static void deletePartial(File out, Throwable primary) {
    try {
      Files.deleteIfExists(out.toPath());
    } catch (IOException cleanupError) {
      primary.addSuppressed(cleanupError);
    }
  }
}
