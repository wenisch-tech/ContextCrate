package tech.wenisch.contextcrate.role;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;

/** Storage sizes for people: limits are entered in GB, usage is shown in the unit that fits. */
public final class StorageSize {
  static final long GB = 1_000_000_000L;
  private StorageSize() {}

  public static String gigabytes(long bytes) {
    return BigDecimal.valueOf(bytes).divide(BigDecimal.valueOf(GB)).stripTrailingZeros().toPlainString();
  }

  /** @throws IllegalArgumentException for a negative, unreadable or too large number */
  public static long bytes(String gigabytes) {
    if (gigabytes == null || gigabytes.isBlank()) return 0;
    BigDecimal value;
    try {
      value = new BigDecimal(gigabytes.strip().replace(',', '.'));
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Enter the storage limit in GB as a number, 0 for unlimited");
    }
    if (value.signum() < 0 || value.compareTo(BigDecimal.valueOf(1_000_000_000)) > 0)
      throw new IllegalArgumentException("The storage limit must be between 0 and 1000000000 GB");
    long bytes = value.multiply(BigDecimal.valueOf(GB)).setScale(0, RoundingMode.CEILING).longValue();
    return bytes;
  }

  public static String readable(long bytes) {
    if (bytes >= GB) return String.format(Locale.ROOT, "%.1f GB", bytes / 1e9);
    if (bytes >= 1_000_000) return String.format(Locale.ROOT, "%.1f MB", bytes / 1e6);
    if (bytes >= 1_000) return String.format(Locale.ROOT, "%.1f kB", bytes / 1e3);
    return bytes + " bytes";
  }
}
