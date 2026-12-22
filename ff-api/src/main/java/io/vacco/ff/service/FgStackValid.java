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
    MSG_UNKNOWN_BRIDGE = "Unknown Linux bridge: %s",
    MSG_RUNNING = "Stack service is running: %s/%s";

  public static boolean validId(String id) {
    return id != null && !id.isBlank() && STACK_ID.matcher(id).matches();
  }

  public static void requireId(String id) {
    if (!validId(id)) {
      throw new FgValidationException(
        MSG_INVALID_ID,
        FgErrors.rv(KEY_INVALID_ID, "id", String.valueOf(id))
      );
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
    errors.throwIfAny(String.format(MSG_INVALID_DEFINITION, errors.size()));
  }

  public static List<RvValidation> validate(FgStack stack) {
    var errors = FgErrors.create();
    validate(stack, errors);
    return errors.list();
  }

  public static void requireValid(FgStack stack) {
    var errors = FgErrors.create();
    validate(stack, errors);
    errors.throwIfAny(String.format(MSG_INVALID_DEFINITION, errors.size()));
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
    try {
      FgStackPlan.startOrder(stack);
    } catch (FgStackPlan.FgCycleException e) {
      errors.add(KEY_CYCLIC, "services", e.getMessage());
    } catch (FgStackPlan.FgUnknownDependencyException e) {
      return;
    }
  }

  public static void requireKnownBridge(String bridge, List<String> knownBridges) {
    if (bridge != null && !bridge.isBlank() && !knownBridges.contains(bridge)) {
      throw new FgValidationException(
        String.format(MSG_UNKNOWN_BRIDGE, bridge),
        FgErrors.rv(KEY_UNKNOWN_BRIDGE, "bridge", bridge)
      );
    }
  }

  public static void requireStopped(String stackId, String service, long pid) {
    if (pid > 0) {
      throw new FgConflictException(
        String.format(MSG_RUNNING, stackId, service),
        FgErrors.rv(KEY_RUNNING, "status", service)
      );
    }
  }

  private FgStackValid() {
  }
}
