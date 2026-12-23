package io.vacco.ff;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

final class FgTarTestSupport {

  static final int TAR_BLOCK = 512;
  private static final AtomicInteger ROOT_SEQ = new AtomicInteger();

  record RawEntry(char type, byte[] data) { // sonda-ignore: java/record-array-component
  }

  record NamedRaw(String name, char type, byte[] data) { // sonda-ignore: java/record-array-component
  }

  record OwnedEntry(Object entry, int uid, int gid) {
  }

  private FgTarTestSupport() {
  }

  static void header(byte[] buf, String name, String link, char type, long size, int mode) {
    header(buf, name, link, type, size, mode, 0, 0);
  }

  static void header(byte[] buf, String name, String link, char type, long size, int mode,
                     int uid, int gid) {
    Arrays.fill(buf, (byte) 0);
    put(buf, 0, name, 100);
    put(buf, 100, String.format("%07o", mode), 8);
    put(buf, 108, String.format("%07o", uid), 8);
    put(buf, 116, String.format("%07o", gid), 8);
    put(buf, 124, String.format("%011o", size), 12);
    put(buf, 136, "00000000000", 12);
    buf[156] = (byte) type;
    put(buf, 157, link, 100);
    put(buf, 257, "ustar", 6);
    put(buf, 263, "00", 2);
    setChecksum(buf);
  }

  static byte[] headerBytes(String name, String link, char type, long size, int mode) {
    return headerBytes(name, link, type, size, mode, 0, 0);
  }

  static byte[] headerBytes(String name, String link, char type, long size, int mode,
                            int uid, int gid) {
    var buf = new byte[TAR_BLOCK];
    header(buf, name, link, type, size, mode, uid, gid);
    return buf;
  }

  static void setChecksum(byte[] buf) {
    int sum = 0;
    for (int i = 0; i < TAR_BLOCK; i++) {
      sum += (i >= 148 && i < 156) ? ' ' : (buf[i] & 0xff);
    }
    Arrays.fill(buf, 148, 156, (byte) 0);
    put(buf, 148, String.format("%06o", sum), 6);
    buf[154] = 0;
    buf[155] = ' ';
  }

  static void put(byte[] buf, int off, String s, int len) {
    byte[] b = s.getBytes(StandardCharsets.UTF_8);
    System.arraycopy(b, 0, buf, off, Math.min(b.length, len));
  }

  static void writeTar(File out, Object... entries) throws IOException {
    try (var fos = new FileOutputStream(out)) {
      for (var e : entries) {
        if (e instanceof RawEntry raw) {
          writeEntry(fos, "raw-entry", raw.type(), raw.data());
        } else if (e instanceof NamedRaw raw) {
          writeEntry(fos, raw.name(), raw.type(), raw.data());
        } else if (e instanceof OwnedEntry owned) {
          writeOwnedEntry(fos, owned.entry(), owned.uid(), owned.gid());
        } else if (e instanceof Object[] entry) {
          writeOwnedEntry(fos, entry, 0, 0);
        }
      }
      fos.write(new byte[1024]);
    }
  }

  private static void writeOwnedEntry(FileOutputStream fos, Object rawEntry, int uid, int gid) throws IOException {
    Object[] entry = (Object[]) rawEntry;
    String name = (String) entry[0];
    char type = (Character) entry[1];
    String link = (String) entry[2];
    byte[] data = type == '0' ? ((String) entry[3]).getBytes(StandardCharsets.UTF_8) : new byte[0];
    long size = data.length;
    int mode = entry.length > 4 ? (Integer) entry[4] : 0755;
    fos.write(headerBytes(name, link, type, size, mode, uid, gid));
    if (size > 0) {
      fos.write(data);
      writePadding(fos, size);
    }
  }

  private static void writeEntry(FileOutputStream fos, String name, char type, byte[] data) throws IOException {
    fos.write(headerBytes(name, "", type, data.length, 0644));
    fos.write(data);
    writePadding(fos, data.length);
  }

