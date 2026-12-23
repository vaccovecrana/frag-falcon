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

    it("rejects NUL in PAX keys and interpreted values", () -> {
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "pax-nul-key.tar");
      var key = "SCHILY.\0xattr".getBytes(StandardCharsets.UTF_8);
      writeTar(tar, pax('x', paxRecord(key, "v".getBytes(StandardCharsets.UTF_8))), file("ok", "x"));
      assertExtractFails(-22, root, tar);

      var root2 = freshRoot();
      var tar2 = new File(FgTest.WORK, "pax-nul-path.tar");
      writeTar(tar2, pax('x', paxRecord("path", new byte[]{'a', 0, 'b'})), file("ok", "x"));
      assertExtractFails(-22, root2, tar2);

      var root3 = freshRoot();
      var tar3 = new File(FgTest.WORK, "pax-nul-linkpath.tar");
      writeTar(tar3, pax('x', paxRecord("linkpath", new byte[]{'a', 0, 'b'})), file("ok", "x"));
      assertExtractFails(-22, root3, tar3);

      var root4 = freshRoot();
      var tar4 = new File(FgTest.WORK, "pax-nul-size.tar");
      writeTar(tar4, pax('x', paxRecord("size", new byte[]{'1', 0})), file("ok", "x"));
      assertExtractFails(-22, root4, tar4);
    });

    it("rejects malformed framing with binary PAX values", () -> {
      var cap = new byte[]{0x01, 0x00, 0x00, 0x02, 0x40, 0x00, 0x00, 0x00};
      var key = "SCHILY.xattr.security.capability";

      var shortLen = paxRecord(key, cap);
      shortLen[1] = '0';
      var root = freshRoot();
      var tar = new File(FgTest.WORK, "pax-binary-short-length.tar");
      writeTar(tar, pax('x', shortLen), file("ok", "x"));
      assertExtractFails(-22, root, tar);

      var longLen = paxRecord(key, cap);
      longLen[0] = '9';
      longLen[1] = '9';
      var root2 = freshRoot();
      var tar2 = new File(FgTest.WORK, "pax-binary-long-length.tar");
      writeTar(tar2, pax('x', longLen), file("ok", "x"));
      assertExtractFails(-22, root2, tar2);

      var noSpace = paxRecord(key, cap);
      noSpace[2] = 'X';
      var root3 = freshRoot();
      var tar3 = new File(FgTest.WORK, "pax-binary-no-space.tar");
      writeTar(tar3, pax('x', noSpace), file("ok", "x"));
      assertExtractFails(-22, root3, tar3);

      var noNewline = paxRecord(key, cap);
      noNewline[noNewline.length - 1] = 'X';
      var root4 = freshRoot();
      var tar4 = new File(FgTest.WORK, "pax-binary-no-newline.tar");
      writeTar(tar4, pax('x', noNewline), file("ok", "x"));
      assertExtractFails(-22, root4, tar4);

      var root5 = freshRoot();
      var tar5 = new File(FgTest.WORK, "pax-no-equals.tar");
      writeTar(tar5, new RawEntry('x', "12 noequals\n".getBytes(StandardCharsets.UTF_8)), file("ok", "x"));
      assertExtractFails(-22, root5, tar5);

      var root6 = freshRoot();
      var tar6 = new File(FgTest.WORK, "pax-empty-key.tar");
      writeTar(tar6, pax('x', paxRecord(new byte[0], "v".getBytes(StandardCharsets.UTF_8))), file("ok", "x"));
      assertExtractFails(-22, root6, tar6);

      var root7 = freshRoot();
      var tar7 = new File(FgTest.WORK, "pax-length-overflow.tar");
      writeTar(tar7, new RawEntry('x', "99999999999999999999 a=b\n".getBytes(StandardCharsets.UTF_8)), file("ok", "x"));
      assertExtractFails(-22, root7, tar7);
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
