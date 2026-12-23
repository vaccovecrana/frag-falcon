package io.vacco.ff;

import io.vacco.ff.net.FgRoot;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;

import static io.vacco.ff.FgTarTestSupport.*;
import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

/**
 * Security: the OCI extractor must confine every entry to the target root
 * (kernel openat2 RESOLVE_IN_ROOT). Hostile layers must fail provisioning
 * instead of escaping.
 */
@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgSecureExtractTest {

  private static File freshRoot() throws IOException {
    return FgTarTestSupport.freshRoot();
  }

  private static void assertExtractFails(int errno, File root, File tar) {
    FgTarTestSupport.assertExtractFails(errno, root, tar);
  }

  static {
    it("extracts ordinary files, directories and absolute-target symlinks", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "ok.tar");
      writeTar(tar, dir("bin"), file("bin/busybox", "BUSYBOX"), symlink("bin/ls", "/bin/busybox"));
      FgRoot.extractTar(root, tar);
      assertTrue(new File(root, "bin/busybox").isFile());
      assertTrue(java.nio.file.Files.isSymbolicLink(new File(root, "bin/ls").toPath()));
      assertEquals("/bin/busybox",
        java.nio.file.Files.readSymbolicLink(new File(root, "bin/ls").toPath()).toString());
    });

    it("rejects a parent-directory traversal entry", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "escape.tar");
      writeTar(tar, file("../escaped.txt", "nope"));
      try {
        FgRoot.extractTar(root, tar);
        fail("expected extraction to fail");
      } catch (IllegalStateException expected) {
        assertFalse("must not write outside the root", new File(root.getParentFile(), "escaped.txt").exists());
      }
    });

    it("rejects an absolute entry name", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "abs.tar");
      writeTar(tar, file("/tmp/ff-absolute.txt", "nope"));
      try {
        FgRoot.extractTar(root, tar);
        fail("expected extraction to fail");
      } catch (IllegalStateException expected) {
        assertFalse(new File("/tmp/ff-absolute.txt").exists());
      }
    });

    it("does not write through a symlinked directory", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "symdir.tar");
      // link -> /etc ; then link/ff-evil.txt must stay inside root (at root/etc/...)
      writeTar(tar, symlink("link", "/etc"), file("link/ff-evil.txt", "nope"));
      try {
        FgRoot.extractTar(root, tar);
      } catch (IllegalStateException ignored) {
      }
      assertFalse("must not write to the host /etc", new File("/etc/ff-evil.txt").exists());
    });

    it("rejects a hardlink to a host file", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "hardlink.tar");
      writeTar(tar, hardlink("steal", "/etc/hosts"));
      try {
        FgRoot.extractTar(root, tar);
        fail("expected extraction to fail");
      } catch (IllegalStateException expected) {
        assertFalse(new File(root, "steal").exists());
      }
    });

    it("extracts a valid hardlink preserving inode identity", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "hardlink-ok.tar");
      writeTar(tar,
        file("etc/hosts", "127.0.0.1 localhost"),
        hardlink("etc/hosts.link", "etc/hosts"));
      FgRoot.extractTar(root, tar);

      var src = new File(root, "etc/hosts").toPath();
      var dst = new File(root, "etc/hosts.link").toPath();
      assertTrue(Files.isRegularFile(src));
      assertTrue(Files.isRegularFile(dst));
      assertTrue("hardlink must share the target inode", Files.isSameFile(src, dst));
      assertEquals("127.0.0.1 localhost", Files.readString(dst));
    });

    it("extracts exact 100-byte header names and hardlinks to them", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "hardlink-100.tar");
      var target = "d/" + "a".repeat(98);
      var alias = "e/" + "b".repeat(98);
      assertEquals(100, target.getBytes(StandardCharsets.UTF_8).length);
      assertEquals(100, alias.getBytes(StandardCharsets.UTF_8).length);

      writeTar(tar,
        file(target, "payload"),
        hardlink("short-link", target),
        hardlink(alias, target));
      FgRoot.extractTar(root, tar);

      var src = new File(root, target).toPath();
      assertTrue(Files.isRegularFile(src));
      assertEquals("payload", Files.readString(src));
      assertTrue(Files.isSameFile(src, new File(root, "short-link").toPath()));
      assertTrue(Files.isSameFile(src, new File(root, alias).toPath()));
      try (var paths = Files.walk(root.toPath())) {
        assertTrue("no corrupted header-name path may exist",
          paths.noneMatch(p -> p.getFileName().toString().contains("0000644")));
      }
    });

    it("rejects an absolute hardlink target explicitly", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "hardlink-abs.tar");
      writeTar(tar,
        file("etc/hosts", "127.0.0.1 localhost"),
        hardlink("steal", "/etc/hosts"));
      assertExtractFails(-22, root, tar);
      assertFalse(new File(root, "steal").exists());
    });

    it("accepts a ./ relative hardlink target", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "hardlink-dot.tar");
      writeTar(tar,
        file("etc/hosts", "127.0.0.1 localhost"),
        hardlink("etc/hosts2", "./etc/hosts"));
      FgRoot.extractTar(root, tar);

      var src = new File(root, "etc/hosts").toPath();
      var dst = new File(root, "etc/hosts2").toPath();
      assertTrue(Files.isRegularFile(dst));
      assertTrue(Files.isSameFile(src, dst));
    });

    it("rejects overlong PAX paths and link targets", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "pax-path-too-long.tar");
      writeTar(tar,
        pax("path", longPath(4096)),
        file("placeholder", "nope"));
      assertExtractFails(-36, root, tar);

      var root2 = freshRoot();
      var tar2 = new File(FgTest.WORK, "pax-link-too-long.tar");
      writeTar(tar2,
        file("etc/hosts", "x"),
        pax("linkpath", longPath(4096)),
        hardlink("alias", "placeholder"));
      assertExtractFails(-36, root2, tar2);
    });

    it("rejects overlong GNU long names and link targets", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "gnu-name-too-long.tar");
      writeTar(tar,
        gnuLong('L', longPath(4096)),
        file("placeholder", "nope"));
      assertExtractFails(-36, root, tar);

      var root2 = freshRoot();
      var tar2 = new File(FgTest.WORK, "gnu-link-too-long.tar");
      writeTar(tar2,
        file("etc/hosts", "x"),
        gnuLong('K', longPath(4096)),
        hardlink("alias", "placeholder"));
      assertExtractFails(-36, root2, tar2);
    });

    it("accepts paths at the 4095-byte boundary", () -> {
      var path = longPath(4095);
      assertEquals(4095, path.getBytes(StandardCharsets.UTF_8).length);

      var root = freshRoot();
      var tar = new File(FgTest.WORK, "pax-max.tar");
      writeTar(tar,
        pax("path", path),
        file("placeholder", "pax"));
      FgRoot.extractTar(root, tar);

      var root2 = freshRoot();
      var tar2 = new File(FgTest.WORK, "gnu-max.tar");
      writeTar(tar2,
        gnuLong('L', path),
        file("placeholder", "gnu"));
      FgRoot.extractTar(root2, tar2);
    });

    it("extracts binary NUL PAX xattr values for ignored keys", () -> {
      var cap = new byte[]{0x01, 0x00, 0x00, 0x02, 0x40, 0x00, 0x00, 0x00};

      var root = freshRoot();
      var tar = new File(FgTest.WORK, "pax-binary-xattr.tar");
      writeTar(tar,
        pax("SCHILY.xattr.security.capability", cap),
        file("usr/bin/newuidmap", "map", 04755));
      FgRoot.extractTar(root, tar);
      assertEquals("map", Files.readString(new File(root, "usr/bin/newuidmap").toPath()));

      var root2 = freshRoot();
      var tar2 = new File(FgTest.WORK, "pax-global-binary-xattr.tar");
      writeTar(tar2,
        pax('g', paxRecord("SCHILY.xattr.security.capability", cap)),
        file("usr/bin/newgidmap", "gmap"));
      FgRoot.extractTar(root2, tar2);
      assertEquals("gmap", Files.readString(new File(root2, "usr/bin/newgidmap").toPath()));

      var root3 = freshRoot();
      var tar3 = new File(FgTest.WORK, "pax-path-and-binary-xattr.tar");
      writeTar(tar3,
        pax('x',
          paxRecord("path", "bin/renamed".getBytes(StandardCharsets.UTF_8)),
          paxRecord("SCHILY.xattr.security.capability", cap)),
        file("placeholder", "renamed"));
      FgRoot.extractTar(root3, tar3);
      assertEquals("renamed", Files.readString(new File(root3, "bin/renamed").toPath()));
      assertFalse(new File(root3, "placeholder").exists());
    });

    it("adds owner-write to read-only files and owner-rwx to read-only dirs", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "normalize.tar");
      writeTar(tar,
        dir("etc", 0555),
        file("etc/resolv.conf", "", 0444),
        file("bin/tool", "x", 0555));
      FgRoot.extractTar(root, tar);

      var resolv = Files.getPosixFilePermissions(new File(root, "etc/resolv.conf").toPath());
      assertTrue("read-only file must become owner-writable", resolv.contains(PosixFilePermission.OWNER_WRITE));
      assertFalse("group/other bits must be untouched", resolv.contains(PosixFilePermission.GROUP_WRITE));

      var etc = Files.getPosixFilePermissions(new File(root, "etc").toPath());
      assertTrue("read-only dir must become owner-rwx", etc.contains(PosixFilePermission.OWNER_WRITE));
      assertTrue("read-only dir must become owner-rwx", etc.contains(PosixFilePermission.OWNER_EXECUTE));

      var tool = Files.getPosixFilePermissions(new File(root, "bin/tool").toPath());
      assertTrue("read-only file must become owner-writable", tool.contains(PosixFilePermission.OWNER_WRITE));
    });
  }
}