  private static void writePadding(FileOutputStream fos, long size) throws IOException {
    int pad = (int) ((TAR_BLOCK - (size % TAR_BLOCK)) % TAR_BLOCK);
    if (pad > 0) {
      fos.write(new byte[pad]);
    }
  }

  static void writeRaw(File out, byte[]... chunks) throws IOException {
    try (var fos = new FileOutputStream(out)) {
      for (var chunk : chunks) {
        fos.write(chunk);
      }
    }
  }

  static Object file(String name, String content) {
    return new Object[]{name, '0', "", content};
  }

  static Object file(String name, String content, int mode) {
    return new Object[]{name, '0', "", content, mode};
  }

  static Object dir(String name) {
    return new Object[]{name, '5', "", ""};
  }

  static Object dir(String name, int mode) {
    return new Object[]{name, '5', "", "", mode};
  }

  static Object symlink(String name, String target) {
    return new Object[]{name, '2', target, ""};
  }

  static Object hardlink(String name, String target) {
    return new Object[]{name, '1', target, ""};
  }

  static Object owner(Object entry, int uid, int gid) {
    return new OwnedEntry(entry, uid, gid);
  }

  static byte[] paxRecord(String key, byte[] value) {
    return paxRecord(key.getBytes(StandardCharsets.UTF_8), value);
  }

  static byte[] paxRecord(byte[] key, byte[] value) {
    int body = 1 + key.length + 1 + value.length + 1;
    int len = body + 1;
    while (Integer.toString(len).length() + body != len) {
      len++;
    }
    byte[] data = new byte[len];
    byte[] prefix = (len + " ").getBytes(StandardCharsets.UTF_8);
    System.arraycopy(prefix, 0, data, 0, prefix.length);
    int off = prefix.length;
    System.arraycopy(key, 0, data, off, key.length);
    off += key.length;
    data[off++] = '=';
    System.arraycopy(value, 0, data, off, value.length);
    data[len - 1] = '\n';
    return data;
  }

  static Object pax(String key, String value) {
    return pax('x', paxRecord(key, value.getBytes(StandardCharsets.UTF_8)));
  }

  static Object pax(String key, byte[] value) {
    return pax('x', paxRecord(key, value));
  }

  static Object pax(char type, byte[]... records) {
    int total = 0;
    for (byte[] r : records) {
      total += r.length;
    }
    byte[] data = new byte[total];
    int off = 0;
    for (byte[] r : records) {
      System.arraycopy(r, 0, data, off, r.length);
      off += r.length;
    }
    return new RawEntry(type, data);
  }

  static Object gnuLong(char type, String value) {
    byte[] v = value.getBytes(StandardCharsets.UTF_8);
    byte[] data = new byte[v.length + 1];
    System.arraycopy(v, 0, data, 0, v.length);
    return new RawEntry(type, data);
  }

  static String longPath(int length) {
    var sb = new StringBuilder(length);
    while (sb.length() < length) {
      if (sb.length() > 0) {
        sb.append('/');
      }
      sb.append("a".repeat(Math.min(length - sb.length(), 100)));
    }
    return sb.toString();
  }

  static File freshRoot() throws IOException {
    try {
      return FgTest.freshDir("sec-" + ProcessHandle.current().pid() + "-" + ROOT_SEQ.incrementAndGet());
    } catch (Exception e) {
      throw new IOException(e);
    }
  }

  static void assertExtractFails(int errno, File root, File tar) {
    try {
      io.vacco.ff.net.FgRoot.extractTar(root, tar);
      fail("expected extraction to fail with errno " + errno);
    } catch (IllegalStateException expected) {
      assertTrue("expected errno " + errno + " in: " + expected.getMessage(),
        expected.getMessage().contains("(" + errno + ")"));
    }
  }

  static String assertExtractFails(File root, File tar) {
    try {
      io.vacco.ff.net.FgRoot.extractTar(root, tar);
      fail("expected extraction to fail");
    } catch (IllegalStateException expected) {
      return expected.getMessage();
    }
    return "";
  }
}
