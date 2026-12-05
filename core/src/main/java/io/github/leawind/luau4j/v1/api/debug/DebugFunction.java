package io.github.leawind.luau4j.v1.api.debug;

import java.util.Objects;

/**
 * A closure of a paused program, addressable for its upvalues.
 *
 * <p>The debugger keeps the closure alive while the invocation is paused, so a function read out of
 * a local stays addressable after the value left the stack. Reading or writing an upvalue goes
 * through the closure, which is what the upstream {@code lua_getupvalue} and {@code lua_setupvalue}
 * do. A function handle stops working when the paused invocation continues.
 */
public final class DebugFunction implements DebugValue {
  private final String name;
  private final String source;
  private final int definedLine;
  private final int protoId;
  private final int bytecodeId;
  private final int upvalueCount;

  /**
   * Creates a function handle.
   *
   * <p>The debugger produces the handles it hands out; a handle built by other code has no closure
   * behind it and every read through it fails.
   *
   * @param name the debug name Luau reports, empty when it has none
   * @param source the source the closure was defined in
   * @param definedLine the line the closure is defined at, or {@code -1} for a function written in
   *     native code
   * @param protoId the globally unique proto identifier, or {@code 0} for a function written in
   *     native code
   * @param bytecodeId the proto index inside its bytecode module, or {@code -1} for a function
   *     written in native code
   * @param upvalueCount the number of upvalues the closure holds
   * @throws NullPointerException if a name or a source is null
   */
  public DebugFunction(
      String name, String source, int definedLine, int protoId, int bytecodeId, int upvalueCount) {
    this.name = Objects.requireNonNull(name, "name");
    this.source = Objects.requireNonNull(source, "source");
    this.definedLine = definedLine;
    this.protoId = protoId;
    this.bytecodeId = bytecodeId;
    this.upvalueCount = upvalueCount;
  }

  /**
   * Returns the debug name Luau reports for the closure.
   *
   * @return the name, empty when the closure has none
   */
  public String name() {
    return name;
  }

  /**
   * Returns the source the closure was defined in, as Luau reports it.
   *
   * @return the raw source name
   */
  public String source() {
    return source;
  }

  /**
   * Returns the line the closure is defined at.
   *
   * @return the definition line, or {@code -1} for a function written in native code
   */
  public int definedLine() {
    return definedLine;
  }

  /**
   * Returns the globally unique identifier of the closure's proto.
   *
   * @return the proto identifier, or {@code 0} for a function written in native code
   */
  public int protoId() {
    return protoId;
  }

  /**
   * Returns the index of the closure's proto inside its bytecode module.
   *
   * @return the bytecode index, or {@code -1} for a function written in native code
   */
  public int bytecodeId() {
    return bytecodeId;
  }

  /**
   * Returns the number of upvalues the closure holds.
   *
   * @return the upvalue count
   */
  public int upvalueCount() {
    return upvalueCount;
  }

  @Override
  public String toString() {
    return "DebugFunction[name=" + name + ", definedLine=" + definedLine + "]";
  }
}
