package io.github.leawind.luau.v1.api.host;

import io.github.leawind.luau.v1.api.value.LuauMember;
import io.github.leawind.luau.v1.api.value.LuauValue;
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
 * <p>Arguments follow the value boundary. A plain script table the script passes back arrives as
 * data and its metatable stays on the Luau side; a table that carries a metatable, a table the host
 * created itself and any reference that has to keep its identity arrive as a handle instead.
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
}
