package io.github.leawind.luau.v1.api;

import io.github.leawind.luau.internal.jni.NativeBindings;
import io.github.leawind.luau.internal.jni.NativeDebugValue;
import io.github.leawind.luau.internal.jni.NativeHostCallResult;
import io.github.leawind.luau.internal.jni.NativeHostRegistry;
import io.github.leawind.luau.internal.jni.NativeResultDecoder;
import io.github.leawind.luau.internal.jni.NativeValue;
import io.github.leawind.luau.internal.jni.NativeValueCodec;
import io.github.leawind.luau.v1.api.debug.FunctionCoverage;
import io.github.leawind.luau.v1.api.debug.PauseInfo;
import io.github.leawind.luau.v1.api.host.HostCallContext;
import io.github.leawind.luau.v1.api.host.HostCallException;
import io.github.leawind.luau.v1.api.host.HostFunction;
import io.github.leawind.luau.v1.api.host.HostModule;
import io.github.leawind.luau.v1.api.runtime.ExecutionBudget;
import io.github.leawind.luau.v1.api.runtime.ExecutionMetrics;
import io.github.leawind.luau.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau.v1.api.runtime.GcOperation;
import io.github.leawind.luau.v1.api.runtime.HostCallbacks;
import io.github.leawind.luau.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau.v1.api.runtime.StandardLibrary;
import io.github.leawind.luau.v1.api.value.HandleRegistry;
import io.github.leawind.luau.v1.api.value.LuauBufferRef;
import io.github.leawind.luau.v1.api.value.LuauFunction;
import io.github.leawind.luau.v1.api.value.LuauHandle;
import io.github.leawind.luau.v1.api.value.LuauMember;
import io.github.leawind.luau.v1.api.value.LuauTable;
import io.github.leawind.luau.v1.api.value.LuauTableRef;
import io.github.leawind.luau.v1.api.value.LuauValue;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * An isolated persistent Luau VM.
 *
 * <p>Mutable globals and required-module caches survive successful calls and are never shared
 * between instances. Globals supplied by the {@link
 * io.github.leawind.luau.v1.api.runtime.InstanceConfig} are part of every VM the instance builds,
 * and a sandboxed VM freezes the table that holds them.
 *
 * <p>An instance belongs to the thread that created it and rejects calls from any other thread.
 * {@link #execute} loads and resumes the root chunk on demand and may be called any number of
 * times; each call sees the globals, module cache and coverage the earlier ones left behind. {@link
 * #initialize} runs that same chunk and additionally adopts one returned table as the export table
 * {@link #invokeExport(String, List)} reads names from; {@link #bindExports(int)} adopts one
 * without running anything.
 *
 * <p>A script error, a host function failure, a reached limit, a rejected value and a debugger
 * termination all arrive as an {@link ExecutionResult} and leave the instance usable: the failed
 * thread is reset and the globals survive, exactly as a failed {@code lua_resume} leaves a Luau
 * state usable. Only a failure of the native boundary itself makes the instance unusable, which
 * {@link #isFaulted()} reports until {@link #reset()} or {@link #close()}.
 *
 * <p>A script yield suspends the invocation until {@link #resumeYielded(List)} supplies the values
 * of the yield expression or {@link #resumeYieldedError(LuauValue)} raises an error there; a
 * debugger pause keeps the invoked coroutine alive until its debugger continues or terminates it.
 * Both a yielded and a paused invocation make the instance reject other calls meanwhile.
 *
 * <p>Every invocation runs under the {@link ExecutionBudget} passed to it and reports its own
 * usage. A host that lets initialization and export calls share one allowance accumulates their
 * {@link ExecutionMetrics} and passes the remainder, computed with {@link
 * ExecutionBudget#remainingAfter}, to the next call. A paused invocation keeps its own remaining
 * budget, and resuming it reports the whole invocation.
 */
public final class ScriptInstance implements AutoCloseable {
  private final Thread ownerThread;
  private final byte[] rootModuleNameUtf8;
  private final byte[][] moduleNamesUtf8;
  private final byte[][] bytecodes;
  private final List<HostModule> hostModules;
  private final InstanceConfig config;
  private final byte[][] globalNamesUtf8;
  private final NativeValue[] globalValues;
  private final byte[][] libraryExtensionNamesUtf8;
  private final byte[][] libraryExtensionKeysUtf8;
  private final NativeValue[] libraryExtensionValues;
  private final HostFunction requireLoader;
  private final ScriptDebugger debugger;
  private final ReentrantReadWriteLock nativeHandleLock = new ReentrantReadWriteLock();
  private NativeHostRegistry hostRegistry;
  private HandleRegistry handleRegistry;
  private long nativeHandle;
  private boolean faulted;
  private boolean exportsBound;
  private boolean running;
  private PausedOperation pausedOperation;
  private HostCallContext pausedHostContext;
  private PauseInfo pauseInfo;
  private PausedOperation yieldedOperation;
  private HostCallContext yieldedHostContext;

  ScriptInstance(
      byte[] rootModuleNameUtf8,
      byte[][] moduleNamesUtf8,
      byte[][] bytecodes,
      List<HostModule> hostModules,
      InstanceConfig config) {
    this.rootModuleNameUtf8 =
        Objects.requireNonNull(rootModuleNameUtf8, "rootModuleNameUtf8").clone();
    this.moduleNamesUtf8 = deepClone(moduleNamesUtf8, "moduleNamesUtf8");
    this.bytecodes = deepClone(bytecodes, "bytecodes");
    this.hostModules = List.copyOf(Objects.requireNonNull(hostModules, "hostModules"));
    this.config = Objects.requireNonNull(config, "config");
    Map<String, LuauMember> globals = config.globals();
    this.globalNamesUtf8 = new byte[globals.size()][];
    List<LuauMember> globalValueList = new ArrayList<>(globals.size());
    int globalIndex = 0;
    for (Map.Entry<String, LuauMember> entry : globals.entrySet()) {
      this.globalNamesUtf8[globalIndex] = entry.getKey().getBytes(StandardCharsets.UTF_8);
      globalValueList.add(entry.getValue());
      ++globalIndex;
    }
    NativeValueCodec.requireWithinBoundary(globalValueList);
    // Globals are host configuration, so they are encoded once here; no VM exists yet, which is
    // also why a handle cannot be one.
    this.globalValues = NativeValueCodec.toNativeValues(globalValueList, HandleRegistry.detached());

    int extensionCount = 0;
    for (Map<String, LuauMember> members : config.libraryExtensions().values()) {
      extensionCount += members.size();
    }
    this.libraryExtensionNamesUtf8 = new byte[extensionCount][];
    this.libraryExtensionKeysUtf8 = new byte[extensionCount][];
    List<LuauMember> extensionValueList = new ArrayList<>(extensionCount);
    int extensionIndex = 0;
    for (StandardLibrary library : StandardLibrary.values()) {
      Map<String, LuauMember> members = config.libraryExtensions().get(library);
      if (members == null) {
        continue;
      }
      for (Map.Entry<String, LuauMember> member : members.entrySet()) {
        this.libraryExtensionNamesUtf8[extensionIndex] =
            library.libraryName().getBytes(StandardCharsets.UTF_8);
        this.libraryExtensionKeysUtf8[extensionIndex] =
            member.getKey().getBytes(StandardCharsets.UTF_8);
        extensionValueList.add(member.getValue());
        ++extensionIndex;
      }
    }
    NativeValueCodec.requireWithinBoundary(extensionValueList);
    // A library extension is host configuration as well, so it is encoded once here, before any VM
    // exists to hand out handles.
    this.libraryExtensionValues =
        NativeValueCodec.toNativeValues(extensionValueList, HandleRegistry.detached());
    this.requireLoader = config.requireLoader().orElse(null);

    this.ownerThread = Thread.currentThread();
    this.hostRegistry = NativeHostRegistry.create(this.hostModules);
    this.nativeHandle = openNativeInstance(this.hostRegistry);
    // Every VM generation owns its reference slots, so a handle from an earlier one is dead.
    this.handleRegistry = new HandleRegistry(nativeHandle, this, ownerThread);
    this.hostRegistry.bindReferences(handleRegistry);
    this.debugger = new ScriptDebugger(this);
  }

  /**
   * Builds the VM for the configured policy. Every instance creation goes through here, so a reset
   * rebuilds exactly the VM the instance started with.
   */
  private long openNativeInstance(NativeHostRegistry registry) {
    int libraryMask = 0;
    for (StandardLibrary library : config.libraries()) {
      libraryMask |= library.bit();
    }
    return NativeBindings.createInstance(
        rootModuleNameUtf8,
        moduleNamesUtf8,
        bytecodes,
        registry,
        globalNamesUtf8,
        globalValues,
        config.maxMemoryBytes(),
        // An explicit EMPTY means the same as installing nothing, which keeps the VM paths free of
        // boundary crossings.
        config.hostCallbacks() == HostCallbacks.EMPTY ? null : config.hostCallbacks(),
        libraryMask,
        config.sandboxed(),
        config.hostTablesReadonly(),
        config.requireGlobal(),
        requireLoader,
        libraryExtensionNamesUtf8,
        libraryExtensionKeysUtf8,
        libraryExtensionValues);
  }

  /**
   * Runs the root chunk once with an empty host context and the default budget.
   *
   * <p>An instance may run its root chunk any number of times, before or after an export table is
   * bound; each run sees the globals, module cache and coverage earlier runs left behind, and a run
   * does not change the bound export table.
   *
   * @return the execution result
   */
  public synchronized ExecutionResult execute() {
    return execute(HostCallContext.empty(), ExecutionBudget.DEFAULT);
  }

  /**
   * Runs the root chunk once with an empty host context and an explicit budget.
   *
   * @param budget the limits for this invocation
   * @return the execution result
   */
  public synchronized ExecutionResult execute(ExecutionBudget budget) {
    return execute(HostCallContext.empty(), budget);
  }

  /**
   * Runs the root chunk once with Java-only host capabilities and the default budget.
   *
   * @param hostContext the capabilities passed to every host call of this invocation
   * @return the execution result
   */
  public synchronized ExecutionResult execute(HostCallContext hostContext) {
    return execute(hostContext, ExecutionBudget.DEFAULT);
  }

  /**
   * Runs the root chunk once with explicit host capabilities and limits.
   *
   * @param hostContext the capabilities passed to every host call of this invocation
   * @param budget the limits for this invocation
   * @return the execution result
   */
  public synchronized ExecutionResult execute(HostCallContext hostContext, ExecutionBudget budget) {
    return executeInternal(hostContext, budget);
  }

  private ExecutionResult executeInternal(HostCallContext hostContext, ExecutionBudget budget) {
    checkOwnerThread();
    handleRegistry.drain();
    checkUsable();
    Objects.requireNonNull(hostContext, "hostContext");
    Objects.requireNonNull(budget, "budget");

    beginInvocation();
    try {
      ExecutionResult result =
          NativeResultDecoder.decodeExecutionResult(
              NativeBindings.executeInstance(
                  nativeHandle,
                  hostContext,
                  budget.maxRuntimeNanos(),
                  budget.maxInterruptChecks(),
                  budget.maxHostCalls(),
                  budget.maxHostOutputBytes()),
              handleRegistry);
      acceptInvocationResult(result, PausedOperation.EXECUTE, hostContext);
      return result;
    } catch (RuntimeException | Error throwable) {
      faulted = true;
      throw throwable;
    } finally {
      running = false;
    }
  }

  /**
   * Runs the root chunk once, adopts its first returned value as the export table, and reports the
   * remaining values.
   *
   * <p>The chunk's return values follow Lua semantics: returning none, one or several values is
   * equally valid and never fails by itself. When the first value is a table it becomes the table
   * {@link #invokeExport(String, List)} reads names from and it is retained rather than returned as
   * data; every other value is returned in {@link ExecutionResult.Completed#values()}. When there
   * is no first value, or it is not a table, nothing is bound and every value is returned.
   *
   * <p>The export table is not frozen, so a script keeps writing to the module table it returned.
   * Calling this method again runs the chunk again and adopts a new export table when the new run
   * returns one; a run that returns no table leaves the previous binding in place. Use {@link
   * #bindExports(int)} to adopt a value other than the first one.
   *
   * @return the execution result
   */
  public synchronized ExecutionResult initialize() {
    return initialize(HostCallContext.empty(), ExecutionBudget.DEFAULT);
  }

  /**
   * Runs the root chunk once, adopts its first returned value as the export table, and reports the
   * remaining values under an explicit initialization budget.
   *
   * @param budget the limits for the initialization invocation
   * @return the execution result
   */
  public synchronized ExecutionResult initialize(ExecutionBudget budget) {
    return initialize(HostCallContext.empty(), budget);
  }

  /**
   * Runs the root chunk once, adopts its first returned value as the export table, and reports the
   * remaining values with Java-only host capabilities.
   *
   * @param hostContext the capabilities passed to every host call of the invocation
   * @return the execution result
   */
  public synchronized ExecutionResult initialize(HostCallContext hostContext) {
    return initialize(hostContext, ExecutionBudget.DEFAULT);
  }

  /**
   * Runs the root chunk once, adopts its first returned value as the export table, and reports the
   * remaining values with explicit host capabilities and limits.
   *
   * @param hostContext the capabilities passed to every host call of the invocation
   * @param budget the limits for the initialization invocation
   * @return the execution result
   */
  public synchronized ExecutionResult initialize(
      HostCallContext hostContext, ExecutionBudget budget) {
    return initializeInternal(hostContext, budget);
  }

  private ExecutionResult initializeInternal(HostCallContext hostContext, ExecutionBudget budget) {
    checkOwnerThread();
    handleRegistry.drain();
    checkUsable();
    Objects.requireNonNull(hostContext, "hostContext");
    Objects.requireNonNull(budget, "budget");

    beginInvocation();
    try {
      ExecutionResult result =
          NativeResultDecoder.decodeExecutionResult(
              NativeBindings.initializeInstance(
                  nativeHandle,
                  hostContext,
                  budget.maxRuntimeNanos(),
                  budget.maxInterruptChecks(),
                  budget.maxHostCalls(),
                  budget.maxHostOutputBytes()),
              handleRegistry);
      acceptInvocationResult(result, PausedOperation.INITIALIZE, hostContext);
      return result;
    } catch (RuntimeException | Error throwable) {
      faulted = true;
      throw throwable;
    } finally {
      running = false;
    }
  }

  /**
   * Invokes a function from the bound export table.
   *
   * <p>A name the table does not carry, or one whose value is not a function, is reported as {@link
   * ExecutionResult.RuntimeFailed} and leaves the instance usable: it is a mistake at the call
   * site, not a failure of the VM.
   *
   * @param name the field name in the export table
   * @param arguments the arguments to pass, in order; a table among them may carry host functions
   *     and a metatable
   * @return the execution result
   * @throws IllegalArgumentException if the name is blank, longer than 256 characters or contains
   *     NUL
   * @throws IllegalStateException if no export table is bound, or the instance is closed, faulted,
   *     executing, yielded or paused
   * @throws NullPointerException if an argument is null or {@code arguments} contains null
   */
  public synchronized ExecutionResult invokeExport(String name, List<LuauValue> arguments) {
    return invokeExport(name, arguments, HostCallContext.empty(), ExecutionBudget.DEFAULT);
  }

  /**
   * Invokes an exported function with an explicit budget.
   *
   * @param name the field name in the export table
   * @param arguments the arguments to pass, in order; a table among them may carry host functions
   *     and a metatable
   * @param budget the limits for this invocation
   * @return the execution result
   * @throws IllegalArgumentException if the name is blank, longer than 256 characters or contains
   *     NUL
   * @throws IllegalStateException if no export table is bound, or the instance is closed, faulted,
   *     executing, yielded or paused
   * @throws NullPointerException if an argument is null or {@code arguments} contains null
   */
  public synchronized ExecutionResult invokeExport(
      String name, List<LuauValue> arguments, ExecutionBudget budget) {
    return invokeExport(name, arguments, HostCallContext.empty(), budget);
  }

  /**
   * Invokes an exported function with Java-only host capabilities.
   *
   * @param name the field name in the export table
   * @param arguments the arguments to pass, in order; a table among them may carry host functions
   *     and a metatable
   * @param hostContext the capabilities passed to every host call of this invocation
   * @return the execution result
   * @throws IllegalArgumentException if the name is blank, longer than 256 characters or contains
   *     NUL
   * @throws IllegalStateException if no export table is bound, or the instance is closed, faulted,
   *     executing, yielded or paused
   * @throws NullPointerException if an argument is null or {@code arguments} contains null
   */
  public synchronized ExecutionResult invokeExport(
      String name, List<LuauValue> arguments, HostCallContext hostContext) {
    return invokeExport(name, arguments, hostContext, ExecutionBudget.DEFAULT);
  }

  /**
   * Invokes an exported function with explicit host capabilities and limits.
   *
   * @param name the field name in the export table
   * @param arguments the arguments to pass, in order; a table among them may carry host functions
   *     and a metatable
   * @param hostContext the capabilities passed to every host call of this invocation
   * @param budget the limits for this invocation
   * @return the execution result
   * @throws IllegalArgumentException if the name is blank, longer than 256 characters or contains
   *     NUL
   * @throws IllegalStateException if no export table is bound, or the instance is closed, faulted,
   *     executing, yielded or paused
   * @throws NullPointerException if an argument is null or {@code arguments} contains null
   */
  public synchronized ExecutionResult invokeExport(
      String name, List<LuauValue> arguments, HostCallContext hostContext, ExecutionBudget budget) {
    return invokeExportInternal(name, arguments, hostContext, budget);
  }

  private ExecutionResult invokeExportInternal(
      String name, List<LuauValue> arguments, HostCallContext hostContext, ExecutionBudget budget) {
    checkOwnerThread();
    handleRegistry.drain();
    checkUsable();
    validateExportName(name);
    Objects.requireNonNull(arguments, "arguments");
    Objects.requireNonNull(hostContext, "hostContext");
    Objects.requireNonNull(budget, "budget");
    if (!exportsBound) {
      throw new IllegalStateException("Script instance has no export table");
    }

    var nativeArguments = NativeValueCodec.toNativeValues(List.copyOf(arguments), handleRegistry);
    beginInvocation();
    try {
      ExecutionResult result =
          NativeResultDecoder.decodeExecutionResult(
              NativeBindings.callExport(
                  nativeHandle,
                  name.getBytes(StandardCharsets.UTF_8),
                  nativeArguments,
                  hostContext,
                  budget.maxRuntimeNanos(),
                  budget.maxInterruptChecks(),
                  budget.maxHostCalls(),
                  budget.maxHostOutputBytes()),
              handleRegistry);
      acceptInvocationResult(result, PausedOperation.INVOKE_EXPORT, hostContext);
      return result;
    } catch (RuntimeException | Error throwable) {
      faulted = true;
      throw throwable;
    } finally {
      running = false;
    }
  }

  /**
   * Adopts one return value of the most recent root execution as the export table.
   *
   * <p>This is the explicit form of what {@link #initialize} does with the first value: the value
   * at {@code index} in the most recent {@link #execute} or {@link #initialize} result becomes the
   * table {@link #invokeExport(String, List)} reads names from. The value is retained as the VM
   * holds it, so a table that carries functions can be adopted even though a function cannot cross
   * the value boundary as data. Adopting another table replaces the previous one.
   *
   * <p>The index counts the values the root chunk returned in that run, starting at 0. A later root
   * execution releases the values, after which only {@code initialize} or a bound table remains
   * available.
   *
   * @param index the 0-based position of the returned value to adopt
   * @throws IllegalArgumentException if {@code index} is negative, out of range, or the value is
   *     not a table
   * @throws IllegalStateException if no root execution completed since the instance was created or
   *     reset, or the instance is closed, faulted, executing, yielded or paused
   */
  public synchronized void bindExports(int index) {
    checkOwnerThread();
    checkUsable();
    if (index < 0) {
      throw new IllegalArgumentException("Return value index must not be negative");
    }
    int status;
    try {
      status = NativeBindings.bindExports(nativeHandle, index);
    } catch (RuntimeException | Error throwable) {
      faulted = true;
      throw new IllegalStateException("Native Luau export binding failed", throwable);
    }
    switch (status) {
      case 0 -> exportsBound = true;
      case 1 ->
          throw new IllegalStateException(
              "The instance has not completed a root execution since it was created or reset");
      case 2 ->
          throw new IllegalArgumentException("Root execution returned no value at index " + index);
      case 3 ->
          throw new IllegalArgumentException("The value at index " + index + " is not a table");
      default -> throw new IllegalStateException("Native Luau export binding failed");
    }
  }

  /**
   * Calls a value from the host: the upstream push-value-then-call primitive.
   *
   * <p>This is {@code lua_pcall} shaped: the value is pushed as it is and called, so any callable
   * value works, including a table that carries a {@code __call} metatable, a {@link LuauFunction}
   * a script handed over earlier, and a {@code HostFunction}. The invocation is a protected call: a
   * script error is reported as a result instead of being thrown, and the call runs under the
   * budget, yield and debugger facilities of the instance.
   *
   * <p>{@link #invokeExport(String, List)} is the same operation with the value read from the
   * stored export table by name first.
   *
   * @param callable the value to call
   * @param arguments the arguments to pass, in order
   * @return the execution result
   * @throws IllegalStateException if the instance is closed, faulted, executing, yielded or paused,
   *     or the call runs on another thread
   * @throws NullPointerException if an argument is null or {@code arguments} contains null
   */
  public synchronized ExecutionResult call(
      LuauMember callable, List<? extends LuauMember> arguments) {
    return call(callable, arguments, HostCallContext.empty(), ExecutionBudget.DEFAULT);
  }

  /**
   * Calls a value from the host with an explicit budget.
   *
   * @param callable the value to call
   * @param arguments the arguments to pass, in order
   * @param budget the limits for this invocation
   * @return the execution result
   */
  public synchronized ExecutionResult call(
      LuauMember callable, List<? extends LuauMember> arguments, ExecutionBudget budget) {
    return call(callable, arguments, HostCallContext.empty(), budget);
  }

  /**
   * Calls a value from the host with Java-only host capabilities.
   *
   * @param callable the value to call
   * @param arguments the arguments to pass, in order
   * @param hostContext the capabilities passed to every host call of this invocation
   * @return the execution result
   */
  public synchronized ExecutionResult call(
      LuauMember callable, List<? extends LuauMember> arguments, HostCallContext hostContext) {
    return call(callable, arguments, hostContext, ExecutionBudget.DEFAULT);
  }

  /**
   * Calls a value from the host with explicit host capabilities and limits.
   *
   * @param callable the value to call
   * @param arguments the arguments to pass, in order
   * @param hostContext the capabilities passed to every host call of this invocation
   * @param budget the limits for this invocation
   * @return the execution result
   * @throws NullPointerException if an argument is null or {@code arguments} contains null
   */
  public synchronized ExecutionResult call(
      LuauMember callable,
      List<? extends LuauMember> arguments,
      HostCallContext hostContext,
      ExecutionBudget budget) {
    return callInternal(callable, arguments, hostContext, budget);
  }

  private ExecutionResult callInternal(
      LuauMember callable,
      List<? extends LuauMember> arguments,
      HostCallContext hostContext,
      ExecutionBudget budget) {
    checkOwnerThread();
    handleRegistry.drain();
    checkUsable();
    Objects.requireNonNull(callable, "callable");
    Objects.requireNonNull(arguments, "arguments");
    Objects.requireNonNull(hostContext, "hostContext");
    Objects.requireNonNull(budget, "budget");

    NativeValue nativeCallable =
        NativeValueCodec.toNativeValues(List.of(callable), handleRegistry)[0];
    var nativeArguments = NativeValueCodec.toNativeValues(List.copyOf(arguments), handleRegistry);
    beginInvocation();
    try {
      ExecutionResult result =
          NativeResultDecoder.decodeExecutionResult(
              NativeBindings.call(
                  nativeHandle,
                  nativeCallable,
                  nativeArguments,
                  hostContext,
                  budget.maxRuntimeNanos(),
                  budget.maxInterruptChecks(),
                  budget.maxHostCalls(),
                  budget.maxHostOutputBytes()),
              handleRegistry);
      acceptInvocationResult(result, PausedOperation.CALL, hostContext);
      return result;
    } catch (RuntimeException | Error throwable) {
      faulted = true;
      throw throwable;
    } finally {
      running = false;
    }
  }

  /**
   * Calls a function handle from inside a host call.
   *
   * <p>This is the upstream {@code lua_pcall} on the running thread. It is internal to {@link
   * LuauFunction#invoke(List)}, which documents what a host function sees.
   *
   * @param function the handle to call
   * @param arguments the arguments to pass, in order
   * @return the values the function returned
   * @throws HostCallException if the function raised an error
   * @throws IllegalStateException if the call does not run inside a host call of this instance
   */
  public List<LuauValue> invokeInHostCall(
      LuauFunction function, List<? extends LuauMember> arguments) throws HostCallException {
    checkOwnerThread();
    Objects.requireNonNull(function, "function");
    Objects.requireNonNull(arguments, "arguments");
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    if (function.instance() != this) {
      throw new IllegalStateException(
          "A Luau handle belongs to the script instance that created it and cannot reach another");
    }
    var nativeArguments = NativeValueCodec.toNativeValues(List.copyOf(arguments), handleRegistry);
    NativeHostCallResult result =
        NativeBindings.invokeReference(
            nativeHandle, HandleRegistry.referenceOf(function), nativeArguments);
    byte[] messageBytes = result.messageUtf8();
    String message = messageBytes == null ? "" : new String(messageBytes, StandardCharsets.UTF_8);
    if (result.status() == 0) {
      return NativeValueCodec.fromNativeValues(result.values(), handleRegistry);
    }
    NativeValue errorValue = result.errorValue();
    if (errorValue == null) {
      throw new HostCallException(
          message.isEmpty() ? "The invoked Luau function raised an error" : message);
    }
    throw HostCallException.withValue(
        message, NativeValueCodec.fromNativeValue(errorValue, handleRegistry));
  }

  /**
   * Reads one entry of a table handle, the upstream {@code lua_rawget}.
   *
   * <p>Internal to {@link io.github.leawind.luau.v1.api.value.LuauTableRef#get(LuauValue)}, which
   * documents what the host sees.
   *
   * @param table the table handle
   * @param key the key to read
   * @return the value stored under the key
   * @throws IllegalStateException if the handle is unusable or the VM cannot serve the read
   */
  public LuauValue tableGet(LuauTableRef table, LuauValue key) {
    checkOwnerThread();
    requireTableHandle(table);
    NativeValue nativeKey = NativeValueCodec.toNativeValues(List.of(key), handleRegistry)[0];
    NativeValue result =
        NativeBindings.referenceGet(nativeHandle, HandleRegistry.referenceOf(table), nativeKey);
    return NativeValueCodec.fromNativeValue(result, handleRegistry);
  }

  /**
   * Writes one entry of a table handle, the upstream {@code lua_rawset}.
   *
   * <p>Internal to {@link io.github.leawind.luau.v1.api.value.LuauTableRef#set(LuauValue,
   * LuauMember)}.
   *
   * @param table the table handle
   * @param key the key to write
   * @param value the value to store
   * @throws IllegalStateException if the handle is unusable or the table rejects the write
   */
  public void tableSet(LuauTableRef table, LuauValue key, LuauMember value) {
    checkOwnerThread();
    requireTableHandle(table);
    NativeValue nativeKey = NativeValueCodec.toNativeValues(List.of(key), handleRegistry)[0];
    NativeValue nativeValue = NativeValueCodec.toNativeValues(List.of(value), handleRegistry)[0];
    NativeBindings.referenceSet(
        nativeHandle, HandleRegistry.referenceOf(table), nativeKey, nativeValue);
  }

  /**
   * Returns the length of a table handle, the upstream {@code lua_objlen}.
   *
   * <p>Internal to {@link io.github.leawind.luau.v1.api.value.LuauTableRef#length()}.
   *
   * @param table the table handle
   * @return the length the VM reports
   * @throws IllegalStateException if the handle is unusable
   */
  public int tableLength(LuauTableRef table) {
    checkOwnerThread();
    requireTableHandle(table);
    return NativeBindings.referenceLength(nativeHandle, HandleRegistry.referenceOf(table));
  }

  /**
   * Copies the contents of a table handle as data.
   *
   * <p>Internal to {@link io.github.leawind.luau.v1.api.value.LuauTableRef#toTable()}.
   *
   * @param table the table handle
   * @return an immutable copy of the table's own entries
   * @throws IllegalStateException if the handle is unusable
   */
  public LuauTable tableCopy(LuauTableRef table) {
    checkOwnerThread();
    requireTableHandle(table);
    NativeValue result =
        NativeBindings.referenceEntries(nativeHandle, HandleRegistry.referenceOf(table));
    return (LuauTable) NativeValueCodec.fromNativeValue(result, handleRegistry);
  }

  /**
   * Copies the bytes a buffer handle names, the upstream {@code lua_tobuffer}.
   *
   * <p>Internal to {@link LuauBufferRef#bytes()}.
   *
   * @param buffer the buffer handle
   * @return a copy of the buffer's bytes
   * @throws IllegalStateException if the handle is unusable or the VM cannot serve the read
   */
  public byte[] bufferBytes(LuauBufferRef buffer) {
    checkOwnerThread();
    requireHandle(buffer);
    return NativeBindings.bufferBytes(nativeHandle, HandleRegistry.referenceOf(buffer));
  }

  /**
   * Writes bytes into a buffer handle in place.
   *
   * <p>Internal to {@link LuauBufferRef#write(int, byte[])}.
   *
   * @param buffer the buffer handle
   * @param offset the byte offset to write at
   * @param source the bytes to write
   * @throws IllegalArgumentException if the write would pass the end of the buffer
   * @throws IllegalStateException if the handle is unusable or the VM cannot serve the write
   */
  public void bufferWrite(LuauBufferRef buffer, int offset, byte[] source) {
    checkOwnerThread();
    Objects.requireNonNull(source, "source");
    requireHandle(buffer);
    NativeBindings.bufferWrite(nativeHandle, HandleRegistry.referenceOf(buffer), offset, source);
  }

  /** Checks that a handle belongs to this instance and that its VM can serve the call. */
  private void requireHandle(LuauHandle handle) {
    Objects.requireNonNull(handle, "handle");
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    if (!handle.isValid()) {
      throw new IllegalStateException("The Luau handle is closed or was invalidated by a reset");
    }
    if (handle.instance() != this) {
      throw new IllegalStateException(
          "A Luau handle belongs to the script instance that created it and cannot reach another");
    }
    handleRegistry.drain();
  }

  private void requireTableHandle(LuauTableRef table) {
    Objects.requireNonNull(table, "table");
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    if (!table.isValid()) {
      throw new IllegalStateException("The Luau handle is closed or was invalidated by a reset");
    }
    if (table.instance() != this) {
      throw new IllegalStateException(
          "A Luau handle belongs to the script instance that created it and cannot reach another");
    }
    handleRegistry.drain();
  }

  /**
   * Reads one global with the upstream {@code lua_getglobal}.
   *
   * <p>The name is looked up in the environment of the thread the root chunk runs on, so the host
   * reads what that script writes and what the configuration exposed. A thread the sandbox gave its
   * own environment is a different scope, so a module reads the VM's globals through its own
   * environment. A name the environment does not hold reads as {@link
   * io.github.leawind.luau.v1.api.value.LuauNil}.
   *
   * @param name the global name, without NUL
   * @return the value the name holds, {@link io.github.leawind.luau.v1.api.value.LuauNil} when it
   *     holds none
   * @throws IllegalStateException if the instance is closed, faulted, executing, debugger-paused or
   *     suspended by a yield
   * @throws IllegalArgumentException if the name contains NUL
   * @throws NullPointerException if {@code name} is null
   */
  public synchronized LuauValue getGlobal(String name) {
    checkOwnerThread();
    checkUsable();
    byte[] nameUtf8 = globalNameUtf8(name);
    NativeValue result = NativeBindings.getGlobal(nativeHandle, nameUtf8);
    return NativeValueCodec.fromNativeValue(result, handleRegistry);
  }

  /**
   * Writes one global with the upstream {@code lua_setglobal}.
   *
   * <p>The value replaces whatever the name held in the environment of the thread the root chunk
   * runs on, and the next invocation of that chunk reads it. Any value crosses: data, a table with
   * a metatable, a handle of this instance, or a host function. The name {@code require} is a name
   * like any other here, so a host that wants its own module loader can replace the installed one.
   *
   * @param name the global name, without NUL
   * @param value the value to store
   * @throws IllegalStateException if the instance is closed, faulted, executing, debugger-paused or
   *     suspended by a yield, or the value cannot cross the boundary
   * @throws IllegalArgumentException if the name contains NUL
   * @throws NullPointerException if an argument is null
   */
  public synchronized void setGlobal(String name, LuauMember value) {
    checkOwnerThread();
    checkUsable();
    Objects.requireNonNull(value, "value");
    byte[] nameUtf8 = globalNameUtf8(name);
    NativeValue nativeValue = NativeValueCodec.toNativeValues(List.of(value), handleRegistry)[0];
    NativeBindings.setGlobal(nativeHandle, nameUtf8, nativeValue);
  }

  private static byte[] globalNameUtf8(String name) {
    Objects.requireNonNull(name, "name");
    if (name.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("A global name must not contain NUL");
    }
    return name.getBytes(StandardCharsets.UTF_8);
  }

  /**
   * Resumes an invocation that the script suspended with {@code coroutine.yield}.
   *
   * <p>The values become the results of the yield expression, exactly as a coroutine resume would
   * supply them. The invocation continues with the host context, operation and remaining budget it
   * started with; the caller does not supply them again. Time spent suspended does not count
   * against the runtime budget.
   *
   * @param values the values the yield expression evaluates to, in order
   * @return the execution result
   * @throws IllegalStateException if the instance is closed, faulted, executing, debugger-paused or
   *     not suspended by a yield
   * @throws NullPointerException if {@code values} is null or contains null
   */
  public synchronized ExecutionResult resumeYielded(List<LuauValue> values) {
    checkOwnerThread();
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    if (faulted) {
      throw new IllegalStateException("Script instance is faulted");
    }
    checkNotRunning();
    Objects.requireNonNull(values, "values");
    if (pausedOperation != null) {
      throw new IllegalStateException(
          "Script instance is paused; use its debugger to resume or terminate");
    }
    if (yieldedOperation == null) {
      throw new IllegalStateException("Script instance is not suspended by a yield");
    }

    PausedOperation operation = yieldedOperation;
    HostCallContext hostContext = yieldedHostContext;
    var nativeValues = NativeValueCodec.toNativeValues(List.copyOf(values), handleRegistry);
    beginInvocation();
    try {
      ExecutionResult result =
          NativeResultDecoder.decodeExecutionResult(
              NativeBindings.resumeYieldedInstance(nativeHandle, nativeValues, hostContext),
              handleRegistry);
      acceptInvocationResult(result, operation, hostContext);
      return result;
    } catch (RuntimeException | Error throwable) {
      faulted = true;
      clearYield();
      throw throwable;
    } finally {
      running = false;
    }
  }

  /**
   * Resumes an invocation that the script suspended with {@code coroutine.yield} by raising an
   * error at the yield expression.
   *
   * <p>This is the upstream {@code lua_resumeerror}: the value becomes the error the yield
   * expression throws. A {@code pcall} that protects the yield catches it and the invocation
   * continues, while an unprotected yield ends the invocation with {@link
   * ExecutionResult.RuntimeFailed} carrying the value as its error value. The invocation continues
   * with the host context, operation and remaining budget it started with; the caller does not
   * supply them again. Time spent suspended does not count against the runtime budget.
   *
   * @param errorValue the value to raise at the yield expression
   * @return the execution result
   * @throws IllegalStateException if the instance is closed, faulted, executing, debugger-paused or
   *     not suspended by a yield
   * @throws NullPointerException if {@code errorValue} is null
   */
  public synchronized ExecutionResult resumeYieldedError(LuauValue errorValue) {
    checkOwnerThread();
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    if (faulted) {
      throw new IllegalStateException("Script instance is faulted");
    }
    checkNotRunning();
    Objects.requireNonNull(errorValue, "errorValue");
    if (pausedOperation != null) {
      throw new IllegalStateException(
          "Script instance is paused; use its debugger to resume or terminate");
    }
    if (yieldedOperation == null) {
      throw new IllegalStateException("Script instance is not suspended by a yield");
    }

    PausedOperation operation = yieldedOperation;
    HostCallContext hostContext = yieldedHostContext;
    NativeValue nativeError =
        NativeValueCodec.toNativeValues(List.of(errorValue), handleRegistry)[0];
    beginInvocation();
    try {
      ExecutionResult result =
          NativeResultDecoder.decodeExecutionResult(
              NativeBindings.resumeYieldedErrorInstance(nativeHandle, nativeError, hostContext),
              handleRegistry);
      acceptInvocationResult(result, operation, hostContext);
      return result;
    } catch (RuntimeException | Error throwable) {
      faulted = true;
      clearYield();
      throw throwable;
    } finally {
      running = false;
    }
  }

  /**
   * Returns whether the instance itself can no longer be used.
   *
   * <p>A script error, a host function failure, a rejected value, a reached limit and a debugger
   * termination do not make the instance unusable; they arrive as an {@link ExecutionResult} and
   * the instance keeps its globals and its export table. This reports the rarer case, a failure of
   * the native boundary that left no sound VM behind, and every invocation is refused until the
   * instance is reset or closed.
   *
   * @return {@code true} when the VM is unusable and every invocation is refused until it is reset
   * @throws IllegalStateException if the instance is closed or called from another thread
   */
  public synchronized boolean isFaulted() {
    checkOwnerThread();
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    return faulted;
  }

  /**
   * Returns the thread this instance belongs to.
   *
   * @return the thread that created the instance
   */
  public Thread ownerThread() {
    return ownerThread;
  }

  /**
   * Performs one garbage collection operation on the VM's heap.
   *
   * <p>This is the upstream {@code lua_gc} call: {@code data} and the return value keep their
   * upstream meaning and are passed through unchanged. Collection may be stopped and restarted,
   * stepped explicitly, queried for its heap size and tuned through the {@code G} and {@code S}
   * parameters. Stopping collection does not relax the heap limit, so an invocation that keeps
   * allocating still fails with {@link ExecutionResult.LimitExceeded.Kind#MEMORY}.
   *
   * @param operation the operation to perform
   * @param data the operation argument, ignored by the operations that take none
   * @return the upstream return value: a heap size, a previous setting, a flag or 0
   * @throws IllegalStateException if the instance is closed or called from another thread
   * @throws NullPointerException if {@code operation} is null
   */
  public synchronized int gc(GcOperation operation, int data) {
    checkOwnerThread();
    if (nativeHandle != 0) {
      handleRegistry.drain();
    }
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    Objects.requireNonNull(operation, "operation");
    return NativeBindings.gc(nativeHandle, operation.nativeCode(), data);
  }

  /**
   * Performs one garbage collection operation with an argument of 0.
   *
   * <p>Every operation except {@link GcOperation#STEP}, {@link GcOperation#SETGOAL}, {@link
   * GcOperation#SETSTEPMUL} and {@link GcOperation#SETSTEPSIZE} ignores the argument, so this
   * overload is the one to use for them.
   *
   * @param operation the operation to perform
   * @return the upstream return value
   * @throws IllegalStateException if the instance is closed or called from another thread
   * @throws NullPointerException if {@code operation} is null
   */
  public synchronized int gc(GcOperation operation) {
    return gc(operation, 0);
  }

  /**
   * Returns the line coverage a loaded module recorded, one entry per function.
   *
   * <p>This is the upstream {@code lua_getcoverage} walk over the module's root function and every
   * function nested in it, in the order the VM walks them. Coverage is recorded only when the
   * program was compiled with a {@link
   * io.github.leawind.luau.v1.api.compile.CompileOptions#coverageLevel()} greater than 0; with
   * level 0 the VM emits no coverage instructions, so every hit count is 0.
   *
   * <p>The result is a snapshot of what this instance recorded so far. A module that was compiled
   * into the program but not loaded yet has no coverage and reports an empty list, and so does a
   * name the program does not contain. Reading the snapshot does not disturb a paused invocation.
   * Resetting the instance builds a new VM and discards the recorded coverage.
   *
   * @param moduleName the logical module name
   * @return an immutable list of functions, the module's root function first
   * @throws IllegalStateException if the instance is closed, faulted, executing or called from
   *     another thread
   * @throws NullPointerException if {@code moduleName} is null
   */
  public synchronized List<FunctionCoverage> coverage(String moduleName) {
    checkOwnerThread();
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    if (faulted) {
      throw new IllegalStateException("Script instance is faulted");
    }
    checkNotRunning();
    Objects.requireNonNull(moduleName, "moduleName");
    return NativeResultDecoder.decodeCoverage(
        NativeBindings.coverage(nativeHandle, moduleName.getBytes(StandardCharsets.UTF_8)));
  }

  /**
   * Returns the line coverage of one function, one entry per function the walk reaches.
   *
   * <p>This is the upstream {@code lua_getcoverage} walk over the closure the handle names. A
   * function the script created at run time, such as one a factory returned, has no module root of
   * its own, so the handle is the way to read its coverage.
   *
   * <p>Coverage is recorded only when the program was compiled with a {@link
   * io.github.leawind.luau.v1.api.compile.CompileOptions#coverageLevel()} greater than 0; with
   * level 0 the VM emits no coverage instructions, so every hit count is 0.
   *
   * @param function the closure to walk
   * @return an immutable list of functions, the one the handle names first
   * @throws IllegalStateException if the instance is closed, faulted, executing, the handle is not
   *     usable, or the call runs on another thread
   * @throws NullPointerException if {@code function} is null
   */
  public synchronized List<FunctionCoverage> coverage(LuauFunction function) {
    checkOwnerThread();
    Objects.requireNonNull(function, "function");
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    if (faulted) {
      throw new IllegalStateException("Script instance is faulted");
    }
    if (!function.isValid()) {
      throw new IllegalStateException("The Luau handle is closed or was invalidated by a reset");
    }
    if (function.instance() != this) {
      throw new IllegalStateException(
          "A Luau handle belongs to the script instance that created it and cannot reach another");
    }
    checkNotRunning();
    handleRegistry.drain();
    return NativeResultDecoder.decodeCoverage(
        NativeBindings.coverageReference(nativeHandle, HandleRegistry.referenceOf(function)));
  }

  /**
   * Returns the debugger bound to this instance.
   *
   * <p>The debugger accepts calls only from the owner thread and only while the instance is idle,
   * yielded or paused; inspecting the paused program additionally requires the instance to be
   * paused.
   *
   * @return the owner-thread debugger of this instance
   */
  public ScriptDebugger debugger() {
    return debugger;
  }

  /**
   * Replaces the VM with a clean one built from the same compiled bytecode.
   *
   * <p>Globals, module caches and the export table are dropped, the fault flag and the export
   * binding are cleared, and resolved breakpoints are carried over to the new VM. A suspended yield
   * is discarded. The instance stays usable from its owner thread only.
   *
   * @throws IllegalStateException if the instance is closed, still executing, paused in the
   *     debugger, or called from another thread
   */
  public synchronized void reset() {
    checkOwnerThread();
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    checkNotRunning();
    if (pausedOperation != null) {
      throw new IllegalStateException(
          "Terminate a paused invocation before resetting its script instance");
    }
    var writeLock = nativeHandleLock.writeLock();
    writeLock.lock();
    try {
      NativeHostRegistry replacementRegistry = NativeHostRegistry.create(hostModules);
      long replacement = openNativeInstance(replacementRegistry);
      // The handle is cleared first so that a host callback raised while the old VM is torn down
      // finds the instance closed instead of reaching a half-freed VM. The reference registry is
      // closed with it, which is what makes every handle of the old VM unusable.
      long previous = nativeHandle;
      HandleRegistry previousHandles = handleRegistry;
      nativeHandle = 0;
      previousHandles.close();
      NativeBindings.closeInstance(previous);
      nativeHandle = replacement;
      handleRegistry = new HandleRegistry(replacement, this, ownerThread);
      hostRegistry = replacementRegistry;
      hostRegistry.bindReferences(handleRegistry);
      faulted = false;
      exportsBound = false;
      clearPause();
      clearYield();
      debugger.reapplyAfterReset();
    } finally {
      writeLock.unlock();
    }
  }

  /**
   * Closes the underlying VM and wipes the bytecode held by this instance.
   *
   * <p>Closing twice has no effect. A suspended invocation, whether yielded or paused, is discarded
   * along with the VM.
   *
   * @throws IllegalStateException if the instance is still executing or called from another thread
   */
  @Override
  public synchronized void close() {
    checkOwnerThread();
    checkNotRunning();
    var writeLock = nativeHandleLock.writeLock();
    writeLock.lock();
    try {
      if (nativeHandle != 0) {
        // Cleared before the close for the same reason as in reset: teardown raises host callbacks.
        long previous = nativeHandle;
        HandleRegistry previousHandles = handleRegistry;
        nativeHandle = 0;
        previousHandles.close();
        NativeBindings.closeInstance(previous);
        clearPause();
        clearYield();
        for (byte[] bytecode : bytecodes) {
          Arrays.fill(bytecode, (byte) 0);
        }
      }
    } finally {
      writeLock.unlock();
    }
  }

  private void checkUsable() {
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    if (faulted) {
      throw new IllegalStateException("Script instance is faulted");
    }
    if (pausedOperation != null) {
      throw new IllegalStateException(
          "Script instance is paused; use its debugger to resume or terminate");
    }
    if (yieldedOperation != null) {
      throw new IllegalStateException(
          "Script instance is suspended by a yield; resume the suspended invocation to continue");
    }
  }

  private void beginInvocation() {
    checkNotRunning();
    running = true;
  }

  private void checkNotRunning() {
    if (running) {
      throw new IllegalStateException("Script instance is already executing");
    }
  }

  private void checkOwnerThread() {
    if (Thread.currentThread() != ownerThread) {
      throw new IllegalStateException("Script instance can only be used from its owner thread");
    }
  }

  /**
   * Checks the access a debugger change needs: the owner thread, a live instance and no running
   * invocation. A paused invocation keeps its coroutine, so changing breakpoints while it waits is
   * allowed and reaches the same prototypes the pause retained.
   */
  synchronized void checkDebuggerAccess() {
    checkOwnerThread();
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    if (faulted) {
      throw new IllegalStateException("Script instance is faulted");
    }
    checkNotRunning();
  }

  synchronized void checkDebuggerReadAccess() {
    checkOwnerThread();
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    checkNotRunning();
  }

  synchronized void checkDebuggerPausedAccess() {
    checkOwnerThread();
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    if (pausedOperation == null) {
      throw new IllegalStateException("Script instance is not paused");
    }
  }

  /**
   * Returns the reference registry of the current VM; used by the debugger and the host registry.
   */
  HandleRegistry handleRegistry() {
    return handleRegistry;
  }

  synchronized long debuggerHandle() {
    checkOwnerThread();
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    return nativeHandle;
  }

  synchronized boolean debugAtBreakpoint(long threadId) {
    checkOwnerThread();
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    return NativeBindings.debugAtBreakpoint(nativeHandle, threadId) != 0;
  }

  synchronized int updateBreakpoint(String moduleName, int line, boolean enabled) {
    checkDebuggerAccess();
    return NativeBindings.setBreakpoint(
        nativeHandle, moduleName.getBytes(StandardCharsets.UTF_8), line, enabled);
  }

  synchronized Optional<PauseInfo> debuggerPauseInfo() {
    checkDebuggerReadAccess();
    return Optional.ofNullable(pauseInfo);
  }

  void requestDebuggerPause() {
    var readLock = nativeHandleLock.readLock();
    readLock.lock();
    try {
      if (nativeHandle == 0) {
        throw new IllegalStateException("Script instance is closed");
      }
      NativeBindings.requestPauseInstance(nativeHandle);
    } finally {
      readLock.unlock();
    }
  }

  void requestDebuggerTermination() {
    var readLock = nativeHandleLock.readLock();
    readLock.lock();
    try {
      if (nativeHandle == 0) {
        throw new IllegalStateException("Script instance is closed");
      }
      NativeBindings.requestTerminateInstance(nativeHandle);
    } finally {
      readLock.unlock();
    }
  }

  synchronized ExecutionResult resumePaused() {
    return continuePaused(0, null);
  }

  synchronized ExecutionResult resumePausedError(NativeDebugValue error) {
    return continuePaused(0, Objects.requireNonNull(error, "error"));
  }

  synchronized ExecutionResult stepPaused(int stepMode) {
    if (stepMode < 1 || stepMode > 3) {
      throw new IllegalArgumentException("Debugger step mode must be between 1 and 3");
    }
    return continuePaused(stepMode, null);
  }

  private ExecutionResult continuePaused(int stepMode, NativeDebugValue error) {
    checkDebuggerAccess();
    if (pausedOperation == null || pausedHostContext == null || pauseInfo == null) {
      throw new IllegalStateException("Script instance is not paused");
    }

    PausedOperation operation = pausedOperation;
    HostCallContext hostContext = pausedHostContext;
    debugger.invalidatePause();
    beginInvocation();
    try {
      ExecutionResult result =
          NativeResultDecoder.decodeExecutionResult(
              error == null
                  ? NativeBindings.resumeInstance(nativeHandle, hostContext, stepMode)
                  : NativeBindings.resumeInstanceError(nativeHandle, hostContext, error),
              handleRegistry);
      acceptInvocationResult(result, operation, hostContext);
      return result;
    } catch (RuntimeException | Error throwable) {
      faulted = true;
      clearPause();
      throw throwable;
    } finally {
      running = false;
    }
  }

  synchronized ExecutionResult terminatePaused() {
    checkDebuggerAccess();
    if (pausedOperation == null) {
      throw new IllegalStateException("Script instance is not paused");
    }

    debugger.invalidatePause();
    ExecutionResult result =
        NativeResultDecoder.decodeExecutionResult(
            NativeBindings.terminatePausedInstance(nativeHandle), handleRegistry);
    if (!(result instanceof ExecutionResult.Terminated)) {
      faulted = true;
      clearPause();
      throw new LinkageError("Native debugger termination returned an invalid result");
    }
    clearPause();
    return result;
  }

  private void acceptInvocationResult(
      ExecutionResult result, PausedOperation operation, HostCallContext hostContext) {
    if (result instanceof ExecutionResult.Paused paused) {
      pausedOperation = operation;
      pausedHostContext = hostContext;
      pauseInfo = paused.pauseInfo();
      clearYield();
      return;
    }
    if (result instanceof ExecutionResult.Yielded) {
      clearPause();
      yieldedOperation = operation;
      yieldedHostContext = hostContext;
      return;
    }

    clearPause();
    clearYield();
    if (result instanceof ExecutionResult.Completed && operation == PausedOperation.INITIALIZE) {
      // The native side adopts a leading table; an initialization without one leaves an earlier
      // binding in place, so the flag comes from the VM rather than from the result type.
      exportsBound = NativeBindings.hasExports(nativeHandle);
    }
  }

  private void clearPause() {
    pausedOperation = null;
    pausedHostContext = null;
    pauseInfo = null;
    debugger.invalidatePause();
  }

  private void clearYield() {
    yieldedOperation = null;
    yieldedHostContext = null;
  }

  private static void validateExportName(String name) {
    Objects.requireNonNull(name, "name");
    if (name.isBlank() || name.length() > 256 || name.indexOf('\0') >= 0) {
      throw new IllegalArgumentException(
          "Export name must be non-blank, at most 256 characters, and contain no NUL");
    }
  }

  private static byte[][] deepClone(byte[][] values, String name) {
    Objects.requireNonNull(values, name);
    byte[][] copy = values.clone();
    for (int index = 0; index < copy.length; ++index) {
      copy[index] = Objects.requireNonNull(copy[index], name + "[" + index + "]").clone();
    }
    return copy;
  }

  private enum PausedOperation {
    EXECUTE,
    INITIALIZE,
    INVOKE_EXPORT,
    CALL
  }
}
