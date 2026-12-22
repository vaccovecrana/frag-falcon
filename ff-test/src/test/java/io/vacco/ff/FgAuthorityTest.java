package io.vacco.ff;

import io.vacco.ff.service.FgResourcesValid;
import io.vacco.ff.service.FgVmId;
import io.vacco.ff.service.FgVmLaunch;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static j8spec.J8Spec.it;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgAuthorityTest {

  private static String read(String relative) throws Exception {
    return Files.readString(FgTest.repoRoot().resolve(relative));
  }

  private static String match(String source, String regex, String label) {
    var matcher = Pattern.compile(regex, Pattern.MULTILINE).matcher(source);
    assertTrue("missing " + label, matcher.find());
    return matcher.group(1);
  }

  private static Map<String, Set<String>> releaseArtifacts() throws Exception {
    var out = new TreeMap<String, Set<String>>();
    for (var line : read("gradle/release-artifacts.txt").split("\n")) {
      line = line.trim();
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      var parts = line.split("\\s+", 2);
      out.computeIfAbsent(parts[0], k -> new TreeSet<>()).add(parts[1]);
    }
    return out;
  }

  static {
    it("keeps the Java and C log-line defaults aligned", () -> {
      var cDefault = Integer.parseInt(match(
        read("ff-jni/src/vmm/fg_vmm.c"),
        "#define\\s+FG_LOG_LINES_DEFAULT\\s+(\\d+)",
        "FG_LOG_LINES_DEFAULT"
      ));
      assertEquals(
        "FgVmLaunch.LOG_LINES_DEFAULT=" + FgVmLaunch.LOG_LINES_DEFAULT
          + " differs from fg_vmm.c FG_LOG_LINES_DEFAULT=" + cDefault,
        FgVmLaunch.LOG_LINES_DEFAULT, cDefault
      );
    });

    it("keeps Java and C resource bounds aligned", () -> {
      var vmm = read("ff-jni/src/vmm/fg_vmm.c");
      assertEquals(FgResourcesValid.MIN_VCPUS, Integer.parseInt(match(vmm, "#define\\s+FG_VCPUS_MIN\\s+(\\d+)", "FG_VCPUS_MIN")));
      assertEquals(FgResourcesValid.MAX_VCPUS, Integer.parseInt(match(vmm, "#define\\s+FG_VCPUS_MAX\\s+(\\d+)", "FG_VCPUS_MAX")));
      assertEquals(FgResourcesValid.MIN_RAM_MIB, Integer.parseInt(match(vmm, "#define\\s+FG_RAM_MIB_MIN\\s+(\\d+)", "FG_RAM_MIB_MIN")));
      assertEquals(FgResourcesValid.MAX_RAM_MIB, Integer.parseInt(match(vmm, "#define\\s+FG_RAM_MIB_MAX\\s+(\\d+)", "FG_RAM_MIB_MAX")));
    });

    it("keeps Java and C MAC prefixes aligned", () -> {
      var vmm = read("ff-jni/src/vmm/fg_vmm.c");
      var matcher = Pattern.compile("#define\\s+FG_MAC_PREFIX_(\\d)\\s+0x([0-9a-fA-F]+)").matcher(vmm);
      var octets = new TreeMap<Integer, Integer>();
      while (matcher.find()) {
        octets.put(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2), 16));
      }
      var cPrefix = String.format("%02x:%02x:%02x",
        octets.getOrDefault(0, -1), octets.getOrDefault(1, -1), octets.getOrDefault(2, -1));
      assertEquals(
        "FgVmId.MAC_PREFIX=" + FgVmId.MAC_PREFIX + " differs from fg_vmm.c FG_MAC_PREFIX=" + cPrefix,
        FgVmId.MAC_PREFIX, cPrefix
      );
    });

    it("derives packaging artifacts from one manifest matching Makefile and setup-caps", () -> {
      var artifacts = releaseArtifacts();
      var built = artifacts.getOrDefault("built", Set.of());
      var vendored = artifacts.getOrDefault("vendored", Set.of());
      var makefile = read("ff-jni/Makefile");
      var allTargets = new TreeSet<String>();
      var allLine = match(makefile, "(?m)^all:\\s*(.+)$", "Makefile all target");
      var targetMatcher = Pattern.compile("\\(OUT\\)/([^\\s]+)").matcher(allLine);
      while (targetMatcher.find()) {
        allTargets.add(targetMatcher.group(1));
      }
      assertEquals("Makefile all targets=" + allTargets + " differ from manifest built=" + built, built, allTargets);

      var linked = new TreeSet<String>();
      var linkMatcher = Pattern.compile("-l:([A-Za-z0-9_.-]+)").matcher(makefile);
      while (linkMatcher.find()) {
        linked.add(linkMatcher.group(1));
      }
      assertEquals("Makefile linked libs=" + linked + " differ from manifest vendored=" + vendored, vendored, linked);

      var setupCaps = read("ff-jni/setup-caps.sh");
      var candidateMatcher = Pattern.compile("\\$here/out/([A-Za-z0-9_.-]+)").matcher(setupCaps);
      var candidates = new TreeSet<String>();
      while (candidateMatcher.find()) {
        candidates.add(candidateMatcher.group(1));
      }
      assertTrue("setup-caps candidates " + candidates + " not in manifest built " + built,
        built.containsAll(candidates));
      assertTrue("ff-jni/build.gradle.kts does not read release-artifacts.txt",
        read("ff-jni/build.gradle.kts").contains("release-artifacts.txt"));
      assertTrue("ff-app/build.gradle.kts does not read release-artifacts.txt",
        read("ff-app/build.gradle.kts").contains("release-artifacts.txt"));
    });

    it("keeps Gradle project version aligned with docs/config.json", () -> {
      var gradleVersion = match(read("build.gradle.kts"), "^\\s*version\\s*=\\s*\"([^\"]+)\"", "build.gradle.kts version");
      var docsVersion = match(read("docs/config.json"), "\"gsVersion\"\\s*:\\s*\"([^\"]+)\"", "docs/config.json gsVersion");
      assertEquals(
        "build.gradle.kts version=" + gradleVersion + " differs from docs/config.json gsVersion=" + docsVersion,
        gradleVersion, docsVersion
      );
    });

    it("keeps release asset naming aligned between Gradle and deploy/setup.sh", () -> {
      var gradleAsset = match(
        read("ff-app/build.gradle.kts"),
        "archiveFileName\\.set\\(\"([^\"]+)\"\\)",
        "ff-app archiveFileName"
      ).replace("${project.version}", "{version}");
      var setupAsset = match(
        read("deploy/setup.sh"),
        "(?m)^\\s*asset_name=\"([^\"]+)\"",
        "deploy/setup.sh asset_name"
      ).replace("${release_tag}", "{version}");
      assertEquals(
        "ff-app archive name=" + gradleAsset + " differs from deploy/setup.sh asset_name=" + setupAsset,
        gradleAsset, setupAsset
      );
      assertTrue("deploy/setup.sh sidecar naming changed", read("deploy/setup.sh").contains("${asset_name}.sha256"));
    });
  }
}
