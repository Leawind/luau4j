package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau4j.v1.api.runtime.StandardLibrary;
import io.github.leawind.luau4j.v1.api.value.LuauBoolean;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class InstanceLibrariesTest {
  private static final long MAX_MEMORY_BYTES = 64L * 1024 * 1024;

  private static InstanceConfig config(Set<StandardLibrary> libraries) {
    return InstanceConfig.builder().maxMemoryBytes(MAX_MEMORY_BYTES).libraries(libraries).build();
  }

  @Test
  void defaultConfigurationOpensEveryLibrary() {
    var compilation =
        LuauRuntime.compile(
            "libraries/default", "return type(string), type(os), type(debug), type(require)");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      assertEquals(
          List.of(
              new LuauString("table"),
              new LuauString("table"),
              new LuauString("table"),
              new LuauString("function")),
          assertInstanceOf(ExecutionResult.Completed.class, chunk.execute()).values());
    }
  }

  @Test
  void selectionClosesTheOtherLibraries() {
    var compilation =
        LuauRuntime.compile(
            "libraries/selection", "return type(string), type(os), type(debug), type(string)");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(config(Set.of(StandardLibrary.BASE, StandardLibrary.STRING)))) {
      assertEquals(
          List.of(
              new LuauString("table"),
              new LuauString("nil"),
              new LuauString("nil"),
              new LuauString("table")),
          assertInstanceOf(ExecutionResult.Completed.class, instance.execute()).values());
    }
  }

  @Test
  void aClosedLibraryIsAbsentAtRunTime() {
    var compilation = LuauRuntime.compile("libraries/table", "return table.concat({\"a\", \"b\"})");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      try (ScriptInstance instance = chunk.createInstance()) {
        assertEquals(
            List.of(new LuauString("ab")),
            assertInstanceOf(ExecutionResult.Completed.class, instance.execute()).values());
      }

      try (ScriptInstance instance = chunk.createInstance(config(Set.of(StandardLibrary.BASE)))) {
        assertInstanceOf(ExecutionResult.RuntimeFailed.class, instance.execute());
      }
    }
  }

  @Test
  void anEmptySelectionLeavesOnlyTheRuntimeGlobals() {
    var compilation =
        LuauRuntime.compile(
            "libraries/empty", "return string == nil, debug == nil, require ~= nil, 1 + 1");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance(config(Set.of()))) {
      assertEquals(
          List.of(
              new LuauBoolean(true),
              new LuauBoolean(true),
              new LuauBoolean(true),
              new LuauNumber(2)),
          assertInstanceOf(ExecutionResult.Completed.class, instance.execute()).values());
    }
  }

  @Test
  void openedLibrariesStayReadOnly() {
    var compilation =
        LuauRuntime.compile(
            "libraries/sandbox",
            """
            local library = string :: any
            library.missing = 1
            return 1
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(config(Set.of(StandardLibrary.BASE, StandardLibrary.STRING)))) {
      assertInstanceOf(ExecutionResult.RuntimeFailed.class, instance.execute());
    }
  }

  @Test
  void legacyConstructorsKeepEveryLibraryOpen() {
    assertEquals(StandardLibrary.ALL, InstanceConfig.DEFAULT.libraries());
    assertEquals(StandardLibrary.ALL, new InstanceConfig(MAX_MEMORY_BYTES).libraries());
    assertEquals(StandardLibrary.ALL, new InstanceConfig(MAX_MEMORY_BYTES, Map.of()).libraries());

    var compilation = LuauRuntime.compile("libraries/legacy", "return type(string)");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MAX_MEMORY_BYTES, Map.of()))) {
      assertEquals(
          List.of(new LuauString("table")),
          assertInstanceOf(ExecutionResult.Completed.class, instance.execute()).values());
    }
  }

  @Test
  void resetKeepsTheSelection() {
    var compilation = LuauRuntime.compile("libraries/reset", "return string == nil");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance(config(Set.of(StandardLibrary.BASE)))) {
      assertEquals(
          List.of(new LuauBoolean(true)),
          assertInstanceOf(ExecutionResult.Completed.class, instance.execute()).values());

      instance.reset();

      assertEquals(
          List.of(new LuauBoolean(true)),
          assertInstanceOf(ExecutionResult.Completed.class, instance.execute()).values());
    }
  }

  @Test
  void rejectsANullLibrarySet() {
    assertThrows(
        NullPointerException.class,
        () -> InstanceConfig.builder().maxMemoryBytes(MAX_MEMORY_BYTES).libraries(null).build());
  }

  @Test
  void everyConstantOwnsOneDistinctBit() {
    int bits = 0;
    for (StandardLibrary library : StandardLibrary.values()) {
      assertEquals(0, bits & library.bit(), () -> "duplicate bit for " + library);
      bits |= library.bit();
    }
    assertEquals(StandardLibrary.values().length, StandardLibrary.ALL.size());
    assertEquals(Set.of(StandardLibrary.values()), StandardLibrary.ALL);
  }
}
