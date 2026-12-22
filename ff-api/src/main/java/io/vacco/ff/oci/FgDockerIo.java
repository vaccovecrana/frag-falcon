package io.vacco.ff.oci;

import com.google.gson.*;
import io.vacco.ff.net.FgProc;
import io.vacco.ff.net.FgRoot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;

import static io.vacco.ff.util.FgIo.delete;
import static io.vacco.ff.util.FgIo.mkDirs;
import static java.lang.String.format;
import static java.lang.String.join;

/**
 * Minimal OCI/Docker registry client: resolves a manifest, downloads layer
 * blobs into a persistent {@link FgOciStore}, and extracts them into a host
 * rootfs directory suitable for sharing as a libkrun virtiofs device.
 */
public class FgDockerIo {

  public static final String
    dockerTld = "docker.io", dockerAuthTld = "auth.docker.io", dockerService = "registry.docker.io",
    githubTld = "ghcr.io",
    mimeTypeOciManifestV1 = "application/vnd.oci.image.manifest.v1+json",
    mimeTypeOciImageV1 = "application/vnd.oci.image.index.v1+json",
    mimeTypeOciConfigV1 = "application/vnd.oci.image.config.v1+json",
    mimeTypeDockerManifestV2 = "application/vnd.docker.distribution.manifest.v2+json";

  public static final String dockerOs = "linux", dockerArch = "amd64";

