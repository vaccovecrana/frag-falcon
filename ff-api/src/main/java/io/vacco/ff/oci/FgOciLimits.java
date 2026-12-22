package io.vacco.ff.oci;

public record FgOciLimits(int maxLayers, long maxLayerBytes, long maxTotalBytes, long maxCompressionRatio) {

  public static final int DEFAULT_MAX_LAYERS = 128;
  public static final long DEFAULT_MAX_LAYER_BYTES = 4L * 1024 * 1024 * 1024;
  public static final long DEFAULT_MAX_TOTAL_BYTES = 16L * 1024 * 1024 * 1024;
  public static final long DEFAULT_MAX_COMPRESSION_RATIO = 100L;

  public FgOciLimits {
    if (maxLayers <= 0) {
      throw FgOciExpansionValid.invalidMaxLayers(maxLayers);
    }
    if (maxLayerBytes <= 0) {
      throw FgOciExpansionValid.invalidMaxLayerBytes(maxLayerBytes);
    }
    if (maxTotalBytes <= 0) {
      throw FgOciExpansionValid.invalidMaxTotalBytes(maxTotalBytes);
    }
    if (maxCompressionRatio <= 0) {
      throw FgOciExpansionValid.invalidMaxCompressionRatio(maxCompressionRatio);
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
