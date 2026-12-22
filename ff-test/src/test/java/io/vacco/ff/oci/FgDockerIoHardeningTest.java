package io.vacco.ff.oci;

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgDockerIoHardeningTest {

  private static final String DIGEST_A = "sha256:" + "a".repeat(64);
  private static final String DIGEST_B = "sha256:" + "b".repeat(64);

  private record FgServer(HttpServer server, ExecutorService executor) implements AutoCloseable {
    static FgServer start(HttpHandler handler) throws IOException {
      var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      var executor = Executors.newCachedThreadPool(r -> {
        var t = new Thread(r, "fg-http-test");
        t.setDaemon(true);
        return t;
      });
      server.createContext("/", handler);
      server.setExecutor(executor);
      server.start();
      return new FgServer(server, executor);
    }

    String base() {
      return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    URI uri(String path) {
      return URI.create(base() + path);
    }

    @Override
    public void close() {
      server.stop(0);
      executor.shutdownNow();
    }
  }

  private static HttpClient testClient() {
    return HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(2))
      .followRedirects(HttpClient.Redirect.NEVER)
      .build();
  }

  private static String responseBody(HttpResponse<InputStream> response) throws IOException {
    try (var body = response.body()) {
      return new String(body.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static void respond(HttpExchange exchange, int status, String location, String body) throws IOException {
    if (location != null) {
      exchange.getResponseHeaders().add("Location", location);
    }
    byte[] data = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
    if (data.length == 0) {
      exchange.sendResponseHeaders(status, -1);
    } else {
      exchange.sendResponseHeaders(status, data.length);
      try (var out = exchange.getResponseBody()) {
        out.write(data);
      }
    }
    exchange.close();
  }

  static {
    it("retains Authorization and Accept on same-origin redirects", () -> {
      var startAuth = new AtomicReference<String>();
      var finalAuth = new AtomicReference<String>();
      var finalAccept = new AtomicReference<String>();
      try (var s = FgServer.start(exchange -> {
        if (exchange.getRequestURI().getPath().equals("/start")) {
          startAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
          respond(exchange, 302, "/final", null);
        } else if (exchange.getRequestURI().getPath().equals("/final")) {
          finalAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
          finalAccept.set(exchange.getRequestHeaders().getFirst("Accept"));
          respond(exchange, 200, null, "ok");
        } else {
          respond(exchange, 404, null, "");
        }
      })) {
        var response = FgDockerIo.registryGet(
          s.uri("/start").toString(), "secret", "application/test", testClient(), Duration.ofSeconds(2)
        );
        assertEquals("ok", responseBody(response));
        assertEquals("Bearer secret", startAuth.get());
        assertEquals("Bearer secret", finalAuth.get());
        assertEquals("application/test", finalAccept.get());
      }
    });

    it("strips Authorization on cross-origin redirects while preserving Accept", () -> {
      var targetAuth = new AtomicReference<String>();
      var targetAccept = new AtomicReference<String>();
      try (var target = FgServer.start(exchange -> {
        targetAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
        targetAccept.set(exchange.getRequestHeaders().getFirst("Accept"));
        respond(exchange, 200, null, "target");
      });
           var origin = FgServer.start(exchange ->
             respond(exchange, 302, target.uri("/final").toString(), null))) {
        var response = FgDockerIo.registryGet(
          origin.uri("/start").toString(), "secret", "application/test", testClient(), Duration.ofSeconds(2)
        );
        assertEquals("target", responseBody(response));
        assertNull("Authorization must not cross origins", targetAuth.get());
        assertEquals("application/test", targetAccept.get());
      }
    });

    it("rejects redirects without Location and bounded redirect loops", () -> {
      try (var s = FgServer.start(exchange -> {
        if (exchange.getRequestURI().getPath().equals("/loop")) {
          respond(exchange, 302, "/loop", null);
        } else {
          respond(exchange, 302, null, null);
        }
      })) {
        var missing = assertThrows(IllegalStateException.class, () ->
          FgDockerIo.registryGet(
            s.uri("/missing").toString(), null, null, testClient(), Duration.ofSeconds(2)
          ));
        assertTrue(missing.getMessage(), missing.getMessage().contains("Location"));
        assertTrue(missing.getMessage(), missing.getMessage().contains("/missing"));

        var loop = assertThrows(IllegalStateException.class, () ->
          FgDockerIo.registryGet(
            s.uri("/loop").toString(), null, null, testClient(), Duration.ofSeconds(2)
          ));
        assertTrue(loop.getMessage(), loop.getMessage().contains("Too many redirects"));
        assertTrue(loop.getMessage(), loop.getMessage().contains("max 5"));
      }
    });

    it("validates redirect schemes, downgrades and relative resolution", () -> {
      var current = URI.create("https://registry.example/v2/repo/manifests/latest");
      assertEquals(
        URI.create("https://registry.example/v2/repo/blobs/sha256:abc"),
        FgDockerIo.resolveRedirect(current, "../blobs/sha256:abc")
      );
      var downgrade = assertThrows(IllegalStateException.class, () ->
        FgDockerIo.resolveRedirect(current, "http://registry.example/v2/repo/manifests/latest"));
      assertTrue(downgrade.getMessage(), downgrade.getMessage().contains("HTTPS to HTTP"));
      var scheme = assertThrows(IllegalStateException.class, () ->
        FgDockerIo.resolveRedirect(current, "ftp://registry.example/blob"));
      assertTrue(scheme.getMessage(), scheme.getMessage().contains("Unsupported redirect scheme"));
      assertEquals(
        URI.create("https://registry.example/relative"),
        FgDockerIo.resolveRedirect(current, "/relative")
      );
      var noHost = assertThrows(IllegalStateException.class, () ->
        FgDockerIo.resolveRedirect(current, "https:///relative"));
      assertTrue(noHost.getMessage(), noHost.getMessage().contains("has no host"));
    });

    it("fails with actionable errors on request timeouts and refused connections", () -> {
      try (var slow = FgServer.start(exchange -> {
        try {
          Thread.sleep(600);
        } catch (InterruptedException ignored) {
          Thread.currentThread().interrupt();
        }
        try {
          respond(exchange, 200, null, "late");
        } catch (IOException ignored) {
        }
      })) {
        var timeout = assertThrows(IllegalStateException.class, () ->
          FgDockerIo.registryGet(
            slow.uri("/slow").toString(), null, null, testClient(), Duration.ofMillis(100)
          ));
        assertTrue(timeout.getMessage(), timeout.getMessage().contains("Timed out"));
        assertTrue(timeout.getMessage(), timeout.getMessage().contains("/slow"));
      }

      int unusedPort;
      try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
        unusedPort = socket.getLocalPort();
      }
      var refused = assertThrows(IllegalStateException.class, () ->
        FgDockerIo.registryGet(
          "http://127.0.0.1:" + unusedPort + "/v2/", null, null, testClient(), Duration.ofSeconds(2)
        ));
      assertTrue(refused.getMessage(), refused.getMessage().contains("Unable to GET"));
    });

    it("preserves HTTP status error semantics through the redirect-aware client", () -> {
      try (var s = FgServer.start(exchange -> {
        if (exchange.getRequestURI().getPath().equals("/unauthorized")) {
          respond(exchange, 401, null, "");
        } else {
          respond(exchange, 404, null, "");
        }
      })) {
        var unauthorized = assertThrows(FgDockerIo.FgHttpException.class, () ->
          FgDockerIo.registryGet(
            s.uri("/unauthorized").toString(), null, null, testClient(), Duration.ofSeconds(2)
          ));
        assertEquals(401, unauthorized.status);
        assertFalse(unauthorized.retryable());
        assertTrue(unauthorized.getMessage(), unauthorized.getMessage().contains("Unauthorized"));

        var notFound = assertThrows(FgDockerIo.FgHttpException.class, () ->
          FgDockerIo.registryGet(
            s.uri("/missing-resource").toString(), null, null, testClient(), Duration.ofSeconds(2)
          ));
        assertEquals(404, notFound.status);
        assertFalse(notFound.retryable());
        assertTrue(notFound.getMessage(), notFound.getMessage().contains("HTTP 404"));
      }
    });

    it("validates JSON objects and auth token payloads", () -> {
      var malformed = assertThrows(IllegalStateException.class, () ->
        FgDockerIo.parseJsonObject("{not-json", "https://registry/manifest"));
      assertTrue(malformed.getMessage(), malformed.getMessage().contains("Invalid JSON"));
      assertTrue(malformed.getMessage(), malformed.getMessage().contains("https://registry/manifest"));

      var array = assertThrows(IllegalStateException.class, () ->
        FgDockerIo.parseJsonObject("[]", "https://registry/manifest"));
      assertTrue(array.getMessage(), array.getMessage().contains("Expected JSON object"));

      assertEquals("tok", FgDockerIo.parseAuthToken("{\"token\":\"tok\"}", "https://auth/token"));
      for (var bad : new String[]{
        "{}", "{\"token\":null}", "{\"token\":\"\"}", "{\"token\":\"   \"}", "{\"token\":123}", "[]"
      }) {
        assertThrows("expected token rejection for " + bad, IllegalStateException.class,
          () -> FgDockerIo.parseAuthToken(bad, "https://auth/token"));
      }
    });

    it("validates image config fields and remains lenient for optional/null fields", () -> {
      var empty = FgDockerIo.parseImageConfig(
        JsonParser.parseString("{}").getAsJsonObject(), "config"
      );
      assertNull(empty.entryPoint());
      assertNull(empty.cmd());
      assertEquals(0, empty.env().length);
      assertNull(empty.workingDir());
      assertTrue(empty.exposedPorts().isEmpty());

      var nulls = FgDockerIo.parseImageConfig(
        JsonParser.parseString(
          "{\"config\":{\"Entrypoint\":null,\"Cmd\":null,\"Env\":null,\"WorkingDir\":null,\"ExposedPorts\":null}}"
        ).getAsJsonObject(), "config"
      );
      assertNull(nulls.entryPoint());
      assertNull(nulls.cmd());
      assertEquals(0, nulls.env().length);
      assertNull(nulls.workingDir());
      assertTrue(nulls.exposedPorts().isEmpty());

      var valid = FgDockerIo.parseImageConfig(
        JsonParser.parseString("""
          {"config":{"Entrypoint":["/bin/sh","-c"],"Cmd":["echo","hi"],
          "Env":["PATH=/bin","BARE"],"WorkingDir":"/work","ExposedPorts":{"80/tcp":{}}}}
          """).getAsJsonObject(), "config"
      );
      assertArrayEquals(new String[]{"/bin/sh", "-c"}, valid.entryPoint());
      assertArrayEquals(new String[]{"echo", "hi"}, valid.cmd());
      assertEquals(2, valid.env().length);
      assertEquals("PATH", valid.env()[0].key);
      assertEquals("/bin", valid.env()[0].val);
      assertEquals("BARE", valid.env()[1].key);
      assertNull(valid.env()[1].val);
      assertEquals("/work", valid.workingDir());
      assertEquals(java.util.List.of("80/tcp"), valid.exposedPorts());

      for (var bad : new String[]{
        "{\"config\":[]}",
        "{\"config\":{\"Entrypoint\":\"not-array\"}}",
        "{\"config\":{\"Entrypoint\":[\"/bin/sh\",1]}}",
        "{\"config\":{\"Cmd\":[null]}}",
        "{\"config\":{\"Env\":\"PATH=/bin\"}}",
        "{\"config\":{\"Env\":[1]}}",
        "{\"config\":{\"WorkingDir\":123}}",
        "{\"config\":{\"ExposedPorts\":[]}}"
      }) {
        assertThrows("expected config rejection for " + bad, IllegalStateException.class,
          () -> FgDockerIo.parseImageConfig(JsonParser.parseString(bad).getAsJsonObject(), "config"));
      }
    });

    it("validates manifests, layer descriptors and optional sizes", () -> {
      var manifest = JsonParser.parseString("""
        {"config":{"digest":"%s","size":12},
         "layers":[{"digest":"%s","size":34},{"blobSum":"%s"}]}
        """.formatted(DIGEST_A, DIGEST_B, DIGEST_A)).getAsJsonObject();
      var parsed = FgDockerIo.parseManifest(manifest, "manifest-url", FgOciLimits.defaults());
      assertEquals(DIGEST_A, parsed.configDigest());
      assertEquals(12, parsed.configSize());
      assertArrayEquals(new String[]{DIGEST_B, DIGEST_A}, parsed.layerDigests());
      assertArrayEquals(new long[]{34, -1}, parsed.layerSizes());
      assertEquals(34, parsed.totalBytes());

      var oldManifest = JsonParser.parseString("""
        {"config":{"digest":"%s"},"fsLayers":[{"blobSum":"%s"}]}
        """.formatted(DIGEST_A, DIGEST_A)).getAsJsonObject();
      assertEquals(1, FgDockerIo.parseManifest(oldManifest, "old-manifest", FgOciLimits.defaults()).layerDigests().length);

      for (var bad : new String[]{
        "{}",
        "{\"config\":{},\"layers\":[]}",
        "{\"config\":{\"digest\":\"sha256:bad\"},\"layers\":[]}",
        "{\"config\":{\"digest\":\"" + DIGEST_A + "\"},\"layers\":[]}".replace("\"layers\":[]", "\"layers\":{}"),
        "{\"config\":{\"digest\":\"" + DIGEST_A + "\"}}",
        "{\"config\":{\"digest\":\"" + DIGEST_A + "\"},\"layers\":[\"bad\"]}",
        "{\"config\":{\"digest\":\"" + DIGEST_A + "\"},\"layers\":[{}]}",
        "{\"config\":{\"digest\":\"" + DIGEST_A + "\",\"size\":-1},\"layers\":[]}",
        "{\"config\":{\"digest\":\"" + DIGEST_A + "\",\"size\":\"12\"},\"layers\":[]}",
        "{\"config\":{\"digest\":\"" + DIGEST_A + "\",\"size\":1.5},\"layers\":[]}",
        "{\"config\":{\"digest\":\"" + DIGEST_A + "\",\"size\":999999999999999999999999},\"layers\":[]}"
      }) {
        assertThrows("expected manifest rejection for " + bad, IllegalStateException.class,
          () -> FgDockerIo.parseManifest(
            JsonParser.parseString(bad).getAsJsonObject(), "bad-manifest", FgOciLimits.defaults()
          ));
      }
    });

    it("validates index descriptors and tolerates missing optional platforms", () -> {
      var index = JsonParser.parseString("""
        {"manifests":[
          {"digest":"%s"},
          {"digest":"%s","platform":{"architecture":"arm64","os":"linux"}},
          {"digest":"%s","platform":{"architecture":"amd64","os":"linux"}}
        ]}
        """.formatted(DIGEST_A, DIGEST_B, DIGEST_A)).getAsJsonObject();
      assertEquals(DIGEST_A, FgDockerIo.selectIndexDigest(index, "amd64", "linux", "index-url"));
      assertNull(FgDockerIo.selectIndexDigest(index, "s390x", "linux", "index-url"));

      for (var bad : new String[]{
        "{}",
        "{\"manifests\":{}}",
        "{\"manifests\":[\"bad\"]}",
        "{\"manifests\":[{\"platform\":\"linux\"}]}",
        "{\"manifests\":[{\"platform\":{\"architecture\":123,\"os\":\"linux\"}}]}",
        "{\"manifests\":[{\"platform\":{\"architecture\":\"amd64\",\"os\":\"linux\"}}]}",
        "{\"manifests\":[{\"platform\":{\"architecture\":\"amd64\",\"os\":\"linux\"},\"digest\":\"sha256:bad\"}]}"
      }) {
        assertThrows("expected index rejection for " + bad, IllegalStateException.class,
          () -> FgDockerIo.selectIndexDigest(
            JsonParser.parseString(bad).getAsJsonObject(), "amd64", "linux", "index-url"
          ));
      }
    });

    it("builds HTTP and parse exceptions through named factories", () -> {
      var uri = URI.create("https://registry.example/v2/repo");
      var unauthorized = FgRegistryValid.unauthorized(uri);
      assertEquals(401, unauthorized.status);
      assertFalse(unauthorized.retryable());
      assertTrue(unauthorized.getMessage().contains("Unauthorized"));
      assertTrue(unauthorized.getMessage().contains(uri.toString()));
      var notFound = FgRegistryValid.httpStatus(404, uri);
      assertEquals(404, notFound.status);
      assertFalse(notFound.retryable());
      assertEquals("Registry returned HTTP 404 for [" + uri + "]", notFound.getMessage());
      for (int code : new int[]{408, 429, 500, 503}) {
        var retryable = FgRegistryValid.httpStatus(code, uri);
        assertTrue(String.valueOf(code), retryable.retryable());
        assertEquals(code, retryable.status);
      }
      var timeout = FgRegistryValid.requestTimedOut(
        Duration.ofSeconds(2), uri, new java.net.http.HttpTimeoutException("slow")
      );
      assertTrue(timeout instanceof IllegalStateException);
      assertTrue(timeout.getMessage().contains("Timed out"));
      var json = FgOciManifestValid.invalidJson("https://x", new com.google.gson.JsonParseException("bad"));
      assertTrue(json.getMessage().contains("Invalid JSON"));
    });
  }
}
