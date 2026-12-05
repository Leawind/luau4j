package io.github.leawind.luau4j.v1.api.runtime;

import io.github.leawind.luau4j.v1.api.value.LuauValue;
import java.util.Objects;

/**
 * The value a script raised as an error.
 *
 * <p>Luau raises an error as one value of any type, and leaves it on the thread stack for the
 * embedder to read as it is. This type carries that value across the boundary in one of two forms:
 * the value itself, or its Luau type name when the boundary has no representation for it.
 *
 * <p>Reading the value never runs script code: an error value is transferred as data, and its text
 * is taken from the value rather than from a conversion to text.
 */
public sealed interface ErrorValue permits ErrorValue.Data, ErrorValue.Opaque {

  /**
   * An error value that crosses the boundary as itself.
   *
   * <p>A table that carries a metatable and a closure are reference values upstream, so they arrive
   * as the handles {@link io.github.leawind.luau4j.v1.api.value.LuauTableRef} and {@link
   * io.github.leawind.luau4j.v1.api.value.LuauFunction} name. A one-shot execution closes its VM
   * when it returns and therefore hands out no handle; such an execution describes those values
   * with {@link Opaque} instead.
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
   * An error value the host boundary has no representation for: a userdata, a thread, or a value
   * beyond the transfer bounds of {@link LuauValue}.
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
