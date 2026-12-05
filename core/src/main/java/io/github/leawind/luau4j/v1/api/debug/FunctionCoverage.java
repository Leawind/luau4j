package io.github.leawind.luau4j.v1.api.debug;

import java.util.Objects;

/**
 * The line coverage one function recorded, as the upstream {@code lua_Coverage} callback reports
 * it.
 *
 * <p>Coverage is recorded only when the program was compiled with a {@link
 * io.github.leawind.luau4j.v1.api.compile.CompileOptions#coverageLevel()} greater than 0. With
 * level 0 the VM emits no coverage instructions, so every line reports that it carries none.
 *
 * <p>The entries follow the upstream walk: {@link #depth()} is 0 for the function the walk starts
 * from and one more for each function nested in it.
 *
 * @param name the debug name Luau reports, empty when the function has none
 * @param lineDefined the source line the function is defined at
 * @param depth the nesting depth below the module's root function
 * @param lineHits the hit count of each source line of the module, indexed by the absolute line
 *     number: entry {@code i} is line {@code i}, {@code -1} marks a line that carries no coverage
 *     instruction, and {@code 0} marks a line no execution reached
 */
public record FunctionCoverage(String name, int lineDefined, int depth, int[] lineHits) {
  /** Rejects null arguments, a negative line or depth, and a hit count below {@code -1}. */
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
      if (hits < -1) {
        throw new IllegalArgumentException("Coverage hit counts must not be negative");
      }
    }
  }

  /**
   * Returns the hit count of each source line of the module.
   *
   * @return a copy of the hit counts, entry {@code i} being line {@code i}
   */
  @Override
  public int[] lineHits() {
    return lineHits.clone();
  }
}
