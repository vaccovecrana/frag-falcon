package io.vacco.ff.oci;

import com.google.gson.*;
import io.vacco.ff.net.FgRoot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;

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
  private static final HttpClient client = HttpClient.newHttpClient();
  private static final int BLOB_ATTEMPTS = 4, CONFIG_ATTEMPTS = 4;
  private static final long MISSING_SIZE = -1L;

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

  public static void expand(File in, File out) {
    try {
      log.info("Expanding layer [{}]", in.getAbsolutePath());
      try (var fis = new FileInputStream(in);
           var zis = new GZIPInputStream(new BufferedInputStream(fis));
           var fos = new FileOutputStream(out);
           var bos = new BufferedOutputStream(fos)) {
        var buffer = new byte[1024];
        int len;
        while ((len = zis.read(buffer)) > 0) {
          bos.write(buffer, 0, len);
        }
      }
    } catch (IOException e) {
      throw new IllegalStateException(format("Unable to expand [%s -> %s]", in, out), e);
    }
  }

  private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);

  /**
   * GETs a registry URL (following redirects) and returns the streaming
   * response. Shared by manifest/config JSON and blob downloads.
   */
  private static HttpResponse<InputStream> registryGet(String urlString, String authToken, String accept) {
    try {
      var builder = HttpRequest.newBuilder().uri(URI.create(urlString)).GET();
      if (accept != null) {
        builder.header("Accept", accept);
      }
      if (authToken != null) {
        builder.header("Authorization", "Bearer " + authToken);
      }
      var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
      int code = response.statusCode();
      if (REDIRECTS.contains(code)) {
        var location = response.headers().firstValue("Location").orElse(null);
        response.body().close();
        if (location == null) {
          throw new IOException("Redirected but no Location header found.");
        }
        return registryGet(location, authToken, accept);
      }
      if (code < 200 || code >= 300) {
        response.body().close();
        if (code == 401) {
          throw new FgHttpException(code, "Unauthorized request. Check token.");
        }
        throw new FgHttpException(code, format("Registry returned HTTP %d for [%s]", code, urlString));
      }
      return response;
    } catch (IOException e) {
      throw new IllegalStateException(format("Unable to GET [%s]", urlString), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(format("Interrupted while GETting [%s]", urlString), e);
    }
  }

  private static JsonObject getJsonResponse(String urlString, String authToken, String... acceptHeaders) {
    var response = registryGet(urlString, authToken, join(",", acceptHeaders));
    try (var body = response.body()) {
      return JsonParser.parseString(new String(body.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
    } catch (IOException e) {
      throw new IllegalStateException(format("Unable to load JSON content: [%s]", urlString), e);
    }
  }

  private static String[] parseJsonArray(JsonArray jsonArray) {
    var array = new String[jsonArray.size()];
    for (int i = 0; i < jsonArray.size(); i++) {
      array[i] = jsonArray.get(i).getAsString();
    }
    return array;
  }

  private static long descriptorSize(JsonObject descriptor) {
    if (descriptor.has("size") && !descriptor.get("size").isJsonNull()) {
      return descriptor.get("size").getAsLong();
    }
    return MISSING_SIZE;
  }

  private static MessageDigest newDigest(String canonicalDigest) {
    try {
      return MessageDigest.getInstance(canonicalDigest.startsWith("sha256:") ? "SHA-256" : "SHA-512");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(format("Unsupported OCI digest algorithm [%s]", canonicalDigest), e);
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
          throw new IllegalStateException(
            format("%s failed after %d attempt(s): %s", label, maxAttempts, e.getMessage()), e
          );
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
        throw new IllegalStateException(format("Invalid content [%s]: %s", canonical, reason));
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
      var msg = format("Unable to download blob [%s, %s, %s, %s]", registryUrl, repository, blobDigest, outputFile);
      throw new IllegalStateException(msg, e);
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
          throw new IllegalStateException(format("Invalid downloaded OCI blob [%s]: %s", blobFile, reason));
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

  private static String requestAuthToken(String registryTld, String... args) {
    var baseUrl = format("https://%s/token?%s", registryTld, join("&", args));
    var response = registryGet(baseUrl, null, null);
    try (var body = response.body()) {
      var jsonResponse = JsonParser.parseString(new String(body.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
      return jsonResponse.get("token").getAsString();
    } catch (IOException e) {
      throw new IllegalStateException(format("Unable to request auth token: [%s, %s]", registryTld, Arrays.toString(args)), e);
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
        return body.readAllBytes();
      } catch (IOException e) {
        throw new IllegalStateException(format("Unable to load config content: [%s]", configUrl), e);
      }
    });
    return JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
  }

  private static FgImage processManifest(JsonObject manifest, String registryUrl, String repoName,
                                         String authToken, FgOciStore store, File rootfsDir,
                                         FgOciProgress progress) {
    var configObj = manifest.getAsJsonObject("config");
    var configDigest = configObj.get("digest").getAsString();
    var configSize = descriptorSize(configObj);
    var configJson = getConfigJson(registryUrl, repoName, configDigest, configSize, authToken);

    String[] entryPoint = null;
    var entryPointJson = configJson.getAsJsonObject("config").get("Entrypoint");
    if (entryPointJson != null && !(entryPointJson instanceof JsonNull)) {
      entryPoint = parseJsonArray(configJson.getAsJsonObject("config").getAsJsonArray("Entrypoint"));
    }

    String workingDir = null;
    var workingDirJson = configJson.getAsJsonObject("config").get("WorkingDir");
    if (workingDirJson != null && !(workingDirJson instanceof JsonNull)) {
      var wd = workingDirJson.getAsString();
      workingDir = wd == null || wd.isBlank() ? null : wd;
    }

    String[] cmd = null;
    var cmdJson = configJson.getAsJsonObject("config").get("Cmd");
    if (cmdJson != null && !(cmdJson instanceof JsonNull)) {
      cmd = parseJsonArray(configJson.getAsJsonObject("config").getAsJsonArray("Cmd"));
    }

    var env = new ArrayList<FgEnvVar>();
    if (configJson.getAsJsonObject("config").has("Env")) {
      var envArr = parseJsonArray(configJson.getAsJsonObject("config").getAsJsonArray("Env"));
      for (var e : envArr) {
        var entry = e.split("=", 2);
        env.add(FgEnvVar.of(entry[0], entry.length == 2 ? entry[1] : null));
      }
    }

    var layers = manifest.has("layers")
      ? manifest.getAsJsonArray("layers")
      : manifest.getAsJsonArray("fsLayers");

    var exposedPorts = new ArrayList<String>();
    var exposedJson = configJson.getAsJsonObject("config").get("ExposedPorts");
    if (exposedJson != null && exposedJson.isJsonObject()) {
      exposedPorts.addAll(exposedJson.getAsJsonObject().keySet());
    }

    long total = 0;
    for (var layer : layers) {
      var layerObj = layer.getAsJsonObject();
      var size = descriptorSize(layerObj);
      if (size >= 0) {
        total += size;
      }
    }
    final long totalBytes = total;
    long[] bytesDone = {0};
    progress.onLayers(0, layers.size());
    progress.onBytes(0, totalBytes);

    var unzippedDir = store.newTmpDir("unzipped");
    delete(rootfsDir, e -> log.warn("Unable to clear rootfs directory [{}]", rootfsDir, e));
    mkDirs(rootfsDir);

    try {
      for (int li = 0; li < layers.size(); li++) {
        var layerObj = layers.get(li).getAsJsonObject();
        var blobSum = layerObj.has("digest")
          ? layerObj.get("digest").getAsString()
          : layerObj.get("blobSum").getAsString();
        var expectedSize = descriptorSize(layerObj);
        var canonicalDigest = FgOciStore.validateDigest(blobSum);
        var bytesAtLayerStart = bytesDone[0];

        var blobFile = ensureBlob(store, canonicalDigest, expectedSize, file ->
            downloadBlob(registryUrl, repoName, canonicalDigest, file, authToken, progress, bytesDone, totalBytes),
          () -> {
            bytesDone[0] = bytesAtLayerStart;
            progress.onBytes(bytesDone[0], totalBytes);
          });
        var extractedFile = new File(unzippedDir, blobFile.getName());
        expand(blobFile, extractedFile);
        FgRoot.extractTar(rootfsDir, extractedFile);
        progress.onLayers(li + 1, layers.size());
      }
    } finally {
      delete(unzippedDir, e -> log.warn("Unable to delete unzipped directory [{}]", unzippedDir, e));
    }

    return FgImage.of(rootfsDir.getAbsolutePath(), entryPoint, cmd, env, workingDir)
      .withExposedPorts(exposedPorts);
  }

  /**
   * Pulls and extracts an OCI image into {@code rootfsDir}.
   *
   * @param dockerImageUri image reference, e.g. {@code alpine:latest} or {@code ghcr.io/org/img:tag}
   * @param rootfsDir      destination directory for the extracted root filesystem
   * @param store          persistent blob cache
   */
  public static FgImage extract(String dockerImageUri, File rootfsDir, FgOciStore store,
                                String architecture, String os,
                                FgOciProgress progress) {
    if (!dockerImageUri.contains("/")) {
      dockerImageUri = dockerTld + "/library/" + dockerImageUri;
    }
    var uriParts = dockerImageUri.split("/", 2);
    var registryUrl = "https://" + (uriParts[0].equals(dockerTld) ? "registry-1.docker.io" : uriParts[0]) + "/v2/";

    var repository = uriParts[1];
    if (uriParts[0].equals(dockerTld) && !uriParts[1].contains("/")) {
      repository = "library/" + uriParts[1];
    }

    var repoParts = repository.split(":");
    var repoName = repoParts[0];
    var imageTag = repoParts.length > 1 ? repoParts[1] : "latest";
    var manifestUrl = registryUrl + repoName + "/manifests/" + imageTag;

    String authToken = null;
    if (registryUrl.contains(dockerTld)) {
      authToken = requestAuthToken(
        dockerAuthTld,
        format("service=%s", dockerService),
        format("scope=repository:%s:pull", repoName)
      );
    } else if (registryUrl.contains(githubTld)) {
      authToken = requestAuthToken(
        githubTld,
        format("scope=repository:%s:pull", repoName)
      );
    }

    log.info("Retrieving manifest: {}", manifestUrl);

    var manifest = getJsonResponse(manifestUrl, authToken, mimeTypeDockerManifestV2, mimeTypeOciManifestV1, mimeTypeOciImageV1);

    if (manifest.has("manifests")) {
      var oDigest = manifest.getAsJsonArray("manifests")
        .asList().stream()
        .map(JsonElement::getAsJsonObject)
        .filter(obj -> {
          var platform = obj.getAsJsonObject("platform");
          var arch = platform.getAsJsonPrimitive("architecture").getAsString();
          var osp = platform.getAsJsonPrimitive("os").getAsString();
          return arch.equals(architecture) && osp.equals(os);
        })
        .map(obj -> obj.getAsJsonPrimitive("digest").getAsString())
        .findFirst();
      if (oDigest.isPresent()) {
        var digestUrl = format("%s%s/manifests/%s", registryUrl, repoName, oDigest.get());
        var manifest0 = getJsonResponse(digestUrl, authToken, mimeTypeOciManifestV1);
        return processManifest(manifest0, registryUrl, repoName, authToken, store, rootfsDir, progress)
          .withSource(dockerImageUri);
      }
      throw new IllegalStateException(format(
        "Unable to find OCI V1 manifest for %s, %s, %s",
        dockerImageUri, architecture, os
      ));
    }
    return processManifest(manifest, registryUrl, repoName, authToken, store, rootfsDir, progress)
      .withSource(dockerImageUri);
  }

  public static FgImage extract(String dockerImageUri, File rootfsDir, FgOciStore store) {
    return extract(dockerImageUri, rootfsDir, store, dockerArch, dockerOs, FgOciProgress.NOOP);
  }

  public static FgImage extract(String dockerImageUri, File rootfsDir, FgOciStore store,
                                FgOciProgress progress) {
    return extract(dockerImageUri, rootfsDir, store, dockerArch, dockerOs, progress);
  }
}
