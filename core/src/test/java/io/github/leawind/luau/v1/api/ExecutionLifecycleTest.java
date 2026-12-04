package io.github.leawind.luau.v1.api;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau.v1.api.host.HostCallContext;
import io.github.leawind.luau.v1.api.runtime.ExecutionBudget;
import io.github.leawind.luau.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau.v1.api.value.LuauNumber;
import io.github.leawind.luau.v1.api.value.LuauString;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExecutionLifecycleTest {

  @Test
  void rootChunkMayReturnNoValues() {
    var compilation = LuauRuntime.compile("lifecycle/none", "local value = 1\nvalue += 1");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertEquals(
          List.of(),
          assertInstanceOf(ExecutionResult.Completed.class, instance.initialize()).values());
      assertFalse(instance.isFaulted());
      assertEquals(
          "Script instance has no export table",
          assertThrows(IllegalStateException.class, () -> instance.invokeExport("run", List.of()))
              .getMessage());
      assertEquals(
          List.of(),
          assertInstanceOf(ExecutionResult.Completed.class, instance.execute()).values());
    }
  }

  @Test
  void rootChunkMayReturnSeveralValues() {
    var compilation = LuauRuntime.compile("lifecycle/several", "return 1, \"two\"");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertEquals(
          List.of(new LuauNumber(1), new LuauString("two")),
          assertInstanceOf(ExecutionResult.Completed.class, instance.initialize()).values());
      assertFalse(instance.isFaulted());
      // Nothing was adopted: the first value is not a table.
      assertThrows(IllegalStateException.class, () -> instance.invokeExport("run", List.of()));
    }
  }

  @Test
  void aNonTableFirstValueIsReportedAsData() {
    var compilation = LuauRuntime.compile("lifecycle/scalar", "return 42");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertEquals(
          List.of(new LuauNumber(42)),
          assertInstanceOf(ExecutionResult.Completed.class, instance.initialize()).values());
      assertFalse(instance.isFaulted());
    }
  }

  @Test
  void initializeAdoptsTheFirstReturnedTableWithoutFreezingIt() {
    var compilation =
        LuauRuntime.compile(
            "lifecycle/module",
            """
            local module = {count = 0}

            function module.bump(): number
                module.count += 1
                return module.count
            end

            return module
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      // The adopted table is retained instead of being returned as data.
      assertEquals(
          List.of(),
          assertInstanceOf(ExecutionResult.Completed.class, instance.initialize()).values());
      // The script may keep writing to the module table it returned.
      assertEquals(
          List.of(new LuauNumber(1)), completed(instance.invokeExport("bump", List.of())).values());
      assertEquals(
          List.of(new LuauNumber(2)), completed(instance.invokeExport("bump", List.of())).values());
    }
  }

  @Test
  void bindExportsAdoptsAnotherReturnedValue() {
    var compilation =
        LuauRuntime.compile(
            "lifecycle/bind",
            """
            local module = {}

            function module.ping(): number
                return 1
            end

            return module, 7
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertEquals(
          List.of(new LuauNumber(7)),
          assertInstanceOf(ExecutionResult.Completed.class, instance.initialize()).values());

      instance.bindExports(0);
      assertEquals(
          List.of(new LuauNumber(1)), completed(instance.invokeExport("ping", List.of())).values());

      assertEquals(
          "The value at index 1 is not a table",
          assertThrows(IllegalArgumentException.class, () -> instance.bindExports(1)).getMessage());
      assertEquals(
          "Root execution returned no value at index 2",
          assertThrows(IllegalArgumentException.class, () -> instance.bindExports(2)).getMessage());
    }
  }

  @Test
  void bindExportsAdoptsATableAFreshExecutionReturned() {
    var compilation = LuauRuntime.compile("lifecycle/bind-after-execute", "return {value = 1}");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.execute());
      instance.bindExports(0);
      // The bound table is consulted even though its member is not callable.
      var notAFunction =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class, instance.invokeExport("value", List.of()));
      assertTrue(notAFunction.message().contains("not a function"), notAFunction::message);
      assertFalse(instance.isFaulted());
    }
  }

  @Test
  void bindExportsRequiresARootExecution() {
    var compilation = LuauRuntime.compile("lifecycle/no-run", "return {}");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertEquals(
          "The instance has not completed a root execution since it was created or reset",
          assertThrows(IllegalStateException.class, () -> instance.bindExports(0)).getMessage());
    }
  }

  @Test
  void aMissingExportIsAHostErrorThatLeavesTheInstanceUsable() {
    var compilation =
        LuauRuntime.compile(
            "lifecycle/missing",
            """
            local module = {}

            function module.ok(): number
                return 1
            end

            return module
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      var missing =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class, instance.invokeExport("missing", List.of()));
      assertTrue(missing.message().contains("Export is missing"), missing::message);
      assertFalse(instance.isFaulted());
      // The export table and the VM survived the host mistake.
      assertEquals(
          List.of(new LuauNumber(1)), completed(instance.invokeExport("ok", List.of())).values());
    }
  }

  @Test
  void aFailedExportLeavesTheOtherExportsReachable() {
    var compilation =
        LuauRuntime.compile(
            "lifecycle/failing-export",
            """
            local module = {}

            function module.fail(): number
                error("boom")
            end

            function module.ok(): number
                return 1
            end

            return module
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertInstanceOf(
          ExecutionResult.RuntimeFailed.class, instance.invokeExport("fail", List.of()));
      assertFalse(instance.isFaulted());
      assertEquals(
          List.of(new LuauNumber(1)), completed(instance.invokeExport("ok", List.of())).values());
    }
  }

  @Test
  void aReachedLimitKeepsTheInstanceUsable() {
    var compilation =
        LuauRuntime.compile(
            "lifecycle/limit",
            """
            local module = {}

            function module.spin(): number
                while true do
                end
            end

            function module.ok(): number
                return 1
            end

            return module
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              instance.invokeExport(
                  "spin",
                  List.of(),
                  HostCallContext.empty(),
                  new ExecutionBudget(Duration.ofSeconds(5), 10)));
      assertEquals(ExecutionResult.LimitExceeded.Kind.INTERRUPT_CHECKS, exceeded.kind());
      assertFalse(instance.isFaulted());
      assertEquals(
          List.of(new LuauNumber(1)), completed(instance.invokeExport("ok", List.of())).values());
    }
  }

  @Test
  void executeIsNotRefusedAfterAnExportTableIsBound() {
    var compilation =
        LuauRuntime.compile(
            "lifecycle/rerun",
            """
            local module = {}

            function module.ping(): number
                return 1
            end

            return module
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      // Re-running the root chunk is allowed; it does not disturb the bound export table.
      assertDoesNotThrow(() -> instance.execute());
      assertFalse(instance.isFaulted());
      assertEquals(
          List.of(new LuauNumber(1)), completed(instance.invokeExport("ping", List.of())).values());
    }
  }

  @Test
  void initializeCanRunTheRootChunkAgain() {
    var compilation =
        LuauRuntime.compile(
            "lifecycle/reinitialize",
            """
            --!nocheck
            runs = (runs or 0) + 1
            return {
                runs = function(): number
                    return runs
                end,
            }
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(
          List.of(new LuauNumber(1)), completed(instance.invokeExport("runs", List.of())).values());
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(
          List.of(new LuauNumber(2)), completed(instance.invokeExport("runs", List.of())).values());
    }
  }

  private static ExecutionResult.Completed completed(ExecutionResult result) {
    return assertInstanceOf(ExecutionResult.Completed.class, result);
  }
}
