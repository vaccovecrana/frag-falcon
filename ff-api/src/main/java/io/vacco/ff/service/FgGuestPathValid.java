package io.vacco.ff.service;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;

public final class FgGuestPathValid {

  public static boolean absolute(String path) {
    return path != null && !path.isBlank() && path.startsWith("/");
  }

  public static boolean hasControl(String path) {
    if (path == null) {
      return false;
    }
    for (int i = 0; i < path.length(); i++) {
      if (Character.isISOControl(path.charAt(i))) {
        return true;
      }
    }
    return false;
  }

  public static boolean hasTraversal(String path) {
    if (path == null) {
      return false;
    }
    for (var segment : path.split("/", -1)) {
      if (segment.equals("..")) {
        return true;
      }
    }
    return false;
  }

  public static boolean valid(String path) {
    return absolute(path) && !hasControl(path) && !hasTraversal(path);
  }

  public static boolean validVolumeGuest(String path) {
    if (!valid(path)) {
      return false;
    }
    try {
      return !Path.of(path).normalize().toString().equals("/");
    } catch (InvalidPathException e) {
      return false;
    }
  }

  public static String normalized(String path) {
    try {
      return Path.of(path).normalize().toString();
    } catch (InvalidPathException e) {
      return path;
    }
  }

  private FgGuestPathValid() {
  }
}
