package io.vacco.ff;

import io.vacco.ff.oci.FgDockerIo;
import io.vacco.ff.oci.FgOciStore;
import io.vacco.ff.oci.FgOciStoreValid;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgOciIntegrityTest {

  private static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  private static String digest(String algorithm, byte[] data) {
    try {
      return algorithm.toLowerCase(Locale.ROOT).replace("-", "") + ":" +
        HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(data));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static String sha256(byte[] data) {
    return digest("SHA-256", data);
  }

  private static String sha512(byte[] data) {
    return digest("SHA-512", data);
  }

  private static FgOciStore freshStore(String name) throws Exception {
    return new FgOciStore(FgTest.freshDir(name + "-cache"), FgTest.freshDir(name + "-work"));
  }

  private static File write(File f, byte[] data) {
    try {
      Files.write(f.toPath(), data);
      return f;
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static byte[] corruptSameLength(byte[] data) {
    var copy = Arrays.copyOf(data, data.length);
    copy[0] ^= 0x01;
    return copy;
  }

  static {
    it("validates supported digests and rejects malformed, unsupported, or unsafe ones", () -> {
      var data = bytes("hello");
      var d256 = sha256(data);
      var d512 = sha512(data);
      assertTrue(d256.matches("sha256:[0-9a-f]{64}"));
      assertTrue(d512.matches("sha512:[0-9a-f]{128}"));
      assertEquals(d256, FgOciStore.validateDigest(d256));
      assertEquals(d512, FgOciStore.validateDigest(d512));
      assertEquals(d256, FgOciStore.validateDigest("sha256:" + d256.substring(7).toUpperCase(Locale.ROOT)));

      var invalid = List.of(
        "", "sha256", "sha256:", "sha256:abc", "sha256:" + "a".repeat(63),
        "sha256:" + "a".repeat(65), "sha512:" + "a".repeat(64),
        "sha256:" + "z".repeat(64), "md5:" + "a".repeat(32),
        "sha1:" + "a".repeat(40), "sha256:../" + "a".repeat(61)
      );
      for (var d : invalid) {
        assertThrows("expected rejection for [" + d + "]",
          IllegalArgumentException.class, () -> FgOciStore.validateDigest(d));
      }
      assertThrows(IllegalArgumentException.class, () -> FgOciStore.validateDigest(null));

      var store = freshStore("oci-integrity-paths");
      assertThrows(IllegalArgumentException.class, () -> store.blobFile("sha256:../../escape"));
      var blob = store.blobFile("sha256:" + "AB".repeat(32));
      assertEquals(store.blobsDir().getCanonicalFile(), blob.getParentFile().getCanonicalFile());
      assertEquals("sha256:" + "ab".repeat(32), blob.getName());
    });

    it("verifies bytes and files against sha256 and sha512", () -> {
      var data = bytes("hello world");
      var d256 = sha256(data);
      var d512 = sha512(data);

      assertNull(FgDockerIo.verifyBytes(data, d256, data.length));
      assertNull(FgDockerIo.verifyBytes(data, d512, data.length));
      assertNull(FgDockerIo.verifyBytes(data, d512, -1));
      assertTrue(FgDockerIo.verifyBytes(data, d256, data.length + 1).contains("size mismatch"));
      assertTrue(FgDockerIo.verifyBytes(corruptSameLength(data), d256, data.length).contains("digest mismatch"));

      var dir = FgTest.freshDir("oci-integrity-verify");
      var ok = write(new File(dir, "ok"), data);
      assertNull(FgDockerIo.verifyBlob(ok, d256, data.length));
      assertNull(FgDockerIo.verifyBlob(ok, d512, -1));
      assertTrue(FgDockerIo.verifyBlob(ok, d256, data.length + 1).contains("size mismatch"));
      assertTrue(FgDockerIo.verifyBlob(ok, sha256(bytes("hello worle")), data.length).contains("digest mismatch"));

      var truncated = write(new File(dir, "truncated"), Arrays.copyOf(data, 3));
      assertTrue(FgDockerIo.verifyBlob(truncated, d256, data.length).contains("size mismatch"));

      var corrupt = write(new File(dir, "corrupt"), corruptSameLength(data));
      assertTrue(FgDockerIo.verifyBlob(corrupt, d256, data.length).contains("digest mismatch"));

      var empty = write(new File(dir, "empty"), new byte[0]);
      assertTrue(FgDockerIo.verifyBlob(empty, d256, data.length).contains("size mismatch"));

      assertTrue(FgDockerIo.verifyBlob(dir, d256, -1).contains("not a regular file"));
      assertTrue(FgDockerIo.verifyBlob(new File(dir, "missing"), d256, -1).contains("not a regular file"));
    });

    it("reuses a valid cached blob without downloading", () -> {
      var store = freshStore("oci-integrity-hit");
      var data = bytes("valid layer");
      var d = sha256(data);
      var blob = write(store.blobFile(d), data);
      var fetches = new AtomicInteger();

      var result = FgDockerIo.ensureBlob(store, d, data.length, dest -> {
        fetches.incrementAndGet();
        write(dest, bytes("should not be used"));
      });

      assertEquals(0, fetches.get());
      assertEquals(blob.getCanonicalFile(), result.getCanonicalFile());
      assertEquals("valid layer", new String(Files.readAllBytes(result.toPath()), StandardCharsets.UTF_8));
      assertNull(FgDockerIo.verifyBlob(result, d, data.length));
    });

    it("self-heals a truncated cached blob", () -> {
      var store = freshStore("oci-integrity-truncated");
      var data = bytes("complete layer content");
      var d = sha256(data);
      var blob = store.blobFile(d);
      write(blob, Arrays.copyOf(data, data.length / 2));
      var fetches = new AtomicInteger();

      var result = FgDockerIo.ensureBlob(store, d, data.length, dest -> {
        fetches.incrementAndGet();
        write(dest, data);
      });

      assertEquals(1, fetches.get());
      assertEquals(data.length, result.length());
      assertNull(FgDockerIo.verifyBlob(result, d, data.length));
    });

    it("self-heals a same-size corrupted cached blob", () -> {
      var store = freshStore("oci-integrity-corrupt");
      var data = bytes("same length corrupted cache");
      var d = sha256(data);
      var blob = store.blobFile(d);
      write(blob, corruptSameLength(data));
      var fetches = new AtomicInteger();

      var result = FgDockerIo.ensureBlob(store, d, data.length, dest -> {
        fetches.incrementAndGet();
        write(dest, data);
      });

      assertEquals(1, fetches.get());
      assertNull(FgDockerIo.verifyBlob(result, d, data.length));
    });

    it("self-heals zero-byte and non-regular cached entries", () -> {
      var data = bytes("cache body");
      var d = sha256(data);

      var zeroStore = freshStore("oci-integrity-zero");
      write(zeroStore.blobFile(d), new byte[0]);
      var zeroFetches = new AtomicInteger();
      var zeroResult = FgDockerIo.ensureBlob(zeroStore, d, data.length, dest -> {
        zeroFetches.incrementAndGet();
        write(dest, data);
      });
      assertEquals(1, zeroFetches.get());
      assertNull(FgDockerIo.verifyBlob(zeroResult, d, data.length));

      var dirStore = freshStore("oci-integrity-dir");
      assertTrue(dirStore.blobFile(d).mkdirs());
      var dirFetches = new AtomicInteger();
      var dirResult = FgDockerIo.ensureBlob(dirStore, d, data.length, dest -> {
        dirFetches.incrementAndGet();
        write(dest, data);
      });
      assertEquals(1, dirFetches.get());
      assertNull(FgDockerIo.verifyBlob(dirResult, d, data.length));
    });

    it("retries size and digest mismatches and deletes failed output before retry", () -> {
      var store = freshStore("oci-integrity-retry");
      var data = bytes("verified layer");
      var d = sha256(data);
      var fetches = new AtomicInteger();

      var result = FgDockerIo.ensureBlob(store, d, data.length, dest -> {
        var attempt = fetches.incrementAndGet();
        assertFalse("failed output must be deleted before retry", dest.exists());
        if (attempt == 1) {
          write(dest, corruptSameLength(data));
        } else if (attempt == 2) {
          write(dest, Arrays.copyOf(data, data.length / 2));
        } else {
          write(dest, data);
        }
      });

      assertEquals(3, fetches.get());
      assertNull(FgDockerIo.verifyBlob(result, d, data.length));
    });

    it("exhausts four download attempts and removes the failed output", () -> {
      var store = freshStore("oci-integrity-exhaust");
      var data = bytes("never valid");
      var d = sha256(data);
      var fetches = new AtomicInteger();

      var error = assertThrows(IllegalStateException.class, () ->
        FgDockerIo.ensureBlob(store, d, data.length, dest -> {
          fetches.incrementAndGet();
          write(dest, Arrays.copyOf(data, 2));
        })
      );

      assertTrue(error.getMessage().contains("4 attempt"));
      assertEquals(4, fetches.get());
      assertFalse("failed blob must not remain cached", Files.exists(store.blobFile(d).toPath()));
    });

    it("fails immediately on non-retryable HTTP responses", () -> {
      var store = freshStore("oci-integrity-http404");
      var data = bytes("http fail");
      var d = sha256(data);
      var fetches = new AtomicInteger();

      var error = assertThrows(FgDockerIo.FgHttpException.class, () ->
        FgDockerIo.ensureBlob(store, d, data.length, dest -> {
          fetches.incrementAndGet();
          throw new FgDockerIo.FgHttpException(404, "Not found");
        })
      );

      assertEquals(404, error.status);
      assertEquals(1, fetches.get());
      assertFalse(Files.exists(store.blobFile(d).toPath()));
    });

    it("counts retries and cleanup for successful and exhausted operations", () -> {
      var attempts = new AtomicInteger();
      var cleanups = new AtomicInteger();
      var result = FgDockerIo.withRetry(4, "test-op", () -> {
        if (attempts.incrementAndGet() < 3) {
          throw new IllegalStateException("transient");
        }
        return "ok";
      }, cleanups::incrementAndGet);
      assertEquals("ok", result);
      assertEquals(3, attempts.get());
      assertEquals(2, cleanups.get());

      var exhaustAttempts = new AtomicInteger();
      var exhaustCleanups = new AtomicInteger();
      var error = assertThrows(IllegalStateException.class, () ->
        FgDockerIo.withRetry(4, "exhaust-op", () -> {
          exhaustAttempts.incrementAndGet();
          throw new IllegalStateException("boom");
        }, exhaustCleanups::incrementAndGet)
      );
      assertTrue(error.getMessage().contains("4 attempt"));
      assertEquals(4, exhaustAttempts.get());
      assertEquals(4, exhaustCleanups.get());
    });

    it("retries retryable HTTP errors but not non-retryable ones", () -> {
      var attempts = new AtomicInteger();
      var result = FgDockerIo.withRetry(4, "http-503", () -> {
        if (attempts.incrementAndGet() == 1) {
          throw new FgDockerIo.FgHttpException(503, "Unavailable");
        }
        return "ok";
      }, null);
      assertEquals("ok", result);
      assertEquals(2, attempts.get());

      var deniedAttempts = new AtomicInteger();
      var deniedCleanups = new AtomicInteger();
      var error = assertThrows(FgDockerIo.FgHttpException.class, () ->
        FgDockerIo.withRetry(4, "http-404", () -> {
          deniedAttempts.incrementAndGet();
          throw new FgDockerIo.FgHttpException(404, "Not found");
        }, deniedCleanups::incrementAndGet)
      );
      assertEquals(404, error.status);
      assertEquals(1, deniedAttempts.get());
      assertEquals(1, deniedCleanups.get());
    });

    it("validates and retries downloaded config bytes", () -> {
      var data = bytes("{\"architecture\":\"amd64\"}");
      var d = sha256(data);
      var reads = new AtomicInteger();

      var result = FgDockerIo.fetchVerified(4, "config", d, data.length, () -> {
        var attempt = reads.incrementAndGet();
        if (attempt == 1) {
          return Arrays.copyOf(data, data.length - 1);
        }
        if (attempt == 2) {
          return corruptSameLength(data);
        }
        return data;
      });

      assertArrayEquals(data, result);
      assertEquals(3, reads.get());

      var validReads = new AtomicInteger();
      var valid = FgDockerIo.fetchVerified(4, "config", sha512(data), data.length, () -> {
        validReads.incrementAndGet();
        return data;
      });
      assertArrayEquals(data, valid);
      assertEquals(1, validReads.get());

      var deniedReads = new AtomicInteger();
      assertThrows(FgDockerIo.FgHttpException.class, () ->
        FgDockerIo.fetchVerified(4, "config", d, data.length, () -> {
          deniedReads.incrementAndGet();
          throw new FgDockerIo.FgHttpException(404, "Not found");
        })
      );
      assertEquals(1, deniedReads.get());

      var unread = new AtomicInteger();
      assertThrows(IllegalArgumentException.class, () ->
        FgDockerIo.fetchVerified(4, "config", "sha256:bad", -1, () -> {
          unread.incrementAndGet();
          return data;
        })
      );
      assertEquals(0, unread.get());
    });

    it("serializes concurrent downloads for the same digest", () -> {
      var store = freshStore("oci-integrity-lock");
      var data = bytes("shared layer bytes");
      var d = sha256(data);
      var fetches = new AtomicInteger();
      var entered = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      var secondDone = new CountDownLatch(1);
      var failure = new AtomicReference<Throwable>();
      var pool = Executors.newFixedThreadPool(2);
      try {
        var first = pool.submit(() -> {
          try {
            FgDockerIo.ensureBlob(store, d, data.length, dest -> {
              fetches.incrementAndGet();
              entered.countDown();
              boolean released;
              try {
                released = release.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
              }
              if (!released) {
                throw new IllegalStateException("timed out waiting for release");
              }
              write(dest, data);
            });
          } catch (Throwable t) {
            failure.compareAndSet(null, t);
          }
        });

        assertTrue(entered.await(5, TimeUnit.SECONDS));
        var second = pool.submit(() -> {
          try {
            FgDockerIo.ensureBlob(store, d, data.length, dest -> {
              fetches.incrementAndGet();
              write(dest, data);
            });
          } catch (Throwable t) {
            failure.compareAndSet(null, t);
          } finally {
            secondDone.countDown();
          }
        });

        assertFalse("second thread must wait for the per-digest lock", secondDone.await(200, TimeUnit.MILLISECONDS));
        release.countDown();
        first.get(5, TimeUnit.SECONDS);
        second.get(5, TimeUnit.SECONDS);
        assertNull(failure.get());
      } finally {
        pool.shutdownNow();
      }
      assertEquals(1, fetches.get());
      assertNull(FgDockerIo.verifyBlob(store.blobFile(d), d, data.length));
    });

    it("builds digest exceptions through named factories", () -> {
      var missing = FgOciStoreValid.missingDigest();
      assertEquals(IllegalArgumentException.class, missing.getClass());
      assertEquals("Missing OCI digest", missing.getMessage());
      assertEquals("Malformed OCI digest: [bad]", FgOciStoreValid.malformedDigest("bad").getMessage());
      assertEquals("Unsupported OCI digest algorithm: [md5]", FgOciStoreValid.unsupportedDigestAlgorithm("md5").getMessage());
      assertEquals("Malformed OCI digest length: [sha256:a]", FgOciStoreValid.malformedDigestLength("sha256:a").getMessage());
    });
  }
}
