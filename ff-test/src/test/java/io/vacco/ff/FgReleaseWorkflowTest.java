package io.vacco.ff;

import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.util.regex.Pattern;

import static j8spec.J8Spec.it;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgReleaseWorkflowTest {

  private static final Pattern USES = Pattern.compile("uses:\\s*([^\\s#]+)");
  private static final Pattern ACTION_PIN = Pattern.compile("^[^@]+@[0-9a-f]{40}$");
  private static final Pattern GRADLE_IMAGE = Pattern.compile("gradle:jdk25-graal(@sha256:[0-9a-f]{64})?");

  static {
    it("pins every GitHub Action to a commit SHA", () -> {
      var workflow = FgRepoSupport.read(".github/workflows/main.yml");
      var matcher = USES.matcher(workflow);
      int count = 0;
      while (matcher.find()) {
        count++;
        var ref = matcher.group(1);
        assertTrue("action must be pinned to a 40-hex commit: " + ref,
          ACTION_PIN.matcher(ref).matches());
      }
      assertTrue("expected at least the checkout action", count > 0);
    });

    it("pins the gradle container image by digest", () -> {
      var workflow = FgRepoSupport.read(".github/workflows/main.yml");
      var matcher = GRADLE_IMAGE.matcher(workflow);
      int count = 0;
      while (matcher.find()) {
        count++;
        assertTrue("gradle image must be pinned by sha256 digest",
          matcher.group(1) != null);
      }
      assertTrue("expected the gradle image reference", count > 0);
    });

    it("publishes immutable versioned assets with a checksum", () -> {
      var workflow = FgRepoSupport.read(".github/workflows/main.yml");
      assertFalse("must not overwrite release assets", workflow.contains("overwrite: true"));
      assertFalse("must not clobber release assets", workflow.contains("--clobber"));
      assertFalse("must not stage a stable-named alias",
        workflow.contains("/tmp/frag-falcon.tar.gz"));
      assertFalse("must not publish a stable-named asset",
        workflow.contains("asset_name: frag-falcon.tar.gz"));
      assertTrue("expected versioned tarball naming",
        workflow.contains("frag-falcon-${RELEASE_TAG}.tar.gz"));
      assertTrue("expected checksum generation", workflow.contains("sha256sum"));
      assertTrue("expected checksum asset", workflow.contains("${asset}.sha256"));
      assertTrue("expected gh release upload", workflow.contains("gh release upload"));
      assertTrue("expected token auth for gh", workflow.contains("GH_TOKEN: ${{ secrets.GITHUB_TOKEN }}"));
      assertTrue("expected release contents permission", workflow.contains("contents: write"));
      assertTrue("expected existing-asset pre-check", workflow.contains("gh release view \"$RELEASE_TAG\""));
      assertFalse("must not publish an unpinned checkout tag",
        workflow.contains("actions/checkout@v"));
    });
  }
}
