package io.github.leawind.luau4j.v1.api.debug;

import java.util.Objects;

/**
 * One call frame, as the upstream {@code lua_getinfo} reports it.
 *
 * <p>Every field follows the {@code lua_Debug} field of the same name; {@link #function()} is the
 * closure the frame runs. A frame written in native code reports {@code -1} lines and a {@code
 * what} of {@code C}.
 *
 * @param source the raw source name the frame runs
 * @param shortSource the short source name Luau builds for display
 * @param what what kind of frame this is
 * @param functionName the name Luau reports for the running function, empty when it has none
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
 * @param function the running closure
 */
public record DebugFrameInfo(
    String source,
    String shortSource,
    String what,
    String functionName,
    int definedLine,
    int currentLine,
    int protoId,
    int bytecodeId,
    int upvalueCount,
    int parameterCount,
    boolean vararg,
    boolean customExecution,
    boolean inCustomExecution,
    DebugFunction function) {
  /** Rejects null arguments. */
  public DebugFrameInfo {
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(shortSource, "shortSource");
    Objects.requireNonNull(what, "what");
    Objects.requireNonNull(functionName, "functionName");
    Objects.requireNonNull(function, "function");
  }
}
