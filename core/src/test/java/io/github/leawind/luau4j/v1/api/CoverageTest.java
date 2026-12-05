package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.compile.CompileOptions;
import io.github.leawind.luau4j.v1.api.debug.FunctionCoverage;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.value.LuauFunction;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CoverageTest {
  private static final String MODULE = "coverage/branches";

  /**
   * The chunk returns the outer function, so one handle reaches both it and the function nested in
   * it; the earlier run leaves a hit count on each.
   */
  private static final String PROGRAM =
      """
      local function makeClassifier(): (number) -> string
          local function classify(value: number): string
              if value > 0 then
                  return "positive"
              else
                  return "non-positive"
              end
          end
          return classify
      end

      local positive = makeClassifier()
      positive(1)
      return makeClassifier
      """;

  private static final CompileOptions COVERED = CompileOptions.builder().coverageLevel(2).build();

  @Test
  void reportsHitsPerFunctionAndNestingDepth() {
    var compilation = LuauRuntime.compile(MODULE, PROGRAM, COVERED);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      var outer =
          assertInstanceOf(
              LuauFunction.class,
              assertInstanceOf(ExecutionResult.Completed.class, instance.execute())
                  .values()
                  .get(0));

      List<FunctionCoverage> coverage = instance.coverage(outer);
      assertEquals(2, coverage.size(), coverage::toString);

      FunctionCoverage root = coverage.get(0);
      assertEquals("makeClassifier", root.name());
      assertEquals(0, root.depth(), root::toString);
      assertEquals(
          -1, hitsAt(root, 0), "a line without a coverage instruction keeps upstream's -1");
      assertTrue(hitsAt(root, 9) > 0, "the run that built the classifier ran its last line");

      FunctionCoverage classify = coverage.get(1);
      assertEquals("classify", classify.name());
      assertEquals(1, classify.depth(), classify::toString);
      assertTrue(hitsAt(classify, 3) > 0, classify::toString);
      assertTrue(hitsAt(classify, 4) > 0, classify::toString);
      assertEquals(0, hitsAt(classify, 6), "the branch that never ran must report no hits");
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
      var completed = assertInstanceOf(ExecutionResult.Completed.class, instance.execute());
      var outer = assertInstanceOf(LuauFunction.class, completed.values().get(0));

      assertEquals(9, instance.debugger().setBreakpoint(MODULE, 9).resolvedLine());
      assertInstanceOf(ExecutionResult.Paused.class, outer.call(List.of()));

      // Reading the snapshot while the invocation is paused reports what the earlier run recorded;
      // the line the breakpoint holds loses its coverage instruction, so the nested one is asked.
      List<FunctionCoverage> coverage = instance.coverage(outer);
      assertEquals(2, coverage.size(), coverage::toString);
      assertTrue(hitsAt(coverage.get(1), 4) > 0, coverage.get(1)::toString);

      // The pause still resumes, so reading the snapshot did not disturb it.
      assertInstanceOf(ExecutionResult.Completed.class, instance.debugger().resume());
    }
  }

  @Test
  void reportsTheUpstreamSentinelForLinesWithoutCoverageInstrumentation() {
    var compilation = LuauRuntime.compile(MODULE, PROGRAM);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      var completed = assertInstanceOf(ExecutionResult.Completed.class, instance.execute());
      var outer = assertInstanceOf(LuauFunction.class, completed.values().get(0));

      List<FunctionCoverage> coverage = instance.coverage(outer);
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
  void reportsCoverageOfAFunctionFromARequiredModule() {
    var compilation =
        LuauRuntime.compile(
            "coverage/main",
            Map.of(
                "coverage/main", "local lib = require(\"coverage/lib\")\nreturn lib.make",
                "coverage/lib",
                    "local function make(): number\n    return 7\nend\nreturn {make = make}"),
            COVERED);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      var completed = assertInstanceOf(ExecutionResult.Completed.class, instance.execute());
      var make = assertInstanceOf(LuauFunction.class, completed.values().get(0));

      List<FunctionCoverage> coverage = instance.coverage(make);
      assertEquals(1, coverage.size(), coverage::toString);
      assertEquals("make", coverage.get(0).name(), coverage.get(0)::toString);
      assertEquals(0, coverage.get(0).depth(), coverage.get(0)::toString);
      assertEquals(
          0, hitsAt(coverage.get(0), 2), "the module defined the function without running it");

      assertEquals(
          List.of(new LuauNumber(7)),
          assertInstanceOf(ExecutionResult.Completed.class, make.call(List.of())).values());
      assertTrue(
          hitsAt(instance.coverage(make).get(0), 2) > 0,
          "the call that ran the function shows up in the module's own line");
    }
  }

  @Test
  void rejectsCoverageFromAClosedInstance() {
    var compilation = LuauRuntime.compile(MODULE, PROGRAM, COVERED);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      ScriptInstance closed = chunk.createInstance();
      var completed = assertInstanceOf(ExecutionResult.Completed.class, closed.execute());
      var outer = assertInstanceOf(LuauFunction.class, completed.values().get(0));

      assertThrows(NullPointerException.class, () -> closed.coverage((LuauFunction) null));
      closed.close();
      assertEquals(
          "Script instance is closed",
          assertThrows(IllegalStateException.class, () -> closed.coverage(outer)).getMessage());
    }
  }

  @Test
  void reportsCoverageAfterAFailedInvocation() {
    var failing =
        LuauRuntime.compile(
            "coverage/failing",
            """
            local function work(): number
                error("boom")
            end

            return work
            """,
            COVERED);
    assertTrue(failing.successful(), () -> failing.diagnostics().toString());

    try (CompiledChunk chunk = failing.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      var completed = assertInstanceOf(ExecutionResult.Completed.class, instance.execute());
      var work = assertInstanceOf(LuauFunction.class, completed.values().get(0));

      assertInstanceOf(ExecutionResult.RuntimeFailed.class, work.call(List.of()));
      assertFalse(instance.isFaulted());
      // The failed call still recorded coverage, and the instance answers after the failure.
      List<FunctionCoverage> coverage = instance.coverage(work);
      assertEquals(1, coverage.size(), coverage::toString);
      assertTrue(hitsAt(coverage.get(0), 2) > 0, coverage.get(0)::toString);
    }
  }

  private static int hitsAt(FunctionCoverage function, int line) {
    assertTrue(
        line >= 0 && line < function.lineHits().length,
        () -> "line " + line + " is outside " + function);
    return function.lineHits()[line];
  }
}
