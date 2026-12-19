package io.vacco.ff;

import io.vacco.ff.oci.FgDockerIo;
import io.vacco.ff.oci.FgImageRef;
import io.vacco.ff.oci.FgOciStore;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.List;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgImageRefTest {

  private static void reject(String ref) {
    assertThrows("expected rejection for [" + ref + "]",
      IllegalArgumentException.class, () -> FgImageRef.parse(ref));
  }

  static {
    it("parses explicit registries and computes internal identity", () -> {
      var ref = FgImageRef.parse("docker.io/library/alpine:latest");
      assertEquals("docker.io/library/alpine:latest", ref.source);
      assertEquals("docker.io", ref.registry);
      assertEquals("docker.io", ref.registryKey);
      assertEquals("library/alpine", ref.repository);
      assertEquals("latest", ref.tag);
      assertEquals("docker.io/library/alpine:latest", ref.identity);

      var ghcr = FgImageRef.parse("ghcr.io/org/img:tag");
      assertEquals("ghcr.io", ghcr.registry);
      assertEquals("org/img", ghcr.repository);
      assertEquals("tag", ghcr.tag);

      var port = FgImageRef.parse("registry.example.com:5000/repo:tag");
      assertEquals("registry.example.com:5000", port.registry);
      assertEquals("repo", port.repository);
      assertEquals("tag", port.tag);
    });

    it("accepts localhost, IPv4, and bracketed IPv6 registries", () -> {
      var local = FgImageRef.parse("localhost/repo");
      assertEquals("localhost", local.registry);
      assertEquals("repo", local.repository);
      assertEquals("latest", local.tag);

      var localPort = FgImageRef.parse("localhost:5000/repo");
      assertEquals("localhost:5000", localPort.registry);

      var ipv4 = FgImageRef.parse("127.0.0.1:5000/repo");
      assertEquals("127.0.0.1:5000", ipv4.registry);

      var ipv6 = FgImageRef.parse("[::1]:5000/repo");
      assertEquals("[::1]:5000", ipv6.registry);
      assertEquals("[::1]:5000", ipv6.identity.substring(0, "[::1]:5000".length()));

      var ipv6Default = FgImageRef.parse("[2001:db8::1]/repo:tag");
      assertEquals("[2001:db8::1]", ipv6Default.registry);
    });

    it("defaults missing tags internally while preserving the entered source", () -> {
      var ref = FgImageRef.parse("docker.io/library/alpine");
      assertEquals("docker.io/library/alpine", ref.source);
      assertEquals("latest", ref.tag);
      assertEquals("docker.io/library/alpine:latest", ref.identity);
      assertEquals(FgImageRef.parse("docker.io/library/alpine:latest").identity, ref.identity);
    });

    it("does not insert library for explicit docker.io namespaces", () -> {
      var ref = FgImageRef.parse("docker.io/alpine:latest");
      assertEquals("alpine", ref.repository);
      assertEquals("docker.io/alpine:latest", ref.identity);
      assertNotEquals(FgImageRef.parse("docker.io/library/alpine:latest").identity, ref.identity);
    });

    it("preserves uppercase hosts and matches identity case-insensitively", () -> {
      var upper = FgImageRef.parse("DOCKER.IO/library/alpine:latest");
      assertEquals("DOCKER.IO", upper.registry);
      assertEquals("DOCKER.IO/library/alpine:latest", upper.source);
      assertEquals("docker.io", upper.registryKey);
      assertEquals(FgImageRef.parse("docker.io/library/alpine:latest").identity, upper.identity);
      assertEquals("localhost", FgImageRef.parse("LOCALHOST/repo").registryKey);
    });

    it("preserves tag case in identity", () -> {
      var ref = FgImageRef.parse("ghcr.io/org/img:Release-1.0_x");
      assertEquals("Release-1.0_x", ref.tag);
      assertNotEquals(
        FgImageRef.parse("ghcr.io/org/img:release-1.0_x").identity,
        ref.identity
      );
    });

    it("rejects short and unqualified image references", () -> {
      for (var ref : List.of("alpine", "alpine:latest", "library/alpine",
        "excalidraw/excalidraw:latest", "myregistry/repo", "localhost",
        "docker.io", "docker.io/", "/repo")) {
        reject(ref);
      }
    });

    it("rejects missing, blank, whitespace, and control characters", () -> {
      reject(null);
      reject("");
      reject("   ");
      reject(" docker.io/library/alpine:latest");
      reject("docker.io/library/alpine:latest ");
      reject("docker.io/library/al pine:latest");
      reject("docker.io/library/alpine:latest\n");
      reject("docker.io/library/alpine:\tlatest");
    });

    it("rejects schemes, userinfo, query, fragment, and digest references", () -> {
      reject("https://docker.io/library/alpine:latest");
      reject("http://registry.example.com/repo");
      reject("docker://docker.io/library/alpine:latest");
      reject("user@docker.io/library/alpine:latest");
      reject("user:pass@docker.io/library/alpine:latest");
      reject("docker.io/library/alpine:latest?x=1");
      reject("docker.io/library/alpine:latest#frag");
      reject("docker.io/library/alpine@sha256:"
        + "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
      reject("docker.io/library/alpine:latest@sha256:"
        + "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
    });

    it("rejects malformed registry hosts and ports", () -> {
      for (var ref : List.of(
        "registry.example.com:0/repo",
        "registry.example.com:65536/repo",
        "registry.example.com:abc/repo",
        "registry.example.com:/repo",
        "localhost:abc/repo",
        "-bad.example/repo",
        "bad..example/repo",
        "bad.example./repo",
        "foo_bar/repo",
        "999.999.999.999/repo",
        "1.2.3/repo",
        "::1/repo",
        "[::1/repo",
        "[::1]x/repo",
        "[12345::1]/repo",
        "[:::]/repo",
        "user:pass@registry.example.com/repo"
      )) {
        reject(ref);
      }
    });

    it("rejects malformed repository paths and tags", () -> {
      for (var ref : List.of(
        "docker.io//library/alpine",
        "docker.io/library//alpine",
        "docker.io/library/alpine/",
        "docker.io/Library/alpine",
        "docker.io/library/..",
        "docker.io/library:tag/extra",
        "docker.io/library/alpine:",
        "docker.io/library/alpine:.bad",
        "docker.io/library/alpine:-bad",
        "docker.io/library/alpine:" + "a".repeat(129)
      )) {
        reject(ref);
      }
    });

    it("fails fast in extract before attempting network access", () -> {
      var root = FgTest.freshDir("img-ref-fail");
      var store = new FgOciStore(
        new File(FgTest.WORK, "oci-ref-fail"),
        new File(FgTest.WORK, "oci-ref-fail-tmp")
      );
      for (var ref : List.of(
        "alpine:latest",
        "excalidraw/excalidraw:latest",
        "myregistry/repo",
        "docker.io/library/alpine@sha256:"
          + "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
      )) {
        assertThrows("expected fail-fast rejection for [" + ref + "]",
          IllegalArgumentException.class, () -> FgDockerIo.extract(ref, root, store));
      }
    });
  }
}
