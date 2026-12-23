package io.vacco.ff;

import io.vacco.ff.service.FgOptions;
import j8spec.annotation.DefinedOrder;
import j8spec.junit.J8SpecRunner;
import org.junit.runner.RunWith;

import java.util.List;

import static j8spec.J8Spec.it;
import static org.junit.Assert.*;

@DefinedOrder
@RunWith(J8SpecRunner.class)
public class FgOptionsTest {

  private static void set(String... extra) {
    var args = new String[2 + extra.length];
    args[0] = "--vm-dir=/tmp/fg-options-test/vm";
    args[1] = "--oci-dir=/tmp/fg-options-test/oci";
    System.arraycopy(extra, 0, args, 2, extra.length);
    FgOptions.setFrom(args);
  }

  static {
    it("defaults token registries to none and resets between parses", () -> {
      var vm = FgOptions.vmDir;
      var oci = FgOptions.ociDir;
      var host = FgOptions.host;
      var port = FgOptions.port;
      var format = FgOptions.logFormat;
      var level = FgOptions.logLevel;
      var registries = FgOptions.tokenRegistries;
      try {
        set("--token-registries=codefloe.com");
        assertEquals(List.of("codefloe.com"), FgOptions.tokenRegistries);
        set();
        assertTrue(FgOptions.tokenRegistries.isEmpty());
      } finally {
        FgOptions.vmDir = vm;
        FgOptions.ociDir = oci;
        FgOptions.host = host;
        FgOptions.port = port;
        FgOptions.logFormat = format;
        FgOptions.logLevel = level;
        FgOptions.tokenRegistries = registries;
      }
    });

    it("parses comma-separated and repeated token registries with normalization", () -> {
      var vm = FgOptions.vmDir;
      var oci = FgOptions.ociDir;
      var host = FgOptions.host;
      var port = FgOptions.port;
      var format = FgOptions.logFormat;
      var level = FgOptions.logLevel;
      var registries = FgOptions.tokenRegistries;
      try {
        set(
          "--token-registries=codefloe.com, registry.example.com:5000",
          "--token-registries=CODEFLOE.COM,localhost,[::1]:5000"
        );
        assertEquals(
          List.of("codefloe.com", "registry.example.com:5000", "localhost", "[::1]:5000"),
          FgOptions.tokenRegistries
        );
        set("--token-registries=");
        assertTrue(FgOptions.tokenRegistries.isEmpty());
      } finally {
        FgOptions.vmDir = vm;
        FgOptions.ociDir = oci;
        FgOptions.host = host;
        FgOptions.port = port;
        FgOptions.logFormat = format;
        FgOptions.logLevel = level;
        FgOptions.tokenRegistries = registries;
      }
    });

    it("rejects malformed token registry entries and documents the option", () -> {
      var vm = FgOptions.vmDir;
      var oci = FgOptions.ociDir;
      var host = FgOptions.host;
      var port = FgOptions.port;
      var format = FgOptions.logFormat;
      var level = FgOptions.logLevel;
      var registries = FgOptions.tokenRegistries;
      try {
        for (var bad : List.of(
          "--token-registries=codefloe.com,,ghcr.io",
          "--token-registries=https://codefloe.com",
          "--token-registries=codefloe.com/repo",
          "--token-registries=bad host"
        )) {
          assertThrows("expected rejection for " + bad, IllegalArgumentException.class,
            () -> set(bad));
        }
        assertTrue(FgOptions.usage().contains("--token-registries=LIST"));
        assertTrue(FgOptions.usage().contains("default none"));
      } finally {
        FgOptions.vmDir = vm;
        FgOptions.ociDir = oci;
        FgOptions.host = host;
        FgOptions.port = port;
        FgOptions.logFormat = format;
        FgOptions.logLevel = level;
        FgOptions.tokenRegistries = registries;
      }
    });
  }
}
