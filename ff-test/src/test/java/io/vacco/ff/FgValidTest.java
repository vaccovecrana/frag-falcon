package io.vacco.ff;

import io.vacco.ff.schema.FgResources;
import io.vacco.ff.schema.FgStack;
import io.vacco.ff.service.FgConflictException;
import io.vacco.ff.service.FgErrors;
import io.vacco.ff.service.FgServiceValid;
import io.vacco.ff.service.FgStackValid;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.util.List;

import static io.vacco.ff.FgStackTestSupport.keys;
import static io.vacco.ff.FgStackTestSupport.svc;
import static io.vacco.ff.FgStackTestSupport.stack;
import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

/**
 * yavi validation of compose-subset stack/service definitions, run before a
 * stack is saved or started. Keys are exposed to the UI via RvValidation.
 */
@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgValidTest {

  static {
    it("accepts a well-formed stack", () -> {
      var host = FgTest.freshDir("valid-vol");
      var s = stack("good-stack", svc("docker.io/library/alpine:latest"));
      s.services.get("svc0").volumes = List.of(host.getAbsolutePath() + ":/data:ro");
      s.services.get("svc0").environment = List.of("FOO=bar", "BAZ");
      s.services.get("svc0").restart = "unless-stopped";
      s.services.get("svc0").resources = new FgResources();
      s.services.get("svc0").resources.vcpus = 2;
      s.services.get("svc0").resources.ramMib = 256;
      assertTrue(keys(s).toString(), FgStackValid.validate(s).isEmpty());
    });

    it("rejects an invalid stack id", () -> {
      assertTrue(keys(stack("bad id!", svc("docker.io/library/alpine:latest"))).contains("ff.stack.invalidId"));
    });

    it("rejects invalid service names", () -> {
      for (var name : List.of("../escape", "/absolute", "", "bad name", "bad/name", "..")) {
        var s = new FgStack().id("s");
        s.services.put(name, svc("docker.io/library/alpine:latest"));
        var vs = FgStackValid.validate(s);
        assertTrue(name, vs.stream().anyMatch(v -> v.key.equals("ff.stack.service.invalidName")));
      }
    });

    it("accepts a valid service name and rejects invalid ones directly", () -> {
      var out = FgErrors.create();
      FgServiceValid.validate("web-1", svc("docker.io/library/alpine:latest"), out);
      assertTrue(out.list().toString(), out.isEmpty());
      FgServiceValid.validate("../pwn", svc("docker.io/library/alpine:latest"), out);
      assertEquals(1, out.size());
      assertEquals("ff.stack.service.invalidName", out.list().get(0).key);
    });

    it("rejects a missing image", () -> {
      assertTrue(keys(stack("s", svc(null))).contains("ff.stack.service.image.required"));
    });

    it("rejects a malformed image reference", () -> {
      assertTrue(keys(stack("s", svc("Not An Image"))).contains("ff.stack.service.image.invalid"));
    });

    it("rejects short and unqualified image references", () -> {
      for (var ref : List.of("alpine", "alpine:latest", "library/alpine",
        "excalidraw/excalidraw:latest", "myregistry/repo")) {
        assertTrue(ref, keys(stack("s", svc(ref))).contains("ff.stack.service.image.invalid"));
      }
    });

    it("accepts explicit registry hosts including localhost and IPv6", () -> {
      for (var ref : List.of("docker.io/library/alpine:latest", "ghcr.io/org/img:tag",
        "registry.example.com:5000/repo:tag", "localhost/repo", "127.0.0.1:5000/repo",
        "[::1]:5000/repo")) {
        assertFalse(ref, keys(stack("s", svc(ref))).contains("ff.stack.service.image.invalid"));
      }
    });

    it("rejects an empty service list", () -> {
      assertTrue(keys(new FgStack().id("s")).contains("ff.stack.services.empty"));
    });

    it("rejects a bad volume spec and a missing host path", () -> {
      var s = stack("s", svc("docker.io/library/alpine:latest"));
      s.services.get("svc0").volumes = List.of("no-colon", "/does/not/exist:/data");
      var k = keys(s);
      assertTrue(k.contains("ff.stack.service.volumes.invalid"));
      assertTrue(k.contains("ff.stack.service.volumes.hostMissing"));
    });

    it("rejects a non-absolute guest path", () -> {
      var host = FgTest.freshDir("valid-vol2");
      var s = stack("s", svc("docker.io/library/alpine:latest"));
      s.services.get("svc0").volumes = List.of(host.getAbsolutePath() + ":data");
      assertTrue(keys(s).contains("ff.stack.service.volumes.guestAbsolute"));
    });

    it("rejects an invalid environment entry and duplicates", () -> {
      var s = stack("s", svc("docker.io/library/alpine:latest"));
      s.services.get("svc0").environment = List.of("1BAD=x", "FOO=a", "FOO=b");
      var k = keys(s);
      assertTrue(k.contains("ff.stack.service.environment.invalid"));
      assertTrue(k.contains("ff.stack.service.environment.duplicate"));
    });

    it("rejects an invalid restart policy", () -> {
      var s = stack("s", svc("docker.io/library/alpine:latest"));
      s.services.get("svc0").restart = "sometimes";
      assertTrue(keys(s).contains("ff.stack.service.restart.invalid"));
    });

    it("accepts empty and whitespace entrypoint/command arguments", () -> {
      var s = stack("s", svc("docker.io/library/alpine:latest"));
      s.services.get("svc0").entrypoint = List.of("/sbin/tini", "--", "entry.sh", "", "/app");
      s.services.get("svc0").command = List.of("", " ");
      assertTrue(keys(s).toString(), FgStackValid.validate(s).isEmpty());
    });

    it("rejects null and NUL entrypoint/command arguments and blank dependencies", () -> {
      var s = stack("s", svc("docker.io/library/alpine:latest"));
      s.services.get("svc0").entrypoint = java.util.Arrays.asList("/bin/app", null);
      s.services.get("svc0").command = List.of("bad\0arg");
      s.services.get("svc0").depends_on = List.of(" ");
      var k = keys(s);
      assertTrue(k.contains("ff.stack.service.list.invalid"));
      assertTrue(k.contains("ff.stack.service.list.blank"));
    });

    it("accepts an absolute or blank service working_dir", () -> {
      var absolute = stack("s", svc("docker.io/library/alpine:latest"));
      absolute.services.get("svc0").working_dir = "/workspace";
      assertTrue(keys(absolute).toString(), FgStackValid.validate(absolute).isEmpty());
      var blank = stack("s", svc("docker.io/library/alpine:latest"));
      blank.services.get("svc0").working_dir = "   ";
      assertTrue(keys(blank).toString(), FgStackValid.validate(blank).isEmpty());
    });

    it("rejects a relative service working_dir", () -> {
      var s = stack("s", svc("docker.io/library/alpine:latest"));
      s.services.get("svc0").working_dir = "workspace";
      var v = FgStackValid.validate(s).stream()
        .filter(x -> x.key.equals("ff.stack.service.workingDir.relative"))
        .findFirst().orElseThrow();
      assertEquals("services.svc0.working_dir", v.name);
      assertEquals("workspace", v.params.get("0"));
    });

    it("rejects bad resources", () -> {
      var s = stack("s", svc("docker.io/library/alpine:latest"));
      s.services.get("svc0").resources = new FgResources();
      s.services.get("svc0").resources.vcpus = 0;
      s.services.get("svc0").resources.ramMib = 64;
      var k = keys(s);
      assertTrue(k.contains("ff.stack.resources.vcpus"));
      assertTrue(k.contains("ff.stack.resources.ramMib"));
    });

    it("rejects an unknown depends_on target", () -> {
      var s = stack("s", svc("docker.io/library/alpine:latest"));
      s.services.get("svc0").depends_on = List.of("nope");
      assertTrue(keys(s).contains("ff.stack.service.dependsOn.unknown"));
    });

    it("rejects a dependency cycle", () -> {
      var a = svc("docker.io/library/alpine:latest");
      var b = svc("docker.io/library/alpine:latest");
      a.depends_on = List.of("svc1");
      b.depends_on = List.of("svc0");
      var s = stack("s", a, b);
      assertTrue(keys(s).contains("ff.stack.services.cyclic"));
    });

    it("carries a name and positional params for the UI", () -> {
      var vs = FgStackValid.validate(stack("bad id!", svc("docker.io/library/alpine:latest")));
      var v = vs.stream().filter(x -> x.key.equals("ff.stack.invalidId")).findFirst().orElseThrow();
      assertEquals("id", v.name);
      assertNotNull(v.params);
    });

    it("builds validation exceptions with the same keys, names, params and order", () -> {
      var idEx = FgStackValid.invalidId("bad id!");
      assertEquals("Invalid stack id", idEx.getMessage());
      assertEquals(1, idEx.validations.size());
      var idRv = idEx.validations.get(0);
      assertEquals("ff.stack.invalidId", idRv.key);
      assertEquals("id", idRv.name);
      assertEquals("bad id!", idRv.params.get("0"));

      var errors = FgErrors.create();
      errors.add(FgStackValid.KEY_INVALID_ID, "id", "bad");
      errors.add(FgServiceValid.KEY_INVALID_NAME, "services", "bad name");
      var defEx = FgStackValid.invalidDefinition(errors);
      assertEquals("Invalid stack definition: 2 error(s)", defEx.getMessage());
      assertEquals(List.of("ff.stack.invalidId", "ff.stack.service.invalidName"),
        defEx.validations.stream().map(v -> v.key).toList());
      assertEquals("bad", defEx.validations.get(0).params.get("0"));
      assertEquals("bad name", defEx.validations.get(1).params.get("0"));

      var bridgeEx = FgStackValid.unknownBridge("br0");
      assertEquals("Unknown Linux bridge: br0", bridgeEx.getMessage());
      var bridgeRv = bridgeEx.validations.get(0);
      assertEquals("ff.stack.unknownBridge", bridgeRv.key);
      assertEquals("bridge", bridgeRv.name);
      assertEquals("br0", bridgeRv.params.get("0"));

      var nameEx = FgServiceValid.invalidName("bad name");
      assertEquals("Invalid service name", nameEx.getMessage());
      var nameRv = nameEx.validations.get(0);
      assertEquals("ff.stack.service.invalidName", nameRv.key);
      assertEquals("services", nameRv.name);
      assertEquals("bad name", nameRv.params.get("0"));
    });

    it("builds conflict and identifier exceptions with existing messages and causes", () -> {
      var runEx = FgStackValid.stackRunning("stack-1", "app");
      assertTrue(runEx instanceof FgConflictException);
      assertEquals("Stack service is running: stack-1/app", runEx.getMessage());
      var runRv = runEx.validations.get(0);
      assertEquals("ff.stack.running", runRv.key);
      assertEquals("status", runRv.name);
      assertEquals("app", runRv.params.get("0"));

      var missingStack = FgStackValid.noSuchStack("missing");
      assertTrue(missingStack instanceof IllegalArgumentException);
      assertEquals("No such stack: missing", missingStack.getMessage());

      var missingService = FgServiceValid.noSuchService("app");
      assertTrue(missingService instanceof IllegalArgumentException);
      assertEquals("No such service: app", missingService.getMessage());

      var cause = new RuntimeException("boom");
      var unreadable = FgStackValid.unreadableDefinition("id", "/tmp/stack.json", cause);
      assertTrue(unreadable instanceof IllegalStateException);
      assertEquals("Unable to read stack definition [id] from [/tmp/stack.json]: boom", unreadable.getMessage());
      assertEquals(cause, unreadable.getCause());

      var empty = FgStackValid.emptyDefinition("id", "/tmp/stack.json");
      assertEquals("Unable to read stack definition [id] from [/tmp/stack.json]: file is empty", empty.getMessage());

      var wrapped = FgStackValid.invalidDefinition("id", "/tmp/stack.json",
        FgStackValid.invalidId("bad id!"));
      assertEquals("Invalid stack definition [id] at [/tmp/stack.json]: Invalid stack id", wrapped.getMessage());
      assertEquals("ff.stack.invalidId", wrapped.validations.get(0).key);
      assertEquals("bad id!", wrapped.validations.get(0).params.get("0"));
    });
  }
}
