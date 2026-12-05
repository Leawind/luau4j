package io.github.leawind.luau4j.v1.api.debug;

import java.util.Objects;

/**
 * A variable of a paused program, with the name Luau reports for it.
 *
 * <p>A local, an argument and an upvalue all read as this pair. Luau reports an empty name for a
 * value it cannot name, such as an upvalue of a function written in native code.
 *
 * <p>An argument carries a name only while its index stays within the declared parameters, because
 * the upstream {@code lua_getargument} reports no name at all; an extra argument of a variadic
 * function arrives unnamed rather than under the name of an unrelated local.
 *
 * <p>Local and upvalue names are part of the debug information the compiler emits, so a program
 * compiled with the default {@code debugLevel} of 1 keeps line information and function names but
 * no variable names; ask for 2 when a debugger is to show them.
 *
 * @param name the name Luau reports, empty when it has none
 * @param value the value the variable holds
 */
public record DebugVariable(String name, DebugValue value) {
  /** Rejects null arguments. */
  public DebugVariable {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(value, "value");
  }
}
