package io.vacco.ff.util;

import com.google.gson.Gson;

import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.function.Consumer;

import static java.lang.String.format;

public final class FgIo {

  private FgIo() {
  }

  public static void mkDirs(File f) {
    if (!f.isDirectory() && !f.mkdirs() && !f.isDirectory()) {
      throw new IllegalStateException(format("Unable to create directories: [%s]", f));
    }
  }

  public static void delete(File f) {
    delete(f, e -> {
      throw new IllegalStateException(format("Unable to delete [%s]", f), e);
    });
  }

  public static void delete(File f, Consumer<Exception> onError) {
    var path = f.toPath();
    if (!f.exists() && !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    try {
      Files.walkFileTree(path, new SimpleFileVisitor<>() {
        @Override
        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
          Files.deleteIfExists(file);
          return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
          throw exc;
        }

        @Override
        public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
          if (exc != null) {
            throw exc;
          }
          Files.deleteIfExists(dir);
          return FileVisitResult.CONTINUE;
        }
      });
    } catch (IOException e) {
      onError.accept(e);
    }
  }

  public static <T> T fromJson(File in, Class<T> clazz, Gson g) {
    try (var fr = new FileReader(in, StandardCharsets.UTF_8)) {
      return g.fromJson(fr, clazz);
    } catch (IOException e) {
      throw new IllegalStateException(format("Unable to read JSON data from [%s]", in), e);
    }
  }

  public static void toJson(Object obj, File out, Gson g) {
    try (var fw = new FileWriter(out, StandardCharsets.UTF_8)) {
      g.toJson(obj, fw);
    } catch (IOException e) {
      throw new IllegalStateException(format("Unable to write JSON data to [%s]", out), e);
    }
  }

  public static URL url(String url) {
    try {
      return new URI(url).toURL();
    } catch (URISyntaxException | MalformedURLException e) {
      throw new IllegalStateException(format("Invalid URL: [%s]", url), e);
    }
  }

  public static String readFile(File in) {
    try {
      return Files.readString(in.toPath(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException(format("Unable to read file [%s]", in), e);
    }
  }

  public static void truncateFile(File in) {
    try {
      if (in.exists()) {
        Files.newOutputStream(in.toPath()).close();
      }
    } catch (IOException e) {
      throw new IllegalStateException(format("Unable to truncate file [%s]", in), e);
    }
  }

  public static String hostName() {
    try {
      return InetAddress.getLocalHost().getHostName();
    } catch (UnknownHostException e) {
      return "localhost";
    }
  }
}
