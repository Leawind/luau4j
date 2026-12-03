package io.github.leawind.luau.v1.api.runtime;

import io.github.leawind.luau.v1.api.value.LuauValue;
import java.util.Objects;

/**
 * The value a script raised as an error.
 *
 * <p>Luau raises an error as one value of any type, and leaves it on the thread stack for the
 * embedder to read as it is. This type carries that value across the boundary in one of two forms:
 * the value itself when it is data, or its Luau type name when it is not.
 *
 * <p>Reading the value never runs script code: an error value is transferred as data, and its text
 * is taken from the value rather than from a conversion to text.
 */
public sealed interface ErrorValue permits ErrorValue.Data, ErrorValue.Opaque {

  /**
   * An error value that is data and therefore crosses the boundary as itself.
   *
   * @param value the error value
   */
  record Data(LuauValue value) implements ErrorValue {
    /** Rejects a null value. */
    public Data {
      Objects.requireNonNull(value, "value");
    }
  }

  /**
   * An error value that cannot cross the boundary by value: a function, a thread, a userdata, a
   * table that carries a metatable, or a value beyond the transfer bounds of {@link LuauValue}.
   *
   * @param luauType the Luau type name of the error value, as {@code lua_typename} reports it
   */
  record Opaque(String luauType) implements ErrorValue {
    /** Rejects a null type name. */
    public Opaque {
      Objects.requireNonNull(luauType, "luauType");
    }
  }
}
