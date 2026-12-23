package io.vacco.ff;

import io.vacco.ff.oci.FgEnvVar;
import io.vacco.ff.oci.FgImage;
import io.vacco.ff.schema.FgVm;
import io.vacco.ff.service.FgVmLaunch;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.io.File;
import java.util.List;

import static j8spec.J8Spec.it;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Regression: an OCI image whose config carries an empty {@code WorkingDir}
 * (e.g. grycap/cowsay) must not produce {@code --workdir ""}; the launcher must
 * omit {@code --workdir} so {@code fg_vmm} defaults to {@code "/"}. The guest
 * init {@code chdir("")} fails and exits before the workload runs, so the VM
 * appears to hang with no console output.
 */
@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgVmLaunchTest {

  private static FgVm vmWith(String workingDir) {
    var vm = new FgVm();
    vm.tag.id = "t";
    vm.image = new FgImage();
    vm.image.source = "x";
    vm.image.workingDir = workingDir;
    vm.machine = new io.vacco.ff.schema.FgVmMachine();
    vm.machine.effective();
    return vm;
  }

  private static String workdirOf(FgVm vm) {
    var args = FgVmLaunch.args(vm, new File("/tmp/none"));
    int i = args.indexOf("--workdir");
    return i >= 0 ? args.get(i + 1) : null;
  }

  static {
    it("omits --workdir for an empty image working dir", () -> {
      var vm = vmWith("");
      assertNull(FgVmLaunch.workingDir(vm));
      assertNull(workdirOf(vm));
    });

    it("omits --workdir for a blank image working dir", () -> {
      var vm = vmWith("   ");
      assertNull(FgVmLaunch.workingDir(vm));
      assertNull(workdirOf(vm));
    });

    it("omits --workdir for a null image working dir", () -> {
      var vm = vmWith(null);
      assertNull(FgVmLaunch.workingDir(vm));
      assertNull(workdirOf(vm));
    });

    it("keeps an explicit image working dir", () -> {
      assertEquals("/srv/app", workdirOf(vmWith("/srv/app")));
    });

    it("uses service working_dir over the image working dir", () -> {
      var vm = vmWith("/srv/image");
      vm.workingDir = "/workspace";
      assertEquals("/workspace", FgVmLaunch.workingDir(vm));
      assertEquals("/workspace", workdirOf(vm));
    });

    it("inherits image working dir when service working_dir is blank or null", () -> {
      var blank = vmWith("/srv/image");
      blank.workingDir = "   ";
      assertEquals("/srv/image", FgVmLaunch.workingDir(blank));
      var nil = vmWith("/srv/image");
      nil.workingDir = null;
      assertEquals("/srv/image", FgVmLaunch.workingDir(nil));
    });

    it("uses service working_dir when image has none", () -> {
      var vm = vmWith(null);
      vm.workingDir = "/workspace";
      assertEquals("/workspace", workdirOf(vm));
    });

    it("emits --workdir exactly once with the resolved value", () -> {
      var vm = vmWith("/srv/image");
      vm.workingDir = "/workspace";
      var args = FgVmLaunch.args(vm, new File("/tmp/none"));
      int count = 0;
      String value = null;
      for (int i = 0; i < args.size(); i++) {
        if ("--workdir".equals(args.get(i))) {
          count++;
          value = args.get(i + 1);
        }
      }
      assertEquals(1, count);
      assertEquals("/workspace", value);
    });

    it("emits the default log-line cap", () -> {
      var vm = vmWith(null);
      var args = FgVmLaunch.args(vm, new File("/tmp/none"));
      int i = args.indexOf("--log-lines");
      assertTrue(i >= 0);
      assertEquals(Integer.toString(FgVmLaunch.LOG_LINES_DEFAULT), args.get(i + 1));
    });

    it("emits the full command from entrypoint + cmd", () -> {
      var vm = vmWith(null);
      vm.image.entryPoint = new String[]{"/bin/sh", "-c"};
      vm.image.cmd = new String[]{"echo hi"};
      assertEquals(List.of("/bin/sh", "-c", "echo hi"), FgVmLaunch.command(vm));
    });

    it("keeps the image entrypoint when a service command overrides Cmd", () -> {
      var vm = vmWith(null);
      vm.image.entryPoint = new String[]{"/bin/app"};
      vm.image.cmd = null;
      vm.command = List.of("--api-host=0.0.0.0", "--data-dir=/data/app");
      assertEquals(
        List.of("/bin/app", "--api-host=0.0.0.0", "--data-dir=/data/app"),
        FgVmLaunch.command(vm)
      );
    });

    it("service command replaces image Cmd but keeps image entrypoint", () -> {
      var vm = vmWith(null);
      vm.image.entryPoint = new String[]{"/entry"};
      vm.image.cmd = new String[]{"default-cmd"};
      vm.command = List.of("custom");
      assertEquals(List.of("/entry", "custom"), FgVmLaunch.command(vm));
    });

    it("service entrypoint replaces image entrypoint and keeps image Cmd", () -> {
      var vm = vmWith(null);
      vm.image.entryPoint = new String[]{"/entry"};
      vm.image.cmd = new String[]{"default-cmd"};
      vm.entrypoint = List.of("/other");
      assertEquals(List.of("/other", "default-cmd"), FgVmLaunch.command(vm));
    });

    it("service entrypoint + command both override the image", () -> {
      var vm = vmWith(null);
      vm.image.entryPoint = new String[]{"/entry"};
      vm.image.cmd = new String[]{"default-cmd"};
      vm.entrypoint = List.of("/other");
      vm.command = List.of("custom");
      assertEquals(List.of("/other", "custom"), FgVmLaunch.command(vm));
    });

    it("preserves an empty entrypoint argument through command and launcher args", () -> {
      var vm = vmWith(null);
      vm.image.entryPoint = new String[]{
        "/sbin/tini", "--", "/usr/local/bin/crow-entrypoint.sh", "", "/bin/crow-agent"
      };
      var expected = List.of(
        "/sbin/tini", "--", "/usr/local/bin/crow-entrypoint.sh", "", "/bin/crow-agent"
      );
      assertEquals(expected, FgVmLaunch.command(vm));
      var args = FgVmLaunch.args(vm, new File("/tmp/none"));
      var idx = args.indexOf("--");
      assertTrue(idx >= 0);
      assertEquals(expected, args.subList(idx + 1, args.size()));
    });

    it("preserves empty and whitespace service override arguments", () -> {
      var vm = vmWith(null);
      vm.image.entryPoint = new String[]{"/entry"};
      vm.command = List.of("", " ");
      assertEquals(List.of("/entry", "", " "), FgVmLaunch.command(vm));
    });

    it("uses the image Cmd alone when the image has no entrypoint", () -> {
      var vm = vmWith(null);
      vm.image.entryPoint = null;
      vm.image.cmd = new String[]{"cmd", "arg"};
      assertEquals(List.of("cmd", "arg"), FgVmLaunch.command(vm));
    });

    it("an empty service entrypoint clears the image entrypoint", () -> {
      var vm = vmWith(null);
      vm.image.entryPoint = new String[]{"/entry"};
      vm.image.cmd = new String[]{"default-cmd"};
      vm.entrypoint = List.of();
      assertEquals(List.of("default-cmd"), FgVmLaunch.command(vm));
    });

    it("falls back to /bin/sh when nothing is set", () -> {
      var vm = vmWith(null);
      vm.image.entryPoint = null;
      vm.image.cmd = null;
      assertEquals(List.of("/bin/sh"), FgVmLaunch.command(vm));
    });

    it("service environment overrides a pre-baked image variable (PATH)", () -> {
      var vm = vmWith(null);
      vm.image.env = List.of(FgEnvVar.of("PATH", "/image/bin"), FgEnvVar.of("LANG", "C"));
      vm.env = List.of(FgEnvVar.of("PATH", "/custom/bin"));
      assertEquals(List.of("PATH=/custom/bin", "LANG=C"), FgVmLaunch.env(vm));
    });

    it("merges image env with new service keys, image order preserved", () -> {
      var vm = vmWith(null);
      vm.image.env = List.of(FgEnvVar.of("PATH", "/image/bin"));
      vm.env = List.of(FgEnvVar.of("FOO", "bar"), FgEnvVar.of("BAZ", "qux"));
      assertEquals(List.of("PATH=/image/bin", "FOO=bar", "BAZ=qux"), FgVmLaunch.env(vm));
    });

    it("keeps image env when the service adds none", () -> {
      var vm = vmWith(null);
      vm.image.env = List.of(FgEnvVar.of("PATH", "/image/bin"));
      assertEquals(List.of("PATH=/image/bin"), FgVmLaunch.env(vm));
    });

    it("emits a bare service key as an empty value", () -> {
      var vm = vmWith(null);
      vm.env = List.of(FgEnvVar.of("FOO", null));
      assertEquals(List.of("FOO="), FgVmLaunch.env(vm));
    });

    it("a bare service key overrides an image value with empty", () -> {
      var vm = vmWith(null);
      vm.image.env = List.of(FgEnvVar.of("FOO", "image"));
      vm.env = List.of(FgEnvVar.of("FOO", null));
      assertEquals(List.of("FOO="), FgVmLaunch.env(vm));
    });

    it("preserves an explicit empty value", () -> {
      var vm = vmWith(null);
      vm.env = List.of(FgEnvVar.of("FOO", ""));
      assertEquals(List.of("FOO="), FgVmLaunch.env(vm));
    });

    it("emits each merged env var exactly once via args", () -> {
      var vm = vmWith(null);
      vm.image.env = List.of(FgEnvVar.of("PATH", "/image/bin"));
      vm.env = List.of(FgEnvVar.of("PATH", "/custom/bin"), FgEnvVar.of("FOO", "bar"));
      var args = FgVmLaunch.args(vm, new File("/tmp/none"));
      var envs = new java.util.ArrayList<String>();
      for (int i = 0; i < args.size(); i++) {
        if ("--env".equals(args.get(i))) {
          envs.add(args.get(i + 1));
        }
      }
      assertEquals(List.of("PATH=/custom/bin", "FOO=bar"), envs);
    });
  }
}
