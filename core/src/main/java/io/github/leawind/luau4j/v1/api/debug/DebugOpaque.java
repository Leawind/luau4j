package io.github.leawind.luau4j.v1.api.debug;

import java.util.Objects;

/**
 * A value the data boundary cannot carry, described instead of converted.
 *
 * <p>The debugger reads every value a paused program holds. A userdata and anything else the data
 * boundary cannot represent keep their state inside the program, so they arrive as this reference:
 * the Luau type name plus a short reason why the value has no host representation.
 *
 * <p>{@code identity} is the address {@code lua_topointer} reports for the value. It tells two
 * opaque values of the same type apart, and it stays the same for as long as the VM keeps the value
 * alive; it is not a stable identifier across a collection, and it carries no meaning a host should
 * depend on beyond distinguishing the values a single pause exposes.
 *
 * @param typeName the Luau type name, for example {@code userdata}
 * @param description why the value has no host representation
 * @param identity the {@code lua_topointer} address of the value, or {@code 0} when it has none
 */
public record DebugOpaque(String typeName, String description, long identity)
    implements DebugValue {
  /** Rejects null arguments. */
  public DebugOpaque {
    Objects.requireNonNull(typeName, "typeName");
    Objects.requireNonNull(description, "description");
  }
}
