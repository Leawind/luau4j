package io.github.leawind.luau.v1.api;

import io.github.leawind.luau.internal.jni.NativeBindings;
import io.github.leawind.luau.internal.jni.NativeHostRegistry;
import io.github.leawind.luau.internal.jni.NativeLuauException;
import io.github.leawind.luau.internal.jni.NativeResultDecoder;
import io.github.leawind.luau.v1.api.host.HostCallContext;
import io.github.leawind.luau.v1.api.host.HostContract;
import io.github.leawind.luau.v1.api.runtime.ExecutionBudget;
import io.github.leawind.luau.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau.v1.api.runtime.StandardLibrary;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * An opaque compiled program containing a trusted root chunk and its source modules.
 *
 * <p>A chunk runs either on its own, in a fresh VM whose state is discarded afterwards, or through
 * instances that keep one VM and its globals alive across calls. Closing the chunk wipes the
 * embedded bytecode, after which it can no longer execute or create instances.
 */
public final class CompiledChunk implements AutoCloseable {
  private static final long DEFAULT_MAX_MEMORY_BYTES = 64L * 1024 * 1024;

  private final String chunkName;
  private final byte[] rootModuleNameUtf8;
  private final byte[][] moduleNamesUtf8;
  private final Set<String> moduleNames;
  private final HostContract contract;
  private final Set<String> hostModuleNames;
  private final Map<String, String> hostModuleVersions;
  private byte[][] bytecodes;

  CompiledChunk(
      String chunkName, byte[][] moduleNamesUtf8, byte[][] bytecodes, HostContract contract) {
    this.chunkName = Objects.requireNonNull(chunkName, "chunkName");
    this.rootModuleNameUtf8 = chunkName.getBytes(StandardCharsets.UTF_8);
    this.moduleNamesUtf8 = deepClone(moduleNamesUtf8, "moduleNamesUtf8");
    this.bytecodes = deepClone(bytecodes, "bytecodes");
    if (this.moduleNamesUtf8.length != this.bytecodes.length) {
      throw new IllegalArgumentException("Module name and bytecode counts must match");
    }
    LinkedHashSet<String> names = new LinkedHashSet<>();
    for (byte[] moduleName : this.moduleNamesUtf8) {
      names.add(new String(moduleName, StandardCharsets.UTF_8));
    }
    this.moduleNames = Set.copyOf(names);
    this.contract = Objects.requireNonNull(contract, "contract");
    LinkedHashSet<String> hostNames = new LinkedHashSet<>();
    LinkedHashMap<String, String> hostVersions = new LinkedHashMap<>();
    contract
        .modules()
        .forEach(module -> {
          hostNames.add(module.name());
          hostVersions.put(module.name(), module.interfaceVersion());
        });
    this.hostModuleNames = Set.copyOf(hostNames);
    this.hostModuleVersions = Map.copyOf(hostVersions);
  }

  /**
   * Returns the logical name of the root module.
   *
   * @return the root module name
   */
  public String chunkName() {
    return chunkName;
  }

  /**
   * Returns all source modules embedded in this compiled program.
   *
   * @return an immutable set of logical module names
   */
  public Set<String> moduleNames() {
    return moduleNames;
  }

  /**
   * Returns all host modules this program was compiled against.
   *
   * @return an immutable set of logical module names
   */
  public Set<String> hostModuleNames() {
    return hostModuleNames;
  }

  /**
   * Returns the interface version retained for each host module.
   *
   * @return an immutable map from host module name to its interface version
   */
  public Map<String, String> hostModuleVersions() {
    return hostModuleVersions;
  }

  /**
   * Executes the root module in a fresh isolated and sandboxed VM.
   *
   * <p>The VM limits its heap to 64 MiB and is discarded afterwards, so nothing it creates survives
   * the call. It has no instance globals, so a program that reads a configured global runs through
   * {@link #createInstance}.
   *
   * @return the execution result
   * @throws IllegalStateException if the chunk is closed, or the native execution boundary fails
   */
  public synchronized ExecutionResult execute() {
    return execute(HostCallContext.empty(), ExecutionBudget.DEFAULT);
  }

  /**
   * Executes the root module in a fresh VM with an explicit execution budget.
   *
   * @param budget the limits for this execution
   * @return the execution result
   * @throws IllegalStateException if the chunk is closed, or the native execution boundary fails
   * @throws NullPointerException if {@code budget} is null
   */
  public synchronized ExecutionResult execute(ExecutionBudget budget) {
    return execute(HostCallContext.empty(), budget);
  }

