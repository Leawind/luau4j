package io.github.leawind.luau4j.v1.api;

import io.github.leawind.luau4j.internal.jni.NativeBindings;
import io.github.leawind.luau4j.internal.jni.NativeCompilationDiagnostic;
import io.github.leawind.luau4j.internal.jni.NativeCompilationResult;
import io.github.leawind.luau4j.internal.jni.NativeLuauException;
import io.github.leawind.luau4j.internal.jni.NativeResultDecoder;
import io.github.leawind.luau4j.internal.loader.NativePlatform;
import io.github.leawind.luau4j.internal.loader.RuntimeProperties;
import io.github.leawind.luau4j.internal.validation.ModuleNames;
import io.github.leawind.luau4j.v1.api.compile.CompilationDiagnostic;
import io.github.leawind.luau4j.v1.api.compile.CompilationResult;
import io.github.leawind.luau4j.v1.api.compile.CompileOptions;
import io.github.leawind.luau4j.v1.api.compile.TypeCheckOptions;
import io.github.leawind.luau4j.v1.api.compile.TypeCheckResult;
import io.github.leawind.luau4j.v1.api.host.HostContract;
import io.github.leawind.luau4j.v1.api.host.HostModule;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Entry point for compiling, type checking and executing sandboxed Luau code.
 *
 * <p>Compilation and type checking are separate steps. {@link #compile} turns source text into
 * bytecode and does exactly what upstream {@code luau_compile} does, so a script that never passes
 * a type check still compiles; {@link #typecheck} runs the upstream analysis front end and reports
 * its diagnostics. Neither step implies the other, and a host that wants both asks for both.
 *
 * <p>The runtime holds no state: compilation is a pure function of its sources and the {@link
 * CompileOptions}, a type check is a pure function of its sources, the {@link HostContract} and the
 * {@link TypeCheckOptions}, and every {@link ScriptInstance} owns its own VM. There is nothing to
 * configure, so there is no runtime instance to obtain.
 *
 * <p>The native library is loaded and verified on first use. A platform this build does not bundle,
 * and a library that fails size or digest verification, fail the call with an unchecked exception
 * instead of a result.
 */
public final class LuauRuntime {
  private static final int MAX_MODULES = 64;
  private static final int MAX_SOURCE_BYTES = 1024 * 1024;
  private static final int MAX_TOTAL_SOURCE_BYTES = 4 * 1024 * 1024;

  private LuauRuntime() {}

  /**
   * Returns version information, loading and validating the native library first.
   *
   * @return the library version, the Luau version, the native ABI version and the detected platform
   *     identifier
   */
  public static RuntimeInfo info() {
    return new RuntimeInfo(
        RuntimeProperties.get("runtimeVersion"),
        NativeBindings.luauVersion(),
        NativeBindings.luauCommit(),
        NativeBindings.abiVersion(),
        NativePlatform.current().id());
  }

  /**
   * Compiles one source text under the default chunk name.
   *
   * @param source the Luau source text
   * @return the compilation result
   */
  public static CompilationResult compile(String source) {
    return compile("main", source);
  }

  /**
   * Compiles one source text under the default chunk name with explicit options.
   *
   * @param source the Luau source text
   * @param options the options the compilation runs with
   * @return the compilation result
   * @throws NullPointerException if an argument is null
   */
  public static CompilationResult compile(String source, CompileOptions options) {
    return compile("main", source, options);
  }

  /**
   * Compiles one in-memory Luau chunk.
   *
   * @param chunkName the logical module name of the chunk, which is also the name its export table
   *     and breakpoints use
   * @param source the Luau source text, at most 1 MiB once encoded as UTF-8
   * @return the compilation result
   * @throws IllegalArgumentException if the chunk name is not a valid logical module name, or the
   *     source is not well-formed UTF-16 or exceeds the size limit
   * @throws NullPointerException if an argument is null
   */
  public static CompilationResult compile(String chunkName, String source) {
    return compile(chunkName, source, CompileOptions.DEFAULT);
  }

  /**
   * Compiles one in-memory Luau chunk with explicit options.
   *
   * @param chunkName the logical module name of the chunk, which is also the name its export table
   *     and breakpoints use
   * @param source the Luau source text, at most 1 MiB once encoded as UTF-8
   * @param options the options the compilation runs with
   * @return the compilation result
   * @throws IllegalArgumentException if the chunk name is not a valid logical module name, or the
   *     source is not well-formed UTF-16 or exceeds the size limit
   * @throws NullPointerException if an argument is null
   */
  public static CompilationResult compile(String chunkName, String source, CompileOptions options) {
    return compile(chunkName, Map.of(chunkName, source), List.of(), options);
  }

  /**
   * Compiles a closed set of in-memory source modules without host modules.
   *
   * @param rootModuleName the module the program starts from
   * @param sources the source text of every module, keyed by its logical name
   * @return the compilation result
   * @throws IllegalArgumentException if a name is not a valid logical module name, the source set
   *     is empty, more than 64 modules are compiled, a single source exceeds 1 MiB, the sources
   *     together exceed 4 MiB, or the root module is not a key of {@code sources}
   * @throws NullPointerException if an argument, a key or a value is null
   */
  public static CompilationResult compile(String rootModuleName, Map<String, String> sources) {
    return compile(rootModuleName, sources, CompileOptions.DEFAULT);
  }

  /**
   * Compiles a closed set of in-memory source modules without host modules, with explicit options.
   *
   * @param rootModuleName the module the program starts from
   * @param sources the source text of every module, keyed by its logical name
   * @param options the options the compilation runs with
   * @return the compilation result
   * @throws IllegalArgumentException if a name is not a valid logical module name, the source set
   *     is empty, more than 64 modules are compiled, a single source exceeds 1 MiB, the sources
   *     together exceed 4 MiB, or the root module is not a key of {@code sources}
   * @throws NullPointerException if an argument, a key, a value or {@code options} is null
   */
  public static CompilationResult compile(
      String rootModuleName, Map<String, String> sources, CompileOptions options) {
    return compile(rootModuleName, sources, List.of(), options);
  }

  /**
   * Compiles source modules together with an explicit set of typed host modules.
   *
   * <p>{@code require("name")} performs an exact lookup among these modules; a logical name never
   * resolves through the filesystem, a search path or the globals. A host module's factory is kept
   * for later per-instance export creation instead of being invoked here.
   *
   * @param rootModuleName the module the program starts from
   * @param sources the source text of every source module, keyed by its logical name
   * @param hostModules the host modules the program may require
   * @return the compilation result
   * @throws IllegalArgumentException if a name is not a valid logical module name, the source set
   *     is empty, source and host modules together exceed 64, a single source or host declaration
   *     exceeds 1 MiB, the sources together exceed 4 MiB, a host module name is duplicated, a host
   *     and a source module share a name, or the root module is not a key of {@code sources}
   * @throws NullPointerException if an argument, a key, a value or a list element is null
   */
  public static CompilationResult compile(
      String rootModuleName, Map<String, String> sources, List<HostModule> hostModules) {
    return compile(rootModuleName, sources, hostModules, CompileOptions.DEFAULT);
  }

  /**
   * Compiles source modules together with an explicit set of typed host modules, with explicit
   * options.
   *
   * <p>This is the whole compilation step: it wraps upstream {@code luau_compile} and nothing else.
   * A module that fails to parse or to compile produces a {@link CompilationDiagnostic} whose stage
   * is {@link CompilationDiagnostic.Stage#COMPILE}; a module that would fail a type check still
   * compiles, because checking is {@link #typecheck}.
   *
   * @param rootModuleName the module the program starts from
   * @param sources the source text of every source module, keyed by its logical name
   * @param hostModules the host modules the program may require
   * @param options the options the compilation runs with
   * @return the compilation result
   * @throws IllegalArgumentException if a name is not a valid logical module name, the source set
   *     is empty, source and host modules together exceed 64, a single source or host declaration
   *     exceeds 1 MiB, the sources together exceed 4 MiB, a host module name is duplicated, a host
   *     and a source module share a name, or the root module is not a key of {@code sources}
   * @throws NullPointerException if an argument, a key, a value, a list element or {@code options}
   *     is null
   */
  public static CompilationResult compile(
      String rootModuleName,
      Map<String, String> sources,
      List<HostModule> hostModules,
      CompileOptions options) {
    Objects.requireNonNull(options, "options");
    Program program = Program.validate(rootModuleName, sources, hostModules);

    byte[][] bytecodes = new byte[program.sourcesUtf8().length][];
    for (int index = 0; index < bytecodes.length; ++index) {
      NativeCompilationResult outcome =
          NativeBindings.compileWithOptions(
              program.moduleNamesUtf8()[index],
              program.sourcesUtf8()[index],
              options.optimizationLevel(),
              options.debugLevel(),
              options.typeInfoLevel(),
              options.coverageLevel(),
              encodeOrNull(options.vectorLib()),
              encodeOrNull(options.vectorCtor()),
              encodeOrNull(options.vectorType()),
              options.vectorPrecision(),
              encodeAll(options.mutableGlobals()),
              encodeAll(options.userdataTypes()),
              encodeAll(options.librariesWithKnownMembers()),
              options.libraryMemberTypeCallback().orElse(null),
              options.libraryMemberConstantCallback().orElse(null),
              encodeAll(options.disabledBuiltins()));
      if (!outcome.successful()) {
        String moduleName = new String(program.moduleNamesUtf8()[index], StandardCharsets.UTF_8);
        byte[] errorText = outcome.errorText();
        String text =
            errorText == null
                ? "Luau compilation failed"
                : new String(errorText, StandardCharsets.UTF_8);
        return CompilationResult.failure(
            List.of(CompilationDiagnostic.compileFailure(moduleName, text)));
      }
      bytecodes[index] = outcome.bytecode();
    }
    return CompilationResult.success(
        new CompiledChunk(
            rootModuleName, program.moduleNamesUtf8(), bytecodes, program.hostModules()));
  }

  /**
   * Type checks one in-memory Luau chunk under the default options.
   *
   * @param chunkName the logical module name of the chunk
   * @param source the Luau source text, at most 1 MiB once encoded as UTF-8
   * @return the diagnostics of the check
   * @throws IllegalArgumentException if the chunk name is not a valid logical module name, or the
   *     source is not well-formed UTF-16 or exceeds the size limit
   * @throws NullPointerException if an argument is null
   */
  public static TypeCheckResult typecheck(String chunkName, String source) {
    return typecheck(chunkName, source, TypeCheckOptions.DEFAULT);
  }

  /**
   * Type checks one in-memory Luau chunk.
   *
   * @param chunkName the logical module name of the chunk
   * @param source the Luau source text, at most 1 MiB once encoded as UTF-8
   * @param options the options the check runs with
   * @return the diagnostics of the check
   * @throws IllegalArgumentException if the chunk name is not a valid logical module name, or the
   *     source is not well-formed UTF-16 or exceeds the size limit
   * @throws NullPointerException if an argument is null
   */
  public static TypeCheckResult typecheck(
      String chunkName, String source, TypeCheckOptions options) {
    return typecheck(chunkName, Map.of(chunkName, source), HostContract.of(), options);
  }

  /**
   * Type checks a program against a host contract under the default options.
   *
   * @param rootModuleName the module the program starts from
   * @param sources the source text of every source module, keyed by its logical name
   * @param contract the host modules and global types the program is checked against
   * @return the diagnostics of the check
   * @throws IllegalArgumentException if a name is not a valid logical module name, the source set
   *     is empty, source and host modules together exceed 64, a single source or host declaration
   *     exceeds 1 MiB, the sources together exceed 4 MiB, a host module name is duplicated, a host
   *     and a source module share a name, or the root module is not a key of {@code sources}
   * @throws NullPointerException if an argument, a key, a value or a module is null
   */
  public static TypeCheckResult typecheck(
      String rootModuleName, Map<String, String> sources, HostContract contract) {
    return typecheck(rootModuleName, sources, contract, TypeCheckOptions.DEFAULT);
  }

  /**
   * Type checks a program against a host contract.
   *
   * <p>The contract contributes the host modules the program may require and the type of every
   * global it may read; nothing else in the runtime consults it. Checking produces diagnostics and
   * no bytecode, so this is the entry an editor or a CI job uses, while {@link #compile} is the one
   * a program that runs uses.
   *
   * @param rootModuleName the module the program starts from
   * @param sources the source text of every source module, keyed by its logical name
   * @param contract the host modules and global types the program is checked against
   * @param options the options the check runs with
   * @return the diagnostics of the check
   * @throws IllegalArgumentException if a name is not a valid logical module name, the source set
   *     is empty, source and host modules together exceed 64, a single source or host declaration
   *     exceeds 1 MiB, the sources together exceed 4 MiB, a host module name is duplicated, a host
   *     and a source module share a name, or the root module is not a key of {@code sources}
   * @throws NullPointerException if an argument, a key, a value, a module or {@code options} is
   *     null
   */
  public static TypeCheckResult typecheck(
      String rootModuleName,
      Map<String, String> sources,
      HostContract contract,
      TypeCheckOptions options) {
    Objects.requireNonNull(contract, "contract");
    Objects.requireNonNull(options, "options");
    Program program = Program.validate(rootModuleName, sources, contract.modules());

    Map<String, String> globalTypes = contract.globalTypes();
    byte[][] globalNamesUtf8 = new byte[globalTypes.size()][];
    byte[][] globalTypeExprsUtf8 = new byte[globalTypes.size()][];
    int index = 0;
    for (Map.Entry<String, String> entry : globalTypes.entrySet()) {
      globalNamesUtf8[index] = entry.getKey().getBytes(StandardCharsets.UTF_8);
      globalTypeExprsUtf8[index] = entry.getValue().getBytes(StandardCharsets.UTF_8);
      ++index;
    }

    NativeCompilationDiagnostic[] diagnostics;
    try {
      diagnostics =
          NativeBindings.typecheckModules(
              rootModuleName.getBytes(StandardCharsets.UTF_8),
              program.moduleNamesUtf8(),
              program.sourcesUtf8(),
              program.hostNamesUtf8(),
              program.hostDeclarationsUtf8(),
              globalNamesUtf8,
              globalTypeExprsUtf8,
              modeId(options.mode()),
              solverId(options.solver()),
              options.lint(),
              moduleTimeLimitSeconds(options.moduleTimeLimit()),
              options.scaleInternalLimits(),
              LibrarySelection.mask(options.libraries()));
    } catch (NativeLuauException exception) {
      throw new IllegalStateException("Native Luau type check boundary failed", exception);
    }
    return new TypeCheckResult(NativeResultDecoder.decodeDiagnostics(diagnostics));
  }

  private static int modeId(TypeCheckOptions.Mode mode) {
    return switch (mode) {
      case NO_CHECK -> 0;
      case NONSTRICT -> 1;
      case STRICT -> 2;
    };
  }

  private static int solverId(TypeCheckOptions.Solver solver) {
    return switch (solver) {
      case OLD -> 0;
      case NEW -> 1;
    };
  }

  private static double moduleTimeLimitSeconds(Optional<Duration> moduleTimeLimit) {
    return moduleTimeLimit.map(limit -> limit.toNanos() / 1_000_000_000.0).orElse(0.0);
  }

  private static byte[] encodeOrNull(Optional<String> value) {
    return value.map(text -> text.getBytes(StandardCharsets.UTF_8)).orElse(null);
  }

  private static byte[][] encodeAll(List<String> values) {
    byte[][] encoded = new byte[values.size()][];
    for (int index = 0; index < encoded.length; ++index) {
      encoded[index] = values.get(index).getBytes(StandardCharsets.UTF_8);
    }
    return encoded;
  }

  /**
   * A program whose modules and limits are validated and already encoded for the native boundary.
   */
  private record Program(
      byte[][] moduleNamesUtf8,
      byte[][] sourcesUtf8,
      List<HostModule> hostModules,
      byte[][] hostNamesUtf8,
      byte[][] hostDeclarationsUtf8) {
    static Program validate(
        String rootModuleName, Map<String, String> sources, List<HostModule> hostModules) {
      ModuleNames.requireValid(rootModuleName);
      Objects.requireNonNull(sources, "sources");
      Objects.requireNonNull(hostModules, "hostModules");
      if (sources.isEmpty()) {
        throw new IllegalArgumentException("At least one source module is required");
      }
      if (sources.size() + hostModules.size() > MAX_MODULES) {
        throw new IllegalArgumentException(
            "Program exceeds the " + MAX_MODULES + " total module limit");
      }

      Map<String, String> sortedSources = new TreeMap<>();
      int totalSourceBytes = 0;
      for (Map.Entry<String, String> entry : sources.entrySet()) {
        String moduleName = Objects.requireNonNull(entry.getKey(), "module name");
        String source = Objects.requireNonNull(entry.getValue(), "source");
        ModuleNames.requireValid(moduleName);
        ModuleNames.requireWellFormedUnicode(source, "source for module " + moduleName);

        byte[] sourceUtf8 = source.getBytes(StandardCharsets.UTF_8);
        totalSourceBytes = addBytes(totalSourceBytes, sourceUtf8.length, moduleName);
        sortedSources.put(moduleName, source);
      }
      if (!sortedSources.containsKey(rootModuleName)) {
        throw new IllegalArgumentException(
            "Root module is not present in the source set: " + rootModuleName);
      }

      Map<String, HostModule> sortedHostModules = new TreeMap<>();
      for (HostModule module : hostModules) {
        Objects.requireNonNull(module, "hostModule");
        if (sortedSources.containsKey(module.name())) {
          throw new IllegalArgumentException(
              "Source and host modules use the same name: " + module.name());
        }
        if (sortedHostModules.putIfAbsent(module.name(), module) != null) {
          throw new IllegalArgumentException("Duplicate host module: " + module.name());
        }

        byte[] declarationUtf8 = module.typeDeclaration().getBytes(StandardCharsets.UTF_8);
        totalSourceBytes = addBytes(totalSourceBytes, declarationUtf8.length, module.name());
      }

      byte[][] moduleNamesUtf8 = new byte[sortedSources.size()][];
      byte[][] sourcesUtf8 = new byte[sortedSources.size()][];
      int index = 0;
      for (Map.Entry<String, String> entry : sortedSources.entrySet()) {
        moduleNamesUtf8[index] = entry.getKey().getBytes(StandardCharsets.UTF_8);
        sourcesUtf8[index] = entry.getValue().getBytes(StandardCharsets.UTF_8);
        ++index;
      }

      byte[][] hostNamesUtf8 = new byte[sortedHostModules.size()][];
      byte[][] hostDeclarationsUtf8 = new byte[sortedHostModules.size()][];
      index = 0;
      for (HostModule module : sortedHostModules.values()) {
        hostNamesUtf8[index] = module.name().getBytes(StandardCharsets.UTF_8);
        hostDeclarationsUtf8[index] = module.typeDeclaration().getBytes(StandardCharsets.UTF_8);
        ++index;
      }

      return new Program(
          moduleNamesUtf8,
          sourcesUtf8,
          List.copyOf(sortedHostModules.values()),
          hostNamesUtf8,
          hostDeclarationsUtf8);
    }

    private static int addBytes(int totalBytes, int addedBytes, String moduleName) {
      if (addedBytes > MAX_SOURCE_BYTES) {
        throw new IllegalArgumentException(
            "Source module " + moduleName + " exceeds the " + MAX_SOURCE_BYTES + " byte limit");
      }
      if (totalBytes > MAX_TOTAL_SOURCE_BYTES - addedBytes) {
        throw new IllegalArgumentException(
            "Program exceeds the " + MAX_TOTAL_SOURCE_BYTES + " total source byte limit");
      }
      return totalBytes + addedBytes;
    }
  }
}
