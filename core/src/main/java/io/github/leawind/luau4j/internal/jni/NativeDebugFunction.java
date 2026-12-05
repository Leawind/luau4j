package io.github.leawind.luau4j.internal.jni;

/**
 * A closure retained for the lifetime of one debugger pause.
 *
 * <p>Every string is UTF-8. The handle stays valid until the paused invocation resumes or is
 * discarded; the native side keeps the closure alive through a registry reference meanwhile.
 *
 * @param handle the native reference handle of the closure
 * @param nameUtf8 the debug name Luau reports, empty when it has none
 * @param sourceUtf8 the raw source the closure was defined in
 * @param definedLine the line the closure is defined at, or {@code -1} for a function written in
 *     native code
 * @param protoId the globally unique proto identifier, or {@code 0} for a function written in
 *     native code
 * @param bytecodeId the proto index inside its bytecode module, or {@code -1} for a function
 *     written in native code
 * @param upvalueCount the number of upvalues the closure holds
 */
public record NativeDebugFunction(
    long handle,
    byte[] nameUtf8,
    byte[] sourceUtf8,
    int definedLine,
    int protoId,
    int bytecodeId,
    int upvalueCount) {
  public NativeDebugFunction {
    nameUtf8 = nameUtf8.clone();
    sourceUtf8 = sourceUtf8.clone();
  }

  @Override
  public byte[] nameUtf8() {
    return nameUtf8.clone();
  }

  @Override
  public byte[] sourceUtf8() {
    return sourceUtf8.clone();
  }
}
