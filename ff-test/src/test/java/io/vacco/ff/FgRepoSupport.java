package io.vacco.ff;

import java.nio.file.Files;
import java.nio.file.Path;

final class FgRepoSupport {

  private FgRepoSupport() {
  }

  static Path root() throws Exception {
    var dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
    while (dir != null && !Files.isDirectory(dir.resolve("deploy"))) {
      dir = dir.getParent();
    }
    if (dir == null) {
      throw new IllegalStateException("expected repository root containing deploy/");
    }
    return dir;
  }

  static String read(String relative) throws Exception {
    return Files.readString(root().resolve(relative));
  }
}
