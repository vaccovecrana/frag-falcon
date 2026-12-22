package io.vacco.ff.service;

import io.vacco.ff.schema.FgResources;

public final class FgResourcesValid {

  public static final int MIN_VCPUS = 1;
  public static final int MAX_VCPUS = 64;
  public static final int MIN_RAM_MIB = 128;
  public static final int MAX_RAM_MIB = 65536;

  public static final String
    KEY_VCPUS = "ff.stack.resources.vcpus",
    KEY_RAM_MIB = "ff.stack.resources.ramMib";

  public static void validate(String path, FgResources r, FgErrors errors) {
    if (r == null) {
      return;
    }
    if (r.vcpus < MIN_VCPUS || r.vcpus > MAX_VCPUS) {
      errors.add(KEY_VCPUS, path + ".vcpus", r.vcpus);
    }
    if (r.ramMib < MIN_RAM_MIB || r.ramMib > MAX_RAM_MIB) {
      errors.add(KEY_RAM_MIB, path + ".ramMib", r.ramMib);
    }
  }

  private FgResourcesValid() {
  }
}
