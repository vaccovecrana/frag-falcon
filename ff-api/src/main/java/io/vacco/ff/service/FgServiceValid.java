package io.vacco.ff.service;

import io.vacco.ff.oci.FgImageRef;
import io.vacco.ff.schema.FgService;

import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

public final class FgServiceValid {

  public static final Pattern SERVICE_NAME = Pattern.compile("[A-Za-z0-9-]+");
  private static final Pattern ENV_KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
  private static final String POLICY_ALWAYS = "always";
  private static final String POLICY_UNLESS_STOPPED = "unless-stopped";
  private static final String POLICY_ON_FAILURE = "on-failure";
  private static final String POLICY_NO = "no";
  private static final List<String> RESTART = List.of(POLICY_ALWAYS, POLICY_UNLESS_STOPPED, POLICY_ON_FAILURE, POLICY_NO);

  public static final String
    KEY_INVALID_NAME = "ff.stack.service.invalidName",
    KEY_MISSING = "ff.stack.service.missing",
    KEY_IMAGE_REQUIRED = "ff.stack.service.image.required",
    KEY_IMAGE_INVALID = "ff.stack.service.image.invalid",
    KEY_RESTART_INVALID = "ff.stack.service.restart.invalid",
    KEY_WORKING_DIR_RELATIVE = "ff.stack.service.workingDir.relative",
    KEY_WORKING_DIR_INVALID = "ff.stack.service.workingDir.invalid",
    KEY_VOLUMES_INVALID = "ff.stack.service.volumes.invalid",
    KEY_VOLUMES_GUEST_ABSOLUTE = "ff.stack.service.volumes.guestAbsolute",
    KEY_VOLUMES_GUEST_INVALID = "ff.stack.service.volumes.guestInvalid",
    KEY_VOLUMES_GUEST_ROOT = "ff.stack.service.volumes.guestRoot",
    KEY_VOLUMES_MODE = "ff.stack.service.volumes.mode",
    KEY_VOLUMES_DUPLICATE_GUEST = "ff.stack.service.volumes.duplicateGuest",
    KEY_VOLUMES_HOST_MISSING = "ff.stack.service.volumes.hostMissing",
    KEY_VOLUMES_HOST_INVALID = "ff.stack.service.volumes.hostInvalid",
    KEY_VOLUMES_HOST_NOT_DIRECTORY = "ff.stack.service.volumes.hostNotDirectory",
    KEY_ENVIRONMENT_INVALID = "ff.stack.service.environment.invalid",
    KEY_ENVIRONMENT_DUPLICATE = "ff.stack.service.environment.duplicate",
    KEY_LIST_BLANK = "ff.stack.service.list.blank",
    KEY_LIST_INVALID = "ff.stack.service.list.invalid",
    KEY_DEPENDS_ON_UNKNOWN = "ff.stack.service.dependsOn.unknown";

  public static final String
    MSG_INVALID_NAME = "Invalid service name",
    MSG_NO_SUCH_SERVICE = "No such service: %s";

  public static FgValidationException invalidName(String name) {
    return FgErrors.failure(
      MSG_INVALID_NAME,
      FgErrors.rv(KEY_INVALID_NAME, "services", String.valueOf(name))
    );
  }

  public static IllegalArgumentException noSuchService(String service) {
    return new IllegalArgumentException(String.format(MSG_NO_SUCH_SERVICE, service));
  }

  public static boolean validName(String name) {
    return name != null && !name.isBlank() && SERVICE_NAME.matcher(name).matches();
  }

  public static void requireName(String name) {
    if (!validName(name)) {
      throw invalidName(name);
    }
  }

  public static boolean restartEnabled(String policy) {
    return POLICY_ALWAYS.equals(policy)
      || POLICY_UNLESS_STOPPED.equals(policy)
      || POLICY_ON_FAILURE.equals(policy);
  }

  public static void validateName(String name, FgErrors errors) {
    if (!validName(name)) {
      errors.add(KEY_INVALID_NAME, "services", String.valueOf(name));
    }
  }

