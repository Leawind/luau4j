package io.github.leawind.luau4j.internal.jni;

/**
 * One compilation as the native half returns it: the bytecode, or the error text the upstream
 * compiler wrote in place of it.
 *
 * <p>Exactly one of the two is present. A source the compiler rejects is not an exception, so a
 * failure here says what the compiler wrote about that source; a broken native boundary still
 * throws.
 *
 * @param bytecode the bytecode, or null when the compilation failed
 * @param errorText the upstream error text, or null when the compilation succeeded
 */
public record NativeCompilationResult(byte[] bytecode, byte[] errorText) {
  public NativeCompilationResult {
    bytecode = bytecode == null ? null : bytecode.clone();
    errorText = errorText == null ? null : errorText.clone();
  }

  @Override
  public byte[] bytecode() {
    return bytecode == null ? null : bytecode.clone();
  }

  @Override
  public byte[] errorText() {
    return errorText == null ? null : errorText.clone();
  }

  /** Whether the compiler produced bytecode. */
  public boolean successful() {
    return bytecode != null;
  }
}
