package io.github.leawind.luau4j.v1.api.runtime;

import io.github.leawind.luau4j.internal.validation.GlobalNames;
import io.github.leawind.luau4j.internal.validation.ModuleNames;
import io.github.leawind.luau4j.v1.api.host.HostFunction;
import io.github.leawind.luau4j.v1.api.value.LuauMember;
import io.github.leawind.luau4j.v1.api.value.LuauValue;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
 * <p>An instance is sandboxed by default: the VM freezes its global table and every library table
 * once the configured values are in place, and every script thread reads them through an
 * environment of its own, so a write to a global only shadows it for that thread. A host that wants
 * the VM a bare {@code lua_newstate} gives turns the sandbox off with {@code sandboxed(false)}; the
 * threads of that VM then share one global table, and its library tables stay writable.
 *
 * <p>Every global in {@code globals} is pushed into a fresh VM while it is created, before the
 * sandbox freezes the table that holds them, so a script reads them by name. Each instance receives
 * its own copy of the configured values, so no two instances share script state, and {@code
 * reset()} builds the VM again from the same configuration.
 *
 * <p>A global is a data value or a host function, and a table among them may carry a metatable that
 * gives it methods and operators. A table a host provides reaches the script read-only unless
 * {@code hostTablesReadonly} turns that off; the script always holds a copy of the table, so a
 * change it makes never reaches the Java object.
 *
 * <p>Every configured global is pushed into the VM under its name, the way upstream {@code
 * lua_setglobal} does; the runtime keeps no list of names a global has to appear on.
 *
 * <p>The VM opens the standard libraries in {@code libraries} and no others. A closed library is
 * absent from the global table, so a script that reaches for it reads nil. {@code
 * libraryExtensions} adds members to the library tables that open; the members are in place before
 * the sandbox freezes the tables, so a script sees them as part of the library and cannot add
 * members of its own.
 *
 * <p>The runtime installs its module loader as the global {@code require}. A host that resolves
 * modules its own way replaces the loader with {@code requireLoader}, and a host that wants no
 * module loader at all leaves the global out with {@code requireGlobal(false)}.
 *
 * <p>The heap limit and the read-only host tables are sandbox policies with no upstream
 * counterpart: upstream leaves the allocator to the embedder and has no notion of a host table, so
 * each one is this runtime's own rule and only takes effect because the runtime enforces it. The
 * sandbox itself is the upstream {@code luaL_sandbox} and {@code luaL_sandboxthread}; the module
 * loader is one this runtime installs behind the upstream global table.
 *
 * <p>Assemble a configuration that departs from the defaults with {@link #builder()}. The
 * constructors are shorthands for a configuration that only limits the heap, with or without
 * globals.
 *
 * @param maxMemoryBytes the hard heap limit in bytes, positive and at most {@link
 *     #MAX_MEMORY_BYTES}; a sandbox policy with no upstream counterpart
 * @param globals the values the VM exposes as globals, keyed by the name scripts use
 * @param hostCallbacks the VM callback hooks, never null; {@link HostCallbacks#EMPTY} installs none
 * @param libraries the standard libraries the VM opens, empty for none
 * @param libraryExtensions the members the VM adds to standard library tables before the sandbox
 *     freezes them, keyed by the library that receives them
 * @param sandboxed whether the VM freezes its globals and libraries and gives every script thread
 *     an environment of its own; performed by the upstream {@code luaL_sandbox} and {@code
 *     luaL_sandboxthread}
 * @param hostTablesReadonly whether a table a host provides reaches the script read-only; a sandbox
 *     policy with no upstream counterpart
 * @param requireGlobal whether the VM installs a module loader as the global {@code require}
 * @param requireLoader the module loader behind {@code require}, or empty for the runtime's own
 */
public record InstanceConfig(
    long maxMemoryBytes,
    Map<String, LuauMember> globals,
    HostCallbacks hostCallbacks,
    Set<StandardLibrary> libraries,
    Map<StandardLibrary, Map<String, LuauMember>> libraryExtensions,
    boolean sandboxed,
    boolean hostTablesReadonly,
    boolean requireGlobal,
    Optional<HostFunction> requireLoader) {
  /** The largest heap limit a VM accepts: 1 GiB. */
  public static final long MAX_MEMORY_BYTES = 1024L * 1024 * 1024;

  /**
   * The default configuration: a 64 MiB VM heap limit, no globals, no host callbacks, every
   * standard library, no library extensions, a sandbox, read-only host tables, the runtime's module
   * loader installed as {@code require} and no host loader.
   */
  public static final InstanceConfig DEFAULT = builder().build();

  /**
   * Rejects a heap limit outside the supported range, a global or library member that is not a
   * {@link LuauValue} or a {@link HostFunction}, a library extension whose library the VM does not
   * open (the base library takes its members as globals), a host loader configured while the {@code
   * require} global is left out, and null.
   */
  public InstanceConfig {
    if (maxMemoryBytes <= 0 || maxMemoryBytes > MAX_MEMORY_BYTES) {
      throw new IllegalArgumentException(
          "VM memory limit must be positive and at most " + MAX_MEMORY_BYTES + " bytes");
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
    Objects.requireNonNull(libraryExtensions, "libraryExtensions");
    libraries = Set.copyOf(Objects.requireNonNull(libraries, "libraries"));
    Map<StandardLibrary, Map<String, LuauMember>> extensions = new LinkedHashMap<>();
    for (Map.Entry<StandardLibrary, Map<String, LuauMember>> entry : libraryExtensions.entrySet()) {
      StandardLibrary library = Objects.requireNonNull(entry.getKey(), "extension library");
      if (library == StandardLibrary.BASE) {
        throw new IllegalArgumentException(
            "The base library opens its members as globals; configure them as globals instead");
      }
      if (!libraries.contains(library)) {
        throw new IllegalArgumentException(
            "A VM cannot extend a library it does not open: " + library.libraryName());
      }
      Map<String, LuauMember> members = new LinkedHashMap<>();
      for (Map.Entry<String, LuauMember> member :
          Objects.requireNonNull(entry.getValue(), "extension members").entrySet()) {
        String name = ModuleNames.requireWellFormedUnicode(member.getKey(), "library member name");
        LuauMember value = Objects.requireNonNull(member.getValue(), "library member value");
        if (!(value instanceof LuauValue) && !(value instanceof HostFunction)) {
          throw new IllegalArgumentException(
              "A library member must be a LuauValue or a HostFunction");
        }
        members.put(name, value);
      }
      extensions.put(library, Map.copyOf(members));
    }
    libraryExtensions = Map.copyOf(extensions);
    requireLoader = Objects.requireNonNull(requireLoader, "requireLoader");
    if (requireLoader.isPresent() && !requireGlobal) {
      throw new IllegalArgumentException(
          "A host module loader needs the require global to be installed");
    }
    globals = Map.copyOf(globals);
  }

  /**
   * Returns a builder that starts from the {@link #DEFAULT default configuration}.
   *
   * @return a new builder
   */
  public static Builder builder() {
    return new Builder();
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

  private InstanceConfig(
      long maxMemoryBytes,
      Map<String, LuauMember> globals,
      HostCallbacks hostCallbacks,
      Set<StandardLibrary> libraries) {
    this(
        maxMemoryBytes,
        globals,
        hostCallbacks,
        libraries,
        Map.of(),
        true,
        true,
        true,
        Optional.empty());
  }

  /**
   * Assembles a configuration component by component, starting from the defaults.
   *
   * <p>Not thread-safe; build one configuration on one thread. Every setter replaces the current
   * value of its component, and {@link #build()} validates the assembled configuration the way the
   * constructor does.
   */
  public static final class Builder {
    private long maxMemoryBytes = 64L * 1024 * 1024;
    private final Map<String, LuauMember> globals = new LinkedHashMap<>();
    private HostCallbacks hostCallbacks = HostCallbacks.EMPTY;
    private Set<StandardLibrary> libraries = StandardLibrary.ALL;
    private final Map<StandardLibrary, Map<String, LuauMember>> libraryExtensions =
        new LinkedHashMap<>();
    private boolean sandboxed = true;
    private boolean hostTablesReadonly = true;
    private boolean requireGlobal = true;
    private Optional<HostFunction> requireLoader = Optional.empty();

    private Builder() {}

    /**
     * Sets the hard heap limit.
     *
     * @param maxMemoryBytes the limit in bytes, positive and at most {@link #MAX_MEMORY_BYTES}
     * @return this builder
     */
    public Builder maxMemoryBytes(long maxMemoryBytes) {
      this.maxMemoryBytes = maxMemoryBytes;
      return this;
    }

    /**
     * Replaces the globals with the given ones.
     *
     * @param globals the values the VM exposes as globals, keyed by the name scripts use
     * @return this builder
     */
    public Builder globals(Map<String, LuauMember> globals) {
      this.globals.clear();
      if (globals != null) {
        this.globals.putAll(globals);
      }
      return this;
    }

    /**
     * Adds one global, replacing a global of the same name.
     *
     * @param name the name scripts read it by
     * @param value the value, a {@link LuauValue} or a {@link HostFunction}
     * @return this builder
     */
    public Builder global(String name, LuauMember value) {
      globals.put(Objects.requireNonNull(name, "name"), value);
      return this;
    }

    /**
     * Sets the VM callback hooks.
     *
     * @param hostCallbacks the hooks, never null
     * @return this builder
     */
    public Builder hostCallbacks(HostCallbacks hostCallbacks) {
      this.hostCallbacks = hostCallbacks;
      return this;
    }

    /**
     * Sets the standard libraries the VM opens, replacing the default set.
     *
     * @param libraries the libraries to open
     * @return this builder
     */
    public Builder libraries(Set<StandardLibrary> libraries) {
      this.libraries = libraries;
      return this;
    }

    /**
     * Replaces the library extensions with the given ones.
     *
     * @param libraryExtensions the members to add, keyed by the library that receives them
     * @return this builder
     */
    public Builder libraryExtensions(
        Map<StandardLibrary, Map<String, LuauMember>> libraryExtensions) {
      this.libraryExtensions.clear();
      if (libraryExtensions != null) {
        libraryExtensions.forEach(this::libraryExtensions);
      }
      return this;
    }

    /**
     * Adds members to one standard library, replacing members of the same name.
     *
     * @param library the library the members belong to, which the VM has to open
     * @param members the members to add, keyed by their name in the library
     * @return this builder
     */
    public Builder libraryExtensions(StandardLibrary library, Map<String, LuauMember> members) {
      Objects.requireNonNull(library, "library");
      if (members == null) {
        return this;
      }
      Map<String, LuauMember> target =
          this.libraryExtensions.computeIfAbsent(library, ignored -> new LinkedHashMap<>());
      members.forEach((name, value) -> target.put(Objects.requireNonNull(name, "name"), value));
      return this;
    }

    /**
     * Adds one member to a standard library, replacing a member of the same name.
     *
     * <p>The compiler sees the standard library as upstream defines it, so a strict-mode program
     * reaches the extension through a cast, such as {@code (string :: any).trim(text)}.
     *
     * @param library the library the member belongs to, which the VM has to open
     * @param name the name the script reads the member by
     * @param value the member, a {@link LuauValue} or a {@link HostFunction}
     * @return this builder
     */
    public Builder libraryExtension(StandardLibrary library, String name, LuauMember value) {
      return libraryExtensions(library, Map.of(Objects.requireNonNull(name, "name"), value));
    }

    /**
     * Sets whether the VM runs in the sandbox.
     *
     * <p>The VM runs in the sandbox unless this is turned off.
     *
     * @param sandboxed whether the VM freezes its globals and libraries and gives every script
     *     thread an environment of its own
     * @return this builder
     */
    public Builder sandboxed(boolean sandboxed) {
      this.sandboxed = sandboxed;
      return this;
    }

    /**
     * Sets whether a table a host provides reaches the script read-only.
     *
     * <p>Host tables are read-only unless this is turned off.
     *
     * @param hostTablesReadonly whether the script may change the fields of a host table
     * @return this builder
     */
    public Builder hostTablesReadonly(boolean hostTablesReadonly) {
      this.hostTablesReadonly = hostTablesReadonly;
      return this;
    }

    /**
     * Sets whether the VM installs a module loader as the global {@code require}.
     *
     * <p>The VM installs the runtime's loader unless this is turned off.
     *
     * @param requireGlobal whether the VM installs the loader
     * @return this builder
     */
    public Builder requireGlobal(boolean requireGlobal) {
      this.requireGlobal = requireGlobal;
      return this;
    }

    /**
     * Replaces the runtime's module loader with a loader of the host's own.
     *
     * <p>The loader is the function the script calls as {@code require}: it receives the module
     * name as its only argument and whatever it returns is the module. Resolving names, caching
     * modules and detecting cycles are its responsibility.
     *
     * @param requireLoader the loader behind {@code require}
     * @return this builder
     */
    public Builder requireLoader(HostFunction requireLoader) {
      this.requireLoader = Optional.of(Objects.requireNonNull(requireLoader, "requireLoader"));
      this.requireGlobal = true;
      return this;
    }

    /**
     * Builds the configuration.
     *
     * @return an immutable configuration
     * @throws IllegalArgumentException if the heap limit is outside the supported range, a global
     *     or library member is not a {@link LuauValue} or a {@link HostFunction}, a library
     *     extension targets a library the VM does not open, or a host loader is configured without
     *     the {@code require} global
     * @throws NullPointerException if a component that must not be null is null, or a global name
     *     or value is null
     */
    public InstanceConfig build() {
      return new InstanceConfig(
          maxMemoryBytes,
          globals,
          hostCallbacks,
          libraries,
          libraryExtensions,
          sandboxed,
          hostTablesReadonly,
          requireGlobal,
          requireLoader);
    }
  }
}