  public static void validate(String svcName, FgService svc, FgErrors errors) {
    if (!validName(svcName)) {
      errors.add(KEY_INVALID_NAME, "services", String.valueOf(svcName));
      return;
    }
    var path = "services." + svcName;
    if (svc == null) {
      errors.add(KEY_MISSING, path, svcName);
      return;
    }
    if (svc.image == null || svc.image.isBlank()) {
      errors.add(KEY_IMAGE_REQUIRED, path + ".image", svcName);
    } else if (!FgImageRef.isValid(svc.image)) {
      errors.add(KEY_IMAGE_INVALID, path + ".image", svc.image);
    }
    if (svc.restart != null && !svc.restart.isBlank() && !RESTART.contains(svc.restart)) {
      errors.add(KEY_RESTART_INVALID, path + ".restart", svc.restart);
    }
    if (svc.working_dir != null && !svc.working_dir.isBlank()) {
      validateWorkingDir(path + ".working_dir", svc.working_dir, errors);
    }
    validateVolumes(path, svc.volumes, errors);
    validateEnvironment(path, svc.environment, errors);
    validateLists(path, svc, errors);
    if (svc.resources != null) {
      FgResourcesValid.validate(path + ".resources", svc.resources, errors);
    }
  }

  private static void validateWorkingDir(String name, String workingDir, FgErrors errors) {
    if (!FgGuestPathValid.absolute(workingDir)) {
      errors.add(KEY_WORKING_DIR_RELATIVE, name, workingDir);
    } else if (FgGuestPathValid.hasControl(workingDir) || FgGuestPathValid.hasTraversal(workingDir)) {
      errors.add(KEY_WORKING_DIR_INVALID, name, workingDir);
    }
  }

  private static void validateVolumes(String path, List<String> volumes, FgErrors errors) {
    if (volumes == null) {
      return;
    }
    var guestPaths = new HashSet<String>();
    for (int i = 0; i < volumes.size(); i++) {
      var spec = volumes.get(i);
      var f = path + ".volumes[" + i + "]";
      FgVolumeValid.validateSpec(spec, f, errors);
      var guest = FgVolumeValid.guestOf(spec);
      if (FgVolumeValid.validGuest(guest)) {
        if (!guestPaths.add(FgGuestPathValid.normalized(guest))) {
          errors.add(KEY_VOLUMES_DUPLICATE_GUEST, f, guest);
        }
      }
    }
  }

  private static void validateEnvironment(String path, List<String> environment, FgErrors errors) {
    if (environment == null) {
      return;
    }
    var keys = new HashSet<String>();
    for (int i = 0; i < environment.size(); i++) {
      var entry = environment.get(i);
      var f = path + ".environment[" + i + "]";
      var k = entry == null ? "" : (entry.contains("=") ? entry.substring(0, entry.indexOf('=')) : entry);
      if (k.isEmpty() || !ENV_KEY.matcher(k).matches()) {
        errors.add(KEY_ENVIRONMENT_INVALID, f, String.valueOf(entry));
      } else if (!keys.add(k)) {
        errors.add(KEY_ENVIRONMENT_DUPLICATE, f, k);
      }
    }
  }

  private static void validateLists(String path, FgService svc, FgErrors errors) {
    validateCommandList(path, "entrypoint", svc.entrypoint, errors);
    validateCommandList(path, "command", svc.command, errors);
    validateDependencyList(path, "depends_on", svc.depends_on, errors);
  }

  private static void validateCommandList(String path, String name, List<String> values, FgErrors errors) {
    if (values == null) {
      return;
    }
    for (int i = 0; i < values.size(); i++) {
      var val = values.get(i);
      if (val == null || val.indexOf('\0') >= 0) {
        errors.add(KEY_LIST_INVALID, path + "." + name + "[" + i + "]", name);
      }
    }
  }

  private static void validateDependencyList(String path, String name, List<String> values, FgErrors errors) {
    if (values == null) {
      return;
    }
    for (int i = 0; i < values.size(); i++) {
      var val = values.get(i);
      if (val == null || val.isBlank()) {
        errors.add(KEY_LIST_BLANK, path + "." + name + "[" + i + "]", name);
      }
    }
  }

  private FgServiceValid() {
  }
}
