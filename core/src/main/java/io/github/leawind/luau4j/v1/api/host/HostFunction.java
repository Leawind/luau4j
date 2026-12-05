package io.github.leawind.luau4j.v1.api.host;

import io.github.leawind.luau4j.v1.api.value.LuauMember;
import io.github.leawind.luau4j.v1.api.value.LuauValue;
import java.util.List;

/**
 * A Java function exposed through a registered host module.
 *
 * <p>A host function is a {@link LuauMember}: it sits in the table a module exports, stands alone
 * as an instance global, travels as a member of any value the host hands to a script, and may be
 * returned by another host function. A table it returns may carry host functions of its own.
 *
 * <p>Host functions run on the owner thread of the script instance that called them, inside the
 * invocation that called them, and share its budget: every call counts against the host-call limit,
 * and every byte counted through {@link HostCallContext#recordOutputBytes(long)} against the
 * host-output limit.
 *
 * <p>Arguments follow the value boundary. A plain table arrives as data, which is a copy; a table
 * that carries a metatable and a table that refers to itself arrive as a {@link
 * io.github.leawind.luau4j.v1.api.value.LuauTableRef} instead, since a copy of either would lose
 * what the script sees. A buffer arrives as a {@link
 * io.github.leawind.luau4j.v1.api.value.LuauBufferRef}, so a write through it is what the script
 * reads. A host function that keeps a table declares it with {@link
 * #keepingTableReferences(HostFunction)}, so that every table it receives arrives as a reference.
 */
@FunctionalInterface
public interface HostFunction extends LuauMember {
  /**
   * Invokes the function with safe decoded arguments.
   *
   * @param context the capabilities and output accounting of the current invocation
   * @param arguments the arguments the script passed, in order; empty when there were none
   * @return all Luau return values; an empty list returns nothing. A member may be a value, a host
   *     function or a handle, so a host function can return a function the host kept.
   * @throws HostCallException to raise a Luau error carrying the error value of the exception, or
   *     its message when the exception reports no value
   */
  List<LuauMember> invoke(HostCallContext context, List<LuauValue> arguments)
      throws HostCallException;

  /**
   * Declares whether the tables this call receives have to keep their identity.
   *
   * <p>A host function that stores a table, or writes to it after returning, needs the table itself
   * rather than a copy of it. Every other host function gets data, which is cheaper and cannot go
   * stale.
   *
   * @return whether every table argument arrives as a reference
   */
  default boolean keepsTableReferences() {
    return false;
  }

  /**
   * Wraps a host function that keeps the tables it is given.
   *
   * <p>The returned function behaves exactly like the one it wraps, and every table argument
   * arrives as a {@link io.github.leawind.luau4j.v1.api.value.LuauTableRef}, including tables
   * nested in another table.
   *
   * @param function the host function to wrap
   * @return a host function whose table arguments are references
   * @throws NullPointerException if {@code function} is null
   */
  static HostFunction keepingTableReferences(HostFunction function) {
    java.util.Objects.requireNonNull(function, "function");
    return new HostFunction() {
      @Override
      public boolean keepsTableReferences() {
        return true;
      }

      @Override
      public List<LuauMember> invoke(HostCallContext context, List<LuauValue> arguments)
          throws HostCallException {
        return function.invoke(context, arguments);
      }
    };
  }
}
