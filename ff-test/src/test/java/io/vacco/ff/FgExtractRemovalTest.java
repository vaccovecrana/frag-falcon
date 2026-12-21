package io.vacco.ff;

import io.vacco.ff.net.FgRoot;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;

import static io.vacco.ff.FgTarTestSupport.*;
import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

/**
 * Security: OCI whiteout/opaque removal must not silently stop early, ignore
 * unlink/open failures, or recurse without a depth bound.
 */
@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgExtractRemovalTest {

  static {
    it("removes more than 4096 entries in an opaque directory", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "opaque-many-entries.tar");
      var entries = new Object[4102];
      entries[0] = dir("d");
      for (int i = 0; i < 4100; i++) {
        entries[i + 1] = file("d/f" + i, "");
      }
      entries[4101] = new NamedRaw("d/.wh..wh..opq", '0', new byte[0]);
      writeTar(tar, entries);
      FgRoot.extractTar(root, tar);
      var d = new File(root, "d");
      assertTrue(d.isDirectory());
      assertEquals("opaque whiteout must remove every child", 0, d.list().length);
    });

    it("fails when an opaque whiteout parent is not a directory", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "opaque-bad-parent.tar");
      writeTar(tar, file("f", "x"), new NamedRaw("f/sub/.wh..wh..opq", '0', new byte[0]));
      assertExtractFails(root, tar);
    });

    it("fails when a whiteout target parent is not a directory", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "whiteout-bad-parent.tar");
      writeTar(tar, file("f", "x"), new NamedRaw("f/sub/.wh.victim", '0', new byte[0]));
      assertExtractFails(root, tar);
    });

    it("treats a whiteout of a missing path as a no-op", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "whiteout-missing.tar");
      writeTar(tar, new NamedRaw(".wh.missing", '0', new byte[0]), file("ok", "v"));
      FgRoot.extractTar(root, tar);
      assertEquals("v", java.nio.file.Files.readString(new File(root, "ok").toPath()));
    });

    it("removes a non-empty directory named by a whiteout", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "whiteout-dir.tar");
      writeTar(tar,
        file("d/a", "1"),
        file("d/b/c", "2"),
        new NamedRaw(".wh.d", '0', new byte[0]),
        file("ok", "v"));
      FgRoot.extractTar(root, tar);
      assertFalse(new File(root, "d").exists());
      assertEquals("v", java.nio.file.Files.readString(new File(root, "ok").toPath()));
    });

    it("fails when a whiteout parent is a symlink", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "whiteout-symlink-parent.tar");
      writeTar(tar,
        symlink("link", "/tmp"),
        new NamedRaw("link/.wh.victim", '0', new byte[0]));
      assertExtractFails(root, tar);
    });

    it("removes a symlink whiteout target without following it", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "whiteout-symlink-target.tar");
      writeTar(tar,
        dir("d"),
        symlink("d/victim", "/etc/passwd"),
        new NamedRaw("d/.wh.victim", '0', new byte[0]),
        file("ok", "v"));
      FgRoot.extractTar(root, tar);
      assertFalse(java.nio.file.Files.exists(new File(root, "d/victim").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS));
      assertEquals("v", java.nio.file.Files.readString(new File(root, "ok").toPath()));
    });

    it("fails when whiteout removal exceeds the recursive removal depth", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "whiteout-too-deep.tar");
      var entries = new java.util.ArrayList<Object>();
      var path = new StringBuilder();
      for (int i = 0; i < 270; i++) {
        if (i > 0) {
          path.append('/');
        }
        path.append("d").append(i);
        entries.add(gnuLong('L', path.toString()));
        entries.add(dir(path.toString()));
      }
      entries.add(new NamedRaw(".wh.d0", '0', new byte[0]));
      writeTar(tar, entries.toArray());
      assertExtractFails(-36, root, tar);
    });

    it("fails when a whiteout target leaf exceeds NAME_MAX", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "whiteout-leaf-too-long.tar");
      var target = "a".repeat(300);
      writeTar(tar,
        gnuLong('L', ".wh." + target),
        new NamedRaw("placeholder", '0', new byte[0]));
      assertExtractFails(-36, root, tar);
    });

    it("bounds recursive removal depth", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "opaque-too-deep.tar");
      var entries = new Object[602];
      var path = new StringBuilder();
      for (int i = 0; i < 300; i++) {
        if (i > 0) {
          path.append('/');
        }
        path.append('d');
        entries[i * 2] = gnuLong('L', path.toString());
        entries[i * 2 + 1] = dir(path.toString());
      }
      entries[600] = new NamedRaw(".wh..wh..opq", '0', new byte[0]);
      entries[601] = file("ok", "v");
      writeTar(tar, entries);
      assertExtractFails(root, tar);
    });
  }
}
