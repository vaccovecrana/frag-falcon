package io.vacco.ff.service;

import io.vacco.ff.FgTest;
import io.vacco.ff.schema.FgNetConfig;
import io.vacco.ff.schema.FgVm;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgVmStartFailureTest {

  private static FgVm vmFor(String vmid, String tap) {
    var vm = new FgVm();
    vm.tag.id = vmid;
    vm.tag.label = vmid;
    vm.network = FgNetConfig.of("virbr0", tap, FgVmId.macString(vmid));
    return vm;
  }

  private static FgVmSvc.FgStartOps ops(
    int spawnRc, int pid, List<String> tapsUp, List<String> tapsDown,
    long timeoutMs, long pollMs) {
    return new FgVmSvc.FgStartOps() {
      @Override
      public int spawn(String vmid, List<String> args, Path log) {
        return spawnRc;
      }

      @Override
      public int pidOf(String vmid) {
        return pid;
      }

      @Override
      public void tapUp(String tapName, String bridge) {
        tapsUp.add(tapName);
      }

      @Override
      public void tapDown(String tapName) {
        tapsDown.add(tapName);
      }

      @Override
      public long timeoutMs() {
        return timeoutMs;
      }

      @Override
      public long pollMs() {
        return pollMs;
      }
    };
  }

  static {
    it("throws on launcher discovery timeout and rolls back the TAP", () -> {
      var vmid = "start-timeout";
      var tap = FgVmId.tapName(vmid);
      var vmRoot = FgTest.freshDir("vm-start-timeout");
      var up = new ArrayList<String>();
      var down = new ArrayList<String>();
      var ex = assertThrows(IllegalStateException.class,
        () -> FgVmSvc.launch(vmFor(vmid, tap), vmRoot, ops(0, -1, up, down, 80, 5)));
      assertTrue(ex.getMessage(), ex.getMessage().contains("did not publish its process name"));
      assertTrue(ex.getMessage(), ex.getMessage().contains(vmid));
      assertEquals(List.of(tap), up);
      assertEquals(List.of(tap), down);
      assertEquals(0, ex.getSuppressed().length);
    });

    it("rolls back the TAP when spawn fails", () -> {
      var vmid = "start-spawnfail";
      var tap = FgVmId.tapName(vmid);
      var vmRoot = FgTest.freshDir("vm-start-spawnfail");
      var up = new ArrayList<String>();
      var down = new ArrayList<String>();
      var ex = assertThrows(IllegalStateException.class,
        () -> FgVmSvc.launch(vmFor(vmid, tap), vmRoot, ops(-1, -1, up, down, 100, 5)));
      assertTrue(ex.getMessage(), ex.getMessage().contains("failed to spawn launcher"));
      assertTrue(ex.getMessage(), ex.getMessage().contains(vmid));
      assertEquals(List.of(tap), up);
      assertEquals(List.of(tap), down);
    });

    it("preserves the primary error when TAP rollback also fails", () -> {
      var vmid = "start-doublefail";
      var tap = FgVmId.tapName(vmid);
      var vmRoot = FgTest.freshDir("vm-start-doublefail");
      var ops = new FgVmSvc.FgStartOps() {
        @Override
        public int spawn(String vmid, List<String> args, Path log) {
          throw new AssertionError("spawn should not run when tap-up fails");
        }

        @Override
        public int pidOf(String vmid) {
          return -1;
        }

        @Override
        public void tapUp(String tapName, String bridge) {
          throw new IllegalStateException("tap-up failed");
        }

        @Override
        public void tapDown(String tapName) {
          throw new IllegalStateException("tap-down failed");
        }

        @Override
        public long timeoutMs() {
          return 100;
        }

        @Override
        public long pollMs() {
          return 5;
        }
      };
      var ex = assertThrows(IllegalStateException.class,
        () -> FgVmSvc.launch(vmFor(vmid, tap), vmRoot, ops));
      assertEquals("tap-up failed", ex.getMessage());
      assertEquals(1, ex.getSuppressed().length);
      assertEquals("tap-down failed", ex.getSuppressed()[0].getMessage());
    });

    it("restores the interrupt flag and throws when discovery is interrupted", () -> {
      var vmid = "start-interrupt";
      var vmRoot = FgTest.freshDir("vm-start-interrupt");
      var entered = new CountDownLatch(1);
      var ops = new FgVmSvc.FgStartOps() {
        @Override
        public int spawn(String vmid, List<String> args, Path log) {
          return 0;
        }

        @Override
        public int pidOf(String vmid) {
          entered.countDown();
          return -1;
        }

        @Override
        public void tapUp(String tapName, String bridge) {
        }

        @Override
        public void tapDown(String tapName) {
        }

        @Override
        public long timeoutMs() {
          return 5000;
        }

        @Override
        public long pollMs() {
          return 50;
        }
      };
      var failure = new AtomicReference<Throwable>();
      var interrupted = new AtomicBoolean();
      var t = new Thread(() -> {
        try {
          FgVmSvc.launch(vmFor(vmid, null), vmRoot, ops);
        } catch (Throwable e) {
          failure.set(e);
          interrupted.set(Thread.currentThread().isInterrupted());
        }
      });
      t.start();
      assertTrue(entered.await(2, TimeUnit.SECONDS));
      t.interrupt();
      t.join(2000);
      assertFalse(t.isAlive());
      assertTrue(String.valueOf(failure.get()), failure.get() instanceof IllegalStateException);
      assertTrue(failure.get().getMessage().contains("interrupted"));
      assertTrue("expected the thread interrupt flag to be restored", interrupted.get());
    });

    it("builds VM lifecycle exceptions with existing messages and causes", () -> {
      var vmid = "vm-factory";
      var spawn = FgVmValid.spawnFailed(vmid, 3);
      assertEquals(IllegalStateException.class, spawn.getClass());
      assertEquals("failed to spawn launcher for vm-factory (spawn returned 3)", spawn.getMessage());
      var timeout = FgVmValid.launcherDiscoveryTimeout(vmid, 2000, new java.io.File("/tmp/vm.log"));
      assertTrue(timeout.getMessage().contains("did not publish its process name"));
      var cause = new InterruptedException("stop");
      var interrupted = FgVmValid.launcherDiscoveryInterrupted(vmid, cause);
      assertEquals(cause, interrupted.getCause());
      var first = FgVmValid.terminateFailed(vmid, 42, 1);
      var second = FgVmValid.tapStillExists("ff0");
      var failed = FgVmValid.stopFailed(vmid, List.of(first, second));
      assertEquals("Failed to stop VM [" + vmid + "]: " + first.getMessage() + "; " + second.getMessage(), failed.getMessage());
      assertEquals(2, failed.getSuppressed().length);
      assertEquals(first, failed.getSuppressed()[0]);
      assertEquals(second, failed.getSuppressed()[1]);
    });
  }
}
