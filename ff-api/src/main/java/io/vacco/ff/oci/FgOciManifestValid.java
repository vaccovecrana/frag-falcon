package io.vacco.ff.oci;

import com.google.gson.JsonParseException;

import java.security.NoSuchAlgorithmException;

import static java.lang.String.format;

public final class FgOciManifestValid {

  public static IllegalStateException invalidJson(String source, JsonParseException cause) {
    return new IllegalStateException(format("Invalid JSON from [%s]: %s", source, cause.getMessage()), cause);
  }

  public static IllegalStateException expectedJsonObject(String source) {
    return new IllegalStateException(format("Expected JSON object from [%s]", source));
  }

  public static IllegalStateException manifestNotFound(String source, String architecture, String os) {
    return new IllegalStateException(format(
      "Unable to find OCI V1 manifest for %s, %s, %s", source, architecture, os
    ));
  }

  public static IllegalStateException invalidDigest(
    String context, String field, IllegalArgumentException cause
  ) {
    return new IllegalStateException(format(
      "Invalid digest in %s.%s: %s", context, field, cause.getMessage()
    ), cause);
  }

  public static IllegalStateException unsupportedDigestAlgorithm(
    String canonicalDigest, NoSuchAlgorithmException cause
  ) {
    return new IllegalStateException(format("Unsupported OCI digest algorithm [%s]", canonicalDigest), cause);
  }

  public static IllegalStateException missingField(String field, String context) {
    return new IllegalStateException(format("Missing required field [%s] in %s", field, context));
  }

  public static IllegalStateException fieldType(String field, String context, String expectedPhrase) {
    return new IllegalStateException(format("Field [%s] in %s must be %s", field, context, expectedPhrase));
  }

  public static IllegalStateException bracketedFieldType(String field, String context, String expectedPhrase) {
    return new IllegalStateException(format("Field [%s] in [%s] must be %s", field, context, expectedPhrase));
  }

  public static IllegalStateException expectedJsonArray(String context) {
    return new IllegalStateException(format("Expected a JSON array for %s", context));
  }

  public static IllegalStateException nonStringElement(int index, String context) {
    return new IllegalStateException(format("Element %d in %s must be a string", index, context));
  }

  public static IllegalStateException invalidSize(String context) {
    return new IllegalStateException(format("Field [size] in %s must be a non-negative integer", context));
  }

  public static IllegalStateException invalidSize(String context, Object size) {
    return new IllegalStateException(format(
      "Field [size] in %s must be a non-negative integer, got [%s]", context, size
    ));
  }

  public static IllegalStateException invalidSize(String context, Object size, RuntimeException cause) {
    return new IllegalStateException(format(
      "Field [size] in %s must be a non-negative integer, got [%s]", context, size
    ), cause);
  }

  public static IllegalStateException indexFieldType(String field, String source, String expectedPhrase) {
    return new IllegalStateException(format(
      "Field [%s] in index from [%s] must be %s", field, source, expectedPhrase
    ));
  }

  public static IllegalStateException indexDescriptorType(int index, String source) {
    return new IllegalStateException(format("Descriptor %d in index from [%s] must be an object", index, source));
  }

  public static IllegalStateException indexPlatformType(int index, String source) {
    return new IllegalStateException(format(
      "Descriptor %d platform in index from [%s] must be an object", index, source
    ));
  }

  public static IllegalStateException indexPlatformFields(int index, String source) {
    return new IllegalStateException(format(
      "Descriptor %d platform fields in index from [%s] must be strings", index, source
    ));
  }

  public static IllegalStateException missingLayers(String source) {
    return new IllegalStateException(format("Manifest from [%s] is missing layers", source));
  }

  public static IllegalStateException manifestFieldType(String field, String source, String expectedPhrase) {
    return new IllegalStateException(format(
      "Field [%s] in manifest from [%s] must be %s", field, source, expectedPhrase
    ));
  }

  public static IllegalStateException manifestLayerType(int index, String source) {
    return new IllegalStateException(format("Layer %d in manifest from [%s] must be an object", index, source));
  }

  private FgOciManifestValid() {
  }
}
