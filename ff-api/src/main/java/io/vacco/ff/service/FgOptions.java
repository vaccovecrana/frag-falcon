package io.vacco.ff.service;

import io.vacco.ff.oci.FgImageRef;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;

public class FgOptions {

  public enum LogLevel {error, warning, info, debug, trace}

  public enum LogFormat {text, json}

  public static File vmDir;
  public static File ociDir;
  public static String host = "127.0.0.1";
  public static int port = 7070;
  public static LogFormat logFormat = LogFormat.text;
  public static LogLevel logLevel = LogLevel.info;
  public static List<String> tokenRegistries = List.of();

  public static String usage() {
    return String.join("\n",
      "frag-falcon - libkrun microVM hypervisor",
      "",
      "  --vm-dir=PATH            VM storage directory (required)",
      "  --oci-dir=PATH           OCI blob cache directory (required)",
      "  --api-host=HOST          API bind address (default 127.0.0.1)",
      "  --api-port=PORT          API port (default 7070)",
      "  --log-format=FORMAT      text|json (default text)",
      "  --log-level=LEVEL        error|warning|info|debug|trace (default info)",
      "  --token-registries=LIST  registries allowed to request anonymous Bearer tokens",
      "                           (comma-separated, repeatable; default none)"
    );
  }

  public static void setFrom(String[] args) {
    var m = new HashMap<String, String>();
    var registries = new LinkedHashSet<String>();
    for (var a : args) {
      if (!a.startsWith("--")) {
        continue;
      }
      var kv = a.substring(2).split("=", 2);
      if (kv.length == 2) {
        if (kv[0].equals("token-registries")) {
          addTokenRegistries(registries, kv[1]);
        } else {
          m.put(kv[0], kv[1]);
        }
      }
    }
    var vmDirPath = m.get("vm-dir");
    if (vmDirPath == null) {
      throw new IllegalArgumentException("--vm-dir is required");
    }
    var ociDirPath = m.get("oci-dir");
    if (ociDirPath == null) {
      throw new IllegalArgumentException("--oci-dir is required");
    }
    vmDir = new File(vmDirPath);
    ociDir = new File(ociDirPath);
    host = m.getOrDefault("api-host", host);
    port = Integer.parseInt(m.getOrDefault("api-port", Integer.toString(port)));
    if (m.containsKey("log-format")) {
      logFormat = LogFormat.valueOf(m.get("log-format"));
    }
    if (m.containsKey("log-level")) {
      logLevel = LogLevel.valueOf(m.get("log-level"));
    }
    tokenRegistries = List.copyOf(registries);
  }

  private static void addTokenRegistries(LinkedHashSet<String> registries, String value) {
    if (value.isBlank()) {
      return;
    }
    var entries = new ArrayList<String>();
    for (var part : value.split(",", -1)) {
      var trimmed = part.trim();
      if (trimmed.isEmpty()) {
        throw new IllegalArgumentException("--token-registries contains an empty registry");
      }
      entries.add(FgImageRef.registryKey(trimmed));
    }
    registries.addAll(entries);
  }
}
