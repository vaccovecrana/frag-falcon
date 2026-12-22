package io.vacco.ff.oci;

import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.vacco.ff.oci.FgHttpTestSupport.FgServer;
import static io.vacco.ff.oci.FgHttpTestSupport.respond;
import static io.vacco.ff.oci.FgHttpTestSupport.responseBody;
import static io.vacco.ff.oci.FgHttpTestSupport.testClient;
import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgDockerIoAuthTest {

  private static FgRegistryAuth authFor(FgServer server, FgRegistryAuthPolicy policy, String repository) {
    return new FgRegistryAuth(
      policy, server.registryKey(), URI.create(server.base() + "/v2/"),
      repository, testClient(), Duration.ofSeconds(2)
    );
  }

  private static String challenge(String realm, String service, String scope) {
    var out = new StringBuilder("Bearer realm=\"").append(realm).append('"');
    if (service != null) {
      out.append(",service=\"").append(service).append('"');
    }
    if (scope != null) {
      out.append(",scope=\"").append(scope).append('"');
    }
    return out.toString();
  }

  private static String unchangedChallenge(AtomicReference<String> base, String service, String scope) {
    return challenge(base.get() + "/token", service, scope);
  }

  static {
    it("parses standard registry Bearer challenges and encodes token queries", () -> {
      var docker = FgRegistryChallenge.findBearer(List.of(
        "Bearer realm=\"https://auth.docker.io/token\",service=\"registry.docker.io\",scope=\"repository:library/alpine:pull\""
      ), URI.create("https://registry-1.docker.io/v2/library/alpine/manifests/latest"));
      assertEquals("https://auth.docker.io/token", docker.realm);
      assertEquals("registry.docker.io", docker.service);
      assertEquals("repository:library/alpine:pull", docker.scope);
      var dockerUrl = docker.tokenUrl(URI.create(docker.realm), "fallback");
      assertEquals(
        "service=registry.docker.io&scope=repository%3Alibrary%2Falpine%3Apull",
        dockerUrl.getRawQuery()
      );

      var ghcr = FgRegistryChallenge.findBearer(List.of(
        "Bearer realm=\"https://ghcr.io/token\",service=\"ghcr.io\",scope=\"repository:org/img:pull\""
      ), URI.create("https://ghcr.io/v2/org/img/manifests/latest"));
      assertEquals("https://ghcr.io/token", ghcr.realm);
      assertEquals("ghcr.io", ghcr.service);

      var codefloe = FgRegistryChallenge.findBearer(List.of(
        "Basic realm=\"ignored\", Bearer realm=\"https://codefloe.com/v2/token\",service=\"container_registry\",scope=\"*\""
      ), URI.create("https://codefloe.com/v2/crowci/crow-agent/manifests/v7.6.0"));
      assertEquals("https://codefloe.com/v2/token", codefloe.realm);
      assertEquals("container_registry", codefloe.service);
      assertEquals("*", codefloe.scope);
      var codefloeUrl = codefloe.tokenUrl(URI.create(codefloe.realm), "fallback");
      assertEquals("service=container_registry&scope=*", codefloeUrl.getRawQuery());

      var noScope = FgRegistryChallenge.findBearer(List.of(
        "bearer realm=\"https://example.test/token?x=1\", service=\"svc\""
      ), URI.create("https://example.test/v2/"));
      assertEquals("https://example.test/token?x=1", noScope.realm);
      assertEquals("x=1&service=svc&scope=repository%3Aorg%2Fimg%3Apull",
        noScope.tokenUrl(URI.create(noScope.realm), "repository:org/img:pull").getRawQuery());
    });

    it("rejects unsupported or malformed Bearer challenges", () -> {
      var source = URI.create("https://registry.example.com/v2/repo/manifests/latest");
      assertNull(FgRegistryChallenge.findBearer(List.of(), source));
      assertNull(FgRegistryChallenge.findBearer(List.of("  "), source));
      var basic = assertThrows(IllegalStateException.class, () -> FgRegistryChallenge.findBearer(
        List.of("Basic realm=\"private\""), source));
      assertTrue(basic.getMessage().contains("Basic"));
      var missing = assertThrows(IllegalStateException.class, () -> FgRegistryChallenge.findBearer(
        List.of("Bearer service=\"x\""), source));
      assertTrue(missing.getMessage().contains("missing realm"));
      var unterminated = assertThrows(IllegalStateException.class, () -> FgRegistryChallenge.findBearer(
        List.of("Bearer realm=\"https://example.test/token"), source));
      assertTrue(unterminated.getMessage().contains("Malformed"));
    });

    it("validates realm scheme, host and origin policy", () -> {
      var dockerUri = URI.create("https://registry-1.docker.io/v2/");
      var ghcrUri = URI.create("https://ghcr.io/v2/");
      var registryUri = URI.create("https://registry.example.com:5000/v2/");
      var policy = FgRegistryAuthPolicy.of(List.of("docker.io", "ghcr.io", "registry.example.com:5000"));
      assertTrue(policy.allows("DOCKER.IO"));
      assertFalse(FgRegistryAuthPolicy.empty().allows("docker.io"));

      assertEquals(URI.create("https://auth.docker.io/token"),
        policy.validateRealm(URI.create("https://auth.docker.io/token"), dockerUri, "docker.io"));
      assertEquals(URI.create("https://ghcr.io/token"),
        policy.validateRealm(URI.create("https://ghcr.io/token"), ghcrUri, "ghcr.io"));
      assertEquals(URI.create("https://auth.ghcr.io/token"),
        policy.validateRealm(URI.create("https://auth.ghcr.io/token"), ghcrUri, "ghcr.io"));
      assertEquals(URI.create("https://registry.example.com:8443/token"),
        policy.validateRealm(URI.create("https://registry.example.com:8443/token"), registryUri, "registry.example.com:5000"));

      for (var bad : List.of(
        "https://evil.example/token",
        "https://evil-docker.io/token",
        "https://docker.io.evil.example/token",
        "http://auth.docker.io/token",
        "ftp://auth.docker.io/token",
        "https://user:pass@auth.docker.io/token",
        "https://auth.docker.io/token#frag",
        "https:///token"
      )) {
        assertThrows("expected realm rejection for " + bad, IllegalStateException.class,
          () -> policy.validateRealm(URI.create(bad), dockerUri, "docker.io"));
      }
    });

    it("authorizes on a 401 Bearer challenge and reuses cached token", () -> {
      var base = new AtomicReference<String>();
      var tokenRequests = new AtomicInteger();
      var tokenQuery = new AtomicReference<String>();
      var retriedAuth = new AtomicReference<String>();
      try (var s = FgServer.start(exchange -> {
        var path = exchange.getRequestURI().getPath();
        if (path.equals("/token")) {
          tokenRequests.incrementAndGet();
          tokenQuery.set(exchange.getRequestURI().getRawQuery());
          respond(exchange, 200, null, "{\"token\":\"tok1\"}");
          return;
        }
        var auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (!"Bearer tok1".equals(auth)) {
          respond(exchange, 401, null, null, "WWW-Authenticate",
            unchangedChallenge(base, "test-svc", "repository:org/img:pull"));
          return;
        }
        retriedAuth.set(auth);
        respond(exchange, 200, null, "ok");
      })) {
        base.set(s.base());
        var policy = FgRegistryAuthPolicy.of(List.of(s.registryKey()));
        var auth = authFor(s, policy, "org/img");
        var client = testClient();
        var url = s.uri("/v2/org/img/manifests/latest").toString();
        var response = FgDockerIo.registryGetWithAuth(url, auth, "application/test", client, Duration.ofSeconds(2));
        assertEquals("ok", responseBody(response));
        assertEquals("Bearer tok1", retriedAuth.get());
        assertEquals(1, tokenRequests.get());
        assertEquals("service=test-svc&scope=repository%3Aorg%2Fimg%3Apull", tokenQuery.get());

        var again = FgDockerIo.registryGetWithAuth(url, auth, "application/test", client, Duration.ofSeconds(2));
        assertEquals("ok", responseBody(again));
        assertEquals(1, tokenRequests.get());
      }
    });

    it("accepts access_token responses and falls back to repository pull scope", () -> {
      var base = new AtomicReference<String>();
      var tokenQuery = new AtomicReference<String>();
      try (var s = FgServer.start(exchange -> {
        if (exchange.getRequestURI().getPath().equals("/token")) {
          tokenQuery.set(exchange.getRequestURI().getRawQuery());
          respond(exchange, 200, null, "{\"access_token\":\"access-1\",\"expires_in\":60}");
          return;
        }
        if (!"Bearer access-1".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
          respond(exchange, 401, null, null, "WWW-Authenticate",
            unchangedChallenge(base, "svc", null));
          return;
        }
        respond(exchange, 200, null, "ok");
      })) {
        base.set(s.base());
        var auth = authFor(s, FgRegistryAuthPolicy.of(List.of(s.registryKey())), "org/img");
        var response = FgDockerIo.registryGetWithAuth(
          s.uri("/v2/org/img/manifests/latest").toString(), auth, null, testClient(), Duration.ofSeconds(2)
        );
        assertEquals("ok", responseBody(response));
        assertEquals("service=svc&scope=repository%3Aorg%2Fimg%3Apull", tokenQuery.get());
      }
      assertEquals("access", FgRegistryAuth.parseAuthToken("{\"access_token\":\"access\"}", "x"));
      assertEquals("primary", FgDockerIo.parseAuthToken(
        "{\"token\":\"primary\",\"access_token\":\"secondary\"}", "x"));
      assertThrows(IllegalStateException.class,
        () -> FgRegistryAuth.parseAuthToken("{\"access_token\":123}", "x"));
    });

    it("rejects unsupported challenges and bare 401 without requesting tokens", () -> {
      var tokenRequests = new AtomicInteger();
      try (var s = FgServer.start(exchange -> {
        var path = exchange.getRequestURI().getPath();
        if (path.equals("/token")) {
          tokenRequests.incrementAndGet();
          respond(exchange, 200, null, "{\"token\":\"unused\"}");
        } else if (path.equals("/basic")) {
          respond(exchange, 401, null, null, "WWW-Authenticate", "Basic realm=\"private\"");
        } else if (path.equals("/missing")) {
          respond(exchange, 401, null, null, "WWW-Authenticate", "Bearer service=\"x\"");
        } else if (path.equals("/unterminated")) {
          respond(exchange, 401, null, null, "WWW-Authenticate", "Bearer realm=\"https://example.test/token");
        } else if (path.equals("/bare")) {
          respond(exchange, 401, null, "");
        } else {
          respond(exchange, 404, null, "");
        }
      })) {
        var auth = authFor(s, FgRegistryAuthPolicy.of(List.of(s.registryKey())), "org/img");
        var client = testClient();
        var timeout = Duration.ofSeconds(2);
        var basic = assertThrows(IllegalStateException.class, () ->
          FgDockerIo.registryGetWithAuth(s.uri("/basic").toString(), auth, null, client, timeout));
        assertTrue(basic.getMessage().contains("Basic"));
        var missing = assertThrows(IllegalStateException.class, () ->
          FgDockerIo.registryGetWithAuth(s.uri("/missing").toString(), auth, null, client, timeout));
        assertTrue(missing.getMessage().contains("missing realm"));
        var unterminated = assertThrows(IllegalStateException.class, () ->
          FgDockerIo.registryGetWithAuth(s.uri("/unterminated").toString(), auth, null, client, timeout));
        assertTrue(unterminated.getMessage().contains("Malformed"));
        var bare = assertThrows(FgDockerIo.FgHttpException.class, () ->
          FgDockerIo.registryGetWithAuth(s.uri("/bare").toString(), auth, null, client, timeout));
        assertEquals(401, bare.status);
        assertTrue(bare.getMessage().contains("Unauthorized"));
        assertEquals(0, tokenRequests.get());
      }
    });

    it("rejects challenge realms outside the allowlisted registry", () -> {
      var base = new AtomicReference<String>();
      var tokenRequests = new AtomicInteger();
      try (var s = FgServer.start(exchange -> {
        if (exchange.getRequestURI().getPath().equals("/token")) {
          tokenRequests.incrementAndGet();
          respond(exchange, 200, null, "{\"token\":\"tok\"}");
          return;
        }
        var port = sPort(base.get());
        var realm = exchange.getRequestURI().getPath().equals("/cross-host")
          ? "http://localhost:" + port + "/token"
          : base.get() + "/token";
        respond(exchange, 401, null, null, "WWW-Authenticate",
          challenge(realm, "svc", "repository:org/img:pull"));
      })) {
        base.set(s.base());
        var policy = FgRegistryAuthPolicy.of(List.of(s.registryKey()));
        var allowed = authFor(s, policy, "org/img");
        var client = testClient();
        var timeout = Duration.ofSeconds(2);
        var cross = assertThrows(IllegalStateException.class, () ->
          FgDockerIo.registryGetWithAuth(s.uri("/cross-host").toString(), allowed, null, client, timeout));
        assertTrue(cross.getMessage().contains("localhost"));
        assertTrue(cross.getMessage().contains("not allowed"));
        assertEquals(0, tokenRequests.get());

        var denied = authFor(s, FgRegistryAuthPolicy.empty(), "org/img");
        var notAllowed = assertThrows(FgDockerIo.FgHttpException.class, () ->
          FgDockerIo.registryGetWithAuth(s.uri("/manifest").toString(), denied, null, client, timeout));
        assertEquals(401, notAllowed.status);
        assertTrue(notAllowed.getMessage().contains("--token-registries=" + s.registryKey()));
        assertEquals(0, tokenRequests.get());
      }
    });

    it("refreshes a cached token once and stops after a fresh-token 401 or 403", () -> {
      var base = new AtomicReference<String>();
      var tokenRequests = new AtomicInteger();
      var rejectCached = new AtomicBoolean(false);
      try (var s = FgServer.start(exchange -> {
        if (exchange.getRequestURI().getPath().equals("/token")) {
          var n = tokenRequests.incrementAndGet();
          respond(exchange, 200, null, "{\"token\":\"tok" + n + "\"}");
          return;
        }
        var auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (auth == null || (rejectCached.get() && auth.equals("Bearer tok1"))) {
          respond(exchange, 401, null, null, "WWW-Authenticate",
            unchangedChallenge(base, "svc", "repository:org/img:pull"));
          return;
        }
        respond(exchange, 200, null, "ok");
      })) {
        base.set(s.base());
        var auth = authFor(s, FgRegistryAuthPolicy.of(List.of(s.registryKey())), "org/img");
        var client = testClient();
        var timeout = Duration.ofSeconds(2);
        var url = s.uri("/v2/org/img/manifests/latest").toString();
        assertEquals("ok", responseBody(FgDockerIo.registryGetWithAuth(url, auth, null, client, timeout)));
        assertEquals(1, tokenRequests.get());

        rejectCached.set(true);
        assertEquals("ok", responseBody(FgDockerIo.registryGetWithAuth(url, auth, null, client, timeout)));
        assertEquals(2, tokenRequests.get());
      }

      var loopBase = new AtomicReference<String>();
      var loopServer = new AtomicInteger();
      try (var s = FgServer.start(exchange -> {
        if (exchange.getRequestURI().getPath().equals("/token")) {
          loopServer.incrementAndGet();
          respond(exchange, 200, null, "{\"token\":\"looped\"}");
          return;
        }
        respond(exchange, 401, null, null, "WWW-Authenticate",
          unchangedChallenge(loopBase, "svc", "repository:org/img:pull"));
      })) {
        loopBase.set(s.base());
        var auth = authFor(s, FgRegistryAuthPolicy.of(List.of(s.registryKey())), "org/img");
        var failed = assertThrows(FgDockerIo.FgHttpException.class, () ->
          FgDockerIo.registryGetWithAuth(
            s.uri("/v2/org/img/manifests/latest").toString(), auth, null, testClient(), Duration.ofSeconds(2)));
        assertEquals(401, failed.status);
        assertTrue(failed.getMessage().contains("after Bearer token"));
        assertEquals(1, loopServer.get());
      }

      var forbiddenBase = new AtomicReference<String>();
      try (var s = FgServer.start(exchange -> {
        if (exchange.getRequestURI().getPath().equals("/token")) {
          respond(exchange, 200, null, "{\"token\":\"tok\"}");
          return;
        }
        if (exchange.getRequestHeaders().getFirst("Authorization") == null) {
          respond(exchange, 401, null, null, "WWW-Authenticate",
            unchangedChallenge(forbiddenBase, "svc", "repository:org/img:pull"));
          return;
        }
        respond(exchange, 403, null, "");
      })) {
        forbiddenBase.set(s.base());
        var auth = authFor(s, FgRegistryAuthPolicy.of(List.of(s.registryKey())), "org/img");
        var forbidden = assertThrows(FgDockerIo.FgHttpException.class, () ->
          FgDockerIo.registryGetWithAuth(
            s.uri("/v2/org/img/manifests/latest").toString(), auth, null, testClient(), Duration.ofSeconds(2)));
        assertEquals(403, forbidden.status);
        assertFalse(forbidden.retryable());
      }
    });

    it("caches tokens per service and scope and rejects token endpoint redirects off host", () -> {
      var base = new AtomicReference<String>();
      var tokenRequests = new AtomicInteger();
      var redirectedHits = new AtomicInteger();
      try (var s = FgServer.start(exchange -> {
        if (exchange.getRequestURI().getPath().equals("/token")) {
          var n = tokenRequests.incrementAndGet();
          respond(exchange, 200, null, "{\"token\":\"t" + n + "\"}");
        } else if (exchange.getRequestURI().getPath().equals("/redirect-token")) {
          respond(exchange, 302, "http://localhost:" + sPort(base.get()) + "/token-other", null);
        } else if (exchange.getRequestURI().getPath().equals("/token-other")) {
          redirectedHits.incrementAndGet();
          respond(exchange, 200, null, "{\"token\":\"other\"}");
        } else {
          respond(exchange, 401, null, null, "WWW-Authenticate",
            exchange.getRequestURI().getPath().equals("/redirect")
              ? "Bearer realm=\"" + base.get() + "/redirect-token\",service=\"svc\""
              : unchangedChallenge(base, "svc", "repository:org/img:pull"));
        }
      })) {
        base.set(s.base());
        var auth = authFor(s, FgRegistryAuthPolicy.of(List.of(s.registryKey())), "org/img");
        var c1 = FgRegistryChallenge.findBearer(List.of(
          challenge(base.get() + "/token", "svc", "repository:org/img:pull")), URI.create(base.get() + "/v2/"));
        var c2 = FgRegistryChallenge.findBearer(List.of(
          challenge(base.get() + "/token", "svc", "repository:org/img:push")), URI.create(base.get() + "/v2/"));
        assertEquals("t1", auth.tokenFor(c1, false));
        assertEquals("t1", auth.tokenFor(c1, false));
        assertEquals(1, tokenRequests.get());
        assertEquals("t2", auth.tokenFor(c2, false));
        assertEquals(2, tokenRequests.get());

        var redirectAuth = authFor(s, FgRegistryAuthPolicy.of(List.of(s.registryKey())), "org/img");
        var redirect = assertThrows(IllegalStateException.class, () ->
          FgDockerIo.registryGetWithAuth(
            s.uri("/redirect").toString(), redirectAuth, null, testClient(), Duration.ofSeconds(2)));
        assertTrue(redirect.getMessage().contains("host") || redirect.getMessage().contains("localhost"));
        assertEquals(0, redirectedHits.get());
      }
    });

    it("does not challenge a cross-origin redirect target", () -> {
      var targetBase = new AtomicReference<String>();
      var targetTokens = new AtomicInteger();
      try (var target = FgServer.start(exchange -> {
        if (exchange.getRequestURI().getPath().equals("/token")) {
          targetTokens.incrementAndGet();
          respond(exchange, 200, null, "{\"token\":\"target\"}");
          return;
        }
        respond(exchange, 401, null, null, "WWW-Authenticate",
          challenge(targetBase.get() + "/token", "svc", "repository:org/img:pull"));
      }); var origin = FgServer.start(exchange ->
        respond(exchange, 302, targetBase.get() + "/manifest", null))) {
        targetBase.set(target.base());
        var auth = authFor(origin, FgRegistryAuthPolicy.of(List.of(origin.registryKey())), "org/img");
        var failed = assertThrows(FgDockerIo.FgHttpException.class, () ->
          FgDockerIo.registryGetWithAuth(
            origin.uri("/v2/org/img/manifests/latest").toString(), auth, null, testClient(), Duration.ofSeconds(2)
          ));
        assertEquals(401, failed.status);
        assertEquals(0, targetTokens.get());
      }
    });
  }

  private static int sPort(String base) {
    return URI.create(base).getPort();
  }
}
