package io.github.leawind.luau.v1.api.debug;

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
