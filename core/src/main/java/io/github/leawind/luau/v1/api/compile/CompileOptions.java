package io.github.leawind.luau.v1.api.compile;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The options one Luau compilation runs with, mirroring the upstream {@code lua_CompileOptions}.
 *
 * <p>Every option is handed to the upstream compiler unchanged. The compiler compares the levels
 * instead of rejecting a value outside the documented range, so such a value behaves like the range
 * boundary it falls beyond.
 *
 * <p>Only the options that shape the bytecode are represented here; type checking is not affected.
 * The two compile-time callbacks run on the thread that calls {@link
 * io.github.leawind.luau.v1.api.LuauRuntime#compile}, inside the compiler, and may be invoked many
 * times for one compilation. A callback that throws aborts the compilation and the exception
 * reaches the caller of {@code compile}.
 *
 * @param optimizationLevel 0 disables optimization, 1 keeps debuggability, 2 adds optimizations
 *     that harm debuggability such as inlining; default 1
 * @param debugLevel 0 emits no debug information, 1 emits line information and function names,
 *     which is enough for backtraces, 2 also emits local and upvalue names, which the debugger
 *     needs; default 2, while upstream defaults to 1
 * @param typeInfoLevel 0 emits type information for modules that are compiled ahead of time, 1 for
 *     every module; used to guide native code generation and invisible to the interpreter; default
 *     0
 * @param coverageLevel 0 emits no coverage support, 1 statement coverage, 2 statement and
 *     expression coverage; default 0
 * @param vectorLib the global library that constructs vectors in addition to {@code vector.create},
 *     or empty for none
 * @param vectorCtor the constructor name inside {@code vectorLib}, or empty for none
 * @param vectorType an alternative name for the vector type in the emitted type tables, or empty
 *     for none
 * @param vectorPrecision 0 folds vector constants as 32-bit components, 1 as 64-bit components;
 *     default 0. This is a compile-time setting only: the precision a vector has at run time is
 *     fixed when the native library is built, and this build uses three 32-bit components, so an
 *     option that disagrees with the build changes folded constants but not the VM.
 * @param mutableGlobals the globals whose fields may change; field access through them is not
 *     optimized away, and the compiler receives the names verbatim
 * @param userdataTypes the userdata type names included in emitted type information
 * @param librariesWithKnownMembers the globals that act as libraries whose members have a known
 *     type or constant value
 * @param libraryMemberTypeCallback the callback that supplies member types, or empty for none
 * @param libraryMemberConstantCallback the callback that supplies member constants, or empty for
 *     none
 * @param disabledBuiltins the library functions that must not compile into a built-in fastcall,
 *     written as {@code "library.member"} or {@code "member"}
 */
public record CompileOptions(
    int optimizationLevel,
    int debugLevel,
    int typeInfoLevel,
    int coverageLevel,
    Optional<String> vectorLib,
    Optional<String> vectorCtor,
    Optional<String> vectorType,
    int vectorPrecision,
    List<String> mutableGlobals,
    List<String> userdataTypes,
    List<String> librariesWithKnownMembers,
    Optional<LibraryMemberTypeCallback> libraryMemberTypeCallback,
    Optional<LibraryMemberConstantCallback> libraryMemberConstantCallback,
    List<String> disabledBuiltins) {
  /**
   * The options of the {@code compile} overloads that take none: the upstream defaults except
   * {@code debugLevel}, which is 2 instead of the upstream 1 because the built-in debugger reads
   * local and upvalue names.
   */
  public static final CompileOptions DEFAULT = builder().build();

  /** Rejects null components, NUL characters and NUL among a list entry. */
  public CompileOptions {
    Objects.requireNonNull(vectorLib, "vectorLib");
    Objects.requireNonNull(vectorCtor, "vectorCtor");
    Objects.requireNonNull(vectorType, "vectorType");
    libraryMemberTypeCallback =
        Objects.requireNonNull(libraryMemberTypeCallback, "libraryMemberTypeCallback");
    libraryMemberConstantCallback =
        Objects.requireNonNull(libraryMemberConstantCallback, "libraryMemberConstantCallback");

    vectorLib.ifPresent(value -> requireNoNul(value, "vectorLib"));
    vectorCtor.ifPresent(value -> requireNoNul(value, "vectorCtor"));
    vectorType.ifPresent(value -> requireNoNul(value, "vectorType"));
    mutableGlobals = List.copyOf(Objects.requireNonNull(mutableGlobals, "mutableGlobals"));
    userdataTypes = List.copyOf(Objects.requireNonNull(userdataTypes, "userdataTypes"));
    librariesWithKnownMembers =
        List.copyOf(Objects.requireNonNull(librariesWithKnownMembers, "librariesWithKnownMembers"));
    disabledBuiltins = List.copyOf(Objects.requireNonNull(disabledBuiltins, "disabledBuiltins"));
    mutableGlobals.forEach(value -> requireNoNul(value, "mutableGlobals entry"));
    userdataTypes.forEach(value -> requireNoNul(value, "userdataTypes entry"));
    librariesWithKnownMembers.forEach(
        value -> requireNoNul(value, "librariesWithKnownMembers entry"));
    disabledBuiltins.forEach(value -> requireNoNul(value, "disabledBuiltins entry"));
  }

  /**
   * Returns a builder whose options start at {@link #DEFAULT}.
   *
   * @return a new builder
   */
  public static Builder builder() {
    return new Builder();
  }

  private static void requireNoNul(String value, String name) {
    Objects.requireNonNull(value, name);
    if (value.indexOf('\0') >= 0) {
      throw new IllegalArgumentException(name + " must not contain NUL");
    }
  }

  /** Builds a {@link CompileOptions} one option at a time, starting at {@link #DEFAULT}. */
  public static final class Builder {
    private int optimizationLevel = 1;
    private int debugLevel = 2;
    private int typeInfoLevel;
    private int coverageLevel;
    private Optional<String> vectorLib = Optional.empty();
    private Optional<String> vectorCtor = Optional.empty();
    private Optional<String> vectorType = Optional.empty();
    private int vectorPrecision;
    private List<String> mutableGlobals = List.of();
    private List<String> userdataTypes = List.of();
    private List<String> librariesWithKnownMembers = List.of();
    private Optional<LibraryMemberTypeCallback> libraryMemberTypeCallback = Optional.empty();
    private Optional<LibraryMemberConstantCallback> libraryMemberConstantCallback =
        Optional.empty();
    private List<String> disabledBuiltins = List.of();

    private Builder() {}

    /**
     * Sets the optimization level.
     *
     * @param optimizationLevel the level, documented by {@link #optimizationLevel()}
     * @return this builder
     */
    public Builder optimizationLevel(int optimizationLevel) {
      this.optimizationLevel = optimizationLevel;
      return this;
    }

    /**
     * Sets the debug level.
     *
     * @param debugLevel the level, documented by {@link #debugLevel()}
     * @return this builder
     */
    public Builder debugLevel(int debugLevel) {
      this.debugLevel = debugLevel;
      return this;
    }

    /**
     * Sets the type information level.
     *
     * @param typeInfoLevel the level, documented by {@link #typeInfoLevel()}
     * @return this builder
     */
    public Builder typeInfoLevel(int typeInfoLevel) {
      this.typeInfoLevel = typeInfoLevel;
      return this;
    }

    /**
     * Sets the coverage level.
     *
     * @param coverageLevel the level, documented by {@link #coverageLevel()}
     * @return this builder
     */
    public Builder coverageLevel(int coverageLevel) {
      this.coverageLevel = coverageLevel;
      return this;
    }

    /**
     * Sets the alternative vector constructor library.
     *
     * @param vectorLib the global library name, or null for none
     * @return this builder
     */
    public Builder vectorLib(String vectorLib) {
      this.vectorLib = Optional.ofNullable(vectorLib);
      return this;
    }

    /**
     * Sets the alternative vector constructor name.
     *
     * @param vectorCtor the constructor name, or null for none
     * @return this builder
     */
    public Builder vectorCtor(String vectorCtor) {
      this.vectorCtor = Optional.ofNullable(vectorCtor);
      return this;
    }

    /**
     * Sets the alternative vector type name.
     *
     * @param vectorType the type name, or null for none
     * @return this builder
     */
    public Builder vectorType(String vectorType) {
      this.vectorType = Optional.ofNullable(vectorType);
      return this;
    }

    /**
     * Sets the vector precision used for folded constants.
     *
     * @param vectorPrecision the precision, documented by {@link #vectorPrecision()}
     * @return this builder
     */
    public Builder vectorPrecision(int vectorPrecision) {
      this.vectorPrecision = vectorPrecision;
      return this;
    }

    /**
     * Sets the globals whose fields may change.
     *
     * @param mutableGlobals the global names
     * @return this builder
     */
    public Builder mutableGlobals(List<String> mutableGlobals) {
      this.mutableGlobals = mutableGlobals;
      return this;
    }

    /**
     * Sets the userdata type names included in emitted type information.
     *
     * @param userdataTypes the type names
     * @return this builder
     */
    public Builder userdataTypes(List<String> userdataTypes) {
      this.userdataTypes = userdataTypes;
      return this;
    }

    /**
     * Sets the globals that act as libraries with known members.
     *
     * @param librariesWithKnownMembers the global names
     * @return this builder
     */
    public Builder librariesWithKnownMembers(List<String> librariesWithKnownMembers) {
      this.librariesWithKnownMembers = librariesWithKnownMembers;
      return this;
    }

    /**
     * Sets the callback that supplies member types.
     *
     * @param libraryMemberTypeCallback the callback, or null for none
     * @return this builder
     */
    public Builder libraryMemberTypeCallback(LibraryMemberTypeCallback libraryMemberTypeCallback) {
      this.libraryMemberTypeCallback = Optional.ofNullable(libraryMemberTypeCallback);
      return this;
    }

    /**
     * Sets the callback that supplies member constants.
     *
     * @param libraryMemberConstantCallback the callback, or null for none
     * @return this builder
     */
    public Builder libraryMemberConstantCallback(
        LibraryMemberConstantCallback libraryMemberConstantCallback) {
      this.libraryMemberConstantCallback = Optional.ofNullable(libraryMemberConstantCallback);
      return this;
    }

    /**
     * Sets the library functions that must not compile into a built-in fastcall.
     *
     * @param disabledBuiltins the function names, written as {@code "library.member"} or {@code
     *     "member"}
     * @return this builder
     */
    public Builder disabledBuiltins(List<String> disabledBuiltins) {
      this.disabledBuiltins = disabledBuiltins;
      return this;
    }

    /**
     * Builds the options.
     *
     * @return the immutable options
     */
    public CompileOptions build() {
      return new CompileOptions(
          optimizationLevel,
          debugLevel,
          typeInfoLevel,
          coverageLevel,
          vectorLib,
          vectorCtor,
          vectorType,
          vectorPrecision,
          mutableGlobals,
          userdataTypes,
          librariesWithKnownMembers,
          libraryMemberTypeCallback,
          libraryMemberConstantCallback,
          disabledBuiltins);
    }
  }
}
