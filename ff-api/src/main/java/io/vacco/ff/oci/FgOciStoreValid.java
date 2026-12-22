package io.vacco.ff.oci;

public final class FgOciStoreValid {

  public static IllegalArgumentException missingDigest() {
    return new IllegalArgumentException("Missing OCI digest");
  }

  public static IllegalArgumentException malformedDigest(String digest) {
    return new IllegalArgumentException("Malformed OCI digest: [" + digest + "]");
  }

  public static IllegalArgumentException unsupportedDigestAlgorithm(String algorithm) {
    return new IllegalArgumentException("Unsupported OCI digest algorithm: [" + algorithm + "]");
  }

  public static IllegalArgumentException malformedDigestLength(String digest) {
    return new IllegalArgumentException("Malformed OCI digest length: [" + digest + "]");
  }

  private FgOciStoreValid() {
  }
}
