package io.vacco.ff.oci;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

final class FgRegistryAuth {

  private static final Logger log = LoggerFactory.getLogger(FgRegistryAuth.class);

  record FgTokenKey(String registryKey, String repository, String service, String scope) {
  }

  private final FgRegistryAuthPolicy policy;
  private final String registryKey;
  private final URI registryUri;
  private final String repository;
  private final HttpClient client;
  private final Duration requestTimeout;
  private final ConcurrentHashMap<FgTokenKey, String> tokens = new ConcurrentHashMap<>();
  private volatile String repositoryToken;

  FgRegistryAuth(FgRegistryAuthPolicy policy, String registryKey, URI registryUri,
                 String repository, HttpClient client, Duration requestTimeout) {
    this.policy = policy;
    this.registryKey = registryKey;
    this.registryUri = registryUri;
    this.repository = repository;
    this.client = client;
    this.requestTimeout = requestTimeout;
  }

  boolean allowsRegistry() {
    return policy.allows(registryKey);
  }

  String registryKey() {
    return registryKey;
  }

  String initialToken() {
    return repositoryToken;
  }

  URI validateRealm(URI realm) {
    return policy.validateRealm(realm, registryUri, registryKey);
  }

  String tokenFor(FgRegistryChallenge challenge, boolean forceRefresh) {
    URI realm;
    try {
      realm = URI.create(challenge.realm);
    } catch (IllegalArgumentException e) {
      throw FgRegistryValid.invalidRealm(registryUri, challenge.realm, e);
    }
    var validatedRealm = validateRealm(realm);
    var fallbackScope = "repository:" + repository + ":pull";
    var tokenUrl = challenge.tokenUrl(validatedRealm, fallbackScope);
    validateRealm(tokenUrl);
    var key = new FgTokenKey(registryKey, repository, challenge.service, challenge.scope);
    if (!forceRefresh) {
      var cached = tokens.get(key);
      if (cached != null) {
        repositoryToken = cached;
        return cached;
      }
    }
    var token = requestToken(tokenUrl);
    tokens.put(key, token);
    repositoryToken = token;
    return token;
  }

  private String requestToken(URI tokenUrl) {
    var realm = validateRealm(tokenUrl);
    log.info("Requesting anonymous Bearer token from [{}://{}{}] for registry [{}]",
      realm.getScheme(), realm.getAuthority(), realm.getPath(), registryKey);
    HttpResponse<java.io.InputStream> response;
    try {
      response = FgDockerIo.registryGet(
        tokenUrl.toString(), null, "application/json", client, requestTimeout, this::validateRealm
      );
    } catch (FgDockerIo.FgHttpException e) {
      throw FgRegistryValid.authTokenEndpointRejected(tokenUrl, e.status);
    }
    try (var body = response.body()) {
      var text = new String(
        FgDockerIo.readBody(body, FgDockerIo.MAX_JSON_BYTES, tokenUrl.toString()),
        StandardCharsets.UTF_8
      );
      return parseAuthToken(text, tokenUrl.toString());
    } catch (IOException e) {
      throw FgRegistryValid.authTokenRequestFailed(tokenUrl, e);
    }
  }

  static String parseAuthToken(String text, String source) {
    var jsonResponse = FgDockerIo.parseJsonObject(text, source);
    for (var field : new String[]{"token", "access_token"}) {
      var token = jsonResponse.get(field);
      if (token != null && !token.isJsonNull() && token.isJsonPrimitive()
          && token.getAsJsonPrimitive().isString() && !token.getAsString().isBlank()) {
        return token.getAsString();
      }
    }
    throw FgRegistryValid.authTokenMissing(source);
  }
}
