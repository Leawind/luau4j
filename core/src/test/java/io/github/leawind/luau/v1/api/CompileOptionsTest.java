package io.github.leawind.luau.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau.v1.api.compile.CompileOptions;
import io.github.leawind.luau.v1.api.compile.LibraryMemberTypeCallback;
import io.github.leawind.luau.v1.api.debug.Breakpoint;
import io.github.leawind.luau.v1.api.host.HostContract;
import io.github.leawind.luau.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau.v1.api.value.LuauNumber;
import io.github.leawind.luau.v1.api.value.LuauTable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class CompileOptionsTest {
  private static final String CUSTOM_LIBRARY = "customlib";
  private static final HostContract CUSTOM_CONTRACT =
      HostContract.of(Map.of(CUSTOM_LIBRARY, "{ answer: number }"));

  private static final String LOOP_SOURCE =
      """
      local value = 40
      value += 2
      return value
      """;

  @Test
  void defaultsMatchTheDocumentedValues() {
    CompileOptions options = CompileOptions.DEFAULT;

    assertEquals(1, options.optimizationLevel());
    assertEquals(2, options.debugLevel());
    assertEquals(0, options.typeInfoLevel());
    assertEquals(0, options.coverageLevel());
    assertEquals(Optional.empty(), options.vectorLib());
    assertEquals(Optional.empty(), options.vectorCtor());
    assertEquals(Optional.empty(), options.vectorType());
    assertEquals(0, options.vectorPrecision());
    assertEquals(List.of(), options.mutableGlobals());
    assertEquals(List.of(), options.userdataTypes());
    assertEquals(List.of(), options.librariesWithKnownMembers());
    assertEquals(Optional.empty(), options.libraryMemberTypeCallback());
    assertEquals(Optional.empty(), options.libraryMemberConstantCallback());
    assertEquals(List.of(), options.disabledBuiltins());
    assertEquals(CompileOptions.DEFAULT, CompileOptions.builder().build());
  }

  @Test
  void debugLevelControlsBreakpointResolution() {
    var withDebugInformation = LuauRuntime.compile("options/debug-on", LOOP_SOURCE);
    assertTrue(
        withDebugInformation.successful(), () -> withDebugInformation.diagnostics().toString());
    try (CompiledChunk chunk = withDebugInformation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertTrue(instance.debugger().setBreakpoint("options/debug-on", 2).resolved());
    }

    var withoutDebugInformation =
        LuauRuntime.compile(
            "options/debug-off", LOOP_SOURCE, CompileOptions.builder().debugLevel(0).build());
    assertTrue(
        withoutDebugInformation.successful(),
        () -> withoutDebugInformation.diagnostics().toString());
    try (CompiledChunk chunk = withoutDebugInformation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      Breakpoint breakpoint = instance.debugger().setBreakpoint("options/debug-off", 2);
      assertFalse(breakpoint.resolved());
      assertEquals(0, breakpoint.resolvedLine());

      assertEquals(
          List.of(new LuauNumber(42)),
          assertInstanceOf(ExecutionResult.Completed.class, instance.execute()).values());
    }
  }

  @Test
  void optimizationLevelZeroKeepsBreakpointsUsable() {
    var compilation =
        LuauRuntime.compile(
            "options/optimize-zero",
            LOOP_SOURCE,
            CompileOptions.builder().optimizationLevel(0).build());
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertTrue(instance.debugger().setBreakpoint("options/optimize-zero", 2).resolved());
      assertInstanceOf(ExecutionResult.Paused.class, instance.execute());
      assertEquals(
          List.of(new LuauNumber(42)),
          assertInstanceOf(ExecutionResult.Completed.class, instance.debugger().resume()).values());
    }
  }

  @Test
  void constantCallbackFoldsLibraryMembersWhenTheOptimizationLevelAllowsIt() {
    List<String> folded = new ArrayList<>();
    CompileOptions foldingOptions =
        CompileOptions.builder()
            .optimizationLevel(2)
            .librariesWithKnownMembers(List.of(CUSTOM_LIBRARY))
            .libraryMemberConstantCallback((library, member, constant) -> {
              folded.add(library + "." + member);
              constant.number(123);
            })
            .build();

    var foldedCompilation =
        LuauRuntime.compile(
            "options/fold-on",
            Map.of("options/fold-on", "return " + CUSTOM_LIBRARY + ".answer"),
            CUSTOM_CONTRACT,
            foldingOptions);
    assertTrue(foldedCompilation.successful(), () -> foldedCompilation.diagnostics().toString());
    assertTrue(folded.contains(CUSTOM_LIBRARY + ".answer"), folded::toString);

    // The folded program never reads the global, so a VM without that global still runs it.
    try (CompiledChunk chunk = foldedCompilation.chunk().orElseThrow()) {
      assertEquals(
          List.of(new LuauNumber(123)),
          assertInstanceOf(ExecutionResult.Completed.class, chunk.execute()).values());
    }

    List<String> notFolded = new ArrayList<>();
    CompileOptions baselineOptions =
        CompileOptions.builder()
            .optimizationLevel(1)
            .librariesWithKnownMembers(List.of(CUSTOM_LIBRARY))
            .libraryMemberConstantCallback((library, member, constant) -> {
              notFolded.add(library + "." + member);
              constant.number(123);
            })
            .build();
    var baselineCompilation =
        LuauRuntime.compile(
            "options/fold-off",
            Map.of("options/fold-off", "return " + CUSTOM_LIBRARY + ".answer"),
            CUSTOM_CONTRACT,
            baselineOptions);
    assertTrue(
        baselineCompilation.successful(), () -> baselineCompilation.diagnostics().toString());
    assertTrue(notFolded.isEmpty());

    try (CompiledChunk chunk = baselineCompilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                new InstanceConfig(
                    64L * 1024 * 1024,
                    Map.of(CUSTOM_LIBRARY, LuauTable.of("answer", new LuauNumber(5)))))) {
      assertEquals(
          List.of(new LuauNumber(5)),
          assertInstanceOf(ExecutionResult.Completed.class, instance.execute()).values());
    }
  }

  @Test
  void typeCallbackReceivesLibraryMembers() {
    List<String> requested = new ArrayList<>();
    CompileOptions options =
        CompileOptions.builder()
            .typeInfoLevel(1)
            .libraryMemberTypeCallback((library, member) -> {
              requested.add(library + "." + member);
              return LibraryMemberTypeCallback.LBC_TYPE_NUMBER;
            })
            .build();

    var compilation =
        LuauRuntime.compile(
            "options/types",
            Map.of("options/types", "return " + CUSTOM_LIBRARY + ".answer"),
            CUSTOM_CONTRACT,
            options);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    assertTrue(requested.contains(CUSTOM_LIBRARY + ".answer"), requested::toString);

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      assertTrue(chunk.moduleNames().contains("options/types"));
    }
  }

  @Test
  void callbackExceptionReachesTheCaller() {
    CompileOptions typeThrows =
        CompileOptions.builder()
            .typeInfoLevel(1)
            .libraryMemberTypeCallback((library, member) -> {
              throw new IllegalStateException("type callback failed");
            })
            .build();
    IllegalStateException typeFailure =
        assertThrows(
            IllegalStateException.class,
            () ->
                LuauRuntime.compile(
                    "options/type-throws",
                    Map.of("options/type-throws", "return " + CUSTOM_LIBRARY + ".answer"),
                    CUSTOM_CONTRACT,
                    typeThrows));
    assertEquals("type callback failed", typeFailure.getMessage());

    CompileOptions constantThrows =
        CompileOptions.builder()
            .optimizationLevel(2)
            .librariesWithKnownMembers(List.of(CUSTOM_LIBRARY))
            .libraryMemberConstantCallback((library, member, constant) -> {
              throw new IllegalStateException("constant callback failed");
            })
            .build();
    IllegalStateException constantFailure =
        assertThrows(
            IllegalStateException.class,
            () ->
                LuauRuntime.compile(
                    "options/constant-throws",
                    Map.of("options/constant-throws", "return " + CUSTOM_LIBRARY + ".answer"),
                    CUSTOM_CONTRACT,
                    constantThrows));
    assertEquals("constant callback failed", constantFailure.getMessage());
  }

  @Test
  void acceptsTheRemainingOptions() {
    CompileOptions options =
        CompileOptions.builder()
            .optimizationLevel(1)
            .typeInfoLevel(1)
            .coverageLevel(1)
            .vectorLib("vector")
            .vectorCtor("create")
            .vectorType("vector")
            .vectorPrecision(0)
            .mutableGlobals(List.of("math"))
            .userdataTypes(List.of("vec2"))
            .librariesWithKnownMembers(List.of("math"))
            .disabledBuiltins(List.of("math.abs"))
            .build();

    var compilation = LuauRuntime.compile("options/all", "return math.abs(-3)", options);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      assertEquals(
          List.of(new LuauNumber(3)),
          assertInstanceOf(ExecutionResult.Completed.class, chunk.execute()).values());
    }
  }

  @Test
  void rejectsNulInOptionStrings() {
    assertThrows(
        IllegalArgumentException.class, () -> CompileOptions.builder().vectorLib("a\0b").build());
    assertThrows(
        IllegalArgumentException.class,
        () -> CompileOptions.builder().mutableGlobals(List.of("a\0b")).build());
    assertThrows(
        NullPointerException.class, () -> CompileOptions.builder().mutableGlobals(null).build());
  }
}
