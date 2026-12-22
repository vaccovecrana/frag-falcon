package io.vacco.ff;

import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static j8spec.J8Spec.it;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgDeployShellTest {

  static {
    it("passes the offline deploy setup shell tests", () -> {
      var script = Path.of("deploy-setup-test.sh");
      assertTrue("expected shell test script at " + script.toAbsolutePath(),
        Files.isRegularFile(script));
      var pb = new ProcessBuilder("bash", script.toString());
      pb.redirectErrorStream(true);
      var p = pb.start();
      var finished = p.waitFor(60, TimeUnit.SECONDS);
      if (!finished) {
        p.destroyForcibly();
      }
      var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertTrue("deploy setup shell tests timed out:\n" + out, finished);
      assertEquals("deploy setup shell tests failed:\n" + out, 0, p.exitValue());
      assertTrue("expected shell test completion marker:\n" + out,
        out.contains("all deploy setup shell tests passed"));
    });
  }
}
