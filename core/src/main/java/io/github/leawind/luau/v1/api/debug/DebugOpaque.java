package io.github.leawind.luau.v1.api.debug;

import java.util.Objects;

/**
 * A value the data boundary cannot carry, described instead of converted.
 *
 * <p>The debugger reads every value a paused program holds. A table that carries a metatable, a
 * userdata and anything else the data boundary cannot represent keep their state inside the
 * program, so they arrive as this reference: the Luau type name plus a short reason why the value
 * has no host representation.
 *
 * @param typeName the Luau type name, for example {@code table} or {@code userdata}
 * @param description why the value has no host representation
 */
public record DebugOpaque(String typeName, String description) implements DebugValue {
  /** Rejects null arguments. */
  public DebugOpaque {
    Objects.requireNonNull(typeName, "typeName");
    Objects.requireNonNull(description, "description");
  }
}