  /**
   * Executes the root module in a fresh VM with Java-only host capabilities.
   *
   * @param hostContext the capabilities passed to every host call of this execution
   * @return the execution result
   * @throws IllegalStateException if the chunk is closed, or the native execution boundary fails
   * @throws NullPointerException if {@code hostContext} is null
   */
  public synchronized ExecutionResult execute(HostCallContext hostContext) {
    return execute(hostContext, ExecutionBudget.DEFAULT);
  }

  /**
   * Executes the root module in a fresh VM with explicit host capabilities and limits.
   *
   * <p>A program that yields returns an {@link ExecutionResult.Yielded} result, but this VM is
   * discarded afterwards, so a suspended invocation that has to continue belongs to an instance
   * created by {@link #createInstance()}.
   *
   * @param hostContext the capabilities passed to every host call of this execution
   * @param budget the limits for this execution
   * @return the execution result
   * @throws IllegalStateException if the chunk is closed, or the native execution boundary fails
   * @throws NullPointerException if an argument is null
   */
  public synchronized ExecutionResult execute(HostCallContext hostContext, ExecutionBudget budget) {
    if (bytecodes == null) {
      throw new IllegalStateException("Compiled chunk is closed");
    }
    Objects.requireNonNull(hostContext, "hostContext");
    Objects.requireNonNull(budget, "budget");

    try {
      var result =
          NativeBindings.execute(
              rootModuleNameUtf8,
              moduleNamesUtf8,
              bytecodes,
              NativeHostRegistry.create(contract.modules()),
              hostContext,
              budget.maxRuntimeNanos(),
              budget.maxInterruptChecks(),
              budget.maxHostCalls(),
              budget.maxHostOutputBytes(),
              DEFAULT_MAX_MEMORY_BYTES);
      return NativeResultDecoder.decodeExecutionResult(result);
    } catch (NativeLuauException exception) {
      throw new IllegalStateException("Native Luau execution boundary failed", exception);
    }
  }

  /**
   * Creates an isolated VM whose mutable globals survive successful calls.
   *
   * <p>The instance belongs to the calling thread and starts with the default configuration: a 64
   * MiB heap limit and no globals.
   *
   * @return a new instance owned by the calling thread
   * @throws IllegalStateException if the chunk is closed
   */
  public synchronized ScriptInstance createInstance() {
    return createInstance(InstanceConfig.DEFAULT);
  }

  /**
   * Creates an isolated VM with an explicit configuration.
   *
   * <p>Every configured global has to be declared by the host contract the program was compiled
   * against.
   *
   * @param config the configuration fixed for the lifetime of the instance
   * @return a new instance owned by the calling thread
   * @throws IllegalStateException if the chunk is closed
   * @throws IllegalArgumentException if the configuration holds a global the contract does not
   *     declare, or a global value that cannot cross the value boundary
   * @throws NullPointerException if {@code config} is null
   */
  public synchronized ScriptInstance createInstance(InstanceConfig config) {
    if (bytecodes == null) {
      throw new IllegalStateException("Compiled chunk is closed");
    }
    Objects.requireNonNull(config, "config");
    for (String name : config.globals().keySet()) {
      if (!contract.globalTypes().containsKey(name)) {
        throw new IllegalArgumentException("Global is not declared by the host contract: " + name);
      }
    }
    return new ScriptInstance(
        rootModuleNameUtf8,
        moduleNamesUtf8,
        bytecodes,
        contract.modules(),
        config.maxMemoryBytes(),
        config.globals(),
        config.hostCallbacks(),
        libraryMask(config.libraries()));
  }

  /**
   * Wipes the embedded bytecode so the program can no longer run.
   *
   * <p>Closing twice has no effect, and instances created earlier keep their own copy.
   */
  @Override
  public synchronized void close() {
    if (bytecodes != null) {
      for (byte[] bytecode : bytecodes) {
        Arrays.fill(bytecode, (byte) 0);
      }
      bytecodes = null;
    }
  }

  private static int libraryMask(Set<StandardLibrary> libraries) {
    int mask = 0;
    for (StandardLibrary library : libraries) {
      mask |= library.bit();
    }
    return mask;
  }

  private static byte[][] deepClone(byte[][] values, String name) {
    Objects.requireNonNull(values, name);
    byte[][] copy = values.clone();
    for (int index = 0; index < copy.length; ++index) {
      copy[index] = Objects.requireNonNull(copy[index], name + "[" + index + "]").clone();
    }
    return copy;
  }
}
