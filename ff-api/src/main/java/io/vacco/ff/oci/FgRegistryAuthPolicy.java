package io.vacco.ff.oci;

import java.net.URI;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

public final class FgRegistryAuthPolicy {

  private final Set<String> registries;

  private FgRegistryAuthPolicy(Set<String> registries) {
    this.registries = Collections.unmodifiableSet(registries);
  }

  public static FgRegistryAuthPolicy empty() {
    return new FgRegistryAuthPolicy(Set.of());
  }

  public static FgRegistryAuthPolicy of(Collection<String> entries) {
    var normalized = new LinkedHashSet<String>();
    if (entries != null) {
      for (var entry : entries) {
        normalized.add(FgImageRef.registryKey(entry));
      }
    }
    return new FgRegistryAuthPolicy(normalized);
  }

  public Set<String> registries() {
    return registries;
  }

  public boolean allows(String registryKey) {
    return registryKey != null && registries.contains(registryKey.toLowerCase(Locale.ROOT));
  }

  URI validateRealm(URI realm, URI registryUri, String registryKey) {
    if (realm == null) {
      throw FgRegistryValid.invalidRealm(registryUri, "null", new IllegalArgumentException("null realm"));
    }
    var scheme = realm.getScheme();
    if (scheme == null || scheme.isBlank()) {
      throw FgRegistryValid.invalidRealm(registryUri, realm.toString(), new IllegalArgumentException("missing scheme"));
    }
    if (!scheme.equalsIgnoreCase("https") && !scheme.equalsIgnoreCase("http")) {
      throw FgRegistryValid.unsupportedRealmScheme(registryUri, realm, scheme);
    }
    if (scheme.equalsIgnoreCase("http")
        && registryUri != null && "https".equalsIgnoreCase(registryUri.getScheme())) {
      throw FgRegistryValid.insecureRealm(registryUri, realm);
    }
    if (realm.getRawUserInfo() != null || realm.getUserInfo() != null) {
      throw FgRegistryValid.realmUserInfo(registryUri, realm);
    }
    if (realm.getFragment() != null) {
      throw FgRegistryValid.realmFragment(registryUri, realm);
    }
    var host = realm.getHost();
    if (host == null || host.isBlank()) {
      throw FgRegistryValid.realmMissingHost(registryUri, realm);
    }
    var expectedHost = hostOfRegistryKey(registryKey);
    if (!hostMatches(host, expectedHost)) {
      throw FgRegistryValid.realmHostNotAllowed(registryUri, realm, registryKey);
    }
    return realm;
  }

  static String hostOfRegistryKey(String registryKey) {
    var key = registryKey.toLowerCase(Locale.ROOT);
    if (key.startsWith("[")) {
      int close = key.indexOf(']');
      return close > 1 ? key.substring(1, close) : key;
    }
    int colon = key.indexOf(':');
    return colon >= 0 ? key.substring(0, colon) : key;
  }

  static boolean hostMatches(String host, String expectedHost) {
    var candidate = normalizeHost(host);
    var base = normalizeHost(expectedHost);
    if (candidate.equals(base)) {
      return true;
    }
    if (candidate.indexOf(':') >= 0 || base.indexOf(':') >= 0) {
      return false;
    }
    return candidate.endsWith("." + base);
  }

  private static String normalizeHost(String host) {
    var value = host.toLowerCase(Locale.ROOT);
    if (value.startsWith("[") && value.endsWith("]")) {
      value = value.substring(1, value.length() - 1);
    }
    if (value.endsWith(".")) {
      value = value.substring(0, value.length() - 1);
    }
    return value;
  }
}
