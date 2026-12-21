package io.vacco.ff;

import com.google.gson.Gson;
import io.vacco.ff.net.FgProc;
import io.vacco.ff.schema.FgService;
import io.vacco.ff.schema.FgStack;
import io.vacco.ff.schema.FgVmState;
import io.vacco.ff.service.FgStackSvc;
import io.vacco.ff.service.FgVmId;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.util.List;

import static io.vacco.ff.FgTest.log;
import static j8spec.J8Spec.it;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgStackReAdoptTest {

  private static final Gson G = new Gson();

  static {
    it("re-adopts a running VM after the hypervisor service closes", () -> {
      var vmDir = FgTest.freshDir("m5readopt");
      var ociDir = FgTest.freshDir("m5readopt-oci");
      var stackId = "m5readopt";
      var service = "svc";
      var vmid = FgVmId.of(stackId, service);
      var stack = new FgStack().id(stackId);
      var s = new FgService();
      s.image = "docker.io/library/alpine:latest";
      s.restart = "always";
      s.command = List.of("/bin/sh", "-c", "echo readopt-ok; sleep 8");
      stack.services.put(service, s);

      FgStackSvc svc1 = null;
      FgStackSvc svc2 = null;
      try {
        svc1 = new FgStackSvc(vmDir, ociDir, G);
        svc1.save(stack);
        svc1.start(stackId);

        var pid = -1;
        for (int i = 0; i < 300 && pid <= 0; i++) {
          var ss = svc1.status(stackId).services.get(service);
          if (ss != null && ss.state == FgVmState.running && ss.pid > 0) {
            pid = ss.pid;
          } else {
            Thread.sleep(100);
          }
        }
        log.info("libkrun: re-adopt original pid={}", pid);
        assertTrue("expected the stack VM to start", pid > 0);
        assertTrue("expected fg_vmm alive before hypervisor close", FgProc.isAlive(pid));

        svc1.close();
        svc1 = null;

        assertTrue("expected fg_vmm to survive hypervisor close", FgProc.isAlive(pid));
        assertEquals("expected the same launcher process to remain discoverable", pid, FgProc.pidOf(vmid));

        svc2 = new FgStackSvc(vmDir, ociDir, G);

        var adopted = svc2.status(stackId).services.get(service);
        assertNotNull("expected service status", adopted);
        assertEquals("expected the re-adopted VM to report running", FgVmState.running, adopted.state);
        assertEquals("expected the re-adopted VM to keep its pid", pid, adopted.pid);

        var logs = "";
        for (int i = 0; i < 100 && !logs.contains("readopt-ok"); i++) {
          logs = svc2.logs(stackId).getOrDefault(service, "");
          if (!logs.contains("readopt-ok")) {
            Thread.sleep(100);
          }
        }
        assertTrue("expected logs to remain intact after re-adoption: " + logs, logs.contains("readopt-ok"));

        var restartedPid = -1;
        for (int i = 0; i < 200 && restartedPid <= 0; i++) {
          var ss = svc2.status(stackId).services.get(service);
          if (ss != null && ss.state == FgVmState.running && ss.pid > 0 && ss.pid != pid) {
            restartedPid = ss.pid;
          } else {
            Thread.sleep(100);
          }
        }
        log.info("libkrun: re-adopt restarted pid={}", restartedPid);
        assertTrue("expected the supervisor to restart the re-adopted VM with a new pid",
          restartedPid > 0 && restartedPid != pid);
      } finally {
        if (svc2 != null) {
          try {
            svc2.stop(stackId);
          } catch (Exception e) {
            log.warn("libkrun: re-adopt cleanup stop failed", e);
          }
          svc2.close();
        }
        if (svc1 != null) {
          svc1.close();
        }
        for (int i = 0; i < 50; i++) {
          var leftover = FgProc.pidOf(vmid);
          if (leftover <= 0) {
            break;
          }
          FgProc.terminate(leftover);
          Thread.sleep(100);
        }
      }
    });
  }
}
