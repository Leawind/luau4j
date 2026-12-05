package io.github.leawind.luau4j.v1.api.debug;

/**
 * A callback the VM runs on a suspended thread.
 *
 * <p>The debugger invokes it through {@link
 * io.github.leawind.luau4j.v1.api.ScriptDebugger#callHook(DebugThread, DebugHook)}, which maps the
 * upstream {@code lua_callhook}: the callback runs inside the VM, before execution continues, so
 * reading the frame it receives is how a hook inspects the point it was called for. The frame
 * addresses level zero, the instruction the hook stands at.
 *
 * <p>A hook that throws is caught and logged, so a failure stays inside the hook and the suspended
 * thread continues from the point it was called for.
 */
@FunctionalInterface
public interface DebugHook {
  /**
   * Runs for the instruction the hook was called for.
   *
   * @param frame the innermost frame of the suspended thread
   */
  void onHook(DebugFrame frame);
}
