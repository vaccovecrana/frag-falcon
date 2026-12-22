package io.vacco.ff.oci;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Arrays;

import static java.lang.String.format;

public final class FgRegistryValid {

  public static FgDockerIo.FgHttpException unauthorized(URI current) {
    return new FgDockerIo.FgHttpException(401, format(
      "Unauthorized request for [%s]. Check token and registry permissions.", current
    ));
  }

  public static FgDockerIo.FgHttpException httpStatus(int code, URI current) {
    return new FgDockerIo.FgHttpException(code, format("Registry returned HTTP %d for [%s]", code, current));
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

  private FgRegistryValid() {
  }
}
