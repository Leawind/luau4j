package io.github.leawind.luau.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau.v1.api.compile.CompileOptions;
import io.github.leawind.luau.v1.api.debug.FunctionCoverage;
import io.github.leawind.luau.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau.v1.api.value.LuauFunction;
import io.github.leawind.luau.v1.api.value.LuauNumber;
import io.github.leawind.luau.v1.api.value.LuauString;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CoverageTest {
  private static final String MODULE = "coverage/branches";
  private static final String PROGRAM =
      """
      local function classify(value: number): string
          if value > 0 then
              return "positive"
          else
              return "non-positive"
          end
      end

      local result = classify(1)
      return result
      """;
  private static final CompileOptions COVERED = CompileOptions.builder().coverageLevel(2).build();

  @Test
  void reportsHitsPerFunctionAndNestingDepth() {
    var compilation = LuauRuntime.compile(MODULE, PROGRAM, COVERED);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertEquals(
          List.of(new LuauString("positive")),
          assertInstanceOf(ExecutionResult.Completed.class, instance.execute()).values());

      List<FunctionCoverage> coverage = instance.coverage(MODULE);
      assertEquals(2, coverage.size(), coverage::toString);

      FunctionCoverage root = coverage.get(0);
      assertEquals(0, root.depth(), root::toString);
      assertEquals(
          -1, hitsAt(root, 0), "a line without a coverage instruction keeps upstream's -1");
      assertTrue(hitsAt(root, 9) > 0, root::toString);
      assertTrue(hitsAt(root, 10) > 0, root::toString);

      FunctionCoverage classify = coverage.get(1);
      assertEquals(1, classify.depth(), classify::toString);
      assertEquals("classify", classify.name());
      assertTrue(hitsAt(classify, 2) > 0, classify::toString);
      assertTrue(hitsAt(classify, 3) > 0, classify::toString);
      assertEquals(0, hitsAt(classify, 5), "the branch that never ran must report no hits");
    }
  }

  @Test
  void reportsCoverageOfAFunctionCreatedAtRunTime() {
    var compilation =
        LuauRuntime.compile(
            MODULE,
            """
            local function make(step: number): (number) -> number
                return function(value: number): number
                    if value > 0 then
                        return step
                    end
                    return 0
                end
            end

            return make(2)
            """,
            COVERED);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      var completed = assertInstanceOf(ExecutionResult.Completed.class, instance.execute());
      var factory = assertInstanceOf(LuauFunction.class, completed.values().get(0));

      // A closure the root returned has no module root of its own; the handle is the way to walk
      // it.
      var before = instance.coverage(factory);
      assertEquals(1, before.size(), before::toString);
      assertEquals(0, before.get(0).depth(), before.get(0)::toString);

      assertInstanceOf(ExecutionResult.Completed.class, factory.call(List.of(new LuauNumber(1))));

      var after = instance.coverage(factory);
      assertEquals(1, after.size(), after::toString);
      assertTrue(
          java.util.Arrays.stream(after.get(0).lineHits()).anyMatch(hits -> hits > 0),
          after.get(0)::toString);
    }
  }

  @Test
  void reportsCoverageWhileTheInvocationIsPaused() {
    var compilation = LuauRuntime.compile(MODULE, PROGRAM, COVERED);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertEquals(10, instance.debugger().setBreakpoint(MODULE, 10).resolvedLine());
      assertInstanceOf(ExecutionResult.Paused.class, instance.execute());

      List<FunctionCoverage> coverage = instance.coverage(MODULE);
      assertEquals(2, coverage.size(), coverage::toString);
      assertTrue(hitsAt(coverage.get(1), 3) > 0, coverage.get(1)::toString);
    }
  }

  @Test
  void reportsTheUpstreamSentinelForLinesWithoutCoverageInstrumentation() {
    var compilation = LuauRuntime.compile(MODULE, PROGRAM);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.execute());

      List<FunctionCoverage> coverage = instance.coverage(MODULE);
      assertEquals(2, coverage.size(), coverage::toString);
      for (FunctionCoverage function : coverage) {
        assertTrue(function.lineHits().length > 0, function::toString);
        // Nothing was instrumented, so every line carries the -1 the VM reports for a line without
        // a coverage instruction.
        for (int hits : function.lineHits()) {
          assertEquals(-1, hits, function::toString);
        }
      }
    }
  }

  @Test
  void reportsCoverageOnlyForModulesTheInstanceLoaded() {
    var compilation =
        LuauRuntime.compile(
            "coverage/main",
            Map.of(
                "coverage/main", "local lib = require(\"coverage/lib\")\nreturn lib.value",
                "coverage/lib", "return {value = 7}",
                "coverage/unused", "return {value = 8}"),
            COVERED);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertEquals(
          List.of(new LuauNumber(7)),
          assertInstanceOf(ExecutionResult.Completed.class, instance.execute()).values());

      List<FunctionCoverage> lib = instance.coverage("coverage/lib");
      assertEquals(1, lib.size(), lib::toString);
      assertEquals(0, lib.get(0).depth(), lib.get(0)::toString);
      assertTrue(hitsAt(lib.get(0), 1) > 0, lib.get(0)::toString);

      assertFalse(instance.coverage("coverage/main").isEmpty());
      assertTrue(instance.coverage("coverage/unused").isEmpty());
      assertTrue(instance.coverage("coverage/not-registered").isEmpty());
    }
  }

  @Test
  void rejectsCoverageFromAClosedInstance() {
    var compilation = LuauRuntime.compile(MODULE, PROGRAM, COVERED);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      ScriptInstance closed = chunk.createInstance();
      assertThrows(NullPointerException.class, () -> closed.coverage((String) null));
      closed.close();
      assertEquals(
          "Script instance is closed",
          assertThrows(IllegalStateException.class, () -> closed.coverage(MODULE)).getMessage());
    }
  }

  @Test
  void reportsCoverageAfterAFailedExecution() {
    var failing = LuauRuntime.compile("coverage/failing", "error('boom')", COVERED);
    assertTrue(failing.successful(), () -> failing.diagnostics().toString());

    try (CompiledChunk chunk = failing.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.RuntimeFailed.class, instance.execute());
      assertFalse(instance.isFaulted());
      // A failed run still recorded coverage, and the instance answers after the failure.
      assertFalse(instance.coverage("coverage/failing").isEmpty());
    }
  }

  private static int hitsAt(FunctionCoverage function, int line) {
    assertTrue(
        line >= 0 && line < function.lineHits().length,
        () -> "line " + line + " is outside " + function);
    return function.lineHits()[line];
  }
}
