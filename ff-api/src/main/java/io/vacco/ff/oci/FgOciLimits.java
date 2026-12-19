package io.vacco.ff.oci;

import static java.lang.String.format;

public record FgOciLimits(int maxLayers, long maxLayerBytes, long maxTotalBytes, long maxCompressionRatio) {

  public static final int DEFAULT_MAX_LAYERS = 128;
  public static final long DEFAULT_MAX_LAYER_BYTES = 4L * 1024 * 1024 * 1024;
  public static final long DEFAULT_MAX_TOTAL_BYTES = 16L * 1024 * 1024 * 1024;
  public static final long DEFAULT_MAX_COMPRESSION_RATIO = 100L;

  private static final String MSG_MAX_LAYERS = "OCI maxLayers must be positive: %d";
  private static final String MSG_MAX_LAYER_BYTES = "OCI maxLayerBytes must be positive: %d";
  private static final String MSG_MAX_TOTAL_BYTES = "OCI maxTotalBytes must be positive: %d";
  private static final String MSG_MAX_COMPRESSION_RATIO = "OCI maxCompressionRatio must be positive: %d";

  public FgOciLimits {
    if (maxLayers <= 0) {
      throw new IllegalArgumentException(format(MSG_MAX_LAYERS, maxLayers));
    }
    if (maxLayerBytes <= 0) {
      throw new IllegalArgumentException(format(MSG_MAX_LAYER_BYTES, maxLayerBytes));
    }
    if (maxTotalBytes <= 0) {
      throw new IllegalArgumentException(format(MSG_MAX_TOTAL_BYTES, maxTotalBytes));
    }
    if (maxCompressionRatio <= 0) {
      throw new IllegalArgumentException(format(MSG_MAX_COMPRESSION_RATIO, maxCompressionRatio));
    }
  }

  public static FgOciLimits defaults() {
    return new FgOciLimits(
      DEFAULT_MAX_LAYERS,
      DEFAULT_MAX_LAYER_BYTES,
      DEFAULT_MAX_TOTAL_BYTES,
      DEFAULT_MAX_COMPRESSION_RATIO
    );
  }
}
