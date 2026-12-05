package io.github.leawind.luau4j.internal.jni;

/**
 * A named variable read from a paused VM.
 *
 * @param nameUtf8 the name Luau reports, UTF-8 and empty when it has none
 * @param value the value the variable holds
 */
public record NativeDebugVariable(byte[] nameUtf8, NativeDebugValue value) {
  public NativeDebugVariable {
    nameUtf8 = nameUtf8.clone();
  }

  @Override
  public byte[] nameUtf8() {
    return nameUtf8.clone();
  }
}
