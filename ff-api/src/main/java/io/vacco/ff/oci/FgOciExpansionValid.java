package io.vacco.ff.oci;

import java.io.File;
import java.io.IOException;

import static java.lang.String.format;

public final class FgOciExpansionValid {

  private static final String
    MSG_MAX_LAYERS = "OCI maxLayers must be positive: %d",
    MSG_MAX_LAYER_BYTES = "OCI maxLayerBytes must be positive: %d",
    MSG_MAX_TOTAL_BYTES = "OCI maxTotalBytes must be positive: %d",
    MSG_MAX_COMPRESSION_RATIO = "OCI maxCompressionRatio must be positive: %d",
    MSG_LAYER_COUNT = "OCI image has %d layers, limit %d",
    MSG_LAYER_BYTES = "OCI layer%s uncompressed size %d exceeds per-layer limit %d bytes",
    MSG_TOTAL_BYTES = "OCI image%s uncompressed size %d exceeds rootfs quota %d bytes",
    MSG_RATIO = "OCI layer%s compression ratio exceeds limit %d (compressed=%d, uncompressed=%d)",
    MSG_UNSUPPORTED = "Unsupported OCI layer format%s: %s (expected gzip or zstd)",
    MSG_MISMATCH = "OCI layer%s declares media type [%s] but content is [%s]",
    MSG_IO = "Unable to expand [%s -> %s]%s: %s";

  public static IllegalArgumentException invalidMaxLayers(int maxLayers) {
    return new IllegalArgumentException(format(MSG_MAX_LAYERS, maxLayers));
  }

  public static IllegalArgumentException invalidMaxLayerBytes(long maxLayerBytes) {
    return new IllegalArgumentException(format(MSG_MAX_LAYER_BYTES, maxLayerBytes));
  }

  public static IllegalArgumentException invalidMaxTotalBytes(long maxTotalBytes) {
    return new IllegalArgumentException(format(MSG_MAX_TOTAL_BYTES, maxTotalBytes));
  }

  public static IllegalArgumentException invalidMaxCompressionRatio(long maxCompressionRatio) {
    return new IllegalArgumentException(format(MSG_MAX_COMPRESSION_RATIO, maxCompressionRatio));
  }

  public static IllegalArgumentException missingLimits() {
    return new IllegalArgumentException("Missing OCI limits");
  }

  public static IllegalStateException layerCountExceeded(int totalLayers, int maxLayers) {
    return new IllegalStateException(format(MSG_LAYER_COUNT, totalLayers, maxLayers));
  }

  public static IllegalStateException layerBytesExceeded(String label, long bytes, long limit) {
    return new IllegalStateException(format(MSG_LAYER_BYTES, layerLabel(label), bytes, limit));
  }

  public static IllegalStateException totalBytesExceeded(String label, long bytes, long limit) {
    return new IllegalStateException(format(MSG_TOTAL_BYTES, layerLabel(label), bytes, limit));
  }

  public static IllegalStateException ratioExceeded(
    String label, long ratio, long compressedBytes, long uncompressedBytes
  ) {
    return new IllegalStateException(format(
      MSG_RATIO, layerLabel(label), ratio, compressedBytes, uncompressedBytes
    ));
  }

  public static IllegalStateException unsupportedLayerFormat(String label, String detail) {
    return new IllegalStateException(format(MSG_UNSUPPORTED, layerLabel(label), detail));
  }

  public static IllegalStateException layerMediaTypeMismatch(String label, String mediaType, String detected) {
    return new IllegalStateException(format(MSG_MISMATCH, layerLabel(label), mediaType, detected));
  }

  public static IllegalStateException expandFailed(File in, File out, String label, IOException cause) {
    return expandFailed(in, out, label, (Throwable) cause);
  }

  public static IllegalStateException expandFailed(File in, File out, String label, Throwable cause) {
    var reason = cause.getMessage();
    if (reason == null || reason.isBlank()) {
      reason = cause.getClass().getSimpleName();
    }
    return new IllegalStateException(format(MSG_IO, in, out, layerLabel(label), reason), cause);
  }

  private static String layerLabel(String label) {
    return label == null || label.isBlank() ? "" : " [" + label + "]";
  }

  private FgOciExpansionValid() {
  }
}
