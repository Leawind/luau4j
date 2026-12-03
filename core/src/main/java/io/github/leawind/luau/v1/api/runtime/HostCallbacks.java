package io.github.leawind.luau.v1.api.runtime;

/**
 * The VM's own callback hooks, forwarded to the host as the upstream API defines them.
 *
 * <p>Luau raises these hooks from inside the VM: at safepoints, when a thread is created or
 * destroyed, on the debugger's break, step and interrupt events, after a protected call ended in an
 * error, around a coroutine resume, on heap allocation and release, when a string is assigned an
 * atom id and before a finalizer is attached to a coroutine. Every hook has an empty default, so a
 * host overrides only the events it observes, and {@link #EMPTY} observes none.
 *
 * <p>A hook runs on the thread that owns the instance, synchronously inside the invocation that
 * raised it. It must not call back into that instance: an invocation started from a hook is
 * rejected like any other invocation started while the instance is executing. Whatever a hook
 * throws is caught and logged on the Java side, so a failure never becomes a pending JNI exception
 * and never unwinds the C stack; the invocation continues as though the hook had returned its
 * default value, except that a failed {@link #interrupt} is read as an interrupt.
 *
 * <p>Installing no hooks costs nothing: Luau tests the callback pointer before it calls one, and
 * the native boundary tests the reference again before it crosses into Java. Passing {@link #EMPTY}
 * installs none as well.
 *
 * <p>The upstream {@code panic} hook is not provided. This build compiles Luau with C++ exceptions
 * ({@code LUA_USE_LONGJMP} is 0), so an unprotected error is reported by throwing {@code
 * lua_exception} and the panic hook is never called.
 */
public interface HostCallbacks {
  /** The hooks that observe nothing; passing it is the same as installing no hooks at all. */
  HostCallbacks EMPTY = new HostCallbacks() {};

  /**
   * Called at a VM safepoint.
   *
   * <p>A negative {@code gcState} marks a safepoint of the instruction loop or of the string
   * library, and a non-negative one marks a GC phase; the value is forwarded unchanged.
   *
   * <p>Interrupting ends the current resume at this safepoint, the way Luau's own {@code lua_break}
   * does. When it ends the invocation, the result is {@link ExecutionResult.RuntimeFailed} and the
   * instance is faulted. A hook that fails is read as an interrupt.
   *
   * @param gcState the safepoint state, negative outside the collector
   * @return {@code true} to interrupt the running script at this safepoint, {@code false} to
   *     continue
   */
  default boolean interrupt(int gcState) {
    return false;
  }

  /**
   * Called when a Luau thread is created or destroyed.
   *
   * @param created {@code true} when the thread has just been created, {@code false} when it is
   *     about to be freed
   * @param threadId the identity of the Luau thread, which stays valid for the lifetime of that
   *     thread; it is not a Java thread id
   */
  default void userthread(boolean created, long threadId) {}

  /** Called when the VM reaches a breakpoint, after the built-in debugger handled it. */
  default void debugBreak() {}

  /** Called after a single-step instruction, after the built-in debugger handled it. */
  default void debugStep() {}

  /** Called when another thread interrupted this one, after the built-in debugger handled it. */
  default void debugInterrupt() {}

  /**
   * Called when a protected call ends in an error.
   *
   * <p>This is where an error the script caught with {@code pcall} stays observable: the invocation
   * itself completes normally.
   */
  default void debugProtectedError() {}

  /** Called before Luau resumes a coroutine. */
  default void beforeResume() {}

  /** Called after Luau returns from resuming a coroutine. */
  default void afterResume() {}

  /**
   * Called after a heap object or array was allocated.
   *
   * <p>It runs for every allocation the VM makes, which is frequent; a host that needs it pays for
   * a boundary crossing per allocation.
   *
   * @param block the address of the block, as a non-zero value
   * @param oldSize the size of the block before the change
   * @param newSize the size of the block after the change
   * @param memCat the memory category the allocation is charged to
   * @param tt the Luau type tag of the object, or the tag that marks a raw array
   * @param tag the tag the allocator was given, or 0 when it was given none
   */
  default void allocated(long block, long oldSize, long newSize, int memCat, int tt, int tag) {}

  /**
   * Called before a heap block is freed.
   *
   * @param block the address of the block, as a non-zero value
   */
  default void freed(long block) {}

  /**
   * Called when a string is created, so the host can assign it an atom id.
   *
   * <p>The value is the string's bytes decoded as UTF-8, with malformed sequences replaced; a host
   * that needs the exact bytes should not rely on atom ids. The returned id is truncated to 16 bits
   * like the upstream {@code int16_t}, and {@code -1} means the host assigns no atom.
   *
   * @param value the string contents
   * @return the atom id for this string, or {@code -1} for none
   */
  default int atomId(String value) {
    return -1;
  }

  /**
   * Called before a finalizer is attached to a coroutine by the current thread.
   *
   * @param threadId the identity of the coroutine the finalizer is attached to
   */
  default void finalizerAttached(long threadId) {}
}
