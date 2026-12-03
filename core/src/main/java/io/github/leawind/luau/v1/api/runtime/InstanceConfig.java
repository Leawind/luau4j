package io.github.leawind.luau.v1.api.runtime;

import io.github.leawind.luau.internal.validation.GlobalNames;
import io.github.leawind.luau.v1.api.host.HostFunction;
import io.github.leawind.luau.v1.api.value.LuauMember;
import io.github.leawind.luau.v1.api.value.LuauValue;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Configuration fixed for the lifetime of one isolated Luau VM.
 *
 * <p>The limit bounds the VM's own heap: an allocation that would exceed it fails the invocation
 * with {@link ExecutionResult.LimitExceeded.Kind#MEMORY}. The runtime installs the allocator that
 * accounts for that heap, and an allocation the VM makes through it is counted byte by byte. Luau
 * also offers a memory cage ({@code lua_setmemorycage}) for embedders that place the VM heap in a
 * separately managed arena; that entry point is not exposed because cage allocations bypass this
 * accounting and would let the VM grow past the limit while the runtime still reports success.
 *
 * <p>Every global in {@code globals} is pushed into a fresh VM while it is created, and the sandbox
 * freezes the global table afterwards, so a script reads them by name and the table that holds them
 * is read-only. Each instance receives its own copy of the configured values, so no two instances
 * share script state, and {@code reset()} builds the VM again from the same configuration.
 *
 * <p>A global is a data value or a host function, and a table among them may carry a metatable that
 * gives it methods and operators. Every table a host provides is read-only.
 *
 * <p>A global can be configured only when the host contract the program was compiled with declares
 * it; a name the contract does not declare is rejected instead of being pushed into the VM.
 *
 * <p>The VM opens the standard libraries in {@code libraries} and no others. A closed library is
 * absent from the global table, so a script that reaches for it reads nil; the sandbox still
 * freezes the libraries that were opened.
 *
 * @param maxMemoryBytes the hard heap limit in bytes, between {@link #MIN_MEMORY_BYTES} and {@link
 *     #MAX_MEMORY_BYTES}
 * @param globals the values the VM exposes as globals, keyed by the name scripts use
 * @param hostCallbacks the VM callback hooks, never null; {@link HostCallbacks#EMPTY} installs none
 * @param libraries the standard libraries the VM opens, empty for none
 */
public record InstanceConfig(
    long maxMemoryBytes,
    Map<String, LuauMember> globals,
    HostCallbacks hostCallbacks,
    Set<StandardLibrary> libraries) {
  /** The smallest heap limit a VM accepts: 16 MiB. */
  public static final long MIN_MEMORY_BYTES = 16L * 1024 * 1024;

  /** The largest heap limit a VM accepts: 1 GiB. */
  public static final long MAX_MEMORY_BYTES = 1024L * 1024 * 1024;

  /**
   * The default configuration: a 64 MiB VM heap limit, no globals, no host callbacks and every
   * standard library.
   */
  public static final InstanceConfig DEFAULT = new InstanceConfig(64L * 1024 * 1024, Map.of());

  /** Rejects a heap limit outside the supported range, globals the VM cannot expose and null. */
  public InstanceConfig {
    if (maxMemoryBytes < MIN_MEMORY_BYTES || maxMemoryBytes > MAX_MEMORY_BYTES) {
      throw new IllegalArgumentException(
          "VM memory limit must be between "
              + MIN_MEMORY_BYTES
              + " and "
              + MAX_MEMORY_BYTES
              + " bytes");
    }
    Objects.requireNonNull(globals, "globals");
    Objects.requireNonNull(hostCallbacks, "hostCallbacks");
    for (Map.Entry<String, LuauMember> entry : globals.entrySet()) {
      GlobalNames.requireValid(entry.getKey());
      LuauMember value = Objects.requireNonNull(entry.getValue(), "global value");
      if (!(value instanceof LuauValue) && !(value instanceof HostFunction)) {
        throw new IllegalArgumentException("A global must be a LuauValue or a HostFunction");
      }
    }
    globals = Map.copyOf(globals);
    libraries = Set.copyOf(Objects.requireNonNull(libraries, "libraries"));
  }

  /**
   * Configures a VM heap limit, no globals, no host callbacks and every standard library.
   *
   * @param maxMemoryBytes the hard heap limit in bytes
   */
  public InstanceConfig(long maxMemoryBytes) {
    this(maxMemoryBytes, Map.of());
  }

  /**
   * Configures a VM heap limit and globals, without host callbacks and with every standard library.
   *
   * @param maxMemoryBytes the hard heap limit in bytes
   * @param globals the values the VM exposes as globals, keyed by the name scripts use
   */
  public InstanceConfig(long maxMemoryBytes, Map<String, LuauMember> globals) {
    this(maxMemoryBytes, globals, HostCallbacks.EMPTY, StandardLibrary.ALL);
  }

  /**
   * Configures a VM heap limit, globals and host callbacks, with every standard library open.
   *
   * @param maxMemoryBytes the hard heap limit in bytes
   * @param globals the values the VM exposes as globals, keyed by the name scripts use
   * @param hostCallbacks the VM callback hooks
   */
  public InstanceConfig(
      long maxMemoryBytes, Map<String, LuauMember> globals, HostCallbacks hostCallbacks) {
    this(maxMemoryBytes, globals, hostCallbacks, StandardLibrary.ALL);
  }

  /**
   * Configures a VM heap limit, globals and standard libraries, without host callbacks.
   *
   * @param maxMemoryBytes the hard heap limit in bytes
   * @param globals the values the VM exposes as globals, keyed by the name scripts use
   * @param libraries the standard libraries the VM opens
   */
  public InstanceConfig(
      long maxMemoryBytes, Map<String, LuauMember> globals, Set<StandardLibrary> libraries) {
    this(maxMemoryBytes, globals, HostCallbacks.EMPTY, libraries);
  }
}