  private static final Logger log = LoggerFactory.getLogger(FgDockerIo.class);
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
  private static final int MAX_REDIRECTS = 5;
  private static final int MAX_JSON_BYTES = 4 * 1024 * 1024;
  private static final HttpClient client = HttpClient.newBuilder()
    .connectTimeout(CONNECT_TIMEOUT)
    .followRedirects(HttpClient.Redirect.NEVER)
    .build();
  private static final int BLOB_ATTEMPTS = 4, CONFIG_ATTEMPTS = 4;
  private static final long MISSING_SIZE = -1L;
  private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);

  @FunctionalInterface
  public interface FgBlobFetcher {
    void fetch(File destination);
  }

  public static class FgHttpException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    public final int status;

    public FgHttpException(int status, String message) {
      super(message);
      this.status = status;
    }

    public boolean retryable() {
      return status == 408 || status == 429 || status >= 500;
    }
  }

  public static FgHttpException unauthorized(URI current) {
    return new FgHttpException(401, format(
      "Unauthorized request for [%s]. Check token and registry permissions.", current
    ));
  }

  public static FgHttpException httpStatus(int code, URI current) {
    return new FgHttpException(code, format("Registry returned HTTP %d for [%s]", code, current));
  }

  public static IllegalStateException invalidOrigin(URI uri) {
    return new IllegalStateException(format("URL is missing scheme or host: [%s]", uri));
  }

  public static IllegalStateException invalidRedirectLocation(
    String location, URI current, IllegalArgumentException cause
  ) {
    return new IllegalStateException(format(
      "Invalid redirect Location [%s] from [%s]", location, current
    ), cause);
  }

  public static IllegalStateException unsupportedRedirectScheme(String scheme, URI current) {
    return new IllegalStateException(format(
      "Unsupported redirect scheme [%s] from [%s]", scheme, current
    ));
  }

  public static IllegalStateException insecureRedirect(URI current, URI next) {
    return new IllegalStateException(format(
      "Refusing HTTPS to HTTP redirect from [%s] to [%s]", current, next
    ));
  }

  public static IllegalStateException redirectMissingHost(String location, URI current) {
    return new IllegalStateException(format(
      "Redirect Location [%s] from [%s] has no host", location, current
    ));
  }

  public static IllegalStateException invalidUrl(String urlString, IllegalArgumentException cause) {
    return new IllegalStateException(format("Invalid URL [%s]", urlString), cause);
  }

  public static IllegalStateException requestTimedOut(
    Duration requestTimeout, URI current, HttpTimeoutException cause
  ) {
    return new IllegalStateException(format("Timed out after %s while GETting [%s]", requestTimeout, current), cause);
  }

  public static IllegalStateException requestFailed(URI current, IOException cause) {
    return new IllegalStateException(format("Unable to GET [%s]", current), cause);
  }

  public static IllegalStateException requestInterrupted(URI current, InterruptedException cause) {
    return new IllegalStateException(format("Interrupted while GETting [%s]", current), cause);
  }

  public static IllegalStateException redirectMissingLocation(int code, URI current) {
    return new IllegalStateException(format(
      "Redirected (%d) without a Location header while GETting [%s]", code, current
    ));
  }

  public static IllegalStateException tooManyRedirects(int maxRedirects, URI initial) {
    return new IllegalStateException(format(
      "Too many redirects (max %d) while GETting [%s]", maxRedirects, initial
    ));
  }

  public static IllegalStateException responseTooLarge(String source, int maxBytes) {
    return new IllegalStateException(format(
      "Response body from [%s] exceeds limit of %d bytes", source, maxBytes
    ));
  }

  public static IllegalStateException invalidJson(String source, JsonParseException cause) {
    return new IllegalStateException(format("Invalid JSON from [%s]: %s", source, cause.getMessage()), cause);
  }

  public static IllegalStateException expectedJsonObject(String source) {
    return new IllegalStateException(format("Expected JSON object from [%s]", source));
  }

  public static IllegalStateException jsonLoadFailed(String urlString, IOException cause) {
    return new IllegalStateException(format("Unable to load JSON content: [%s]", urlString), cause);
  }

  public static IllegalStateException invalidContent(String canonical, String reason) {
    return new IllegalStateException(format("Invalid content [%s]: %s", canonical, reason));
  }

  public static IllegalStateException retryExhausted(String label, int maxAttempts, RuntimeException cause) {
    return new IllegalStateException(
      format("%s failed after %d attempt(s): %s", label, maxAttempts, cause.getMessage()), cause
    );
  }

  public static IllegalStateException invalidDownloadedBlob(File blobFile, String reason) {
    return new IllegalStateException(format("Invalid downloaded OCI blob [%s]: %s", blobFile, reason));
  }

  public static IllegalStateException downloadFailed(
    String registryUrl, String repository, String blobDigest, File outputFile, IOException cause
  ) {
    var msg = format("Unable to download blob [%s, %s, %s, %s]", registryUrl, repository, blobDigest, outputFile);
    return new IllegalStateException(msg, cause);
  }

  public static IllegalStateException authTokenMissing(String baseUrl) {
    return new IllegalStateException(format("Auth token response from [%s] is missing a valid token", baseUrl));
  }

  public static IllegalStateException authTokenRequestFailed(
    String registryTld, String[] args, IOException cause
  ) {
    return new IllegalStateException(
      format("Unable to request auth token: [%s, %s]", registryTld, Arrays.toString(args)), cause
    );
  }

  public static IllegalStateException configLoadFailed(String configUrl, IOException cause) {
    return new IllegalStateException(format("Unable to load config content: [%s]", configUrl), cause);
  }

  public static IllegalStateException manifestNotFound(String source, String architecture, String os) {
    return new IllegalStateException(format(
      "Unable to find OCI V1 manifest for %s, %s, %s", source, architecture, os
    ));
  }

  public static IllegalStateException invalidDigest(
    String context, String field, IllegalArgumentException cause
  ) {
    return new IllegalStateException(format(
      "Invalid digest in %s.%s: %s", context, field, cause.getMessage()
    ), cause);
  }

  public static IllegalStateException unsupportedDigestAlgorithm(
    String canonicalDigest, NoSuchAlgorithmException cause
  ) {
    return new IllegalStateException(format("Unsupported OCI digest algorithm [%s]", canonicalDigest), cause);
  }

  private static IllegalStateException missingField(String field, String context) {
    return new IllegalStateException(format("Missing required field [%s] in %s", field, context));
  }

  private static IllegalStateException fieldType(String field, String context, String expectedPhrase) {
    return new IllegalStateException(format("Field [%s] in %s must be %s", field, context, expectedPhrase));
  }

  private static IllegalStateException bracketedFieldType(String field, String context, String expectedPhrase) {
    return new IllegalStateException(format("Field [%s] in [%s] must be %s", field, context, expectedPhrase));
  }

  private static IllegalStateException expectedJsonArray(String context) {
    return new IllegalStateException(format("Expected a JSON array for %s", context));
  }

  private static IllegalStateException nonStringElement(int index, String context) {
    return new IllegalStateException(format("Element %d in %s must be a string", index, context));
  }

  private static IllegalStateException invalidSize(String context) {
    return new IllegalStateException(format("Field [size] in %s must be a non-negative integer", context));
  }

  private static IllegalStateException invalidSize(String context, Object size) {
    return new IllegalStateException(format(
      "Field [size] in %s must be a non-negative integer, got [%s]", context, size
    ));
  }

  private static IllegalStateException invalidSize(String context, Object size, RuntimeException cause) {
    return new IllegalStateException(format(
      "Field [size] in %s must be a non-negative integer, got [%s]", context, size
    ), cause);
  }

  private static IllegalStateException indexFieldType(String field, String source, String expectedPhrase) {
    return new IllegalStateException(format(
      "Field [%s] in index from [%s] must be %s", field, source, expectedPhrase
    ));
  }

  private static IllegalStateException indexDescriptorType(int index, String source) {
    return new IllegalStateException(format("Descriptor %d in index from [%s] must be an object", index, source));
  }

  private static IllegalStateException indexPlatformType(int index, String source) {
    return new IllegalStateException(format(
      "Descriptor %d platform in index from [%s] must be an object", index, source
    ));
  }

  private static IllegalStateException indexPlatformFields(int index, String source) {
    return new IllegalStateException(format(
      "Descriptor %d platform fields in index from [%s] must be strings", index, source
    ));
  }

  private static IllegalStateException missingLayers(String source) {
    return new IllegalStateException(format("Manifest from [%s] is missing layers", source));
  }

  private static IllegalStateException manifestFieldType(String field, String source, String expectedPhrase) {
    return new IllegalStateException(format(
      "Field [%s] in manifest from [%s] must be %s", field, source, expectedPhrase
    ));
  }

  private static IllegalStateException manifestLayerType(int index, String source) {
    return new IllegalStateException(format("Layer %d in manifest from [%s] must be an object", index, source));
  }

  record FgImageConfig(String[] entryPoint, String[] cmd, FgEnvVar[] env, String workingDir, List<String> exposedPorts) {
  }

  record FgManifest(String configDigest, long configSize, String[] layerDigests, long[] layerSizes, long totalBytes) {
  }

  public static void expand(File in, File out) {
    expand(in, out, FgOciLimits.defaults());
  }

  public static void expand(File in, File out, FgOciLimits limits) {
    log.info("Expanding layer [{}]", in.getAbsolutePath());
    new FgOciExpansion(limits).expandLayer(in, out, in.getName());
  }

  private static void closeQuietly(InputStream body) {
    if (body != null) {
      try {
        body.close();
      } catch (IOException ignored) {
      }
    }
  }

  private static String originOf(URI uri) {
    var scheme = uri.getScheme();
    var host = uri.getHost();
    if (scheme == null || host == null) {
      throw invalidOrigin(uri);
    }
    int port = uri.getPort();
    if (port < 0) {
      if (scheme.equalsIgnoreCase("https")) {
        port = 443;
      } else if (scheme.equalsIgnoreCase("http")) {
        port = 80;
      }
    }
    return scheme.toLowerCase(Locale.ROOT) + "://" + host.toLowerCase(Locale.ROOT) + ":" + port;
  }

  private static HttpResponse<InputStream> registryGet(String urlString, String authToken, String accept) {
    return registryGet(urlString, authToken, accept, client, REQUEST_TIMEOUT);
  }

  static URI resolveRedirect(URI current, String location) {
    URI next;
    try {
      next = current.resolve(location);
    } catch (IllegalArgumentException e) {
      throw invalidRedirectLocation(location, current, e);
    }
    var scheme = next.getScheme();
    if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
      throw unsupportedRedirectScheme(scheme, current);
    }
    if (current.getScheme().equalsIgnoreCase("https") && scheme.equalsIgnoreCase("http")) {
      throw insecureRedirect(current, next);
    }
    if (next.getHost() == null) {
      throw redirectMissingHost(location, current);
    }
    return next;
  }

  static HttpResponse<InputStream> registryGet(String urlString, String authToken, String accept,
                                                HttpClient httpClient, Duration requestTimeout) {
    URI initial;
    try {
      initial = URI.create(urlString);
    } catch (IllegalArgumentException e) {
      throw invalidUrl(urlString, e);
    }
    var initialOrigin = originOf(initial);
    var current = initial;
    String token = authToken;
    for (int redirects = 0; ; redirects++) {
      var builder = HttpRequest.newBuilder(current).timeout(requestTimeout).GET();
      if (accept != null) {
        builder.header("Accept", accept);
      }
      if (token != null) {
        builder.header("Authorization", "Bearer " + token);
      }
      HttpResponse<InputStream> response;
      try {
        response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
      } catch (HttpTimeoutException e) {
        throw requestTimedOut(requestTimeout, current, e);
      } catch (IOException e) {
        throw requestFailed(current, e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw requestInterrupted(current, e);
      }
      int code = response.statusCode();
      if (REDIRECTS.contains(code)) {
        var location = response.headers().firstValue("Location").orElse(null);
        closeQuietly(response.body());
        if (location == null || location.isBlank()) {
          throw redirectMissingLocation(code, current);
        }
        if (redirects >= MAX_REDIRECTS) {
          throw tooManyRedirects(MAX_REDIRECTS, initial);
        }
        var next = resolveRedirect(current, location);
        if (!initialOrigin.equals(originOf(next))) {
          token = null;
        }
        current = next;
        continue;
      }
      if (code < 200 || code >= 300) {
        closeQuietly(response.body());
        if (code == 401) {
          throw unauthorized(current);
        }
        throw httpStatus(code, current);
      }
      return response;
    }
  }

  private static byte[] readBody(InputStream body, int maxBytes, String source) throws IOException {
    var out = new ByteArrayOutputStream();
    var buf = new byte[8192];
    int total = 0;
    int read;
    while ((read = body.read(buf)) != -1) {
      total += read;
      if (total > maxBytes) {
        throw responseTooLarge(source, maxBytes);
      }
      out.write(buf, 0, read);
    }
    return out.toByteArray();
  }

  private static JsonElement parseJson(String body, String source) {
    try {
      return JsonParser.parseString(body);
    } catch (JsonParseException e) {
      throw invalidJson(source, e);
    }
  }

  static JsonObject parseJsonObject(String body, String source) {
    var element = parseJson(body, source);
    if (element == null || !element.isJsonObject()) {
      throw expectedJsonObject(source);
    }
    return element.getAsJsonObject();
  }

  private static JsonObject getJsonResponse(String urlString, String authToken, String... acceptHeaders) {
    var response = registryGet(urlString, authToken, join(",", acceptHeaders));
    try (var body = response.body()) {
      var text = new String(readBody(body, MAX_JSON_BYTES, urlString), StandardCharsets.UTF_8);
      return parseJsonObject(text, urlString);
    } catch (IOException e) {
      throw jsonLoadFailed(urlString, e);
    }
  }

  private static JsonObject requireObject(JsonObject parent, String field, String context) {
    var element = parent.get(field);
    if (element == null || element.isJsonNull()) {
      throw missingField(field, context);
    }
    if (!element.isJsonObject()) {
      throw fieldType(field, context, "an object");
    }
    return element.getAsJsonObject();
  }

  private static JsonArray requireArray(JsonObject parent, String field, String context) {
    var element = parent.get(field);
    if (element == null || element.isJsonNull()) {
      throw missingField(field, context);
    }
    if (!element.isJsonArray()) {
      throw fieldType(field, context, "an array");
    }
    return element.getAsJsonArray();
  }

  private static String requireString(JsonObject parent, String field, String context) {
    var element = parent.get(field);
    if (element == null || element.isJsonNull()) {
      throw missingField(field, context);
    }
    if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
      throw fieldType(field, context, "a string");
    }
    return element.getAsString();
  }

  private static String[] parseStringArray(JsonElement element, String context) {
    if (element == null || !element.isJsonArray()) {
      throw expectedJsonArray(context);
    }
    var array = element.getAsJsonArray();
    var result = new String[array.size()];
    for (int i = 0; i < array.size(); i++) {
      var item = array.get(i);
      if (item == null || !item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
        throw nonStringElement(i, context);
      }
      result[i] = item.getAsString();
    }
    return result;
  }

  private static String[] parseOptionalStringArray(JsonObject parent, String field, String context) {
    var element = parent.get(field);
    if (element == null || element.isJsonNull()) {
      return null;
    }
    return parseStringArray(element, context + "." + field);
  }

  private static long descriptorSize(JsonObject descriptor, String context) {
    var size = descriptor.get("size");
    if (size == null || size.isJsonNull()) {
      return MISSING_SIZE;
    }
    if (!size.isJsonPrimitive() || !size.getAsJsonPrimitive().isNumber()) {
      throw invalidSize(context);
    }
    try {
      var decimal = size.getAsBigDecimal();
      if (decimal.signum() < 0 || decimal.stripTrailingZeros().scale() > 0) {
        throw invalidSize(context, size);
      }
      return decimal.longValueExact();
    } catch (NumberFormatException | ArithmeticException e) {
      throw invalidSize(context, size, e);
    }
  }

  private static String requireDigest(JsonObject descriptor, String field, String context) {
    var value = requireString(descriptor, field, context);
    try {
      return FgOciStore.validateDigest(value);
    } catch (IllegalArgumentException e) {
      throw invalidDigest(context, field, e);
    }
  }

  private static MessageDigest newDigest(String canonicalDigest) {
    try {
      return MessageDigest.getInstance(canonicalDigest.startsWith("sha256:") ? "SHA-256" : "SHA-512");
    } catch (NoSuchAlgorithmException e) {
      throw unsupportedDigestAlgorithm(canonicalDigest, e);
    }
  }

  private static String compareDigest(MessageDigest md, String canonicalDigest) {
    var actualHex = HexFormat.of().formatHex(md.digest());
    int sep = canonicalDigest.indexOf(':');
    var actual = canonicalDigest.substring(0, sep + 1) + actualHex;
    var expectedHex = canonicalDigest.substring(sep + 1);
    if (!MessageDigest.isEqual(
      expectedHex.getBytes(StandardCharsets.US_ASCII),
      actualHex.getBytes(StandardCharsets.US_ASCII)
    )) {
      return format("digest mismatch: expected [%s], actual [%s]", canonicalDigest, actual);
    }
    return null;
  }

  private static String sizeMismatch(long expectedSize, long actualSize) {
    return format("size mismatch: expected %d, actual %d", expectedSize, actualSize);
  }

  public static String verifyBytes(byte[] data, String digest, long expectedSize) {
    var canonical = FgOciStore.validateDigest(digest);
    if (data == null) {
      return "missing content";
    }
    if (expectedSize >= 0 && data.length != expectedSize) {
      return sizeMismatch(expectedSize, data.length);
    }
    var md = newDigest(canonical);
    md.update(data);
    return compareDigest(md, canonical);
  }

  public static String verifyBlob(File file, String digest, long expectedSize) {
    var canonical = FgOciStore.validateDigest(digest);
    var path = file.toPath();
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
      return "not a regular file";
    }
    long actualSize;
    try {
      actualSize = Files.size(path);
    } catch (IOException e) {
      return format("unable to read blob: %s", e.getMessage());
    }
    if (expectedSize >= 0 && actualSize != expectedSize) {
      return sizeMismatch(expectedSize, actualSize);
    }
    try (var in = new BufferedInputStream(new FileInputStream(file))) {
      var md = newDigest(canonical);
      var buffer = new byte[8192];
      int bytesRead;
      while ((bytesRead = in.read(buffer)) != -1) {
        md.update(buffer, 0, bytesRead);
      }
      return compareDigest(md, canonical);
    } catch (IOException e) {
      return format("unable to read blob: %s", e.getMessage());
    }
  }

  private static boolean isRetryable(RuntimeException e) {
    return !(e instanceof FgHttpException http) || http.retryable();
  }

  public static <T> T withRetry(int maxAttempts, String label, Supplier<T> attempt, Runnable cleanup) {
    RuntimeException last = null;
    for (int i = 1; i <= maxAttempts; i++) {
      try {
        return attempt.get();
      } catch (RuntimeException e) {
        last = e;
        if (cleanup != null) {
          try {
            cleanup.run();
          } catch (RuntimeException cleanupError) {
            log.warn("Cleanup failed for [{}]", label, cleanupError);
          }
        }
        if (!isRetryable(e) || Thread.currentThread().isInterrupted()) {
          throw e;
        }
        if (i == maxAttempts) {
          throw retryExhausted(label, maxAttempts, e);
        }
        log.warn("{} failed (attempt {}/{}): {}; retrying", label, i, maxAttempts, e.getMessage());
      }
    }
    throw last;
  }

  public static byte[] fetchVerified(int maxAttempts, String label, String digest, long expectedSize,
                                     Supplier<byte[]> reader) {
    var canonical = FgOciStore.validateDigest(digest);
    return withRetry(maxAttempts, label, () -> {
      var bytes = reader.get();
      var reason = verifyBytes(bytes, canonical, expectedSize);
      if (reason != null) {
        throw invalidContent(canonical, reason);
      }
      return bytes;
    }, null);
  }

  private static void deleteBlobFile(File file) {
    var path = file.toPath();
    if (Files.isSymbolicLink(path)) {
      try {
        Files.deleteIfExists(path);
      } catch (IOException e) {
        log.warn("Unable to delete OCI blob [{}]", file, e);
      }
      return;
    }
    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
      delete(file, e -> log.warn("Unable to delete OCI blob [{}]", file, e));
      return;
    }
    try {
      Files.deleteIfExists(path);
    } catch (IOException e) {
      log.warn("Unable to delete OCI blob [{}]", file, e);
    }
  }

  private static void downloadBlob(String registryUrl, String repository, String blobDigest,
                                   File outputFile, String authToken, FgOciProgress progress,
                                   long[] bytesDone, long totalBytes) {
    var blobUrl = registryUrl + repository + "/blobs/" + blobDigest;
    log.info("Downloading layer: {}", blobUrl);
    var response = registryGet(blobUrl, authToken, null);
    try (var in = new BufferedInputStream(response.body());
         var out = new FileOutputStream(outputFile)) {
      var buffer = new byte[8192];
      int bytesRead;
      while ((bytesRead = in.read(buffer)) != -1) {
        out.write(buffer, 0, bytesRead);
        bytesDone[0] += bytesRead;
        progress.onBytes(bytesDone[0], totalBytes);
      }
    } catch (IOException e) {
      throw downloadFailed(registryUrl, repository, blobDigest, outputFile, e);
    }
  }

  private static File ensureBlob(FgOciStore store, String digest, long expectedSize,
                                 FgBlobFetcher fetcher, Runnable onFailure) {
    var canonical = FgOciStore.validateDigest(digest);
    var blobFile = store.blobFile(canonical);
    return store.withBlobLock(canonical, () -> {
      if (Files.exists(blobFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
        var reason = verifyBlob(blobFile, canonical, expectedSize);
        if (reason == null) {
          log.info("Cache hit for layer: {}", canonical);
          return blobFile;
        }
        log.warn("Invalid cached OCI blob [{}]: {}; deleting and redownloading", blobFile, reason);
        deleteBlobFile(blobFile);
      }
      withRetry(BLOB_ATTEMPTS, format("Download layer [%s]", canonical), () -> {
        fetcher.fetch(blobFile);
        var reason = verifyBlob(blobFile, canonical, expectedSize);
        if (reason != null) {
          throw invalidDownloadedBlob(blobFile, reason);
        }
        return null;
      }, () -> {
        deleteBlobFile(blobFile);
        if (onFailure != null) {
          onFailure.run();
        }
      });
      return blobFile;
    });
  }

  public static File ensureBlob(FgOciStore store, String digest, long expectedSize, FgBlobFetcher fetcher) {
    return ensureBlob(store, digest, expectedSize, fetcher, null);
  }

  static String parseAuthToken(String text, String baseUrl) {
    var jsonResponse = parseJsonObject(text, baseUrl);
    var token = jsonResponse.get("token");
    if (token == null || token.isJsonNull() || !token.isJsonPrimitive()
        || !token.getAsJsonPrimitive().isString() || token.getAsString().isBlank()) {
      throw authTokenMissing(baseUrl);
    }
    return token.getAsString();
  }

  private static String requestAuthToken(String registryTld, String... args) {
    var baseUrl = format("https://%s/token?%s", registryTld, join("&", args));
    var response = registryGet(baseUrl, null, null);
    try (var body = response.body()) {
      var text = new String(readBody(body, MAX_JSON_BYTES, baseUrl), StandardCharsets.UTF_8);
      return parseAuthToken(text, baseUrl);
    } catch (IOException e) {
      throw authTokenRequestFailed(registryTld, args, e);
    }
  }

  private static JsonObject getConfigJson(String registryUrl, String repository,
                                          String configDigest, long configSize, String authToken) {
    var canonical = FgOciStore.validateDigest(configDigest);
    var configUrl = registryUrl + repository + "/blobs/" + canonical;
    log.info("Retrieving config: {}", configUrl);
    var data = fetchVerified(CONFIG_ATTEMPTS, format("Download config [%s]", canonical), canonical, configSize, () -> {
      var response = registryGet(configUrl, authToken, mimeTypeOciConfigV1);
      try (var body = response.body()) {
        return readBody(body, MAX_JSON_BYTES, configUrl);
      } catch (IOException e) {
        throw configLoadFailed(configUrl, e);
      }
    });
    return parseJsonObject(new String(data, StandardCharsets.UTF_8), configUrl);
  }

  static FgImageConfig parseImageConfig(JsonObject configJson, String source) {
    var configElement = configJson.get("config");
    JsonObject configObj;
    if (configElement == null || configElement.isJsonNull()) {
      configObj = new JsonObject();
    } else if (!configElement.isJsonObject()) {
      throw bracketedFieldType("config", source, "an object");
    } else {
      configObj = configElement.getAsJsonObject();
    }
    var context = source + ".config";
    var entryPoint = parseOptionalStringArray(configObj, "Entrypoint", context);
    var cmd = parseOptionalStringArray(configObj, "Cmd", context);

    String workingDir = null;
    var workingDirJson = configObj.get("WorkingDir");
    if (workingDirJson != null && !workingDirJson.isJsonNull()) {
      if (!workingDirJson.isJsonPrimitive() || !workingDirJson.getAsJsonPrimitive().isString()) {
        throw bracketedFieldType("WorkingDir", context, "a string");
      }
      var wd = workingDirJson.getAsString();
      workingDir = wd.isBlank() ? null : wd;
    }

    var env = new ArrayList<FgEnvVar>();
    var envJson = configObj.get("Env");
    if (envJson != null && !envJson.isJsonNull()) {
      var envArr = parseStringArray(envJson, context + ".Env");
      for (var value : envArr) {
        var split = value.split("=", 2);
        env.add(FgEnvVar.of(split[0], split.length == 2 ? split[1] : null));
      }
    }

    var exposedPorts = new ArrayList<String>();
    var exposedJson = configObj.get("ExposedPorts");
    if (exposedJson != null && !exposedJson.isJsonNull()) {
      if (!exposedJson.isJsonObject()) {
        throw bracketedFieldType("ExposedPorts", context, "an object");
      }
      exposedPorts.addAll(exposedJson.getAsJsonObject().keySet());
    }
    return new FgImageConfig(entryPoint, cmd, env.toArray(FgEnvVar[]::new), workingDir, exposedPorts);
  }

  static String selectIndexDigest(JsonObject index, String architecture, String os, String source) {
    var manifestsElement = index.get("manifests");
    if (manifestsElement == null || manifestsElement.isJsonNull() || !manifestsElement.isJsonArray()) {
      throw indexFieldType("manifests", source, "an array");
    }
    var manifests = manifestsElement.getAsJsonArray();
    for (int i = 0; i < manifests.size(); i++) {
      var element = manifests.get(i);
      if (element == null || !element.isJsonObject()) {
        throw indexDescriptorType(i, source);
      }
      var descriptor = element.getAsJsonObject();
      var platformElement = descriptor.get("platform");
      if (platformElement == null || platformElement.isJsonNull()) {
        continue;
      }
      if (!platformElement.isJsonObject()) {
        throw indexPlatformType(i, source);
      }
      var platform = platformElement.getAsJsonObject();
      var archElement = platform.get("architecture");
      var osElement = platform.get("os");
      if (archElement == null || archElement.isJsonNull() || osElement == null || osElement.isJsonNull()) {
        continue;
      }
      if (!archElement.isJsonPrimitive() || !archElement.getAsJsonPrimitive().isString()
          || !osElement.isJsonPrimitive() || !osElement.getAsJsonPrimitive().isString()) {
        throw indexPlatformFields(i, source);
      }
      if (!archElement.getAsString().equals(architecture) || !osElement.getAsString().equals(os)) {
        continue;
      }
      return requireDigest(descriptor, "digest", format("index descriptor %d from [%s]", i, source));
    }
    return null;
  }

  static FgManifest parseManifest(JsonObject manifest, String manifestSource, FgOciLimits limits) {
    var configObj = requireObject(manifest, "config", manifestSource);
    var configDigest = requireDigest(configObj, "digest", format("manifest config in [%s]", manifestSource));
    var configSize = descriptorSize(configObj, format("manifest config in [%s]", manifestSource));

    JsonElement layersElement = manifest.get("layers");
    if (layersElement == null || layersElement.isJsonNull()) {
      layersElement = manifest.get("fsLayers");
    }
    if (layersElement == null || layersElement.isJsonNull()) {
      throw missingLayers(manifestSource);
    }
    if (!layersElement.isJsonArray()) {
      throw manifestFieldType("layers", manifestSource, "an array");
    }
    var layers = layersElement.getAsJsonArray();
    new FgOciExpansion(limits).checkLayerCount(layers.size());

    var layerDigests = new String[layers.size()];
    var layerSizes = new long[layers.size()];
    long total = 0;
    for (int li = 0; li < layers.size(); li++) {
      var layerElement = layers.get(li);
      if (layerElement == null || !layerElement.isJsonObject()) {
        throw manifestLayerType(li + 1, manifestSource);
      }
      var layerObj = layerElement.getAsJsonObject();
      var layerContext = format("manifest layer %d from [%s]", li + 1, manifestSource);
      var digestElement = layerObj.get("digest");
      String blobSum;
      if (digestElement != null && !digestElement.isJsonNull()) {
        blobSum = requireDigest(layerObj, "digest", layerContext);
      } else {
        blobSum = requireDigest(layerObj, "blobSum", layerContext);
      }
      long size = descriptorSize(layerObj, layerContext);
      layerDigests[li] = blobSum;
      layerSizes[li] = size;
      if (size >= 0) {
        total += size;
      }
    }
    return new FgManifest(configDigest, configSize, layerDigests, layerSizes, total);
  }

  private static FgImage processManifest(JsonObject manifest, String registryUrl, String repoName,
                                         String authToken, FgOciStore store, File rootfsDir,
                                         FgOciProgress progress, FgOciLimits limits,
                                         String manifestSource) {
    var layout = parseManifest(manifest, manifestSource, limits);
    var expansion = new FgOciExpansion(limits);
    var configJson = getConfigJson(registryUrl, repoName, layout.configDigest(), layout.configSize(), authToken);
    var imageConfig = parseImageConfig(configJson, format("image config [%s]", layout.configDigest()));

    final long totalBytes = layout.totalBytes();
    long[] bytesDone = {0};
    progress.onLayers(0, layout.layerDigests().length);
    progress.onBytes(0, totalBytes);

    var unzippedDir = store.newTmpDir("unzipped");
    FgProc.rmTree(rootfsDir);
    mkDirs(rootfsDir);

    try {
      for (int li = 0; li < layout.layerDigests().length; li++) {
        var canonicalDigest = layout.layerDigests()[li];
        var expectedSize = layout.layerSizes()[li];
        var bytesAtLayerStart = bytesDone[0];

        var blobFile = ensureBlob(store, canonicalDigest, expectedSize, file ->
            downloadBlob(registryUrl, repoName, canonicalDigest, file, authToken, progress, bytesDone, totalBytes),
          () -> {
            bytesDone[0] = bytesAtLayerStart;
            progress.onBytes(bytesDone[0], totalBytes);
          });
        var extractedFile = new File(unzippedDir, blobFile.getName());
        expansion.expandLayer(blobFile, extractedFile, format("layer %d [%s]", li + 1, canonicalDigest));
        FgRoot.extractTar(rootfsDir, extractedFile);
        progress.onLayers(li + 1, layout.layerDigests().length);
      }
    } finally {
      delete(unzippedDir, e -> log.warn("Unable to delete unzipped directory [{}]", unzippedDir, e));
    }

    return FgImage.of(rootfsDir.getAbsolutePath(), imageConfig.entryPoint(), imageConfig.cmd(),
        List.of(imageConfig.env()), imageConfig.workingDir())
      .withExposedPorts(imageConfig.exposedPorts());
  }

  public static FgImage extract(String dockerImageUri, File rootfsDir, FgOciStore store,
                                String architecture, String os,
                                FgOciProgress progress) {
    return extract(dockerImageUri, rootfsDir, store, architecture, os, progress, FgOciLimits.defaults());
  }

  public static FgImage extract(String dockerImageUri, File rootfsDir, FgOciStore store,
                                String architecture, String os,
                                FgOciProgress progress, FgOciLimits limits) {
    var ref = FgImageRef.parse(dockerImageUri);
    var registryUrl = "https://"
      + (ref.registryKey.equals(dockerTld) ? "registry-1.docker.io" : ref.registry)
      + "/v2/";

    var repoName = ref.repository;
    var imageTag = ref.tag;
    var manifestUrl = registryUrl + repoName + "/manifests/" + imageTag;

    String authToken = null;
    if (ref.registryKey.equals(dockerTld)) {
      authToken = requestAuthToken(
        dockerAuthTld,
        format("service=%s", dockerService),
        format("scope=repository:%s:pull", repoName)
      );
    } else if (ref.registryKey.equals(githubTld)) {
      authToken = requestAuthToken(
        githubTld,
        format("scope=repository:%s:pull", repoName)
      );
    }

    log.info("Retrieving manifest: {}", manifestUrl);

    var manifest = getJsonResponse(manifestUrl, authToken, mimeTypeDockerManifestV2, mimeTypeOciManifestV1, mimeTypeOciImageV1);

    if (manifest.has("manifests")) {
      var oDigest = selectIndexDigest(manifest, architecture, os, manifestUrl);
      if (oDigest != null) {
        var digestUrl = format("%s%s/manifests/%s", registryUrl, repoName, oDigest);
        var manifest0 = getJsonResponse(digestUrl, authToken, mimeTypeOciManifestV1);
        return processManifest(manifest0, registryUrl, repoName, authToken, store, rootfsDir, progress, limits, digestUrl)
          .withSource(ref.source);
      }
      throw manifestNotFound(ref.source, architecture, os);
    }
    return processManifest(manifest, registryUrl, repoName, authToken, store, rootfsDir, progress, limits, manifestUrl)
      .withSource(ref.source);
  }

  public static FgImage extract(String dockerImageUri, File rootfsDir, FgOciStore store) {
    return extract(dockerImageUri, rootfsDir, store, dockerArch, dockerOs, FgOciProgress.NOOP);
  }

  public static FgImage extract(String dockerImageUri, File rootfsDir, FgOciStore store,
                                FgOciProgress progress) {
    return extract(dockerImageUri, rootfsDir, store, dockerArch, dockerOs, progress);
  }
}
