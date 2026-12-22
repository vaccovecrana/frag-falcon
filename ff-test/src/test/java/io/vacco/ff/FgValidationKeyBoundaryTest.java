package io.vacco.ff;

import io.vacco.ff.service.*;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static j8spec.J8Spec.it;
import static org.junit.Assert.assertTrue;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgValidationKeyBoundaryTest {

  private static final Pattern UI_KEY = Pattern.compile("(?m)^\\s*\"(ff\\.[^\"]+)\"\\s*:");
  private static final List<Class<?>> VALIDATORS = List.of(
    FgStackValid.class,
    FgServiceValid.class,
    FgImageValid.class,
    FgVolumeValid.class,
    FgResourcesValid.class
  );
  private static final Set<String> VALIDATOR_CLASS_NAMES = Set.of(
    "FgStackValid.java",
    "FgServiceValid.java",
    "FgImageValid.java",
    "FgVolumeValid.java",
    "FgResourcesValid.java",
    "FgWorkingDirValid.java",
    "FgGuestPathValid.java",
    "FgErrors.java"
  );

  private static Set<String> backendKeys() throws Exception {
    var keys = new TreeSet<String>();
    for (var type : VALIDATORS) {
      for (var field : type.getDeclaredFields()) {
        if (Modifier.isStatic(field.getModifiers())
          && Modifier.isFinal(field.getModifiers())
          && field.getName().startsWith("KEY_")
          && field.getType() == String.class) {
          var value = (String) field.get(null);
          if (value != null && value.startsWith("ff.")) {
            keys.add(value);
          }
        }
      }
    }
    return keys;
  }

  private static Set<String> uiKeys() throws Exception {
    var source = Files.readString(FgTest.repoRoot().resolve("ff-ui/src/i18n.ts"));
    var matcher = UI_KEY.matcher(source);
    var keys = new TreeSet<String>();
    while (matcher.find()) {
      keys.add(matcher.group(1));
    }
    return keys;
  }

  static {
    it("has a UI template for every backend validation key and no orphan templates", () -> {
      var backend = backendKeys();
      var ui = uiKeys();
      var missing = new TreeSet<>(backend);
      missing.removeAll(ui);
      var orphan = new TreeSet<>(ui);
      orphan.removeAll(backend);
      assertTrue("backend validation keys lack UI templates: " + missing, missing.isEmpty());
      assertTrue("UI templates have no backend validation key: " + orphan, orphan.isEmpty());
    });

    it("keeps validation key literals inside per-concept validator classes", () -> {
      var API_ROOT = FgTest.repoRoot().resolve("ff-api/src/main/java");
      var offenders = new TreeSet<String>();
      try (var paths = Files.walk(API_ROOT)) {
        for (var path : paths.filter(p -> p.toString().endsWith(".java")).toList()) {
          var name = path.getFileName().toString();
          if (VALIDATOR_CLASS_NAMES.contains(name)) {
            continue;
          }
          var lines = Files.readAllLines(path);
          for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains("\"ff.")) {
              offenders.add(name + ":" + (i + 1));
            }
          }
        }
      }
      assertTrue("validation key literals outside validator classes: " + offenders, offenders.isEmpty());
    });
  }
}
