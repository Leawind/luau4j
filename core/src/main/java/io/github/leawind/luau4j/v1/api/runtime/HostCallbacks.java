package io.github.leawind.luau4j.v1.api.runtime;

import java.util.Optional;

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
 * <p>The upstream callback struct carries one private pointer slot for the embedder, {@code
 * lua_Callbacks::userdata}, which Luau promises never to overwrite. This runtime keeps its own
 * state in the thread data {@code lua_getthreaddata} returns instead, so that slot stays at its
 * null value and the host's state belongs in its {@code HostCallbacks} implementation.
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
   * does, so the invocation is suspended and the result is {@link ExecutionResult.Paused} with
   * {@link io.github.leawind.luau4j.v1.api.debug.PauseInfo.Reason#HOST_INTERRUPT}. The suspended
   * invocation can be resumed, stepped or terminated through its debugger, and the VM stays usable
   * either way. A hook that fails is read as an interrupt.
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
   * <p>This is the upstream {@code userthread(lua_State* LP, lua_State* L)}, with each state named
   * by the identity {@link io.github.leawind.luau4j.v1.api.debug.DebugThread#id()} reports.
   *
   * @param parentThreadId the thread that created {@code threadId}, or {@code 0} when the thread is
   *     being destroyed, which is the upstream {@code LP == NULL}
   * @param threadId the identity of the Luau thread, which stays valid for the lifetime of that
   *     thread; it is not a Java thread id
   */
  default void userthread(long parentThreadId, long threadId) {}

  /**
   * Called when the VM reaches a breakpoint, after the built-in debugger handled it.
   *
   * <p>This is the upstream {@code debugbreak(lua_State* L, lua_Debug* ar)}. Luau fills only {@code
   * ar->currentline} before that hook, and passes its own state as {@code L}; the call arrives here
   * with the same two pieces of information. Read the rest of the frame through {@link
   * io.github.leawind.luau4j.v1.api.ScriptDebugger} once execution pauses.
   *
   * @param threadId the identity of the thread that reached the breakpoint
   * @param currentLine the line the instruction stands at, or {@code -1} for a frame written in
   *     native code
   */
  default void debugBreak(long threadId, int currentLine) {}

  /**
   * Called after a single-step instruction, after the built-in debugger handled it.
   *
   * <p>This is the upstream {@code debugstep(lua_State* L, lua_Debug* ar)}, which carries the same
   * two pieces of information as {@link #debugBreak(long, int)}.
   *
   * @param threadId the identity of the thread that stepped
   * @param currentLine the line the instruction stands at, or {@code -1} for a frame written in
   *     native code
   */
  default void debugStep(long threadId, int currentLine) {}

  /**
   * Called when another thread interrupted this one, after the built-in debugger handled it.
   *
   * <p>This is the upstream {@code debuginterrupt(lua_State* L, lua_Debug* ar)}: the hook runs on
   * {@code L}, the thread whose break is being reported, and {@code ar->userdata} is the coroutine
   * that was suspended, which Luau passes here as a thread identity.
   *
   * @param threadId the identity of the thread the hook runs on
   * @param suspendedThreadId the identity of the coroutine that was suspended, or {@code 0} when
   *     Luau passed none
   */
  default void debugInterrupt(long threadId, long suspendedThreadId) {}

  /**
   * Called when a protected call ends in an error.
   *
   * <p>This is the upstream {@code debugprotectederror(lua_State* L)}. The hook runs on the thread
   * whose protected call caught the error, and the error value Luau raised is still on that
   * thread's stack when the hook runs, which is what makes an error the script caught with {@code
   * pcall} observable here; the invocation itself completes normally.
   *
   * @param threadId the identity of the thread the error was raised in
   * @param error the error value Luau raised, empty when the thread carries none
   */
  default void debugProtectedError(long threadId, Optional<ErrorValue> error) {}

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
   * <p>This is the upstream {@code useratom(lua_State* L, const char* s, size_t l)}: the value is
   * the string's bytes exactly as Luau holds them, and Luau strings are arbitrary byte sequences,
   * so a host that wants text decodes it itself. The returned id is truncated to 16 bits like the
   * upstream {@code int16_t}, and {@code -1} means the host assigns no atom.
   *
   * @param value the string's bytes, which the host must not modify
   * @return the atom id for this string, or {@code -1} for none
   */
  default int atomId(byte[] value) {
    return -1;
  }

  /**
   * Called before a finalizer is attached to a coroutine by the current thread.
   *
   * <p>This is the upstream {@code userfinalizer(lua_State* L, lua_State* co)}, with each state
   * named by the identity {@link io.github.leawind.luau4j.v1.api.debug.DebugThread#id()} reports.
   *
   * @param ownerThreadId the identity of the thread that attaches the finalizer
   * @param coroutineThreadId the identity of the coroutine the finalizer is attached to
   */
  default void finalizerAttached(long ownerThreadId, long coroutineThreadId) {}
}
