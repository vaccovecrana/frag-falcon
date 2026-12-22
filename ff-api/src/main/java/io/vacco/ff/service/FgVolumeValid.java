package io.vacco.ff.service;

import io.vacco.ff.schema.FgVolume;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

public final class FgVolumeValid {

  public static final String
    KEY_MISSING = "ff.volume.missing",
    KEY_HOST_MISSING = "ff.volume.host.missing",
    KEY_HOST_INVALID = "ff.volume.host.invalid",
    KEY_HOST_NOT_DIRECTORY = "ff.volume.host.notDirectory",
    KEY_GUEST_ABSOLUTE = "ff.volume.guest.absolute",
    KEY_GUEST_INVALID = "ff.volume.guest.invalid",
    KEY_GUEST_ROOT = "ff.volume.guest.root";

  public static final String
    MSG_INVALID_SPEC = "Invalid volume spec (expected HOST:GUEST[:ro]): %s";

  private record FgVolumeSpec(String host, String guest, String mode) {
  }

  private static FgVolumeSpec splitSpec(String spec) {
    if (spec == null) {
      return null;
    }
    var parts = spec.split(":", -1);
    if (parts.length < 2 || parts.length > 3) {
      return null;
    }
    return new FgVolumeSpec(parts[0], parts[1], parts.length == 3 ? parts[2] : null);
  }

  public static IllegalArgumentException invalidSpec(String spec) {
    return new IllegalArgumentException(String.format(MSG_INVALID_SPEC, String.valueOf(spec)));
  }

  public static FgVolume parse(String spec) {
    var parsed = splitSpec(spec);
    if (parsed == null || (parsed.mode != null && !parsed.mode.equals("ro"))) {
      throw invalidSpec(spec);
    }
    return FgVolume.of(parsed.host, parsed.guest, "ro".equals(parsed.mode));
  }

  public static String guestOf(String spec) {
    var parsed = splitSpec(spec);
    return parsed == null ? null : parsed.guest;
  }

  public static void validate(FgVolume v, String path, FgErrors errors) {
    if (v == null) {
      errors.add(KEY_MISSING, path);
      return;
    }
    validateHost(v.hostPath, path + ".hostPath", errors, KEY_HOST_MISSING, KEY_HOST_INVALID, KEY_HOST_NOT_DIRECTORY);
    validateGuest(v.guestPath, path + ".guestPath", errors, KEY_GUEST_ABSOLUTE, KEY_GUEST_INVALID, KEY_GUEST_ROOT);
  }

  public static void validateSpec(String spec, String path, FgErrors errors) {
    var parsed = splitSpec(spec);
    if (parsed == null) {
      errors.add(FgServiceValid.KEY_VOLUMES_INVALID, path, String.valueOf(spec));
      return;
    }
    validateHost(
      parsed.host, path, errors,
      FgServiceValid.KEY_VOLUMES_HOST_MISSING,
      FgServiceValid.KEY_VOLUMES_HOST_INVALID,
      FgServiceValid.KEY_VOLUMES_HOST_NOT_DIRECTORY
    );
    validateGuest(
      parsed.guest, path, errors,
      FgServiceValid.KEY_VOLUMES_GUEST_ABSOLUTE,
      FgServiceValid.KEY_VOLUMES_GUEST_INVALID,
      FgServiceValid.KEY_VOLUMES_GUEST_ROOT
    );
    if (parsed.mode != null && !parsed.mode.equals("ro")) {
      errors.add(FgServiceValid.KEY_VOLUMES_MODE, path, parsed.mode);
    }
  }

  public static boolean validGuest(String guest) {
    return FgGuestPathValid.validVolumeGuest(guest);
  }

  private static void validateHost(
    String host, String name, FgErrors errors,
    String missingKey, String invalidKey, String notDirectoryKey
  ) {
    if (host == null || host.isBlank()) {
      errors.add(missingKey, name, host == null ? "" : host);
      return;
    }
    if (!host.startsWith("/") || FgGuestPathValid.hasControl(host)) {
      errors.add(invalidKey, name, host);
      return;
    }
    Path hostPath;
    try {
      hostPath = Path.of(host);
    } catch (InvalidPathException e) {
      errors.add(invalidKey, name, host);
      return;
    }
    if (!Files.exists(hostPath)) {
      errors.add(missingKey, name, host);
    } else if (!Files.isDirectory(hostPath)) {
      errors.add(notDirectoryKey, name, host);
    }
  }

  private static void validateGuest(
    String guest, String name, FgErrors errors,
    String absoluteKey, String invalidKey, String rootKey
  ) {
    if (!FgGuestPathValid.absolute(guest)) {
      errors.add(absoluteKey, name, guest);
      return;
    }
    if (FgGuestPathValid.hasControl(guest) || FgGuestPathValid.hasTraversal(guest)) {
      errors.add(invalidKey, name, guest);
      return;
    }
    if (!FgGuestPathValid.validVolumeGuest(guest)) {
      errors.add(rootKey, name, guest);
    }
  }

  private FgVolumeValid() {
  }
}
