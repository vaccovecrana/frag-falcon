package io.vacco.ff;

import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.nio.file.Files;
import java.nio.file.Path;

import static j8spec.J8Spec.it;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgDeployUnitTest {

  private static String read(String relative) throws Exception {
    var dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
    while (dir != null && !Files.isDirectory(dir.resolve("deploy"))) {
      dir = dir.getParent();
    }
    assertNotNull("expected repository root containing deploy/", dir);
    return Files.readString(dir.resolve(relative));
  }

  private static String serviceSection(String unit) {
    int start = unit.indexOf("[Service]");
    assertTrue("expected a [Service] section", start >= 0);
    int end = unit.indexOf("\n[", start + 1);
    return end < 0 ? unit.substring(start) : unit.substring(start, end);
  }

  private static void assertPreservesVmLaunchers(String unit) {
    var service = serviceSection(unit);
    assertTrue("expected KillMode=process",
      service.lines().anyMatch(line -> line.trim().equals("KillMode=process")));
    assertFalse("KillMode=none is not allowed", service.contains("KillMode=none"));
    assertTrue("expected Type=simple", service.contains("Type=simple"));
    assertTrue("expected AmbientCapabilities=CAP_NET_ADMIN",
      service.contains("AmbientCapabilities=CAP_NET_ADMIN"));
    assertTrue("expected CapabilityBoundingSet",
      service.contains("CapabilityBoundingSet=CAP_NET_ADMIN CAP_SETUID CAP_SETGID"));
    assertTrue("expected Restart=on-failure", service.contains("Restart=on-failure"));
  }

  static {
    it("keeps the reference systemd unit from killing VM launchers", () -> {
      assertPreservesVmLaunchers(read("deploy/flc.service"));
    });

    it("generates a systemd unit that keeps VM launchers alive", () -> {
      var setup = read("deploy/setup.sh");
      int start = setup.indexOf("cat > \"$target_unit\" <<EOF");
      assertTrue("expected the generated unit heredoc", start >= 0);
      int end = setup.indexOf("\nEOF", start);
      assertTrue("expected the heredoc terminator", end > start);
      assertPreservesVmLaunchers(setup.substring(start, end));
    });

    it("stages release binaries before moving them into place", () -> {
      var setup = read("deploy/setup.sh");
      assertTrue("expected staging directory inside the install directory",
        setup.contains("stage_dir=\"$(mktemp -d \"$install_dir/"));
      assertTrue("expected release extraction into the staging directory",
        setup.contains("tar -xzf \"$tarball\" -C \"$stage_dir\""));
      assertTrue("expected staged files to be moved into place",
        setup.contains("mv -f \"$f\" \"$install_dir\"/"));
      assertFalse("must not extract directly over the install directory",
        setup.contains("tar -xzf \"$tarball\" -C \"$install_dir\""));
    });

    it("verifies the release checksum before stopping the service or extracting", () -> {
      var setup = read("deploy/setup.sh");
      int verify = setup.indexOf("download_release_tarball \"$resolved_url\"");
      int stop = setup.indexOf("systemctl stop flc");
      int extract = setup.indexOf("tar -xzf \"$tarball\" -C \"$stage_dir\"");
      assertTrue("expected the verified download step", verify >= 0);
      assertTrue("expected checksum verification before stopping flc", verify < stop);
      assertTrue("expected checksum verification before extraction", verify < extract);
    });
  }
}
