package io.github.leawind.luau.v1.api.host;

import io.github.leawind.luau.v1.api.value.LuauMember;
import io.github.leawind.luau.v1.api.value.LuauValue;
import java.util.List;

/**
 * A Java function exposed through a registered host module.
 *
 * <p>A host function is a {@link LuauMember}: it sits in the table a module exports, stands alone
 * as an instance global, or travels as a member of any value the host hands to a script, and a
 * table it returns may carry host functions of its own.
 *
 * <p>Host functions run on the owner thread of the script instance that called them, inside the
 * invocation that called them, and share its budget: every call counts against the host-call limit,
 * and every byte counted through {@link HostCallContext#recordOutputBytes(long)} against the
 * host-output limit.
 *
 * <p>Arguments follow the value boundary. A host table the script passes back arrives as a data
 * table holding its fields, and its metatable stays on the Luau side.
 */
@FunctionalInterface
public interface HostFunction extends LuauMember {
  /**
   * Invokes the function with safe decoded arguments.
   *
   * @param context the capabilities and output accounting of the current invocation
   * @param arguments the arguments the script passed, in order; empty when there were none
   * @return all Luau return values; an empty list returns nothing
   * @throws HostCallException to raise a Luau error carrying the error value of the exception, or
   *     its message when the exception reports no value
   */
  List<LuauValue> invoke(HostCallContext context, List<LuauValue> arguments)
      throws HostCallException;
}
