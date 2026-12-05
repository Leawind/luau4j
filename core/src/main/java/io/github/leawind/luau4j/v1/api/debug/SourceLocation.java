package io.github.leawind.luau4j.v1.api.debug;

import java.util.Objects;

/**
 * A source line in a logical Luau module.
 *
 * <p>The module name has to be non-blank. The line is one-based for a frame written in Luau, and
 * {@code -1} for a frame written in native code, which is the {@code currentline} upstream reports
 * for it.
 *
 * @param moduleName the logical module name
 * @param line the one-based source line, or {@code -1} for a frame written in native code
 */
public record SourceLocation(String moduleName, int line) {
  /** Rejects a null or blank module name and a line below {@code -1}. */
  public SourceLocation {
    Objects.requireNonNull(moduleName, "moduleName");
    if (moduleName.isBlank()) {
      throw new IllegalArgumentException("Source module name must not be blank");
    }
    if (line == 0 || line < -1) {
      throw new IllegalArgumentException("Source line must be positive or -1");
    }
  }
}
