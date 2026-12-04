package io.github.leawind.luau.v1.api;

import io.github.leawind.luau.internal.jni.NativeBindings;
import io.github.leawind.luau.internal.jni.NativeHostRegistry;
import io.github.leawind.luau.internal.jni.NativeResultDecoder;
import io.github.leawind.luau.internal.jni.NativeValue;
import io.github.leawind.luau.internal.jni.NativeValueCodec;
import io.github.leawind.luau.v1.api.debug.FunctionCoverage;
import io.github.leawind.luau.v1.api.debug.PauseInfo;
import io.github.leawind.luau.v1.api.host.HostCallContext;
import io.github.leawind.luau.v1.api.host.HostFunction;
import io.github.leawind.luau.v1.api.host.HostModule;
import io.github.leawind.luau.v1.api.runtime.ExecutionBudget;
import io.github.leawind.luau.v1.api.runtime.ExecutionMetrics;
import io.github.leawind.luau.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau.v1.api.runtime.GcOperation;
import io.github.leawind.luau.v1.api.runtime.HostCallbacks;
import io.github.leawind.luau.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau.v1.api.runtime.StandardLibrary;
import io.github.leawind.luau.v1.api.value.LuauMember;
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
 * Before initialization it runs its root chunk with {@code execute}; after it, the stored export
 * table is reached through {@code invokeExport}, and initializing again is rejected. A failed
 * invocation faults the instance, which then rejects every call until it is reset or closed. A
 * script yield suspends the invocation until {@link #resumeYielded(List)} supplies the values of
 * the yield expression or {@link #resumeYieldedError(LuauValue)} raises an error there; a debugger
 * pause keeps the invoked coroutine alive until its debugger continues or terminates it. Both a
 * yielded and a paused invocation make the instance reject other calls meanwhile.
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
  private final LuauMember[] globalValues;
  private final byte[][] libraryExtensionNamesUtf8;
  private final byte[][] libraryExtensionKeysUtf8;
  private final LuauMember[] libraryExtensionValues;
  private final HostFunction requireLoader;
  private final ScriptDebugger debugger;
  private final ReentrantReadWriteLock nativeHandleLock = new ReentrantReadWriteLock();
  private NativeHostRegistry hostRegistry;
  private long nativeHandle;
  private boolean faulted;
  private boolean initialized;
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
    this.globalValues = globalValueList.toArray(LuauMember[]::new);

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
    this.libraryExtensionValues = extensionValueList.toArray(LuauMember[]::new);
    this.requireLoader = config.requireLoader().orElse(null);

    this.ownerThread = Thread.currentThread();
    this.hostRegistry = NativeHostRegistry.create(this.hostModules);
    this.nativeHandle = openNativeInstance(this.hostRegistry);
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
   * <p>The export table the chunk returns is discarded; use {@link #initialize()} to keep it for
   * {@link #invokeExport}.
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
    checkUsable();
    Objects.requireNonNull(hostContext, "hostContext");
    Objects.requireNonNull(budget, "budget");
    if (initialized) {
      throw new IllegalStateException("Use invokeExport after the instance is initialized");
    }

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
                  budget.maxHostOutputBytes()));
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
   * Runs the root chunk once, keeps its export table, and marks the instance initialized.
   *
   * <p>The table has to be a Luau table; its fields are then reachable through {@link
   * #invokeExport(String, List)} until the instance is reset or closed.
   *
   * @return the execution result
   */
  public synchronized ExecutionResult initialize() {
    return initialize(HostCallContext.empty(), ExecutionBudget.DEFAULT);
  }

  /**
   * Initializes the instance with an explicit initialization budget.
   *
   * @param budget the limits for the initialization invocation
   * @return the execution result
   */
  public synchronized ExecutionResult initialize(ExecutionBudget budget) {
    return initialize(HostCallContext.empty(), budget);
  }

  /**
   * Initializes the instance with Java-only host capabilities and the default budget.
   *
   * @param hostContext the capabilities passed to every host call of the invocation
   * @return the execution result
   */
  public synchronized ExecutionResult initialize(HostCallContext hostContext) {
    return initialize(hostContext, ExecutionBudget.DEFAULT);
  }

  /**
   * Initializes the instance with explicit host capabilities and limits.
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
    checkUsable();
    Objects.requireNonNull(hostContext, "hostContext");
    Objects.requireNonNull(budget, "budget");
    if (initialized) {
      throw new IllegalStateException("Script instance is already initialized");
    }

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
                  budget.maxHostOutputBytes()));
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
   * Invokes a function from the root module's stored export table.
   *
   * @param name the field name in the export table
   * @param arguments the arguments to pass, in order; a table among them may carry host functions
   *     and a metatable
   * @return the execution result
   * @throws IllegalArgumentException if the name is blank, longer than 256 characters or contains
   *     NUL
   * @throws IllegalStateException if the instance is not initialized, closed, faulted, executing,
   *     yielded or paused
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
   * @throws IllegalStateException if the instance is not initialized, closed, faulted, executing,
   *     yielded or paused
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
   * @throws IllegalStateException if the instance is not initialized, closed, faulted, executing,
   *     yielded or paused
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
   * @throws IllegalStateException if the instance is not initialized, closed, faulted, executing,
   *     yielded or paused
   * @throws NullPointerException if an argument is null or {@code arguments} contains null
   */
  public synchronized ExecutionResult invokeExport(
      String name, List<LuauValue> arguments, HostCallContext hostContext, ExecutionBudget budget) {
    return invokeExportInternal(name, arguments, hostContext, budget);
  }

  private ExecutionResult invokeExportInternal(
      String name, List<LuauValue> arguments, HostCallContext hostContext, ExecutionBudget budget) {
    checkOwnerThread();
    checkUsable();
    validateExportName(name);
    Objects.requireNonNull(arguments, "arguments");
    Objects.requireNonNull(hostContext, "hostContext");
    Objects.requireNonNull(budget, "budget");
    if (!initialized) {
      throw new IllegalStateException("Script instance is not initialized");
    }

    var nativeArguments = NativeValueCodec.toNativeValues(List.copyOf(arguments));
    beginInvocation();
    try {
      ExecutionResult result =
          NativeResultDecoder.decodeExecutionResult(
              NativeBindings.invokeExport(
                  nativeHandle,
                  name.getBytes(StandardCharsets.UTF_8),
                  nativeArguments,
                  hostContext,
                  budget.maxRuntimeNanos(),
                  budget.maxInterruptChecks(),
                  budget.maxHostCalls(),
                  budget.maxHostOutputBytes()));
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
    var nativeValues = NativeValueCodec.toNativeValues(List.copyOf(values));
    beginInvocation();
    try {
      ExecutionResult result =
          NativeResultDecoder.decodeExecutionResult(
              NativeBindings.resumeYieldedInstance(nativeHandle, nativeValues, hostContext));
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
    NativeValue nativeError = NativeValueCodec.toNativeValues(List.of(errorValue))[0];
    beginInvocation();
    try {
      ExecutionResult result =
          NativeResultDecoder.decodeExecutionResult(
              NativeBindings.resumeYieldedErrorInstance(nativeHandle, nativeError, hostContext));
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
   * Returns whether the VM rejected an invocation and now requires a reset.
   *
   * @return {@code true} when every invocation is refused until the instance is reset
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
   * <p>Globals, module caches and the export table are dropped, the fault flag and the initialized
   * flag are cleared, and resolved breakpoints are carried over to the new VM. A suspended yield is
   * discarded. The instance stays usable from its owner thread only.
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
      // finds the instance closed instead of reaching a half-freed VM.
      long previous = nativeHandle;
      nativeHandle = 0;
      NativeBindings.closeInstance(previous);
      nativeHandle = replacement;
      hostRegistry = replacementRegistry;
      faulted = false;
      initialized = false;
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
        nativeHandle = 0;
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

  synchronized void checkDebuggerAccess(boolean allowPaused) {
    checkOwnerThread();
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    if (faulted) {
      throw new IllegalStateException("Script instance is faulted");
    }
    checkNotRunning();
    if (!allowPaused && pausedOperation != null) {
      throw new IllegalStateException("Breakpoints cannot change while execution is paused");
    }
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

  synchronized long debuggerHandle() {
    checkOwnerThread();
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    return nativeHandle;
  }

  synchronized boolean debugAtBreakpoint() {
    checkOwnerThread();
    if (nativeHandle == 0) {
      throw new IllegalStateException("Script instance is closed");
    }
    return NativeBindings.debugAtBreakpoint(nativeHandle) != 0;
  }

  synchronized int updateBreakpoint(String moduleName, int line, boolean enabled) {
    checkDebuggerAccess(false);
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
    return continuePaused(0);
  }

  synchronized ExecutionResult stepPaused(int stepMode) {
    if (stepMode < 1 || stepMode > 3) {
      throw new IllegalArgumentException("Debugger step mode must be between 1 and 3");
    }
    return continuePaused(stepMode);
  }

  private ExecutionResult continuePaused(int stepMode) {
    checkDebuggerAccess(true);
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
              NativeBindings.resumeInstance(nativeHandle, hostContext, stepMode));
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
    checkDebuggerAccess(true);
    if (pausedOperation == null) {
      throw new IllegalStateException("Script instance is not paused");
    }

    debugger.invalidatePause();
    ExecutionResult result =
        NativeResultDecoder.decodeExecutionResult(
            NativeBindings.terminatePausedInstance(nativeHandle));
    if (!(result instanceof ExecutionResult.Terminated)) {
      faulted = true;
      clearPause();
      throw new LinkageError("Native debugger termination returned an invalid result");
    }
    faulted = true;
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
    if (result instanceof ExecutionResult.Completed) {
      if (operation == PausedOperation.INITIALIZE) {
        initialized = true;
      }
    } else {
      faulted = true;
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
    INVOKE_EXPORT
  }
}
