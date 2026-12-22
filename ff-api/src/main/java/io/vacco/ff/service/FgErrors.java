package io.vacco.ff.service;

import io.vacco.ronove.util.RvValidation;

import java.util.ArrayList;
import java.util.List;

public final class FgErrors {

  private final List<RvValidation> items = new ArrayList<>();

  public void add(String key, String name, Object... args) {
    items.add(rv(key, name, args));
  }

  public boolean isEmpty() {
    return items.isEmpty();
  }

  public int size() {
    return items.size();
  }

  public List<RvValidation> list() {
    return List.copyOf(items);
  }

  public RvValidation[] toArray() {
    return items.toArray(RvValidation[]::new);
  }

  public void throwIfAny(String message) {
    if (!items.isEmpty()) {
      throw failure(message, items);
    }
  }

  public static FgValidationException failure(String message, List<RvValidation> validations) {
    return new FgValidationException(message, validations.toArray(RvValidation[]::new));
  }

  public static FgValidationException failure(String message, RvValidation... validations) {
    return new FgValidationException(message, validations);
  }

  public static RvValidation rv(String key, String name, Object... args) {
    var v = RvValidation.of(key).withName(name);
    for (int i = 0; i < args.length; i++) {
      v.withParam(String.valueOf(i), args[i] == null ? "" : String.valueOf(args[i]));
    }
    return v;
  }

  public static String describe(Throwable e) {
    if (e == null) {
      return "unknown error";
    }
    if (e instanceof FgValidationException ve && !ve.validations.isEmpty()) {
      var keys = ve.validations.stream().map(v -> v.key).toList();
      return e.getMessage() + " [" + String.join(", ", keys) + "]";
    }
    var message = e.getMessage();
    return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
  }

  private FgErrors() {
  }

  public static FgErrors create() {
    return new FgErrors();
  }
}
