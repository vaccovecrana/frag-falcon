package io.vacco.ff.oci;

import java.util.Locale;
import java.util.regex.Pattern;

public final class FgImageRef {

  private static final Pattern REPO_COMPONENT = Pattern.compile(
    "[a-z0-9]+(?:(?:[._]|__|[-]+)[a-z0-9]+)*"
  );
  private static final Pattern TAG = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}");
  private static final Pattern DIGITS = Pattern.compile("[0-9]+");
  private static final Pattern IPv4 = Pattern.compile("[0-9]+(?:\\.[0-9]+){3}");

  public final String source;
  public final String registry;
  public final String registryKey;
  public final String repository;
  public final String tag;
  public final String identity;

  private FgImageRef(String source, String registry, String repository, String tag) {
    this.source = source;
    this.registry = registry;
    this.registryKey = registry.toLowerCase(Locale.ROOT);
    this.repository = repository;
    this.tag = tag;
    this.identity = this.registryKey + "/" + repository + ":" + tag;
  }

  private static IllegalArgumentException invalid(String message, String source) {
    return new IllegalArgumentException(message + ": " + source);
  }

  public static boolean isValid(String source) {
    try {
      parse(source);
      return true;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  public static String registryKey(String registryPart) {
    if (registryPart == null || registryPart.isEmpty()) {
      throw invalid("Registry host is missing", String.valueOf(registryPart));
    }
    for (int i = 0; i < registryPart.length(); i++) {
      char c = registryPart.charAt(i);
      if (Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.isISOControl(c)) {
        throw invalid("Registry host contains whitespace or control characters", registryPart);
      }
    }
    if (registryPart.contains("://")) {
      throw invalid("Registry host must not include a scheme", registryPart);
    }
    if (registryPart.indexOf('/') >= 0 || registryPart.indexOf('?') >= 0
        || registryPart.indexOf('#') >= 0 || registryPart.indexOf('\\') >= 0
        || registryPart.indexOf('@') >= 0) {
      throw invalid("Registry host contains invalid URL characters", registryPart);
    }
    validateRegistry(registryPart, registryPart);
    return registryPart.toLowerCase(Locale.ROOT);
  }

  public static FgImageRef parse(String source) {
    if (source == null || source.isEmpty()) {
      throw invalid("Image reference is missing", String.valueOf(source));
    }
    for (int i = 0; i < source.length(); i++) {
      char c = source.charAt(i);
      if (Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.isISOControl(c)) {
        throw invalid("Image reference contains whitespace or control characters", source);
      }
    }
    if (source.contains("://")) {
      throw invalid("Image reference must not include a scheme", source);
    }
    if (source.indexOf('?') >= 0 || source.indexOf('#') >= 0 || source.indexOf('\\') >= 0) {
      throw invalid("Image reference contains invalid URL characters", source);
    }
    int at = source.indexOf('@');
    if (at >= 0) {
      if (at > source.lastIndexOf('/')) {
        throw new IllegalArgumentException("Digest references are not supported: " + source);
      }
      throw invalid("Userinfo is not allowed in image reference", source);
    }

    int slash = source.indexOf('/');
    if (slash <= 0 || slash == source.length() - 1) {
      throw invalid("Image reference must include an explicit registry host and repository", source);
    }
    String registryPart = source.substring(0, slash);
    String rest = source.substring(slash + 1);
    validateRegistry(registryPart, source);

    int lastColon = rest.lastIndexOf(':');
    int lastSlash = rest.lastIndexOf('/');
    String repository;
    String tag = "latest";
    if (lastColon > lastSlash) {
      tag = rest.substring(lastColon + 1);
      if (!TAG.matcher(tag).matches()) {
        throw invalid("Image reference has an invalid tag", source);
      }
      repository = rest.substring(0, lastColon);
    } else {
      repository = rest;
    }
    validateRepository(repository, source);

    return new FgImageRef(source, registryPart, repository, tag);
  }

  private static void validateRepository(String repository, String source) {
    if (repository.isEmpty()) {
      throw invalid("Image reference must include a repository path", source);
    }
    for (String component : repository.split("/", -1)) {
      if (!REPO_COMPONENT.matcher(component).matches()) {
        throw invalid("Image reference has an invalid repository path", source);
      }
    }
  }

  private static void validateRegistry(String registryPart, String source) {
    if (registryPart.startsWith("[")) {
      int close = registryPart.indexOf(']');
      if (close < 0) {
        throw invalid("Image reference has an invalid bracketed IPv6 host", source);
      }
      String literal = registryPart.substring(1, close);
      if (!isValidIpv6(literal)) {
        throw invalid("Image reference has an invalid bracketed IPv6 host", source);
      }
      String remainder = registryPart.substring(close + 1);
      if (!remainder.isEmpty()) {
        if (!remainder.startsWith(":")) {
          throw invalid("Image reference has an invalid registry host", source);
        }
        validatePort(remainder.substring(1), source);
      }
      return;
    }
    if (registryPart.indexOf('[') >= 0 || registryPart.indexOf(']') >= 0) {
      throw invalid("Image reference has an invalid registry host", source);
    }
    int firstColon = registryPart.indexOf(':');
    int lastColon = registryPart.lastIndexOf(':');
    if (firstColon != lastColon) {
      throw invalid("Image reference has an invalid registry host or port", source);
    }
    String host = firstColon < 0 ? registryPart : registryPart.substring(0, firstColon);
    if (firstColon >= 0) {
      validatePort(registryPart.substring(firstColon + 1), source);
    }
    validateHost(host, source);
    if (!host.contains(".") && !registryPart.contains(":") && !host.equalsIgnoreCase("localhost")) {
      throw invalid("Image reference must include an explicit registry host", source);
    }
  }

  private static void validatePort(String port, String source) {
    if (port.isEmpty() || !DIGITS.matcher(port).matches() || port.length() > 5) {
      throw invalid("Image reference has an invalid registry port", source);
    }
    int value;
    try {
      value = Integer.parseInt(port);
    } catch (NumberFormatException e) {
      throw invalid("Image reference has an invalid registry port", source);
    }
    if (value < 1 || value > 65535) {
      throw invalid("Image reference has an invalid registry port", source);
    }
  }

  private static void validateHost(String host, String source) {
    if (host.isEmpty()) {
      throw invalid("Image reference has an invalid registry host", source);
    }
    if (host.matches("[0-9.]+")) {
      if (!isValidIpv4(host)) {
        throw invalid("Image reference has an invalid registry host", source);
      }
      return;
    }
    if (host.length() > 253) {
      throw invalid("Image reference has an invalid registry host", source);
    }
    for (String label : host.split("\\.", -1)) {
      if (label.isEmpty() || label.length() > 63) {
        throw invalid("Image reference has an invalid registry host", source);
      }
      if (label.charAt(0) == '-' || label.charAt(label.length() - 1) == '-') {
        throw invalid("Image reference has an invalid registry host", source);
      }
      for (int i = 0; i < label.length(); i++) {
        char c = label.charAt(i);
        boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
          || (c >= '0' && c <= '9') || c == '-';
        if (!ok) {
          throw invalid("Image reference has an invalid registry host", source);
        }
      }
    }
  }

  private static boolean isValidIpv4(String host) {
    if (!IPv4.matcher(host).matches()) {
      return false;
    }
    for (String octet : host.split("\\.")) {
      int value;
      try {
        value = Integer.parseInt(octet);
      } catch (NumberFormatException e) {
        return false;
      }
      if (value < 0 || value > 255) {
        return false;
      }
    }
    return true;
  }

  private static boolean isValidIpv6(String host) {
    if (host.isEmpty() || host.contains("%") || host.contains(":::")) {
      return false;
    }
    int dbl = host.indexOf("::");
    if (dbl >= 0 && host.indexOf("::", dbl + 2) >= 0) {
      return false;
    }
    String left = dbl >= 0 ? host.substring(0, dbl) : host;
    String right = dbl >= 0 ? host.substring(dbl + 2) : null;
    int leftCount = ipv6SideCount(left, dbl < 0);
    if (leftCount < 0) {
      return false;
    }
    int rightCount = right == null ? 0 : ipv6SideCount(right, true);
    if (rightCount < 0) {
      return false;
    }
    int total = leftCount + rightCount;
    return dbl >= 0 ? total <= 7 : total == 8;
  }

  private static int ipv6SideCount(String side, boolean allowIpv4) {
    if (side.isEmpty()) {
      return 0;
    }
    String[] parts = side.split(":", -1);
    int count = 0;
    for (int i = 0; i < parts.length; i++) {
      String part = parts[i];
      if (part.isEmpty()) {
        return -1;
      }
      if (part.indexOf('.') >= 0) {
        if (!allowIpv4 || i != parts.length - 1 || !isValidIpv4(part)) {
          return -1;
        }
        count += 2;
      } else {
        if (part.length() > 4) {
          return -1;
        }
        for (int j = 0; j < part.length(); j++) {
          char c = part.charAt(j);
          boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
          if (!ok) {
            return -1;
          }
        }
        count++;
      }
    }
    return count;
  }
}
