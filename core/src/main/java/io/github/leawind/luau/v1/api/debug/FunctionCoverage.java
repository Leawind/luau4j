package io.github.leawind.luau.v1.api.debug;

import java.util.Objects;

/**
 * The line coverage one function recorded, as the upstream {@code lua_Coverage} callback reports
 * it.
 *
 * <p>Coverage is recorded only when the program was compiled with a {@link
 * io.github.leawind.luau.v1.api.compile.CompileOptions#coverageLevel()} greater than 0. With level
 * 0 the VM emits no coverage instructions, so every hit count is 0.
 *
 * <p>The entries follow the nesting of the module: {@link #depth()} is 0 for the module's root
 * function and one more for each function nested in it.
 *
 * @param name the debug name Luau reports, empty when the function has none
 * @param lineDefined the one-based source line the function is defined at
 * @param depth the nesting depth below the module's root function
 * @param lineHits the hit count of each source line; index {@code i} is line {@code lineDefined +
 *     i}, and a line that never ran or carries no coverage instruction reports 0
 */
public record FunctionCoverage(String name, int lineDefined, int depth, int[] lineHits) {
  /** Rejects null arguments, a negative line or depth, and a negative hit count. */
  public FunctionCoverage {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(lineHits, "lineHits");
    if (lineDefined < 0) {
      throw new IllegalArgumentException("Coverage line must not be negative");
    }
    if (depth < 0) {
      throw new IllegalArgumentException("Coverage depth must not be negative");
    }
    lineHits = lineHits.clone();
    for (int hits : lineHits) {
      if (hits < 0) {
        throw new IllegalArgumentException("Coverage hit counts must not be negative");
      }
    }
  }

  /**
   * Returns the hit count of each source line.
   *
   * @return a copy of the hit counts, index {@code i} being line {@code lineDefined + i}
   */
  @Override
  public int[] lineHits() {
    return lineHits.clone();
  }
}
