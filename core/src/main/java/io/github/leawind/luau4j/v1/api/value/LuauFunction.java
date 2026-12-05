package io.github.leawind.luau4j.v1.api.value;

import io.github.leawind.luau4j.v1.api.ScriptInstance;
import io.github.leawind.luau4j.v1.api.host.HostCallException;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import java.util.List;
import java.util.Objects;

/**
 * A handle to a Luau function.
 *
 * <p>A function is a value like any other, so a script can hand one to a host function, and the
 * host can keep it and call it later. This handle is that value: it names the closure the VM holds,
 * not a copy of it.
 *
 * <p>Two ways lead to the function:
 *
 * <ul>
 *   <li>{@link #call(List)} calls it from outside a running invocation, with the same
 *       protected-call semantics {@code lua_pcall} has and with the budget, yield and debugger
 *       facilities of the instance.
 *   <li>{@link #invoke(List)} calls it from inside a host call, which is the upstream {@code
 *       lua_pcall} on the running thread. A function invoked this way cannot yield, exactly like
 *       the host function that invokes it.
 * </ul>
 *
 * <p>A handle keeps the closure reachable until it is closed or its instance is reset or closed.
 * Close a handle that the host no longer needs so that the closure can be collected.
 */
public final class LuauFunction implements LuauHandle {
  private final HandleState state;

  LuauFunction(HandleRegistry registry, long referenceId) {
    this.state = new HandleState(this, registry, referenceId);
  }

  @Override
  public ScriptInstance instance() {
    return state.instance();
  }

  @Override
  public boolean isValid() {
    return state.isValid();
  }

  @Override
  public void close() {
    state.close();
  }

  /**
   * Calls this function from outside a running invocation.
   *
   * <p>This is the same operation as {@link ScriptInstance#call(LuauMember, List)} with this handle
   * as the callable, so the instance has to be idle on its owner thread.
   *
   * @param arguments the arguments to pass, in order
   * @return the execution result
   * @throws IllegalStateException if this handle is not valid, the instance is busier than an idle
   *     owner thread allows, or the call runs on another thread
   * @throws NullPointerException if {@code arguments} is null or contains null
   */
  public ExecutionResult call(List<? extends LuauMember> arguments) {
    Objects.requireNonNull(arguments, "arguments");
    return state.instance().call(this, arguments);
  }

  /**
   * Calls this function from inside a host call of its own instance.
   *
   * <p>This is the upstream {@code lua_pcall} on the running thread: the call is protected, so a
   * script error arrives as a {@link HostCallException} carrying the error value, and the host
   * function that invoked it continues. The invoked function cannot yield, because the host
   * function that runs the call is not yieldable either.
   *
   * @param arguments the arguments to pass, in order
   * @return the values the function returned
   * @throws HostCallException if the function raised an error
   * @throws IllegalStateException if this handle is not valid, or the call does not run inside a
   *     host call of its instance
   * @throws NullPointerException if {@code arguments} is null or contains null
   */
  public List<LuauValue> invoke(List<? extends LuauMember> arguments) throws HostCallException {
    Objects.requireNonNull(arguments, "arguments");
    return state.instance().invokeInHostCall(this, arguments);
  }

  long referenceSlot() {
    return state.referenceId();
  }

  @Override
  public String toString() {
    return "LuauFunction[valid=" + isValid() + "]";
  }
}
