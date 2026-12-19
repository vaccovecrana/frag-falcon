package io.vacco.ff;

import io.vacco.ff.net.FgRoot;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static io.vacco.ff.FgTarTestSupport.*;
import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

/**
 * Security: tar headers and PAX records must be validated fail-closed. Truncated
 * archives, malformed checksums/numbers and unbounded PAX sizes must fail
 * provisioning instead of being treated as clean EOF or truncated input.
 */
@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgTarValidationTest {

  private static byte[] zeros(int n) {
    return new byte[n];
  }

  static {
    it("rejects a truncated trailing header block", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "truncated-header.tar");
      var entry = headerBytes("a", "", '0', 0, 0644);
      var trailing = "x".repeat(100).getBytes(StandardCharsets.UTF_8);
      writeRaw(tar, entry, trailing);
      assertExtractFails(root, tar);
    });

    it("rejects an archive without an end-of-archive marker", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "missing-eoa.tar");
      writeRaw(tar, headerBytes("a", "", '0', 0, 0644));
      assertExtractFails(root, tar);
    });

    it("rejects a single-zero-block end marker", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "short-eoa.tar");
      writeRaw(tar, headerBytes("a", "", '0', 0, 0644), zeros(TAR_BLOCK));
      assertExtractFails(root, tar);
    });

    it("rejects a header with a bad checksum", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "bad-checksum.tar");
      var hdr = headerBytes("a", "", '0', 0, 0644);
      hdr[136] ^= 1;
      writeRaw(tar, hdr, zeros(1024));
      assertExtractFails(root, tar);
    });

    it("rejects an octal field containing invalid digits", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "bad-octal.tar");
      var hdr = headerBytes("a", "", '0', 0, 0644);
      for (int i = 124; i < 136; i++) {
        hdr[i] = '0';
      }
      hdr[134] = 'X';
      hdr[135] = 0;
      setChecksum(hdr);
      writeRaw(tar, hdr, zeros(1024));
      assertExtractFails(root, tar);
    });

    it("rejects a negative base-256 size field", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "negative-base256.tar");
      var hdr = headerBytes("a", "", '0', 0, 0644);
      for (int i = 124; i < 136; i++) {
        hdr[i] = (byte) 0xff;
      }
      setChecksum(hdr);
      writeRaw(tar, hdr, zeros(1024));
      assertExtractFails(root, tar);
    });

    it("rejects truncated entry data", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "truncated-data.tar");
      var hdr = headerBytes("a", "", '0', 10, 0644);
      writeRaw(tar, hdr, "four".getBytes(StandardCharsets.UTF_8));
      assertExtractFails(root, tar);
    });

    it("rejects an oversized base-256 size field", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "oversized-base256.tar");
      var hdr = headerBytes("a", "", '0', 0, 0644);
      for (int i = 124; i < 136; i++) {
        hdr[i] = 0;
      }
      hdr[124] = (byte) 0x80;
      hdr[126] = 1;
      setChecksum(hdr);
      writeRaw(tar, hdr, zeros(1024));
      assertExtractFails(root, tar);
    });

    it("rejects a negative PAX size", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "pax-negative-size.tar");
      writeTar(tar, pax("size", "-1"), file("placeholder", "nope"));
      assertExtractFails(root, tar);
    });

    it("rejects a non-numeric PAX size", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "pax-junk-size.tar");
      writeTar(tar, pax("size", "12x"), file("placeholder", "nope"));
      assertExtractFails(root, tar);
    });

    it("rejects an overflowing PAX size", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "pax-overflow-size.tar");
      writeTar(tar, pax("size", "999999999999999999999999999999"), file("placeholder", "nope"));
      assertExtractFails(root, tar);
    });

    it("rejects an oversized PAX header payload", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "pax-header-too-large.tar");
      var hdr = headerBytes("pax", "", 'x', 2 * 1024 * 1024, 0644);
      writeRaw(tar, hdr, zeros(1024));
      assertExtractFails(root, tar);
    });

    it("rejects a malformed PAX record", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "pax-malformed-record.tar");
      writeTar(tar, new RawEntry('x', "not-a-pax-record".getBytes(StandardCharsets.UTF_8)), file("ok", "x"));
      assertExtractFails(root, tar);
    });

    it("rejects a malformed global PAX header", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "global-pax-malformed.tar");
      writeTar(tar, new RawEntry('g', "not-a-pax-record".getBytes(StandardCharsets.UTF_8)), file("ok", "x"));
      assertExtractFails(root, tar);
    });

    it("rejects a PAX record without a trailing newline", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "pax-no-newline.tar");
      writeTar(tar, new RawEntry('x', "5 a=bc".getBytes(StandardCharsets.UTF_8)), file("ok", "x"));
      assertExtractFails(root, tar);
    });

    it("rejects malformed PAX path lengths", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "pax-bad-length.tar");
      writeTar(tar, new RawEntry('x', "99 path=x\n".getBytes(StandardCharsets.UTF_8)), file("ok", "x"));
      assertExtractFails(root, tar);
    });

    it("resets PAX metadata after a whiteout entry", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "pax-whiteout-reset.tar");
      writeTar(tar,
        file("d/victim", "x"),
        pax("path", "d/.wh.victim"),
        new NamedRaw("placeholder", '0', new byte[0]),
        file("after", "ok"));
      FgRoot.extractTar(root, tar);
      assertFalse("whiteout should remove victim", new File(root, "d/victim").exists());
      assertTrue("entry after whiteout must keep its own header name", new File(root, "after").isFile());
      assertEquals("ok", Files.readString(new File(root, "after").toPath()));
    });

    it("skips the data of a non-empty whiteout entry", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "whiteout-data.tar");
      writeTar(tar,
        file("d/victim", "x"),
        new NamedRaw("d/.wh.victim", '0', "abcde".getBytes(StandardCharsets.UTF_8)),
        file("after", "ok"));
      FgRoot.extractTar(root, tar);
      assertFalse(new File(root, "d/victim").exists());
      assertEquals("ok", Files.readString(new File(root, "after").toPath()));
    });
  }
}
