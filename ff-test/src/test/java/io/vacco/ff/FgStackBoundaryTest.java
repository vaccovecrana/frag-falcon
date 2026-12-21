package io.vacco.ff;

import com.google.gson.Gson;
import io.vacco.ff.schema.FgService;
import io.vacco.ff.schema.FgStack;
import io.vacco.ff.service.FgStackSvc;
import io.vacco.ff.service.FgValidationException;
import io.vacco.ff.util.FgIo;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;
import java.util.List;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgStackBoundaryTest {

  private static final Gson G = new Gson();

  private static void assertValidationKey(Runnable op, String key) {
    var e = assertThrows(FgValidationException.class, op::run);
    assertTrue(e.getMessage(), e.validations.stream().anyMatch(v -> v.key.equals(key)));
  }

  static {
    it("rejects invalid stack ids at every entry point without touching traversal targets", () -> {
      var vmDir = FgTest.freshDir("boundary-vm");
      var ociDir = FgTest.freshDir("boundary-oci");
      var victim = FgTest.freshDir("boundary-victim");
      var victimStack = new File(victim, "stack.json");
      var victimFile = new File(victim, "keep.txt");
      FgIo.toJson(FgTest.stack("boundary-victim", "app"), victimStack, G);
      Files.writeString(victimFile.toPath(), "keep");

      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        svc.save(FgTest.stack("safe", "app"));
        var invalidIds = List.of("../boundary-victim", victim.getAbsolutePath(), "", "..", ".", "bad id!");
        for (var id : invalidIds) {
          assertValidationKey(() -> svc.load(id), "ff.stack.invalidId");
          assertValidationKey(() -> svc.status(id), "ff.stack.invalidId");
          assertValidationKey(() -> svc.start(id), "ff.stack.invalidId");
          assertValidationKey(() -> svc.stop(id), "ff.stack.invalidId");
          assertValidationKey(() -> svc.update(id), "ff.stack.invalidId");
          assertValidationKey(() -> svc.logs(id), "ff.stack.invalidId");
          assertValidationKey(() -> svc.delete(id), "ff.stack.invalidId");
          assertValidationKey(() -> svc.logsDelete(id, "app"), "ff.stack.invalidId");
          assertValidationKey(() -> svc.stackDir(id), "ff.stack.invalidId");
          assertValidationKey(() -> svc.serviceDir(id, "app"), "ff.stack.invalidId");
        }
        assertTrue(victimStack.isFile());
        assertTrue(victimFile.isFile());
        assertTrue(FgTest.activeKeys(svc).isEmpty());
      }
    });

    it("rejects invalid service names before any service path is constructed", () -> {
      var vmDir = FgTest.freshDir("boundary-svc");
      var ociDir = FgTest.freshDir("boundary-svc-oci");
      var victim = FgTest.freshDir("boundary-svc-victim");
      var victimFile = new File(victim, "keep.txt");
      Files.writeString(victimFile.toPath(), "keep");

      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        svc.save(FgTest.stack("safe", "app"));
        var invalidNames = List.of("../../boundary-svc-victim", "../pwn", victim.getAbsolutePath(), "", "bad name", "bad/name", "..");
        for (var name : invalidNames) {
          var stack = new FgStack().id("invalid-name");
          var s = new FgService();
          s.image = "docker.io/library/alpine:latest";
          s.restart = "no";
          stack.services.put(name, s);
          assertValidationKey(() -> svc.save(stack), "ff.stack.service.invalidName");
          assertFalse(new File(vmDir, "invalid-name").exists());
          assertValidationKey(() -> svc.serviceDir("safe", name), "ff.stack.service.invalidName");
          assertValidationKey(() -> svc.logsDelete("safe", name), "ff.stack.service.invalidName");
          assertValidationKey(() -> svc.toVm(stack, name), "ff.stack.service.invalidName");
        }
        assertTrue(victimFile.isFile());
        assertTrue(FgTest.activeKeys(svc).isEmpty());
      }
    });

    it("rejects a tampered persisted service name before any filesystem access", () -> {
      var vmDir = FgTest.freshDir("boundary-tampered");
      var ociDir = FgTest.freshDir("boundary-tampered-oci");
      var victim = FgTest.freshDir("boundary-tampered-victim");
      var victimFile = new File(victim, "keep.txt");
      Files.writeString(victimFile.toPath(), "keep");
      var tamperedDir = new File(vmDir, "tampered");
      FgIo.mkDirs(tamperedDir);
      var stack = FgTest.stack("tampered", "unused");
      stack.services.clear();
      var s = new FgService();
      s.image = "docker.io/library/alpine:latest";
      stack.services.put("../../boundary-tampered-victim", s);
      FgIo.toJson(stack, new File(tamperedDir, "stack.json"), G);

      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        var status = svc.status("tampered");
        assertEquals(io.vacco.ff.schema.FgStackState.failed, status.state);
        assertNotNull(status.error);
        assertTrue(status.error.contains("Invalid stack definition"));
        assertTrue(status.services.isEmpty());
        assertValidationKey(() -> svc.load("tampered"), "ff.stack.service.invalidName");
        assertValidationKey(() -> svc.start("tampered"), "ff.stack.service.invalidName");
        assertValidationKey(() -> svc.stop("tampered"), "ff.stack.service.invalidName");
        assertValidationKey(() -> svc.update("tampered"), "ff.stack.service.invalidName");
        assertValidationKey(() -> svc.logs("tampered"), "ff.stack.service.invalidName");
        assertValidationKey(() -> svc.delete("tampered"), "ff.stack.service.invalidName");
        assertTrue(victimFile.isFile());
        assertTrue(new File(tamperedDir, "stack.json").isFile());
        assertTrue(FgTest.activeKeys(svc).isEmpty());
      }
    });
  }
}
