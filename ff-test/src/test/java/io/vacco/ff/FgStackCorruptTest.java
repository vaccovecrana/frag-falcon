package io.vacco.ff;

import com.google.gson.Gson;
import io.vacco.ff.api.FgApiHdl;
import io.vacco.ff.schema.FgStackState;
import io.vacco.ff.service.FgStackSvc;
import io.vacco.ff.service.FgValidationException;
import io.vacco.ff.util.FgIo;
import jakarta.ws.rs.core.Response;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Files;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgStackCorruptTest {

  private static final Gson G = new Gson();

  private static File writeStack(File vmDir, String id, String content) throws Exception {
    var dir = new File(vmDir, id);
    Files.createDirectories(dir.toPath());
    var file = new File(dir, "stack.json");
    Files.writeString(file.toPath(), content);
    return file;
  }

  static {
    it("isolates corrupt and invalid stack definitions in list and status", () -> {
      var vmDir = FgTest.freshDir("corrupt-list");
      var ociDir = FgTest.freshDir("corrupt-list-oci");
      var badJson = writeStack(vmDir, "bad-json", "{not valid json");
      var badIds = writeStack(vmDir, "bad-ids",
        "{\"id\":\"other\",\"services\":{\"app\":{\"image\":\"docker.io/library/alpine:latest\"}}}");
      writeStack(vmDir, "empty-stack", "");
      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        svc.save(FgTest.stack("good-stack", "app"));

        var list = svc.list();
        assertEquals(4, list.size());
        var good = list.stream().filter(s -> s.id.equals("good-stack")).findFirst().orElseThrow();
        assertEquals(FgStackState.stopped, good.state);
        assertNull(good.error);
        assertEquals(1, good.services.size());

        for (var id : new String[]{"bad-json", "bad-ids", "empty-stack"}) {
          var failed = list.stream().filter(s -> s.id.equals(id)).findFirst().orElseThrow();
          assertEquals(id, FgStackState.failed, failed.state);
          assertNotNull(id, failed.error);
          assertTrue(id, failed.error.contains(id));
          assertTrue(id + " should not expose services: " + failed.services, failed.services.isEmpty());
        }

        var jsonStatus = svc.status("bad-json");
        assertEquals("bad-json", FgStackState.failed, jsonStatus.state);
        assertTrue(jsonStatus.error, jsonStatus.error.contains("bad-json"));
        assertTrue(jsonStatus.error, jsonStatus.error.contains("stack.json"));

        var idsStatus = svc.status("bad-ids");
        assertEquals(FgStackState.failed, idsStatus.state);
        assertTrue(idsStatus.error, idsStatus.error.contains("Invalid stack definition"));

        var resp = new FgApiHdl(svc).apiV1StackGet();
        assertEquals(Response.Status.OK, resp.status);
        assertNull(resp.body.error);
        assertEquals(4, resp.body.stacks.size());
        assertTrue(resp.body.stacks.stream().anyMatch(s -> s.id.equals("good-stack")));
        assertTrue(resp.body.stacks.stream().anyMatch(s ->
          s.id.equals("bad-json") && s.state == FgStackState.failed && s.error != null));

        var ex = assertThrows(IllegalArgumentException.class, () -> svc.status("missing-stack"));
        assertTrue(ex.getMessage().contains("No such stack"));
      }
    });

    it("rejects lifecycle operations on corrupt stacks with actionable errors", () -> {
      var vmDir = FgTest.freshDir("corrupt-lifecycle");
      var ociDir = FgTest.freshDir("corrupt-lifecycle-oci");
      var badJson = writeStack(vmDir, "bad-json", "{not valid json");
      writeStack(vmDir, "bad-ids",
        "{\"id\":\"other\",\"services\":{\"app\":{\"image\":\"docker.io/library/alpine:latest\"}}}");
      try (var svc = new FgStackSvc(vmDir, ociDir, G)) {
        var jsonMessages = new java.util.ArrayList<String>();
        for (Runnable op : new Runnable[]{
          () -> svc.start("bad-json"), () -> svc.stop("bad-json"),
          () -> svc.update("bad-json"), () -> svc.delete("bad-json"),
          () -> svc.load("bad-json")
        }) {
          var ex = assertThrows(IllegalStateException.class, op::run);
          jsonMessages.add(ex.getMessage());
        }
        for (var msg : jsonMessages) {
          assertTrue(msg, msg.contains("bad-json"));
          assertTrue(msg, msg.contains("Unable to read stack definition"));
          assertTrue(msg, msg.contains("stack.json"));
        }
        assertTrue(badJson.isFile());
        assertTrue(FgTest.activeKeys(svc).isEmpty());

        for (Runnable op : new Runnable[]{
          () -> svc.start("bad-ids"), () -> svc.stop("bad-ids"),
          () -> svc.update("bad-ids"), () -> svc.delete("bad-ids")
        }) {
          var ex = assertThrows(FgValidationException.class, op::run);
          assertTrue(ex.getMessage(), ex.getMessage().contains("bad-ids"));
          assertTrue(ex.getMessage(), ex.getMessage().contains("stack.json"));
          assertTrue(ex.validations.stream().anyMatch(v -> v.key.equals("ff.stack.invalidId")));
        }
        assertTrue(new File(vmDir, "bad-ids/stack.json").isFile());
        assertTrue(FgTest.activeKeys(svc).isEmpty());
        FgIo.delete(new File(vmDir, "bad-json"));
      }
    });
  }
}
