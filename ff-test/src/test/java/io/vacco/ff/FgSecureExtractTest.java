package io.vacco.ff;

import io.vacco.ff.net.FgRoot;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;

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

  /* --- minimal tar writer -------------------------------------------- */

  private record RawEntry(char type, byte[] data) {
  }

  private static void header(byte[] buf, String name, String link, char type, long size, int mode) {
    java.util.Arrays.fill(buf, (byte) 0);
    put(buf, 0, name, 100);
    put(buf, 100, String.format("%07o", mode), 8);
    put(buf, 108, "0000000", 8);
    put(buf, 116, "0000000", 8);
    put(buf, 124, String.format("%011o", size), 12);
    put(buf, 136, "00000000000", 12);
    buf[156] = (byte) type;
    put(buf, 157, link, 100);
    put(buf, 257, "ustar", 6);
    put(buf, 263, "00", 2);
  }

  private static void put(byte[] buf, int off, String s, int len) {
    byte[] b = s.getBytes(StandardCharsets.UTF_8);
    System.arraycopy(b, 0, buf, off, Math.min(b.length, len));
  }

  private static void writeTar(File out, Object... entries) throws IOException {
    try (var fos = new FileOutputStream(out)) {
      for (var e : entries) {
        if (e instanceof RawEntry raw) {
          byte[] hdr = new byte[512];
          header(hdr, "raw-entry", "", raw.type(), raw.data().length, 0644);
          fos.write(hdr);
          fos.write(raw.data());
          int pad = (512 - (raw.data().length % 512)) % 512;
          if (pad > 0) {
            fos.write(new byte[pad]);
          }
        } else if (e instanceof Object[] entry) {
          String name = (String) entry[0];
          char type = (Character) entry[1];
          String link = (String) entry[2];
          byte[] data = type == '0' ? ((String) entry[3]).getBytes(StandardCharsets.UTF_8) : new byte[0];
          long size = data.length;
          int mode = entry.length > 4 ? (Integer) entry[4] : 0755;
          byte[] hdr = new byte[512];
          header(hdr, name, link, type, size, mode);
          fos.write(hdr);
          if (size > 0) {
            fos.write(data);
            int pad = (int) ((512 - (size % 512)) % 512);
            if (pad > 0) {
              fos.write(new byte[pad]);
            }
          }
        }
      }
      fos.write(new byte[1024]);
    }
  }

  private static Object file(String name, String content) {
    return new Object[]{name, '0', "", content};
  }

  private static Object file(String name, String content, int mode) {
    return new Object[]{name, '0', "", content, mode};
  }

  private static Object dir(String name) {
    return new Object[]{name, '5', "", ""};
  }

  private static Object dir(String name, int mode) {
    return new Object[]{name, '5', "", "", mode};
  }

  private static Object symlink(String name, String target) {
    return new Object[]{name, '2', target, ""};
  }

  private static Object hardlink(String name, String target) {
    return new Object[]{name, '1', target, ""};
  }

  private static Object pax(String key, String value) {
    byte[] v = value.getBytes(StandardCharsets.UTF_8);
    byte[] keyBytes = (" " + key + "=").getBytes(StandardCharsets.UTF_8);
    int body = keyBytes.length + v.length + 1;
    int len = body + 1;
    while (Integer.toString(len).length() + body != len) {
      len++;
    }
    byte[] data = new byte[len];
    byte[] prefix = (len + " " + key + "=").getBytes(StandardCharsets.UTF_8);
    System.arraycopy(prefix, 0, data, 0, prefix.length);
    System.arraycopy(v, 0, data, prefix.length, v.length);
    data[len - 1] = '\n';
    return new RawEntry('x', data);
  }

  private static Object gnuLong(char type, String value) {
    byte[] v = value.getBytes(StandardCharsets.UTF_8);
    byte[] data = new byte[v.length + 1];
    System.arraycopy(v, 0, data, 0, v.length);
    return new RawEntry(type, data);
  }

  private static String longPath(int length) {
    var sb = new StringBuilder(length);
    while (sb.length() < length) {
      if (sb.length() > 0) {
        sb.append('/');
      }
      sb.append("a".repeat(Math.min(length - sb.length(), 100)));
    }
    return sb.toString();
  }

  private static void assertExtractFails(int errno, File root, File tar) {
    try {
      FgRoot.extractTar(root, tar);
      fail("expected extraction to fail with errno " + errno);
    } catch (IllegalStateException expected) {
      assertTrue("expected errno " + errno + " in: " + expected.getMessage(),
        expected.getMessage().contains("(" + errno + ")"));
    }
  }

  private static File freshRoot() throws IOException {
    var dir = new File(FgTest.WORK, "sec-" + System.nanoTime());
    dir.mkdirs();
    return dir;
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
