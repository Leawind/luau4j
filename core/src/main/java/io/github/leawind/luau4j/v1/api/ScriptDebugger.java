package io.github.leawind.luau4j.v1.api;

import io.github.leawind.luau4j.internal.jni.NativeBindings;
import io.github.leawind.luau4j.internal.jni.NativeDebugFrame;
import io.github.leawind.luau4j.internal.jni.NativeDebugFunction;
import io.github.leawind.luau4j.internal.jni.NativeDebugThread;
import io.github.leawind.luau4j.internal.jni.NativeDebugValue;
import io.github.leawind.luau4j.internal.jni.NativeDebugVariable;
import io.github.leawind.luau4j.internal.jni.NativeValue;
import io.github.leawind.luau4j.internal.jni.NativeValueCodec;
import io.github.leawind.luau4j.internal.validation.ModuleNames;
import io.github.leawind.luau4j.v1.api.debug.Breakpoint;
import io.github.leawind.luau4j.v1.api.debug.DebugFrame;
import io.github.leawind.luau4j.v1.api.debug.DebugFrameInfo;
import io.github.leawind.luau4j.v1.api.debug.DebugFunction;
import io.github.leawind.luau4j.v1.api.debug.DebugHook;
import io.github.leawind.luau4j.v1.api.debug.DebugOpaque;
import io.github.leawind.luau4j.v1.api.debug.DebugThread;
import io.github.leawind.luau4j.v1.api.debug.DebugValue;
import io.github.leawind.luau4j.v1.api.debug.DebugVariable;
import io.github.leawind.luau4j.v1.api.debug.PauseInfo;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.value.LuauValue;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Owner-thread debugger for one {@link ScriptInstance}.
 *
 * <p>Breakpoints and stepping refer to the compiled program the instance was created from. Every
 * method except {@link #requestPause()} and {@link #requestTerminate()} has to run on the
 * instance's owner thread while it is not executing. Breakpoints can be changed at any time the
 * instance is not executing, including while it is paused, and the read-only methods also work
 * while it is faulted.
 *
 * <p>While an invocation is paused the debugger inspects the program the way the upstream debug API
 * does: it lists coroutines, reads call frames, locals, arguments and upvalues, formats a stack
 * trace, sets a breakpoint on a closure, switches a coroutine into single-step mode and runs a hook
 * on a suspended coroutine. The closures and coroutines it reads are handles of that pause: they
 * become invalid as soon as the invocation continues.
 */
public final class ScriptDebugger {
  private final ScriptInstance instance;
  private final Map<RequestKey, Breakpoint> breakpoints = new LinkedHashMap<>();
  private final Map<ResolvedKey, Integer> resolvedReferences = new LinkedHashMap<>();
  private final Map<DebugThread, Long> threadIds = new IdentityHashMap<>();
  private final Map<Long, DebugThread> threadsById = new HashMap<>();
  private final Map<DebugFunction, Long> functionIds = new IdentityHashMap<>();
  private final Map<Long, DebugFunction> functionsById = new HashMap<>();
  private final Map<FrameKey, DebugFrame> framesByKey = new HashMap<>();
  private static final System.Logger LOGGER = System.getLogger(ScriptDebugger.class.getName());
  private static final byte[] EMPTY_BYTES = new byte[0];
  private int hookDepth;

  ScriptDebugger(ScriptInstance instance) {
    this.instance = Objects.requireNonNull(instance, "instance");
  }

  /**
   * Enables a source breakpoint and returns the executable line Luau selected.
   *
   * <p>A breakpoint that resolved is retained until it is removed or cleared and stops execution
   * whenever that line is about to run. A request that did not resolve reports {@code
   * resolvedLine() == 0} and is not retained. Asking for the same line again returns the existing
   * breakpoint.
   *
   * @param moduleName the logical module name
   * @param line the one-based requested line
   * @return the resolved breakpoint
   * @throws IllegalArgumentException if the module name is not a valid logical module name or the
   *     line is not positive
   * @throws IllegalStateException if the instance is closed, faulted or executing
   * @throws NullPointerException if {@code moduleName} is null
   */
  public Breakpoint setBreakpoint(String moduleName, int line) {
    ModuleNames.requireValid(moduleName);
    if (line <= 0) {
      throw new IllegalArgumentException("Breakpoint line must be positive");
    }
    instance.checkDebuggerAccess();
    RequestKey request = new RequestKey(moduleName, line);
    Breakpoint existing = breakpoints.get(request);
    if (existing != null) {
      return existing;
    }

    int resolvedLine = instance.updateBreakpoint(moduleName, line, true);
    Breakpoint breakpoint = new Breakpoint(moduleName, line, Math.max(resolvedLine, 0));
    if (breakpoint.resolved()) {
      breakpoints.put(request, breakpoint);
      ResolvedKey resolved = new ResolvedKey(moduleName, resolvedLine);
      resolvedReferences.merge(resolved, 1, Integer::sum);
    }
    return breakpoint;
  }

  /**
   * Enables or disables a breakpoint directly on a closure read from the paused program.
   *
   * <p>This is the upstream {@code lua_breakpoint}: the line is resolved inside that closure and no
   * module name is involved. The breakpoint lives in the closure's prototype for as long as the VM
   * lives, so it survives resuming the pause; resetting the instance builds a new VM, which drops
   * it.
   *
   * @param function the closure to place the breakpoint on
   * @param line the one-based requested line
   * @param enabled {@code true} to enable the breakpoint, {@code false} to disable it
   * @return the executable line Luau selected, or {@code -1} when the closure has no executable
   *     line at or after the request
   * @throws IllegalArgumentException if the line is not positive
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or
   *     the handle does not belong to the current pause
   * @throws NullPointerException if {@code function} is null
   */
  public int setBreakpoint(DebugFunction function, int line, boolean enabled) {
    Objects.requireNonNull(function, "function");
    if (line <= 0) {
      throw new IllegalArgumentException("Breakpoint line must be positive");
    }
    long handle = pausedHandle();
    return NativeBindings.debugBreakpoint(handle, requireFunction(function), line, enabled);
  }

  /**
   * Enables a breakpoint directly on a closure read from the paused program.
   *
   * @param function the closure to place the breakpoint on
   * @param line the one-based requested line
   * @return the executable line Luau selected, or {@code -1} when the closure has no executable
   *     line at or after the request
   * @throws IllegalArgumentException if the line is not positive
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or
   *     the handle does not belong to the current pause
   * @throws NullPointerException if {@code function} is null
   */
  public int setBreakpoint(DebugFunction function, int line) {
    return setBreakpoint(function, line, true);
  }

  /**
   * Disables a breakpoint previously returned by {@link #setBreakpoint}.
   *
   * <p>Only the exact active breakpoint can be removed; a breakpoint that already was removed, or
   * one that never resolved, is rejected.
   *
   * @param breakpoint the active breakpoint to disable
   * @throws IllegalArgumentException if the breakpoint is not active on this debugger
   * @throws IllegalStateException if the instance is closed, faulted or executing
   * @throws NullPointerException if {@code breakpoint} is null
   */
  public void removeBreakpoint(Breakpoint breakpoint) {
    instance.checkDebuggerAccess();
    Objects.requireNonNull(breakpoint, "breakpoint");
    RequestKey request = new RequestKey(breakpoint.moduleName(), breakpoint.requestedLine());
    Breakpoint active = breakpoints.get(request);
    if (!breakpoint.equals(active)) {
      throw new IllegalArgumentException("Breakpoint is not active on this debugger");
    }

    ResolvedKey resolved = new ResolvedKey(breakpoint.moduleName(), breakpoint.resolvedLine());
    int references = resolvedReferences.getOrDefault(resolved, 0);
    if (references <= 1) {
      instance.updateBreakpoint(breakpoint.moduleName(), breakpoint.resolvedLine(), false);
      resolvedReferences.remove(resolved);
    } else {
      resolvedReferences.put(resolved, references - 1);
    }
    breakpoints.remove(request);
  }

  /**
   * Disables every active breakpoint.
   *
   * @throws IllegalStateException if the instance is closed, faulted or executing
   */
  public void clearBreakpoints() {
    instance.checkDebuggerAccess();
    for (ResolvedKey breakpoint : Set.copyOf(resolvedReferences.keySet())) {
      instance.updateBreakpoint(breakpoint.moduleName(), breakpoint.line(), false);
    }
    resolvedReferences.clear();
    breakpoints.clear();
  }

  /**
   * Returns a snapshot of the breakpoints that are currently active.
   *
   * @return an immutable set of resolved breakpoints
   * @throws IllegalStateException if the instance is closed or executing
   */
  public Set<Breakpoint> breakpoints() {
    instance.checkDebuggerReadAccess();
    return Set.copyOf(breakpoints.values());
  }

  /**
   * Returns whether an invocation is paused in this debugger.
   *
   * @return {@code true} while a resumable invocation waits for the debugger
   * @throws IllegalStateException if the instance is closed or executing
   */
  public boolean isPaused() {
    return instance.debuggerPauseInfo().isPresent();
  }

  /**
   * Returns whether a coroutine stands on a breakpoint instruction.
   *
   * <p>This is the upstream {@code lua_atbreakpoint}, which reports whether the instruction the
   * coroutine stopped at is a breakpoint Luau planted rather than an ordinary instruction. A pause
   * a source breakpoint produced therefore reports {@code true}, while a pause requested through
   * {@link #requestPause()}, a debugger step and a single-step stop report {@code false}.
   *
   * <p>The upstream call only means something on a coroutine stopped inside Luau, and Luau moves
   * the instruction pointer past the breakpoint for the duration of its own debug hook, so inside a
   * {@link io.github.leawind.luau4j.v1.api.runtime.HostCallbacks#debugBreak(long, int)} hook the
   * upstream answer is {@code false}. Ask a paused coroutine instead.
   *
   * @param thread the coroutine to ask
   * @return {@code true} when the coroutine stopped on a breakpoint instruction
   * @throws IllegalStateException if the instance is closed, faulted, not paused, or the handle
   *     does not belong to the current pause
   * @throws NullPointerException if {@code thread} is null
   */
  public boolean atBreakpoint(DebugThread thread) {
    long threadId = requireThread(thread);
    instance.checkDebuggerPausedAccess();
    return instance.debugAtBreakpoint(threadId);
  }

  /**
   * Returns where and why the currently paused invocation stopped.
   *
   * @return the pause state, or empty when no invocation is paused
   * @throws IllegalStateException if the instance is closed or executing
   */
  public Optional<PauseInfo> pauseInfo() {
    return instance.debuggerPauseInfo();
  }

  /**
   * Lists the coroutines the paused program created.
   *
   * <p>This is the coroutine view a debugger needs to inspect work that is not on the paused stack:
   * every coroutine the VM still holds is listed with its status, its frame count and, for the ones
   * the pause suspended, its position in the suspended chain. A coroutine that the program created
   * but never resumed is listed with the {@link DebugThread.Status#OK} status and no frames.
   *
   * @return an immutable list of coroutine handles, ordered by their VM identity
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused
   */
  public List<DebugThread> threads() {
    return decodeThreads(NativeBindings.debugThreads(pausedHandle()));
  }

  /**
   * Returns the innermost coroutine the current pause suspended.
   *
   * <p>This is the coroutine that reached the breakpoint, the one whose location the pause reports
   * and whose frames come first in {@link PauseInfo#stackFrames()}.
   *
   * @return the innermost suspended coroutine, or empty when the pause has no coroutine
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused
   */
  public Optional<DebugThread> pausedThread() {
    for (DebugThread thread : threads()) {
      if (thread.pauseIndex() == 0) {
        return Optional.of(thread);
      }
    }
    return Optional.empty();
  }

  /**
   * Returns the number of call frames a coroutine holds.
   *
   * <p>This is the upstream {@code lua_stackdepth}.
   *
   * @param thread the coroutine to measure
   * @return the frame count
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or
   *     the handle does not belong to the current pause
   * @throws NullPointerException if {@code thread} is null
   */
  public int stackDepth(DebugThread thread) {
    long handle = pausedHandle();
    return NativeBindings.debugStackDepth(handle, requireThread(thread));
  }

  /**
   * Returns one call frame of a coroutine.
   *
   * <p>Level zero is the innermost frame. A level at or beyond {@link #stackDepth} has no frame.
   *
   * @param thread the coroutine to read
   * @param level the zero-based call level
   * @return the frame, or empty when the level holds no frame
   * @throws IllegalArgumentException if {@code level} is negative
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or
   *     the handle does not belong to the current pause
   * @throws NullPointerException if {@code thread} is null
   */
  public Optional<DebugFrame> frame(DebugThread thread, int level) {
    if (level < 0) {
      throw new IllegalArgumentException("Frame level must not be negative");
    }
    long handle = pausedHandle();
    long threadId = requireThread(thread);
    if (level >= NativeBindings.debugStackDepth(handle, threadId)) {
      return Optional.empty();
    }
    return Optional.of(canonicalFrame(thread, level));
  }

  /**
   * Returns every call frame of a coroutine, innermost first.
   *
   * @param thread the coroutine to read
   * @return an immutable list of frames, level zero first
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or
   *     the handle does not belong to the current pause
   * @throws NullPointerException if {@code thread} is null
   */
  public List<DebugFrame> frames(DebugThread thread) {
    long handle = pausedHandle();
    long threadId = requireThread(thread);
    int depth = NativeBindings.debugStackDepth(handle, threadId);
    List<DebugFrame> frames = new ArrayList<>(Math.max(depth, 0));
    for (int level = 0; level < depth; ++level) {
      frames.add(canonicalFrame(thread, level));
    }
    return List.copyOf(frames);
  }

  /**
   * Formats the call stack of a coroutine as text.
   *
   * <p>This is the upstream {@code lua_debugtrace}: one line per frame carrying the short source,
   * the current line and the function name where Luau reports one.
   *
   * @param thread the coroutine to format
   * @return the formatted stack, empty when the coroutine holds no frame
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or
   *     the handle does not belong to the current pause
   * @throws NullPointerException if {@code thread} is null
   */
  public String debugTrace(DebugThread thread) {
    long handle = pausedHandle();
    return text(NativeBindings.debugTrace(handle, requireThread(thread)));
  }

  /**
   * Reads one call frame, as the upstream {@code lua_getinfo} reports it.
   *
   * <p>The returned information carries the {@code n}, {@code S}, {@code l}, {@code u}, {@code a},
   * {@code p} and {@code f} groups: the function name, the source, the current and definition
   * lines, the upvalue and parameter counts, the proto identifiers, and the running closure.
   *
   * @param frame the frame to read
   * @return the frame information, or empty when the frame no longer addresses a call level
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or
   *     the handle does not belong to the current pause
   * @throws NullPointerException if {@code frame} is null
   */
  public Optional<DebugFrameInfo> frameInfo(DebugFrame frame) {
    Objects.requireNonNull(frame, "frame");
    long handle = pausedHandle();
    NativeDebugFrame nativeFrame =
        NativeBindings.debugFrameInfo(handle, requireThread(frame.thread()), frame.level());
    return Optional.ofNullable(nativeFrame).map(this::decodeFrameInfo);
  }

  /**
   * Reads one local variable of a call frame.
   *
   * <p>This is the upstream {@code lua_getlocal}: the index selects an active local of the frame,
   * starting at one, and a local the frame does not hold has no value.
   *
   * @param frame the frame to read
   * @param index the one-based local index
   * @return the named value, or empty when the frame holds no local at that index
   * @throws IllegalArgumentException if {@code index} is not positive
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or
   *     the handle does not belong to the current pause
   * @throws NullPointerException if {@code frame} is null
   */
  public Optional<DebugVariable> local(DebugFrame frame, int index) {
    return readVariable(frame, index, false);
  }

  /**
   * Reads every active local variable of a call frame, in index order.
   *
   * @param frame the frame to read
   * @return an immutable list of named values
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or
   *     the handle does not belong to the current pause
   * @throws NullPointerException if {@code frame} is null
   */
  public List<DebugVariable> locals(DebugFrame frame) {
    return readVariables(frame, false);
  }

  /**
   * Writes one local variable of a call frame.
   *
   * <p>This is the upstream {@code lua_setlocal}: the value is any value read from the same
   * program, so a closure read out of one slot can be stored into another. A coroutine handle and
   * an opaque reference have no value that can be pushed onto the stack, so they cannot be written.
   *
   * @param frame the frame to write
   * @param index the one-based local index
   * @param value the value to store
   * @return the name Luau reports for the local that was written, or empty when the frame held no
   *     local at that index
   * @throws IllegalArgumentException if {@code index} is not positive or the value cannot be
   *     written
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or
   *     the handle does not belong to the current pause
   * @throws NullPointerException if {@code frame} or {@code value} is null
   */
  public Optional<String> setLocal(DebugFrame frame, int index, DebugValue value) {
    Objects.requireNonNull(frame, "frame");
    if (index <= 0) {
      throw new IllegalArgumentException("Variable index must be positive");
    }
    long handle = pausedHandle();
    long threadId = requireThread(frame.thread());
    return name(
        NativeBindings.debugSetLocal(
            handle, threadId, frame.level(), index, toNativeWriteValue(value)));
  }

  /**
   * Reads one argument of a call frame.
   *
   * <p>This is the upstream {@code lua_getargument}. A frame written in native code has no
   * arguments to read, and an index beyond the declared parameters reads the extra arguments of a
   * variadic function.
   *
   * @param frame the frame to read
   * @param index the one-based argument index
   * @return the named value, or empty when the frame holds no argument at that index
   * @throws IllegalArgumentException if {@code index} is not positive
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or
   *     the handle does not belong to the current pause
   * @throws NullPointerException if {@code frame} is null
   */
  public Optional<DebugVariable> argument(DebugFrame frame, int index) {
    return readVariable(frame, index, true);
  }

  /**
   * Reads every argument of a call frame, in index order.
   *
   * @param frame the frame to read
   * @return an immutable list of named values
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or
   *     the handle does not belong to the current pause
   * @throws NullPointerException if {@code frame} is null
   */
  public List<DebugVariable> arguments(DebugFrame frame) {
    return readVariables(frame, true);
  }

  /**
   * Reads one upvalue of a closure.
   *
   * <p>This is the upstream {@code lua_getupvalue}: the index selects an upvalue of the closure,
   * starting at one, whether the closure is still on the stack or was read out of a variable.
   *
   * @param function the closure to read
   * @param index the one-based upvalue index
   * @return the named value, or empty when the closure has no upvalue at that index
   * @throws IllegalArgumentException if {@code index} is not positive
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or
   *     the handle does not belong to the current pause
   * @throws NullPointerException if {@code function} is null
   */
  public Optional<DebugVariable> upvalue(DebugFunction function, int index) {
    Objects.requireNonNull(function, "function");
    if (index <= 0) {
      throw new IllegalArgumentException("Upvalue index must be positive");
    }
    long handle = pausedHandle();
    NativeDebugVariable nativeVariable =
        NativeBindings.debugUpvalue(handle, requireFunction(function), index);
    return Optional.ofNullable(nativeVariable).map(this::decodeVariable);
  }

  /**
   * Writes one upvalue of a closure.
   *
   * <p>This is the upstream {@code lua_setupvalue}: the value is any value read from the same
   * program, and the name is the one Luau reports for the upvalue that was written.
   *
   * @param function the closure to write
   * @param index the one-based upvalue index
   * @param value the value to store
   * @return the name Luau reports for the upvalue that was written, or empty when the closure held
   *     no upvalue at that index
   * @throws IllegalArgumentException if {@code index} is not positive or the value cannot be
   *     written
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or
   *     the handle does not belong to the current pause
   * @throws NullPointerException if {@code function} or {@code value} is null
   */
  public Optional<String> setUpvalue(DebugFunction function, int index, DebugValue value) {
    Objects.requireNonNull(function, "function");
    if (index <= 0) {
      throw new IllegalArgumentException("Upvalue index must be positive");
    }
    long handle = pausedHandle();
    return name(
        NativeBindings.debugSetUpvalue(
            handle, requireFunction(function), index, toNativeWriteValue(value)));
  }

  /**
   * Switches one coroutine into or out of single-step mode.
   *
   * <p>This is the upstream {@code lua_singlestep}. A coroutine in single-step mode stops at every
   * instruction it runs, which is the raw switch the stepping conveniences {@link #stepInto()},
   * {@link #stepOver()} and {@link #stepOut()} are built on. The switch stays in effect until it is
   * turned off, also across further pauses.
   *
   * @param thread the coroutine to switch
   * @param enabled {@code true} to stop at every instruction, {@code false} to run normally
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or
   *     the handle does not belong to the current pause
   * @throws NullPointerException if {@code thread} is null
   */
  public void setSingleStep(DebugThread thread, boolean enabled) {
    long handle = pausedHandle();
    NativeBindings.debugSingleStep(handle, requireThread(thread), enabled);
  }

  /**
   * Runs a callback inside the VM on a suspended coroutine.
   *
   * <p>This is the upstream {@code lua_callhook}. The callback runs before the coroutine continues
   * and receives its innermost frame, so it can read the instruction the coroutine stands at. The
   * callback may read the program through this debugger but must not continue it.
   *
   * @param thread the suspended coroutine to run the hook on
   * @param hook the callback to run
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, the
   *     handle does not belong to the current pause, the coroutine is not suspended, the coroutine
   *     holds no call frame, or another hook is already running
   * @throws NullPointerException if {@code thread} or {@code hook} is null
   */
  public void callHook(DebugThread thread, DebugHook hook) {
    Objects.requireNonNull(hook, "hook");
    long handle = pausedHandle();
    long threadId = requireThread(thread);
    if (hookDepth > 0) {
      throw new IllegalStateException("A debug hook cannot run another debug hook");
    }
    if (NativeBindings.debugStackDepth(handle, threadId) <= 0) {
      throw new IllegalStateException("A debug hook requires a coroutine with a call frame");
    }
    DebugFrame frame = canonicalFrame(thread, 0);
    ++hookDepth;
    try {
      NativeBindings.debugCallHook(
          handle,
          threadId,
          () -> {
            try {
              hook.onHook(frame);
            } catch (Throwable throwable) {
              // A hook that fails has already done whatever it did to the program; letting the
              // failure cross the boundary would leave an exception pending on the VM stack for the
              // calls that still run inside the hook.
              LOGGER.log(System.Logger.Level.WARNING, "Debug hook failed", throwable);
            }
          });
    } finally {
      --hookDepth;
    }
  }

  /**
   * Requests a resumable pause at the next yieldable Luau safepoint.
   *
   * <p>This method is thread-safe and does not access the Luau stack from the calling thread.
   */
  public void requestPause() {
    instance.requestDebuggerPause();
  }

  /**
   * Requests termination at the next Luau safepoint or before a paused invocation resumes.
   *
   * <p>This method is thread-safe and does not access the Luau stack from the calling thread.
   */
  public void requestTerminate() {
    instance.requestDebuggerTermination();
  }

  /**
   * Continues the paused invocation with its original context and remaining budget.
   *
   * @return the result of the continued execution
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or a
   *     debug hook is running
   */
  public ExecutionResult resume() {
    requireNoHook();
    return instance.resumePaused();
  }

  /**
   * Continues until execution reaches a different visible source location.
   *
   * @return the result of the continued execution
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or a
   *     debug hook is running
   */
  public ExecutionResult stepInto() {
    requireNoHook();
    return instance.stepPaused(1);
  }

  /**
   * Continues until the current frame reaches a new location or returns.
   *
   * @return the result of the continued execution
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or a
   *     debug hook is running
   */
  public ExecutionResult stepOver() {
    requireNoHook();
    return instance.stepPaused(2);
  }

  /**
   * Continues until execution returns from the current Luau call level.
   *
   * @return the result of the continued execution
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or a
   *     debug hook is running
   */
  public ExecutionResult stepOut() {
    requireNoHook();
    return instance.stepPaused(3);
  }

  /**
   * Continues the paused invocation by raising an error value in it.
   *
   * <p>This is the upstream {@code lua_resumeerror} on the coroutine the pause suspended: the value
   * travels through the paused program the way an error Luau raised does, so a {@code pcall} or an
   * {@code xpcall} handler still standing above the stop sees it and can handle it. The invocation
   * therefore ends through the script's own error handling rather than being discarded; use {@link
   * #terminate()} to drop it instead.
   *
   * @param error the error value to raise, which must be a value that can be pushed
   * @return the result of the continued execution
   * @throws IllegalArgumentException if the value cannot be written
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or a
   *     debug hook is running
   * @throws NullPointerException if {@code error} is null
   */
  public ExecutionResult resumeError(DebugValue error) {
    requireNoHook();
    return instance.resumePausedError(toNativeWriteValue(error));
  }

  /**
   * Discards the paused invocation.
   *
   * <p>The invocation ends as {@link ExecutionResult.Terminated}; the instance keeps its VM, so the
   * next invocation runs normally.
   *
   * @return a result that reports the termination
   * @throws IllegalStateException if the instance is closed, faulted, executing or not paused, or a
   *     debug hook is running
   */
  public ExecutionResult terminate() {
    requireNoHook();
    return instance.terminatePaused();
  }

  void reapplyAfterReset() {
    for (ResolvedKey breakpoint : resolvedReferences.keySet()) {
      int resolved = instance.updateBreakpoint(breakpoint.moduleName(), breakpoint.line(), true);
      if (resolved != breakpoint.line()) {
        throw new IllegalStateException(
            "Breakpoint resolution changed after resetting the same compiled program");
      }
    }
  }

  /** Drops the handles of the pause that just ended and forgets that a hook is running. */
  void invalidatePause() {
    threadIds.clear();
    threadsById.clear();
    functionIds.clear();
    functionsById.clear();
    framesByKey.clear();
    hookDepth = 0;
  }

  private long pausedHandle() {
    instance.checkDebuggerPausedAccess();
    return instance.debuggerHandle();
  }

  private long requireThread(DebugThread thread) {
    Objects.requireNonNull(thread, "thread");
    Long id = threadIds.get(thread);
    if (id == null) {
      throw new IllegalStateException("Debug thread handle does not belong to the current pause");
    }
    return id;
  }

  private long requireFunction(DebugFunction function) {
    Long id = functionIds.get(function);
    if (id == null) {
      throw new IllegalStateException("Debug function handle does not belong to the current pause");
    }
    return id;
  }

  /**
   * Encodes a value the debugger writes back into the program.
   *
   * <p>A closure travels as the handle the pause retained it under. A coroutine cannot be pushed
   * onto a stack by the upstream API at all, and an opaque reference has no value behind it, so
   * neither can be written.
   */
  private NativeDebugValue toNativeWriteValue(DebugValue value) {
    Objects.requireNonNull(value, "value");
    if (value instanceof DebugFunction function) {
      NativeDebugFunction closure =
          new NativeDebugFunction(
              requireFunction(function), EMPTY_BYTES, EMPTY_BYTES, -1, 0, -1, 0);
      return new NativeDebugValue(1, null, closure, null, EMPTY_BYTES, EMPTY_BYTES, 0);
    }
    if (value instanceof LuauValue data) {
      return new NativeDebugValue(
          0,
          NativeValueCodec.toNativeValues(List.of(data), instance.handleRegistry())[0],
          null,
          null,
          EMPTY_BYTES,
          EMPTY_BYTES,
          0);
    }
    if (value instanceof DebugThread) {
      throw new IllegalArgumentException(
          "A coroutine handle cannot be written back into the program");
    }
    throw new IllegalArgumentException("An opaque reference carries no value to write");
  }

  private static Optional<String> name(byte[] utf8) {
    return Optional.ofNullable(utf8).map(ScriptDebugger::text);
  }

  private static String text(byte[] utf8) {
    return new String(utf8, StandardCharsets.UTF_8);
  }

  private void requireNoHook() {
    if (hookDepth > 0) {
      throw new IllegalStateException(
          "A paused invocation cannot continue while a debug hook runs");
    }
  }

  private Optional<DebugVariable> readVariable(DebugFrame frame, int index, boolean argument) {
    Objects.requireNonNull(frame, "frame");
    if (index <= 0) {
      throw new IllegalArgumentException("Variable index must be positive");
    }
    long handle = pausedHandle();
    long threadId = requireThread(frame.thread());
    NativeDebugVariable nativeVariable =
        argument
            ? NativeBindings.debugArgument(handle, threadId, frame.level(), index)
            : NativeBindings.debugLocal(handle, threadId, frame.level(), index);
    return Optional.ofNullable(nativeVariable).map(this::decodeVariable);
  }

  private List<DebugVariable> readVariables(DebugFrame frame, boolean argument) {
    Objects.requireNonNull(frame, "frame");
    long handle = pausedHandle();
    long threadId = requireThread(frame.thread());
    List<DebugVariable> variables = new ArrayList<>();
    for (int index = 1; ; ++index) {
      NativeDebugVariable nativeVariable =
          argument
              ? NativeBindings.debugArgument(handle, threadId, frame.level(), index)
              : NativeBindings.debugLocal(handle, threadId, frame.level(), index);
      if (nativeVariable == null) {
        return List.copyOf(variables);
      }
      variables.add(decodeVariable(nativeVariable));
    }
  }

  private List<DebugThread> decodeThreads(NativeDebugThread[] nativeThreads) {
    List<DebugThread> threads = new ArrayList<>(nativeThreads.length);
    for (NativeDebugThread nativeThread : nativeThreads) {
      threads.add(decodeThread(nativeThread));
    }
    return List.copyOf(threads);
  }

  private DebugThread decodeThread(NativeDebugThread nativeThread) {
    DebugThread existing = threadsById.get(nativeThread.id());
    if (existing != null) {
      return existing;
    }
    DebugThread thread = nativeThread.toDebugThread();
    threadsById.put(nativeThread.id(), thread);
    threadIds.put(thread, nativeThread.id());
    return thread;
  }

  private DebugFunction decodeFunction(NativeDebugFunction nativeFunction) {
    if (nativeFunction == null) {
      throw new LinkageError("Native debugger frame carried no closure");
    }
    DebugFunction existing = functionsById.get(nativeFunction.handle());
    if (existing != null) {
      return existing;
    }
    DebugFunction function =
        new DebugFunction(
            text(nativeFunction.nameUtf8()),
            text(nativeFunction.sourceUtf8()),
            nativeFunction.definedLine(),
            nativeFunction.protoId(),
            nativeFunction.bytecodeId(),
            nativeFunction.upvalueCount());
    functionsById.put(nativeFunction.handle(), function);
    functionIds.put(function, nativeFunction.handle());
    return function;
  }

  private DebugFrameInfo decodeFrameInfo(NativeDebugFrame nativeFrame) {
    return new DebugFrameInfo(
        text(nativeFrame.sourceUtf8()),
        text(nativeFrame.shortSourceUtf8()),
        text(nativeFrame.whatUtf8()),
        text(nativeFrame.functionNameUtf8()),
        nativeFrame.definedLine(),
        nativeFrame.currentLine(),
        nativeFrame.protoId(),
        nativeFrame.bytecodeId(),
        nativeFrame.upvalueCount(),
        nativeFrame.parameterCount(),
        nativeFrame.vararg(),
        nativeFrame.customExecution(),
        nativeFrame.inCustomExecution(),
        decodeFunction(nativeFrame.function()));
  }

  private DebugVariable decodeVariable(NativeDebugVariable nativeVariable) {
    return new DebugVariable(text(nativeVariable.nameUtf8()), decodeValue(nativeVariable.value()));
  }

  private DebugValue decodeValue(NativeDebugValue nativeValue) {
    return switch (nativeValue.kind()) {
      case 0 ->
          NativeValueCodec.fromNativeValues(
                  new NativeValue[] {nativeValue.data()}, instance.handleRegistry())
              .get(0);
      case 1 -> decodeFunction(nativeValue.function());
      case 2 -> decodeThread(nativeValue.thread());
      case 3 ->
          new DebugOpaque(
              text(nativeValue.typeNameUtf8()),
              text(nativeValue.descriptionUtf8()),
              nativeValue.identity());
      default -> throw new LinkageError("Unknown native debug value kind: " + nativeValue.kind());
    };
  }

  private DebugFrame canonicalFrame(DebugThread thread, int level) {
    return framesByKey.computeIfAbsent(
        new FrameKey(thread, level), key -> new DebugFrame(key.thread(), key.level()));
  }

  private record RequestKey(String moduleName, int line) {}

  private record ResolvedKey(String moduleName, int line) {}

  private record FrameKey(DebugThread thread, int level) {}
}
