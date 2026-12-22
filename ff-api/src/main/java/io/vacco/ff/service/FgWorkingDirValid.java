package io.vacco.ff.service;

import io.vacco.ff.schema.FgVm;
import io.vacco.ff.schema.FgVolume;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;

public final class FgWorkingDirValid {

  public static final String
    MSG_MISSING = "Working directory [%s] does not exist in the guest rootfs; "
      + "create it in the image or mount it as a volume";

  public static IllegalStateException missing(String workingDir) {
    return new IllegalStateException(String.format(MSG_MISSING, workingDir));
  }

  public static void requireExists(FgVm vm, File vmRoot) {
    var workdir = FgVmLaunch.workingDir(vm);
    if (workdir == null) {
      return;
    }
    if (!workingDirExists(vm, vmRoot, workdir)) {
      throw missing(workdir);
    }
  }

  private static boolean workingDirExists(FgVm vm, File vmRoot, String workingDir) {
    if (!FgGuestPathValid.valid(workingDir)) {
      return false;
    }
    var guest = Paths.get(workingDir);
    if (guest.getNameCount() == 0) {
      return true;
    }
    var volumes = new ArrayList<FgVolume>(vm.volumes);
    volumes.sort(Comparator.comparingInt((FgVolume v) ->
      v.guestPath == null ? 0 : Paths.get(v.guestPath).normalize().getNameCount()
    ).reversed());
    for (var v : volumes) {
      if (v.guestPath == null || v.hostPath == null) {
        continue;
      }
      var volGuest = Paths.get(v.guestPath).normalize();
      if (guest.startsWith(volGuest)) {
        var rel = volGuest.relativize(guest);
        return Files.isDirectory(Paths.get(v.hostPath).resolve(rel).normalize());
      }
      if (volGuest.startsWith(guest)) {
        return true;
      }
    }
    var root = FgVmSvc.rootfsOf(vmRoot).toPath().toAbsolutePath().normalize();
    var target = root.resolve(guest.toString().substring(1)).normalize();
    return target.startsWith(root) && Files.isDirectory(target);
  }

  private FgWorkingDirValid() {
  }
}
