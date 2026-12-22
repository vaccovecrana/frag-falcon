package io.vacco.ff;

import io.vacco.ff.net.FgRoot;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.PosixFilePermission;

import static io.vacco.ff.FgTarTestSupport.*;
import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgExtractOwnershipTest {

  private static long attr(File f, String name) throws Exception {
    return ((Number) Files.getAttribute(f.toPath(), name, LinkOption.NOFOLLOW_LINKS)).longValue();
  }

  static {
    it("preserves declared ownership for root and remaps to the extractor when unprivileged", () -> {
      var root = freshRoot();
      long selfUid = attr(root, "unix:uid");
      long selfGid = attr(root, "unix:gid");
      var tar = new File(FgTest.WORK, "ownership.tar");
      writeTar(tar,
        owner(file("etc/app.conf", "config", 0644), 1234, 5678),
        owner(dir("etc"), 1235, 5679),
        owner(symlink("link", "/target"), 1234, 5678),
        owner(file("root-owned", "zero", 0644), 0, 0));
      FgRoot.extractTar(root, tar);

      var conf = new File(root, "etc/app.conf");
      var etc = new File(root, "etc");
      var link = new File(root, "link");
      var zero = new File(root, "root-owned");
      assertEquals("config", Files.readString(conf.toPath()));
      assertEquals("/target", Files.readSymbolicLink(link.toPath()).toString());

      if (selfUid == 0) {
        assertEquals(1234, attr(conf, "unix:uid"));
        assertEquals(5678, attr(conf, "unix:gid"));
        assertEquals(1235, attr(etc, "unix:uid"));
        assertEquals(5679, attr(etc, "unix:gid"));
        assertEquals(1234, attr(link, "unix:uid"));
        assertEquals(5678, attr(link, "unix:gid"));
        assertEquals(0, attr(zero, "unix:uid"));
        assertEquals(0, attr(zero, "unix:gid"));
      } else {
        assertEquals(selfUid, attr(conf, "unix:uid"));
        assertEquals(selfGid, attr(conf, "unix:gid"));
        assertEquals(selfUid, attr(etc, "unix:uid"));
        assertEquals(selfGid, attr(etc, "unix:gid"));
        assertEquals(selfUid, attr(link, "unix:uid"));
        assertEquals(selfGid, attr(link, "unix:gid"));
        assertEquals(selfUid, attr(zero, "unix:uid"));
        assertEquals(selfGid, attr(zero, "unix:gid"));
      }
    });

    it("fails when a directory entry collides with an existing file or symlink", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "dir-over-file.tar");
      writeTar(tar, file("x", "file"), dir("x"));
      assertExtractFails(-20, root, tar);
      assertTrue("original file must remain untouched", new File(root, "x").isFile());

      var symRoot = freshRoot();
      var symTar = new File(FgTest.WORK, "dir-over-symlink.tar");
      writeTar(symTar, symlink("s", "/target"), dir("s"));
      assertExtractFails(-20, symRoot, symTar);
      assertTrue(Files.isSymbolicLink(new File(symRoot, "s").toPath()));
    });

    it("fails when a file, symlink or hardlink entry collides with an existing directory", () -> {
      var rootA = freshRoot();
      var tarA = new File(FgTest.WORK, "file-over-dir.tar");
      writeTar(tarA, dir("d"), file("d", "nope"));
      assertExtractFails(-21, rootA, tarA);
      assertTrue(new File(rootA, "d").isDirectory());

      var rootB = freshRoot();
      var tarB = new File(FgTest.WORK, "symlink-over-dir.tar");
      writeTar(tarB, dir("d"), symlink("d", "/target"));
      assertExtractFails(-21, rootB, tarB);
      assertTrue(new File(rootB, "d").isDirectory());

      var rootC = freshRoot();
      var tarC = new File(FgTest.WORK, "hardlink-over-dir.tar");
      writeTar(tarC, file("src", "x"), dir("d"), hardlink("d", "src"));
      assertExtractFails(-21, rootC, tarC);
      assertTrue(new File(rootC, "d").isDirectory());
    });

    it("fails when a parent path component is a file instead of a directory", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "parent-file.tar");
      writeTar(tar, file("p", "file"), file("p/child", "nope"));
      assertExtractFails(-20, root, tar);
      assertTrue(new File(root, "p").isFile());
    });

    it("accepts repeated directory entries and applies the final mode", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "repeated-dir.tar");
      writeTar(tar, dir("d", 0500), dir("d", 0755));
      FgRoot.extractTar(root, tar);
      var perms = Files.getPosixFilePermissions(new File(root, "d").toPath());
      assertTrue(perms.contains(PosixFilePermission.OWNER_READ));
      assertTrue(perms.contains(PosixFilePermission.OWNER_WRITE));
      assertTrue(perms.contains(PosixFilePermission.OWNER_EXECUTE));
    });

    it("replaces files and symlinks without following symlink targets", () -> {
      var root = freshRoot();
      var victim = new File(root.getParentFile(), "ff-collision-victim-" + System.nanoTime());
      var tar = new File(FgTest.WORK, "replace-symlink.tar");
      writeTar(tar,
        symlink("x", victim.getAbsolutePath()),
        file("x", "new-content"),
        file("y", "old-content"),
        symlink("y", "/bin/busybox"));
      FgRoot.extractTar(root, tar);

      var x = new File(root, "x");
      assertFalse("file entry must replace symlink", Files.isSymbolicLink(x.toPath()));
      assertEquals("new-content", Files.readString(x.toPath()));
      assertFalse("must not write through symlink", victim.exists());

      var y = new File(root, "y");
      assertTrue("symlink entry must replace file", Files.isSymbolicLink(y.toPath()));
      assertEquals("/bin/busybox", Files.readSymbolicLink(y.toPath()).toString());
    });

    it("keeps hardlink identity when replacing an existing file", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "replace-hardlink.tar");
      writeTar(tar,
        file("src", "payload"),
        file("dst", "old"),
        hardlink("dst", "src"));
      FgRoot.extractTar(root, tar);
      assertTrue(Files.isSameFile(new File(root, "src").toPath(), new File(root, "dst").toPath()));
      assertEquals("payload", Files.readString(new File(root, "dst").toPath()));
    });
  }
}
