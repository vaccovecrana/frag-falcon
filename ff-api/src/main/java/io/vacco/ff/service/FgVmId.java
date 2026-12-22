package io.vacco.ff.service;

/**
 * Derives a VM's identity from its stack id and service name. The identity is
 * deterministic (no bookkeeping) and is used as {@code FF_VMID}, the
 * {@code /proc} comm tag, the TAP name, and the MAC seed.
 *
 * <p>Caveat: this is a Java {@code hashCode}-based derivation, so a (unlikely)
 * cross-service collision is possible.
 */
public final class FgVmId {

  private FgVmId() {
  }

  public static final String TAP_PREFIX = "ff";
  public static final String MAC_PREFIX = "52:54:00";
  public static final int MAC_PREFIX_OCTET_0 = 0x52;
  public static final int MAC_PREFIX_OCTET_1 = 0x54;
  public static final int MAC_PREFIX_OCTET_2 = 0x00;
  public static final int MAX_INTERFACE_NAME_LEN = 15;

  public static String of(String stackId, String serviceId) {
    return Integer.toHexString((stackId + serviceId).hashCode());
  }

  public static String tapName(String vmId) {
    return TAP_PREFIX + Integer.toHexString(vmId.hashCode());
  }

  public static byte[] mac(String vmId) {
    int h = vmId.hashCode();
    return new byte[]{
      (byte) MAC_PREFIX_OCTET_0,
      (byte) MAC_PREFIX_OCTET_1,
      (byte) MAC_PREFIX_OCTET_2,
      (byte) ((h >> 16) & 0xff),
      (byte) ((h >> 8) & 0xff),
      (byte) (h & 0xff)
    };
  }

  public static String macString(String vmId) {
    var mac = mac(vmId);
    var sb = new StringBuilder();
    for (int i = 0; i < 6; i++) {
      if (i > 0) {
        sb.append(':');
      }
      sb.append(String.format("%02x", mac[i] & 0xff));
    }
    return sb.toString();
  }
}
