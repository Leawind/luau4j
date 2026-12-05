package io.github.leawind.luau4j.internal.jni;

/**
 * One function the native coverage walk reported.
 *
 * @param nameUtf8 the debug name Luau reports, UTF-8 and empty when it has none
 * @param lineDefined the one-based source line the function is defined at
 * @param depth the nesting depth below the module's root function
 * @param lineHits the hit count of each source line starting at {@code lineDefined}
 */
public record NativeFunctionCoverage(byte[] nameUtf8, int lineDefined, int depth, int[] lineHits) {
  public NativeFunctionCoverage {
    nameUtf8 = nameUtf8 == null ? new byte[0] : nameUtf8.clone();
    lineHits = lineHits == null ? new int[0] : lineHits.clone();
  }

  @Override
  public byte[] nameUtf8() {
    return nameUtf8.clone();
  }

  @Override
  public int[] lineHits() {
    return lineHits.clone();
  }
}
