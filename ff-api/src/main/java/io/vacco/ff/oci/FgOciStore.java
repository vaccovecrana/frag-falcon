package io.vacco.ff.oci;

import io.vacco.ff.util.FgIo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Persistent, content-addressable cache for OCI layer blobs.
 *
 * <p>Blobs are keyed by their registry digest and reused across VM builds, so an
 * image pulled once is not downloaded again for subsequent VMs.
 *
 * <p>The cache root ({@code blobs/}) and the extraction work root ({@code tmp/})
 * are deliberately separate directories: the blob cache is read-mostly bulk
 * storage and may live on a slower disk, while the transient expanded layers are
 * written and read on the hot path and belong next to the VM rootfs (fast disk).
 */
public class FgOciStore {

  public static final String pBlobs = "blobs", pTmp = "tmp";

  private static final Logger log = LoggerFactory.getLogger(FgOciStore.class);

  private final File cacheRoot;
  private final File workRoot;
  private final ConcurrentHashMap<String, ReentrantLock> blobLocks = new ConcurrentHashMap<>();

  public FgOciStore(File cacheRoot, File workRoot) {
    this.cacheRoot = cacheRoot;
    this.workRoot = workRoot;
    FgIo.mkDirs(cacheRoot);
    FgIo.mkDirs(workRoot);
  }

  public File cacheRoot() {
    return cacheRoot;
  }

  public File workRoot() {
    return workRoot;
  }

  public File blobsDir() {
    var d = new File(cacheRoot, pBlobs);
    FgIo.mkDirs(d);
    return d;
  }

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

  public static String validateDigest(String digest) {
    if (digest == null) {
      throw missingDigest();
    }
    int sep = digest.indexOf(':');
    if (sep <= 0 || sep == digest.length() - 1) {
      throw malformedDigest(digest);
    }
    var algorithm = digest.substring(0, sep);
    if (!algorithm.equals("sha256") && !algorithm.equals("sha512")) {
      throw unsupportedDigestAlgorithm(algorithm);
    }
    var hex = digest.substring(sep + 1);
    int expectedLength = algorithm.equals("sha256") ? 64 : 128;
    if (hex.length() != expectedLength) {
      throw malformedDigestLength(digest);
    }
    for (int i = 0; i < hex.length(); i++) {
      char c = hex.charAt(i);
      boolean valid = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
      if (!valid) {
        throw malformedDigest(digest);
      }
    }
    return algorithm + ":" + hex.toLowerCase(Locale.ROOT);
  }

  public File blobFile(String digest) {
    return new File(blobsDir(), validateDigest(digest));
  }

  public <T> T withBlobLock(String digest, Supplier<T> action) {
    var canonical = validateDigest(digest);
    var lock = blobLocks.computeIfAbsent(canonical, _ -> new ReentrantLock());
    lock.lock();
    try {
      return action.get();
    } finally {
      lock.unlock();
    }
  }

  private File tmpBase() {
    var d = new File(workRoot, pTmp);
    FgIo.mkDirs(d);
    return d;
  }

  public File tmpDir(String name) {
    var d = new File(tmpBase(), name);
    FgIo.mkDirs(d);
    return d;
  }

  /**
   * Creates a fresh, uniquely-named temporary directory under the shared store's
   * {@code tmp/} area. Callers must delete it when done. Uniqueness lets
   * concurrent extractions (e.g. two services pulling the same image) not
   * clobber each other's expanded layers.
   */
  public File newTmpDir(String prefix) {
    var base = tmpBase();
    final java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger();
    for (; ; ) {
      var d = new File(base, prefix + "-" + ProcessHandle.current().pid() + "-" + System.nanoTime() + "-" + seq.getAndIncrement());
      if (d.mkdirs()) {
        return d;
      }
    }
  }

  /**
   * Deletes every entry under the work {@code tmp/} area. Temp dirs are removed
   * in a {@code finally} during normal extraction, but a crash can orphan them;
   * callers invoke this once at startup to reclaim space.
   */
  public void sweepTmp() {
    var base = new File(workRoot, pTmp);
    var entries = base.listFiles();
    if (entries != null) {
      for (var e : entries) {
        FgIo.delete(e, err -> log.warn("Unable to delete OCI temp entry [{}]", e, err));
      }
    }
  }
}
