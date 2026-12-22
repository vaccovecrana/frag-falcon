package io.vacco.ff.service;

import io.vacco.ff.schema.FgStack;
import io.vacco.ronove.util.RvValidation;

import java.util.List;
import java.util.regex.Pattern;

public final class FgStackValid {

  public static final Pattern STACK_ID = Pattern.compile("[A-Za-z0-9-]+");

  public static final String
    KEY_INVALID_ID = "ff.stack.invalidId",
    KEY_MISSING = "ff.stack.missing",
    KEY_SERVICES_EMPTY = "ff.stack.services.empty",
    KEY_CYCLIC = "ff.stack.services.cyclic",
    KEY_UNKNOWN_BRIDGE = "ff.stack.unknownBridge",
    KEY_RUNNING = "ff.stack.running";

  public static final String
    MSG_INVALID_ID = "Invalid stack id",
    MSG_INVALID_DEFINITION = "Invalid stack definition: %d error(s)",
    MSG_INVALID_DEFINITION_AT = "Invalid stack definition [%s] at [%s]: %s",
    MSG_NO_SUCH_STACK = "No such stack: %s",
    MSG_UNREADABLE_DEFINITION = "Unable to read stack definition [%s] from [%s]: %s",
    MSG_EMPTY_DEFINITION = "Unable to read stack definition [%s] from [%s]: file is empty",
    MSG_UNKNOWN_BRIDGE = "Unknown Linux bridge: %s",
    MSG_RUNNING = "Stack service is running: %s/%s",
    MSG_UNKNOWN_DEPENDENCY = "Service [%s] depends on unknown service [%s]",
    MSG_CYCLE = "Cyclic depends_on among services: %s";

  public static FgValidationException invalidId(String id) {
    return FgErrors.failure(
      MSG_INVALID_ID,
      FgErrors.rv(KEY_INVALID_ID, "id", String.valueOf(id))
    );
  }

  public static FgValidationException invalidDefinition(FgErrors errors) {
    return FgErrors.failure(
      String.format(MSG_INVALID_DEFINITION, errors.size()),
      errors.list()
    );
  }

  public static FgValidationException invalidDefinition(String stackId, String location, FgValidationException cause) {
    return FgErrors.failure(
      String.format(MSG_INVALID_DEFINITION_AT, stackId, location, cause.getMessage()),
      cause.validations
    );
  }

  public static FgValidationException unknownBridge(String bridge) {
    return FgErrors.failure(
      String.format(MSG_UNKNOWN_BRIDGE, bridge),
      FgErrors.rv(KEY_UNKNOWN_BRIDGE, "bridge", bridge)
    );
  }

  public static FgConflictException stackRunning(String stackId, String service) {
    return new FgConflictException(
      String.format(MSG_RUNNING, stackId, service),
      FgErrors.rv(KEY_RUNNING, "status", service)
    );
  }

  public static IllegalArgumentException noSuchStack(String id) {
    return new IllegalArgumentException(String.format(MSG_NO_SUCH_STACK, id));
  }

  public static IllegalStateException unreadableDefinition(String id, String location, Throwable cause) {
    return new IllegalStateException(
      String.format(MSG_UNREADABLE_DEFINITION, id, location, FgErrors.describe(cause)),
      cause
    );
  }

  public static IllegalStateException emptyDefinition(String id, String location) {
    return new IllegalStateException(String.format(MSG_EMPTY_DEFINITION, id, location));
  }

  public static IllegalStateException unknownDependency(String service, String dependency) {
    return new IllegalStateException(String.format(MSG_UNKNOWN_DEPENDENCY, service, dependency));
  }

  public static IllegalStateException cyclic(List<String> remaining) {
    return new IllegalStateException(String.format(MSG_CYCLE, remaining));
  }

  public static boolean validId(String id) {
    return id != null && !id.isBlank() && STACK_ID.matcher(id).matches();
  }

  public static void requireId(String id) {
    if (!validId(id)) {
      throw invalidId(id);
    }
  }

  public static void requireIdentifiers(String id, FgStack stack) {
    var errors = FgErrors.create();
    if (!validId(id)) {
      errors.add(KEY_INVALID_ID, "id", String.valueOf(id));
    }
    if (stack == null) {
      errors.add(KEY_MISSING, "stack");
    } else {
      if (!validId(stack.id) || (id != null && !id.equals(stack.id))) {
        errors.add(KEY_INVALID_ID, "id", String.valueOf(stack.id));
      }
      if (stack.services != null) {
        for (var service : stack.services.keySet()) {
          FgServiceValid.validateName(service, errors);
        }
      }
    }
    if (!errors.isEmpty()) {
      throw invalidDefinition(errors);
    }
  }

  public static List<RvValidation> validate(FgStack stack) {
    var errors = FgErrors.create();
    validate(stack, errors);
    return errors.list();
  }

  public static void requireValid(FgStack stack) {
    var errors = FgErrors.create();
    validate(stack, errors);
    if (!errors.isEmpty()) {
      throw invalidDefinition(errors);
    }
  }

  private static void validate(FgStack stack, FgErrors errors) {
    if (stack == null) {
      errors.add(KEY_MISSING, "stack");
      return;
    }
    if (!validId(stack.id)) {
      errors.add(KEY_INVALID_ID, "id", String.valueOf(stack.id));
    }
    if (stack.services == null || stack.services.isEmpty()) {
      errors.add(KEY_SERVICES_EMPTY, "services");
      return;
    }
    for (var e : stack.services.entrySet()) {
      FgServiceValid.validate(e.getKey(), e.getValue(), errors);
    }
    validateDependsOn(stack, errors);
    validateNoCycles(stack, errors);
  }

  private static void validateDependsOn(FgStack stack, FgErrors errors) {
    for (var e : stack.services.entrySet()) {
      var svc = e.getValue();
      var deps = svc == null ? null : svc.depends_on;
      if (deps == null) {
        continue;
      }
      for (var d : deps) {
        if (d != null && !stack.services.containsKey(d)) {
          errors.add(FgServiceValid.KEY_DEPENDS_ON_UNKNOWN, "services." + e.getKey() + ".depends_on", d);
        }
      }
    }
  }

  private static void validateNoCycles(FgStack stack, FgErrors errors) {
    if (hasUnknownDependency(stack)) {
      return;
    }
    try {
      FgStackPlan.startOrder(stack);
    } catch (IllegalStateException e) {
      errors.add(KEY_CYCLIC, "services", e.getMessage());
    }
  }

  private static boolean hasUnknownDependency(FgStack stack) {
    for (var e : stack.services.entrySet()) {
      var svc = e.getValue();
      var deps = svc == null ? null : svc.depends_on;
      if (deps == null) {
        continue;
      }
      for (var d : deps) {
        if (!stack.services.containsKey(d)) {
          return true;
        }
      }
    }
    return false;
  }

  public static void requireKnownBridge(String bridge, List<String> knownBridges) {
    if (bridge != null && !bridge.isBlank() && !knownBridges.contains(bridge)) {
      throw unknownBridge(bridge);
    }
  }

  public static void requireStopped(String stackId, String service, long pid) {
    if (pid > 0) {
      throw stackRunning(stackId, service);
    }
  }

  private FgStackValid() {
  }
}
