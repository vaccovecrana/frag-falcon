package io.vacco.ff.oci;

import com.google.gson.*;
import io.vacco.ff.net.FgProc;
import io.vacco.ff.net.FgRoot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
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
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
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
    mimeTypeOciManifestV1 = "application/vnd.oci.image.manifest.v1+json",
    mimeTypeOciImageV1 = "application/vnd.oci.image.index.v1+json",
    mimeTypeOciConfigV1 = "application/vnd.oci.image.config.v1+json",
    mimeTypeDockerManifestV2 = "application/vnd.docker.distribution.manifest.v2+json";

  public static final String dockerOs = "linux", dockerArch = "amd64";

  private static final String DOCKER_HUB_REGISTRY = "docker.io";
  private static final String DOCKER_HUB_ENDPOINT = "registry-1.docker.io";

  private static final Logger log = LoggerFactory.getLogger(FgDockerIo.class);
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
  private static final int MAX_REDIRECTS = 5;
  static final int MAX_JSON_BYTES = 4 * 1024 * 1024;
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

  record FgImageConfig(String[] entryPoint, String[] cmd, FgEnvVar[] env, String workingDir, List<String> exposedPorts) { // sonda-ignore: java/record-array-component
  }

  record FgManifest(String configDigest, long configSize, String[] layerDigests, long[] layerSizes, String[] layerMediaTypes, long totalBytes) { // sonda-ignore: java/record-array-component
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
      throw FgRegistryValid.invalidOrigin(uri);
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

  private static HttpResponse<InputStream> registryGet(String urlString, FgRegistryAuth auth, String accept) {
    return registryGetWithAuth(urlString, auth, accept, client, REQUEST_TIMEOUT);
  }

  static URI resolveRedirect(URI current, String location) {
    URI next;
    try {
      next = current.resolve(location);
    } catch (IllegalArgumentException e) {
      throw FgRegistryValid.invalidRedirectLocation(location, current, e);
    }
    var scheme = next.getScheme();
    if (scheme == null || (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https"))) {
      throw FgRegistryValid.unsupportedRedirectScheme(scheme, current);
    }
    if (current.getScheme().equalsIgnoreCase("https") && scheme.equalsIgnoreCase("http")) {
      throw FgRegistryValid.insecureRedirect(current, next);
    }
    if (next.getHost() == null) {
      throw FgRegistryValid.redirectMissingHost(location, current);
    }
    return next;
  }

  static HttpResponse<InputStream> registryGet(String urlString, String authToken, String accept,
                                                HttpClient httpClient, Duration requestTimeout) {
    return registryGet(urlString, authToken, accept, httpClient, requestTimeout, null);
  }

  static HttpResponse<InputStream> registryGet(String urlString, String authToken, String accept,
                                                HttpClient httpClient, Duration requestTimeout,
                                                Consumer<URI> redirectValidator) {
    return registryGetRaw(
      urlString, authToken, accept, httpClient, requestTimeout, redirectValidator, false
    ).response();
  }

  private record FgRawResponse(HttpResponse<InputStream> response, URI finalUri) {
  }

  private static FgRawResponse registryGetRaw(String urlString, String authToken, String accept,
                                               HttpClient httpClient, Duration requestTimeout,
                                               Consumer<URI> redirectValidator, boolean returnUnauthorized) {
    URI initial;
    try {
      initial = URI.create(urlString);
    } catch (IllegalArgumentException e) {
      throw FgRegistryValid.invalidUrl(urlString, e);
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
        throw FgRegistryValid.requestTimedOut(requestTimeout, current, e);
      } catch (IOException e) {
        throw FgRegistryValid.requestFailed(current, e);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw FgRegistryValid.requestInterrupted(current, e);
      }
      int code = response.statusCode();
      if (REDIRECTS.contains(code)) {
        var location = response.headers().firstValue("Location").orElse(null);
        closeQuietly(response.body());
        if (location == null || location.isBlank()) {
          throw FgRegistryValid.redirectMissingLocation(code, current);
        }
        if (redirects >= MAX_REDIRECTS) {
          throw FgRegistryValid.tooManyRedirects(MAX_REDIRECTS, initial);
        }
        var next = resolveRedirect(current, location);
        if (redirectValidator != null) {
          redirectValidator.accept(next);
        }
        if (!initialOrigin.equals(originOf(next))) {
          token = null;
        }
        current = next;
        continue;
      }
      if (code < 200 || code >= 300) {
        if (code == 401 && returnUnauthorized) {
          return new FgRawResponse(response, current);
        }
        closeQuietly(response.body());
        if (code == 401) {
          throw FgRegistryValid.unauthorized(current);
        }
        throw FgRegistryValid.httpStatus(code, current);
      }
      return new FgRawResponse(response, current);
    }
  }

  static HttpResponse<InputStream> registryGetWithAuth(String urlString, FgRegistryAuth auth, String accept,
                                                       HttpClient httpClient, Duration requestTimeout) {
    if (auth == null) {
      return registryGet(urlString, null, accept, httpClient, requestTimeout);
    }
    URI initial;
    try {
      initial = URI.create(urlString);
    } catch (IllegalArgumentException e) {
      throw FgRegistryValid.invalidUrl(urlString, e);
    }
    var initialOrigin = originOf(initial);
    var token = auth.initialToken();
    int authAttempts = 0;
    while (true) {
      var raw = registryGetRaw(urlString, token, accept, httpClient, requestTimeout, null, true);
      var response = raw.response();
      if (response.statusCode() != 401) {
        return response;
      }
      var current = raw.finalUri();
      var headers = response.headers().allValues("WWW-Authenticate");
      closeQuietly(response.body());
      if (headers == null || headers.isEmpty() || headers.stream().allMatch(h -> h == null || h.isBlank())) {
        throw FgRegistryValid.unauthorized(current);
      }
      if (!initialOrigin.equals(originOf(current))) {
        throw FgRegistryValid.unauthorized(current);
      }
      if (!auth.allowsRegistry()) {
        throw FgRegistryValid.tokenAuthNotAllowed(current, auth.registryKey());
      }
      if (authAttempts >= 1) {
        throw FgRegistryValid.unauthorizedAfterToken(current);
      }
      var challenge = FgRegistryChallenge.findBearer(headers, current);
      if (challenge == null) {
        throw FgRegistryValid.unauthorized(current);
      }
      token = auth.tokenFor(challenge, token != null);
      authAttempts++;
    }
  }

  static byte[] readBody(InputStream body, int maxBytes, String source) throws IOException {
    var out = new ByteArrayOutputStream();
    var buf = new byte[8192];
    int total = 0;
    int read;
    while ((read = body.read(buf)) != -1) {
      total += read;
      if (total > maxBytes) {
        throw FgRegistryValid.responseTooLarge(source, maxBytes);
      }
      out.write(buf, 0, read);
    }
    return out.toByteArray();
  }

  private static JsonElement parseJson(String body, String source) {
    try {
      return JsonParser.parseString(body);
    } catch (JsonParseException e) {
      throw FgOciManifestValid.invalidJson(source, e);
    }
  }

  static JsonObject parseJsonObject(String body, String source) {
    var element = parseJson(body, source);
    if (element == null || !element.isJsonObject()) {
      throw FgOciManifestValid.expectedJsonObject(source);
    }
    return element.getAsJsonObject();
  }

  private static JsonObject getJsonResponse(String urlString, FgRegistryAuth auth, String... acceptHeaders) {
    var response = registryGet(urlString, auth, join(",", acceptHeaders));
    try (var body = response.body()) {
      var text = new String(readBody(body, MAX_JSON_BYTES, urlString), StandardCharsets.UTF_8);
      return parseJsonObject(text, urlString);
    } catch (IOException e) {
      throw FgRegistryValid.jsonLoadFailed(urlString, e);
    }
  }

  private static JsonObject requireObject(JsonObject parent, String field, String context) {
    var element = parent.get(field);
    if (element == null || element.isJsonNull()) {
      throw FgOciManifestValid.missingField(field, context);
    }
    if (!element.isJsonObject()) {
      throw FgOciManifestValid.fieldType(field, context, "an object");
    }
    return element.getAsJsonObject();
  }

  private static String requireString(JsonObject parent, String field, String context) {
    var element = parent.get(field);
    if (element == null || element.isJsonNull()) {
      throw FgOciManifestValid.missingField(field, context);
    }
    if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
      throw FgOciManifestValid.fieldType(field, context, "a string");
    }
    return element.getAsString();
  }

  private static String[] parseStringArray(JsonElement element, String context) {
    if (element == null || !element.isJsonArray()) {
      throw FgOciManifestValid.expectedJsonArray(context);
    }
    var array = element.getAsJsonArray();
    var result = new String[array.size()];
    for (int i = 0; i < array.size(); i++) {
      var item = array.get(i);
      if (item == null || !item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
        throw FgOciManifestValid.nonStringElement(i, context);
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

  private static String optionalString(JsonObject parent, String field, String context) {
    var element = parent.get(field);
    if (element == null || element.isJsonNull()) {
      return null;
    }
    if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
      throw FgOciManifestValid.fieldType(field, context, "a string");
    }
    return element.getAsString();
  }

  private static long descriptorSize(JsonObject descriptor, String context) {
    var size = descriptor.get("size");
    if (size == null || size.isJsonNull()) {
      return MISSING_SIZE;
    }
    if (!size.isJsonPrimitive() || !size.getAsJsonPrimitive().isNumber()) {
      throw FgOciManifestValid.invalidSize(context);
    }
    try {
      var decimal = size.getAsBigDecimal();
      if (decimal.signum() < 0 || decimal.stripTrailingZeros().scale() > 0) {
        throw FgOciManifestValid.invalidSize(context, size);
      }
      return decimal.longValueExact();
    } catch (NumberFormatException | ArithmeticException e) {
      throw FgOciManifestValid.invalidSize(context, size, e);
    }
  }

  private static String requireDigest(JsonObject descriptor, String field, String context) {
    var value = requireString(descriptor, field, context);
    try {
      return FgOciStore.validateDigest(value);
    } catch (IllegalArgumentException e) {
      throw FgOciManifestValid.invalidDigest(context, field, e);
    }
  }

  private static MessageDigest newDigest(String canonicalDigest) {
    try {
      return MessageDigest.getInstance(canonicalDigest.startsWith("sha256:") ? "SHA-256" : "SHA-512");
    } catch (NoSuchAlgorithmException e) {
      throw FgOciManifestValid.unsupportedDigestAlgorithm(canonicalDigest, e);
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
          throw FgRegistryValid.retryExhausted(label, maxAttempts, e);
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
        throw FgRegistryValid.invalidContent(canonical, reason);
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
                                   File outputFile, FgRegistryAuth auth, FgOciProgress progress,
                                   long[] bytesDone, long totalBytes) {
    var blobUrl = registryUrl + repository + "/blobs/" + blobDigest;
    log.info("Downloading layer: {}", blobUrl);
    var response = registryGet(blobUrl, auth, null);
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
      throw FgRegistryValid.downloadFailed(registryUrl, repository, blobDigest, outputFile, e);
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
          throw FgRegistryValid.invalidDownloadedBlob(blobFile, reason);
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
    return FgRegistryAuth.parseAuthToken(text, baseUrl);
  }

  private static JsonObject getConfigJson(String registryUrl, String repository,
                                          String configDigest, long configSize, FgRegistryAuth auth) {
    var canonical = FgOciStore.validateDigest(configDigest);
    var configUrl = registryUrl + repository + "/blobs/" + canonical;
    log.info("Retrieving config: {}", configUrl);
    var data = fetchVerified(CONFIG_ATTEMPTS, format("Download config [%s]", canonical), canonical, configSize, () -> {
      var response = registryGet(configUrl, auth, mimeTypeOciConfigV1);
      try (var body = response.body()) {
        return readBody(body, MAX_JSON_BYTES, configUrl);
      } catch (IOException e) {
        throw FgRegistryValid.configLoadFailed(configUrl, e);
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
      throw FgOciManifestValid.bracketedFieldType("config", source, "an object");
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
        throw FgOciManifestValid.bracketedFieldType("WorkingDir", context, "a string");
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
        throw FgOciManifestValid.bracketedFieldType("ExposedPorts", context, "an object");
      }
      exposedPorts.addAll(exposedJson.getAsJsonObject().keySet());
    }
    return new FgImageConfig(entryPoint, cmd, env.toArray(FgEnvVar[]::new), workingDir, exposedPorts);
  }

  static String selectIndexDigest(JsonObject index, String architecture, String os, String source) {
    var manifestsElement = index.get("manifests");
    if (manifestsElement == null || manifestsElement.isJsonNull() || !manifestsElement.isJsonArray()) {
      throw FgOciManifestValid.indexFieldType("manifests", source, "an array");
    }
    var manifests = manifestsElement.getAsJsonArray();
    for (int i = 0; i < manifests.size(); i++) {
      var element = manifests.get(i);
      if (element == null || !element.isJsonObject()) {
        throw FgOciManifestValid.indexDescriptorType(i, source);
      }
      var descriptor = element.getAsJsonObject();
      var platformElement = descriptor.get("platform");
      if (platformElement == null || platformElement.isJsonNull()) {
        continue;
      }
      if (!platformElement.isJsonObject()) {
        throw FgOciManifestValid.indexPlatformType(i, source);
      }
      var platform = platformElement.getAsJsonObject();
      var archElement = platform.get("architecture");
      var osElement = platform.get("os");
      if (archElement == null || archElement.isJsonNull() || osElement == null || osElement.isJsonNull()) {
        continue;
      }
      if (!archElement.isJsonPrimitive() || !archElement.getAsJsonPrimitive().isString()
          || !osElement.isJsonPrimitive() || !osElement.getAsJsonPrimitive().isString()) {
        throw FgOciManifestValid.indexPlatformFields(i, source);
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
      throw FgOciManifestValid.missingLayers(manifestSource);
    }
    if (!layersElement.isJsonArray()) {
      throw FgOciManifestValid.manifestFieldType("layers", manifestSource, "an array");
    }
    var layers = layersElement.getAsJsonArray();
    new FgOciExpansion(limits).checkLayerCount(layers.size());

    var layerDigests = new String[layers.size()];
    var layerSizes = new long[layers.size()];
    var layerMediaTypes = new String[layers.size()];
    long total = 0;
    for (int li = 0; li < layers.size(); li++) {
      var layerElement = layers.get(li);
      if (layerElement == null || !layerElement.isJsonObject()) {
        throw FgOciManifestValid.manifestLayerType(li + 1, manifestSource);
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
      layerMediaTypes[li] = optionalString(layerObj, "mediaType", layerContext);
      if (size >= 0) {
        total += size;
      }
    }
    return new FgManifest(configDigest, configSize, layerDigests, layerSizes, layerMediaTypes, total);
  }

  private static FgImage processManifest(JsonObject manifest, String registryUrl, String repoName,
                                         FgRegistryAuth auth, FgOciStore store, File rootfsDir,
                                         FgOciProgress progress, FgOciLimits limits,
                                         String manifestSource) {
    var layout = parseManifest(manifest, manifestSource, limits);
    var expansion = new FgOciExpansion(limits);
    var configJson = getConfigJson(registryUrl, repoName, layout.configDigest(), layout.configSize(), auth);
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
            downloadBlob(registryUrl, repoName, canonicalDigest, file, auth, progress, bytesDone, totalBytes),
          () -> {
            bytesDone[0] = bytesAtLayerStart;
            progress.onBytes(bytesDone[0], totalBytes);
          });
        var extractedFile = new File(unzippedDir, blobFile.getName());
        expansion.expandLayer(
          blobFile, extractedFile, format("layer %d [%s]", li + 1, canonicalDigest),
          layout.layerMediaTypes()[li]
        );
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
    return extract(dockerImageUri, rootfsDir, store, architecture, os, progress, limits, FgRegistryAuthPolicy.empty());
  }

  public static FgImage extract(String dockerImageUri, File rootfsDir, FgOciStore store,
                                FgOciProgress progress, FgRegistryAuthPolicy policy) {
    return extract(dockerImageUri, rootfsDir, store, dockerArch, dockerOs, progress, FgOciLimits.defaults(), policy);
  }

  public static FgImage extract(String dockerImageUri, File rootfsDir, FgOciStore store,
                                String architecture, String os,
                                FgOciProgress progress, FgOciLimits limits, FgRegistryAuthPolicy policy) {
    Objects.requireNonNull(policy, "policy");
    var ref = FgImageRef.parse(dockerImageUri);
    var registryUrl = "https://"
      + (ref.registryKey.equals(DOCKER_HUB_REGISTRY) ? DOCKER_HUB_ENDPOINT : ref.registry)
      + "/v2/";
    var auth = new FgRegistryAuth(
      policy, ref.registryKey, URI.create(registryUrl), ref.repository, client, REQUEST_TIMEOUT
    );

    var repoName = ref.repository;
    var imageTag = ref.tag;
    var manifestUrl = registryUrl + repoName + "/manifests/" + imageTag;

    log.info("Retrieving manifest: {}", manifestUrl);

    var manifest = getJsonResponse(manifestUrl, auth, mimeTypeDockerManifestV2, mimeTypeOciManifestV1, mimeTypeOciImageV1);

    if (manifest.has("manifests")) {
      var oDigest = selectIndexDigest(manifest, architecture, os, manifestUrl);
      if (oDigest != null) {
        var digestUrl = format("%s%s/manifests/%s", registryUrl, repoName, oDigest);
        var manifest0 = getJsonResponse(digestUrl, auth, mimeTypeOciManifestV1);
        return processManifest(manifest0, registryUrl, repoName, auth, store, rootfsDir, progress, limits, digestUrl)
          .withSource(ref.source);
      }
      throw FgOciManifestValid.manifestNotFound(ref.source, architecture, os);
    }
    return processManifest(manifest, registryUrl, repoName, auth, store, rootfsDir, progress, limits, manifestUrl)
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
