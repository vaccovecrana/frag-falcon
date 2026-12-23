package io.vacco.ff.service;

import io.vacco.ff.oci.FgImage;
import io.vacco.ff.oci.FgImageRef;
import io.vacco.ronove.util.RvValidation;

import java.io.File;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

public final class FgImageValid {

  private static final Pattern ENV_KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
  private static final Pattern EXPOSED_PORT = Pattern.compile("(\\d+)/(tcp|udp)");

  public static final String
    KEY_MISSING = "ff.image.missing",
    KEY_SOURCE_MISSING = "ff.image.source.missing",
    KEY_SOURCE_INVALID = "ff.image.source.invalid",
    KEY_ROOT_DIR_MISSING = "ff.image.rootDir.missing",
    KEY_WORKING_DIR_RELATIVE = "ff.image.workingDir.relative",
    KEY_WORKING_DIR_INVALID = "ff.image.workingDir.invalid",
    KEY_COMMAND_INVALID = "ff.image.command.invalid",
    KEY_ENV_INVALID = "ff.image.env.invalid",
    KEY_ENV_DUPLICATE = "ff.image.env.duplicate",
    KEY_EXPOSED_PORTS_INVALID = "ff.image.exposedPorts.invalid";

  public static final String
    MSG_INVALID_METADATA = "Invalid image metadata for %s: %d error(s)";

  public static List<RvValidation> validate(FgImage img) {
    var errors = FgErrors.create();
    validate(img, errors);
    return errors.list();
  }

  public static FgValidationException invalidMetadata(FgImage img, FgErrors errors) {
    var source = img == null ? "" : String.valueOf(img.source);
    return FgErrors.failure(
      String.format(MSG_INVALID_METADATA, source, errors.size()),
      errors.list()
    );
  }

  public static void requireValid(FgImage img) {
    var errors = FgErrors.create();
    validate(img, errors);
    if (!errors.isEmpty()) {
      throw invalidMetadata(img, errors);
    }
  }

  private static void validate(FgImage img, FgErrors errors) {
    if (img == null) {
      errors.add(KEY_MISSING, "image");
      return;
    }
    if (img.source == null || img.source.isBlank()) {
      errors.add(KEY_SOURCE_MISSING, "image.source");
    } else if (!FgImageRef.isValid(img.source)) {
      errors.add(KEY_SOURCE_INVALID, "image.source", img.source);
    }
    if (img.rootDir == null || img.rootDir.isBlank()) {
      errors.add(KEY_ROOT_DIR_MISSING, "image.rootDir", img.rootDir == null ? "" : img.rootDir);
    } else if (!new File(img.rootDir).isDirectory()) {
      errors.add(KEY_ROOT_DIR_MISSING, "image.rootDir", img.rootDir);
    }
    if (img.workingDir != null && !img.workingDir.isBlank()) {
      if (!FgGuestPathValid.absolute(img.workingDir)) {
        errors.add(KEY_WORKING_DIR_RELATIVE, "image.workingDir", img.workingDir);
      } else if (FgGuestPathValid.hasControl(img.workingDir) || FgGuestPathValid.hasTraversal(img.workingDir)) {
        errors.add(KEY_WORKING_DIR_INVALID, "image.workingDir", img.workingDir);
      }
    }
    validateCommand("image.entryPoint", img.entryPoint, errors);
    validateCommand("image.cmd", img.cmd, errors);
    if (img.env != null) {
      var keys = new HashSet<String>();
      for (int i = 0; i < img.env.size(); i++) {
        var e = img.env.get(i);
        var path = "image.env[" + i + "]";
        if (e == null || e.key == null || e.key.isBlank() || !ENV_KEY.matcher(e.key).matches()) {
          errors.add(KEY_ENV_INVALID, path, e == null ? null : e.key);
        } else if (!keys.add(e.key)) {
          errors.add(KEY_ENV_DUPLICATE, path, e.key);
        }
      }
    }
    if (img.exposedPorts != null) {
      for (int i = 0; i < img.exposedPorts.size(); i++) {
        var p = img.exposedPorts.get(i);
        if (!validExposedPort(p)) {
          errors.add(KEY_EXPOSED_PORTS_INVALID, "image.exposedPorts[" + i + "]", p);
        }
      }
    }
  }

  private static boolean validExposedPort(String value) {
    if (value == null) {
      return false;
    }
    var matcher = EXPOSED_PORT.matcher(value);
    if (!matcher.matches()) {
      return false;
    }
    try {
      var port = Integer.parseInt(matcher.group(1));
      return port >= 1 && port <= 65535;
    } catch (NumberFormatException e) {
      return false;
    }
  }

  private static void validateCommand(String path, String[] cmd, FgErrors errors) {
    if (cmd == null) {
      return;
    }
    for (int i = 0; i < cmd.length; i++) {
      if (cmd[i] == null || cmd[i].indexOf('\0') >= 0) {
        errors.add(KEY_COMMAND_INVALID, path + "[" + i + "]", path);
      }
    }
  }

  private FgImageValid() {
  }
}
