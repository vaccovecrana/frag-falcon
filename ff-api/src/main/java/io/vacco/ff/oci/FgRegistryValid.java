package io.vacco.ff.oci;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;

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

  public static FgDockerIo.FgHttpException tokenAuthNotAllowed(URI current, String registryKey) {
    return new FgDockerIo.FgHttpException(401, format(
      "Unauthorized request for [%s]. Check token and registry permissions. "
        + "Anonymous Bearer token auth is not enabled for registry [%s]; add --token-registries=%s.",
      current, registryKey, registryKey
    ));
  }

  public static FgDockerIo.FgHttpException unauthorizedAfterToken(URI current) {
    return new FgDockerIo.FgHttpException(401, format(
      "Unauthorized request for [%s] after Bearer token authentication. Check token and registry permissions.", current
    ));
  }

  public static IllegalStateException unsupportedAuthScheme(URI source, String scheme) {
    return new IllegalStateException(format(
      "Registry [%s] requires unsupported authentication scheme [%s]; anonymous Bearer auth only",
      source, scheme
    ));
  }

  public static IllegalStateException malformedAuthChallenge(URI source, String reason) {
    return new IllegalStateException(format(
      "Malformed Bearer authentication challenge from [%s]: %s", source, reason
    ));
  }

  public static IllegalStateException invalidRealm(URI registryUri, String realm, IllegalArgumentException cause) {
    return new IllegalStateException(format(
      "Invalid Bearer token realm [%s] for registry [%s]", realm, registryUri
    ), cause);
  }

  public static IllegalStateException unsupportedRealmScheme(URI registryUri, URI realm, String scheme) {
    return new IllegalStateException(format(
      "Unsupported Bearer token realm scheme [%s] for registry [%s]", scheme, registryUri
    ));
  }

  public static IllegalStateException insecureRealm(URI registryUri, URI realm) {
    return new IllegalStateException(format(
      "Refusing HTTPS to HTTP Bearer token realm from [%s] to [%s]", registryUri, realm
    ));
  }

  public static IllegalStateException realmUserInfo(URI registryUri, URI realm) {
    return new IllegalStateException(format(
      "Bearer token realm [%s] for registry [%s] must not include userinfo", realm, registryUri
    ));
  }

  public static IllegalStateException realmFragment(URI registryUri, URI realm) {
    return new IllegalStateException(format(
      "Bearer token realm [%s] for registry [%s] must not include a fragment", realm, registryUri
    ));
  }

  public static IllegalStateException realmMissingHost(URI registryUri, URI realm) {
    return new IllegalStateException(format(
      "Bearer token realm [%s] for registry [%s] has no host", realm, registryUri
    ));
  }

  public static IllegalStateException realmHostNotAllowed(URI registryUri, URI realm, String registryKey) {
    return new IllegalStateException(format(
      "Bearer token realm host [%s] is not allowed for registry [%s] (configured as [%s])",
      realm.getHost(), registryUri, registryKey
    ));
  }

  public static FgDockerIo.FgHttpException authTokenEndpointRejected(URI tokenUrl, int status) {
    return new FgDockerIo.FgHttpException(status, format(
      "Registry token endpoint returned HTTP %d for [%s]", status, tokenUrl
    ));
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

  public static IllegalStateException authTokenRequestFailed(URI tokenUrl, IOException cause) {
    return new IllegalStateException(format("Unable to request auth token from [%s]", tokenUrl), cause);
  }

  public static IllegalStateException configLoadFailed(String configUrl, IOException cause) {
    return new IllegalStateException(format("Unable to load config content: [%s]", configUrl), cause);
  }

  private FgRegistryValid() {
  }
}
