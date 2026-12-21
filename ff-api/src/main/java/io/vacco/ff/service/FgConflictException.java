package io.vacco.ff.service;

import io.vacco.ronove.util.RvValidation;

public class FgConflictException extends FgValidationException {

  private static final long serialVersionUID = 1L;

  public FgConflictException(String message, RvValidation... validations) {
    super(message, validations);
  }
}
