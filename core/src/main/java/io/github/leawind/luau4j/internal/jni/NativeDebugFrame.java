package io.github.leawind.luau4j.internal.jni;

/**
 * One call frame, as {@code lua_getinfo} reports it.
 *
 * <p>Every string is UTF-8. The numeric fields follow the upstream {@code lua_Debug} fields of the
 * same name; a field requests what the corresponding character of a {@code lua_getinfo} request
 * letter would report.
 *
 * @param sourceUtf8 the raw source the frame runs
 * @param shortSourceUtf8 the short source Luau builds for display
 * @param whatUtf8 what kind of frame this is
 * @param functionNameUtf8 the name Luau reports for the running function, empty when it has none
 * @param definedLine the line the running function is defined at, or {@code -1} for a function
 *     written in native code
 * @param currentLine the line the frame currently executes, or {@code -1} when there is none
 * @param protoId the globally unique proto identifier, or {@code 0} for a function written in
 *     native code
 * @param bytecodeId the proto index inside its bytecode module, or {@code -1} for a function
 *     written in native code
 * @param upvalueCount the number of upvalues the running closure holds
 * @param parameterCount the number of declared parameters
 * @param vararg whether the function accepts a variable number of arguments
 * @param customExecution whether the function carries custom execution data
 * @param inCustomExecution whether the frame runs with custom execution
 * @param function the running closure, retained for the lifetime of the pause
 */
public record NativeDebugFrame(
    byte[] sourceUtf8,
    byte[] shortSourceUtf8,
    byte[] whatUtf8,
    byte[] functionNameUtf8,
    int definedLine,
    int currentLine,
    int protoId,
    int bytecodeId,
    int upvalueCount,
    int parameterCount,
    boolean vararg,
    boolean customExecution,
    boolean inCustomExecution,
    NativeDebugFunction function) {
  public NativeDebugFrame {
    sourceUtf8 = sourceUtf8.clone();
    shortSourceUtf8 = shortSourceUtf8.clone();
    whatUtf8 = whatUtf8.clone();
    functionNameUtf8 = functionNameUtf8.clone();
  }

  @Override
  public byte[] sourceUtf8() {
    return sourceUtf8.clone();
  }

  @Override
  public byte[] shortSourceUtf8() {
    return shortSourceUtf8.clone();
  }

  @Override
  public byte[] whatUtf8() {
    return whatUtf8.clone();
  }

  @Override
  public byte[] functionNameUtf8() {
    return functionNameUtf8.clone();
  }
}
