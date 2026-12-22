package io.vacco.ff.oci;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class FgHttpTestSupport {

  record FgServer(HttpServer server, ExecutorService executor) implements AutoCloseable {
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

    String registryKey() {
      return "127.0.0.1:" + server.getAddress().getPort();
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

  static HttpClient testClient() {
    return HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(2))
      .followRedirects(HttpClient.Redirect.NEVER)
      .build();
  }

  static String responseBody(HttpResponse<InputStream> response) throws IOException {
    try (var body = response.body()) {
      return new String(body.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  static void respond(HttpExchange exchange, int status, String location, String body) throws IOException {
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

  static void respond(HttpExchange exchange, int status, String location, String body,
                      String headerName, String headerValue) throws IOException {
    exchange.getResponseHeaders().add(headerName, headerValue);
    respond(exchange, status, location, body);
  }

  private FgHttpTestSupport() {
  }
}
