package io.vacco.ff.oci;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class FgRegistryChallenge {

  record FgParsed(String scheme, Map<String, String> params) {
  }

  final String realm;
  final String service;
  final String scope;

  private FgRegistryChallenge(Map<String, String> params) {
    this.realm = params.get("realm");
    this.service = params.get("service");
    this.scope = params.get("scope");
  }

  static FgRegistryChallenge findBearer(List<String> headers, URI source) {
    if (headers == null || headers.isEmpty()) {
      return null;
    }
    var parsed = new ArrayList<FgParsed>();
    boolean any = false;
    for (var header : headers) {
      if (header == null || header.isBlank()) {
        continue;
      }
      any = true;
      parseHeader(header, parsed, source);
    }
    if (!any) {
      return null;
    }
    FgParsed bearer = null;
    String firstScheme = null;
    for (var challenge : parsed) {
      if (firstScheme == null) {
        firstScheme = challenge.scheme();
      }
      if (challenge.scheme().equalsIgnoreCase("Bearer")) {
        if (bearer == null || (missingRealm(bearer) && !missingRealm(challenge))) {
          bearer = challenge;
        }
      }
    }
    if (bearer == null) {
      throw FgRegistryValid.unsupportedAuthScheme(source, firstScheme == null ? "unknown" : firstScheme);
    }
    var realm = bearer.params().get("realm");
    if (realm == null || realm.isBlank()) {
      throw FgRegistryValid.malformedAuthChallenge(source, "missing realm");
    }
    return new FgRegistryChallenge(bearer.params());
  }

  private static boolean missingRealm(FgParsed parsed) {
    var realm = parsed.params().get("realm");
    return realm == null || realm.isBlank();
  }

  URI tokenUrl(URI validatedRealm, String fallbackScope) {
    var out = new StringBuilder(validatedRealm.toString());
    var effectiveScope = scope == null || scope.isBlank() ? fallbackScope : scope;
    boolean first = validatedRealm.getRawQuery() == null;
    if (service != null && !service.isBlank()) {
      out.append(first ? '?' : '&');
      first = false;
      out.append("service=").append(encode(service));
    }
    if (effectiveScope != null && !effectiveScope.isBlank()) {
      out.append(first ? '?' : '&');
      out.append("scope=").append(encode(effectiveScope));
    }
    try {
      return URI.create(out.toString());
    } catch (IllegalArgumentException e) {
      throw FgRegistryValid.invalidRealm(validatedRealm, out.toString(), e);
    }
  }

  static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private static void parseHeader(String header, List<FgParsed> out, URI source) {
    int i = 0;
    int n = header.length();
    while (i < n) {
      i = skipOwsAndCommas(header, i);
      if (i >= n) {
        break;
      }
      int schemeStart = i;
      while (i < n && isTokenChar(header.charAt(i))) {
        i++;
      }
      if (i == schemeStart) {
        throw FgRegistryValid.malformedAuthChallenge(source, "invalid authentication scheme");
      }
      var scheme = header.substring(schemeStart, i);
      var params = new LinkedHashMap<String, String>();
      while (i < n) {
        i = skipOws(header, i);
        if (i >= n) {
          break;
        }
        if (header.charAt(i) == ',') {
          int next = skipOws(header, i + 1);
          if (looksLikeParam(header, next)) {
            i = next;
            continue;
          }
          i++;
          break;
        }
        int nameStart = i;
        while (i < n && isTokenChar(header.charAt(i))) {
          i++;
        }
        if (i == nameStart) {
          throw FgRegistryValid.malformedAuthChallenge(source, "invalid auth parameter");
        }
        var name = header.substring(nameStart, i).toLowerCase(Locale.ROOT);
        i = skipOws(header, i);
        if (i >= n || header.charAt(i) != '=') {
          throw FgRegistryValid.malformedAuthChallenge(source, "missing '=' after " + name);
        }
        i++;
        i = skipOws(header, i);
        if (i >= n) {
          throw FgRegistryValid.malformedAuthChallenge(source, "missing value for " + name);
        }
        String value;
        if (header.charAt(i) == '"') {
          var parsed = parseQuoted(header, i, source);
          value = parsed.value();
          i = parsed.next();
        } else {
          int valueStart = i;
          while (i < n && header.charAt(i) != ',' && !Character.isWhitespace(header.charAt(i))) {
            i++;
          }
          if (i == valueStart) {
            throw FgRegistryValid.malformedAuthChallenge(source, "missing value for " + name);
          }
          value = header.substring(valueStart, i);
        }
        params.put(name, value);
        i = skipOws(header, i);
        if (i < n && header.charAt(i) == ',') {
          int next = skipOws(header, i + 1);
          if (looksLikeParam(header, next)) {
            i = next;
            continue;
          }
          i++;
          break;
        }
        if (i < n) {
          throw FgRegistryValid.malformedAuthChallenge(source, "unexpected character after " + name);
        }
      }
      out.add(new FgParsed(scheme, params));
    }
  }

  private record FgQuoted(String value, int next) {
  }

  private static FgQuoted parseQuoted(String header, int start, URI source) {
    var out = new StringBuilder();
    int i = start + 1;
    while (i < header.length()) {
      char c = header.charAt(i);
      if (c == '"') {
        return new FgQuoted(out.toString(), i + 1);
      }
      if (c == '\\') {
        i++;
        if (i >= header.length()) {
          throw FgRegistryValid.malformedAuthChallenge(source, "unterminated escape in quoted string");
        }
        c = header.charAt(i);
      }
      if (Character.isISOControl(c)) {
        throw FgRegistryValid.malformedAuthChallenge(source, "control character in quoted string");
      }
      out.append(c);
      i++;
    }
    throw FgRegistryValid.malformedAuthChallenge(source, "unterminated quoted string");
  }

  private static boolean looksLikeParam(String value, int start) {
    if (start >= value.length() || !isTokenChar(value.charAt(start))) {
      return false;
    }
    int i = start;
    while (i < value.length() && isTokenChar(value.charAt(i))) {
      i++;
    }
    i = skipOws(value, i);
    return i < value.length() && value.charAt(i) == '=';
  }

  private static int skipOws(String value, int start) {
    int i = start;
    while (i < value.length() && (value.charAt(i) == ' ' || value.charAt(i) == '\t')) {
      i++;
    }
    return i;
  }

  private static int skipOwsAndCommas(String value, int start) {
    int i = start;
    while (i < value.length()) {
      char c = value.charAt(i);
      if (c == ' ' || c == '\t' || c == ',') {
        i++;
      } else {
        break;
      }
    }
    return i;
  }

  private static boolean isTokenChar(char c) {
    return c > 0x20 && c < 0x7f
      && c != '(' && c != ')' && c != '<' && c != '>' && c != '@'
      && c != ',' && c != ';' && c != ':' && c != '\\' && c != '"'
      && c != '/' && c != '[' && c != ']' && c != '?' && c != '='
      && c != '{' && c != '}';
  }
}
