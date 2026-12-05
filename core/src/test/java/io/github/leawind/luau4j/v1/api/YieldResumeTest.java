package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.debug.Breakpoint;
import io.github.leawind.luau4j.v1.api.host.HostCallContext;
import io.github.leawind.luau4j.v1.api.host.HostFunction;
import io.github.leawind.luau4j.v1.api.host.HostModule;
import io.github.leawind.luau4j.v1.api.runtime.ErrorValue;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionBudget;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.value.LuauFunction;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import io.github.leawind.luau4j.v1.api.value.LuauTable;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class YieldResumeTest {
  private static final String HOST_NAME = "yield/host@1";
  private static final String HOST_DECLARATION =
      """
      return (nil :: any) :: {
          tick: () -> (),
          name: () -> string,
      }
      """;

  @Test
  void statelessExecutionReportsAYieldAndDiscardsTheVm() {
    var compilation = LuauRuntime.compile("yield/stateless", "return coroutine.yield(3)");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      assertEquals(
          List.of(new LuauNumber(3)),
          assertInstanceOf(ExecutionResult.Yielded.class, chunk.execute()).values());
      assertEquals(
          List.of(new LuauNumber(3)),
          assertInstanceOf(ExecutionResult.Yielded.class, chunk.execute()).values());
    }
  }

  @Test
  void resumesYieldedExecutionWithSuppliedValues() {
    var compilation =
        LuauRuntime.compile(
            "yield/single",
            """
            local value: number = coroutine.yield(7, "seven")
            return value + 1
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      var yielded = assertInstanceOf(ExecutionResult.Yielded.class, instance.execute());
      assertEquals(List.of(new LuauNumber(7), new LuauString("seven")), yielded.values());

      var completed =
          assertInstanceOf(
              ExecutionResult.Completed.class, instance.resumeYielded(List.of(new LuauNumber(41))));
      assertEquals(List.of(new LuauNumber(42)), completed.values());
      assertTrue(
          completed.metrics().runtime().compareTo(yielded.metrics().runtime()) >= 0,
          "the resumed segment adds to the accumulated runtime");
      assertFalse(instance.isFaulted());
    }
  }

  @Test
  void resumesYieldedExecutionWithAnError() {
    var compilation =
        LuauRuntime.compile(
            "yield/error",
            """
            local resumed: number = coroutine.yield(1) :: number
            return resumed
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertThrows(NullPointerException.class, () -> instance.resumeYieldedError(null));
      assertEquals(
          "Script instance is not suspended by a yield",
          assertThrows(
                  IllegalStateException.class,
                  () -> instance.resumeYieldedError(new LuauString("boom")))
              .getMessage());

      assertEquals(
          List.of(new LuauNumber(1)),
          assertInstanceOf(ExecutionResult.Yielded.class, instance.execute()).values());
      var failed =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class,
              instance.resumeYieldedError(new LuauString("boom")));
      assertEquals(
          new LuauString("boom"),
          assertInstanceOf(ErrorValue.Data.class, failed.errorValue().orElseThrow()).value());
      assertTrue(failed.message().contains("boom"), failed::message);
      // The failed resume reset the thread, so the chunk is runnable again.
      assertFalse(instance.isFaulted());
      assertInstanceOf(ExecutionResult.Yielded.class, instance.execute());
    }
  }

  @Test
  void anErrorResumeIsCaughtByThePcallProtectingTheYield() {
    var compilation =
        LuauRuntime.compile(
            "yield/error-pcall",
            """
            local ok, value = pcall(function()
                coroutine.yield(1)
            end)
            if ok then
                return "completed"
            end
            return value
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertEquals(
          List.of(new LuauNumber(1)),
          assertInstanceOf(ExecutionResult.Yielded.class, instance.execute()).values());
      assertEquals(
          List.of(new LuauString("caught")),
          assertInstanceOf(
                  ExecutionResult.Completed.class,
                  instance.resumeYieldedError(new LuauString("caught")))
              .values());
      assertEquals(
          "Script instance is not suspended by a yield",
          assertThrows(
                  IllegalStateException.class,
                  () -> instance.resumeYieldedError(new LuauString("again")))
              .getMessage());
      assertFalse(instance.isFaulted());
    }
  }

  @Test
  void resumesRepeatedYields() {
    var compilation =
        LuauRuntime.compile(
            "yield/repeated",
            """
            local total = 0
            for index = 1, 3 do
                total += (coroutine.yield(index) :: number)
            end
            return total
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertEquals(
          List.of(new LuauNumber(1)),
          assertInstanceOf(ExecutionResult.Yielded.class, instance.execute()).values());
      assertEquals(
          List.of(new LuauNumber(2)),
          assertInstanceOf(
                  ExecutionResult.Yielded.class,
                  instance.resumeYielded(List.of(new LuauNumber(10))))
              .values());
      assertEquals(
          List.of(new LuauNumber(3)),
          assertInstanceOf(
                  ExecutionResult.Yielded.class,
                  instance.resumeYielded(List.of(new LuauNumber(20))))
              .values());
      assertEquals(
          List.of(new LuauNumber(60)),
          assertInstanceOf(
                  ExecutionResult.Completed.class,
                  instance.resumeYielded(List.of(new LuauNumber(30))))
              .values());
    }
  }

  @Test
  void yieldedFunctionValuesCrossAsHandles() {
    var compilation =
        LuauRuntime.compile(
            "yield/function-value",
            """
            coroutine.yield(function(): number
                return 1
            end)
            return 0
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      var yielded = assertInstanceOf(ExecutionResult.Yielded.class, instance.execute());
      LuauFunction handle = assertInstanceOf(LuauFunction.class, yielded.values().get(0));

      assertEquals(
          List.of(new LuauNumber(0)),
          assertInstanceOf(ExecutionResult.Completed.class, instance.resumeYielded(List.of()))
              .values());
      assertEquals(
          List.of(new LuauNumber(1)),
          assertInstanceOf(ExecutionResult.Completed.class, instance.call(handle, List.of()))
              .values());
    }
  }

  @Test
  void rejectsOtherCallsWhileAnInvocationIsYielded() {
    var compilation =
        LuauRuntime.compile("yield/busy", "local value: number = coroutine.yield()\nreturn value");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertEquals(
          "Script instance is not suspended by a yield",
          assertThrows(IllegalStateException.class, () -> instance.resumeYielded(List.of()))
              .getMessage());
      assertInstanceOf(ExecutionResult.Yielded.class, instance.execute());
      String suspendedMessage =
          "Script instance is suspended by a yield; resume the suspended invocation to continue";
      assertEquals(
          suspendedMessage,
          assertThrows(IllegalStateException.class, instance::execute).getMessage());
      assertEquals(
          suspendedMessage,
          assertThrows(IllegalStateException.class, instance::initialize).getMessage());
      assertEquals(
          suspendedMessage,
          assertThrows(IllegalStateException.class, () -> instance.invokeExport("run", List.of()))
              .getMessage());
      assertFalse(instance.debugger().isPaused());
      assertTrue(instance.debugger().pauseInfo().isEmpty());
      assertEquals(
          "Script instance is not paused",
          assertThrows(IllegalStateException.class, () -> instance.debugger().resume())
              .getMessage());

      assertEquals(
          List.of(new LuauNumber(5)),
          assertInstanceOf(
                  ExecutionResult.Completed.class,
                  instance.resumeYielded(List.of(new LuauNumber(5))))
              .values());
      assertInstanceOf(ExecutionResult.Yielded.class, instance.execute());
    }
  }

  @Test
  void closesAnInstanceSuspendedByYield() {
    var compilation =
        LuauRuntime.compile("yield/close", "local value: number = coroutine.yield()\nreturn value");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      ScriptInstance instance = chunk.createInstance();
      assertInstanceOf(ExecutionResult.Yielded.class, instance.execute());
      instance.close();
      assertEquals(
          "Script instance is closed",
          assertThrows(IllegalStateException.class, instance::execute).getMessage());
      assertEquals(
          "Script instance is closed",
          assertThrows(IllegalStateException.class, () -> instance.resumeYielded(List.of()))
              .getMessage());
    }
  }

  @Test
  void resetDiscardsSuspendedYield() {
    var compilation =
        LuauRuntime.compile("yield/reset", "local value: number = coroutine.yield()\nreturn value");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Yielded.class, instance.execute());
      instance.reset();
      assertFalse(instance.isFaulted());
      assertInstanceOf(ExecutionResult.Yielded.class, instance.execute());
    }
  }

  @Test
  void requiredModulesStillCannotYield() {
    var compilation =
        LuauRuntime.compile(
            "yield/require",
            Map.of(
                "yield/require",
                """
                local value = require("yield/module")
                return value
                """,
                "yield/module",
                """
                coroutine.yield()
                return 1
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      var failed = assertInstanceOf(ExecutionResult.RuntimeFailed.class, instance.execute());
      assertTrue(failed.message().contains("Required module cannot yield"), failed.message());
      assertFalse(instance.isFaulted());
      assertInstanceOf(ExecutionResult.RuntimeFailed.class, instance.execute());
    }
  }

  @Test
  void suspensionDoesNotConsumeTheRuntimeBudget() throws InterruptedException {
    var compilation =
        LuauRuntime.compile(
            "yield/budget",
            """
            local total = 0
            for index = 1, 200000 do
                total += index
            end
            coroutine.yield(total)
            for index = 1, 200000 do
                total += index
            end
            local supplied: number = coroutine.yield(total) :: number
            return total + supplied
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      var budget = new ExecutionBudget(Duration.ofSeconds(5), 20_000_000);
      long firstStart = System.nanoTime();
      var first =
          assertInstanceOf(
              ExecutionResult.Yielded.class, instance.execute(HostCallContext.empty(), budget));
      long firstEnd = System.nanoTime();
      assertEquals(List.of(new LuauNumber(20000100000L)), first.values());

      Thread.sleep(300);

      long secondStart = System.nanoTime();
      var second =
          assertInstanceOf(
              ExecutionResult.Yielded.class, instance.resumeYielded(List.of(new LuauNumber(1))));
      long secondEnd = System.nanoTime();
      assertEquals(List.of(new LuauNumber(40000200000L)), second.values());

      var completed =
          assertInstanceOf(
              ExecutionResult.Completed.class, instance.resumeYielded(List.of(new LuauNumber(2))));
      assertEquals(List.of(new LuauNumber(40000200002L)), completed.values());
      Duration callWallTime = Duration.ofNanos((firstEnd - firstStart) + (secondEnd - secondStart));
      assertTrue(
          second.metrics().runtime().compareTo(callWallTime.plusMillis(50)) < 0,
          () ->
              "suspended time must not count as runtime: "
                  + second.metrics()
                  + " against the "
                  + callWallTime
                  + " the calls took");
      assertTrue(
          second.metrics().runtime().compareTo(first.metrics().runtime()) >= 0,
          "runtime accumulates across yield and resume");
      assertTrue(
          completed.metrics().interruptChecks() >= second.metrics().interruptChecks(),
          "interrupt checks accumulate across yield and resume");
    }
  }

  @Test
  void metricsAccumulateAcrossSegmentsWithoutDoubleCounting() {
    var compilation =
        LuauRuntime.compile(
            "yield/scope",
            Map.of(
                "yield/scope",
                """
                local host = require("yield/host@1")
                host.tick()
                coroutine.yield()
                host.tick()
                local value: number = coroutine.yield() :: number
                return value
                """),
            List.of(hostModule()));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      var budget = new ExecutionBudget(Duration.ofSeconds(1), 1_000_000, 10, 1024);
      var first =
          assertInstanceOf(
              ExecutionResult.Yielded.class, instance.execute(HostCallContext.empty(), budget));
      assertEquals(1, first.metrics().hostCalls());

      var second =
          assertInstanceOf(ExecutionResult.Yielded.class, instance.resumeYielded(List.of()));
      assertEquals(2, second.metrics().hostCalls());

      var completed =
          assertInstanceOf(
              ExecutionResult.Completed.class, instance.resumeYielded(List.of(new LuauNumber(9))));
      assertEquals(List.of(new LuauNumber(9)), completed.values());
      assertEquals(2, completed.metrics().hostCalls(), "a segment must not be counted twice");
      assertTrue(completed.metrics().runtime().compareTo(first.metrics().runtime()) >= 0);
    }
  }

  @Test
  void resumesYieldedInitializationAndKeepsExports() {
    var compilation =
        LuauRuntime.compile(
            "yield/initialize",
            """
            local supplied: string = coroutine.yield("ready") :: string
            return {
                value = function(): string
                    return supplied
                end,
            }
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertEquals(
          List.of(new LuauString("ready")),
          assertInstanceOf(ExecutionResult.Yielded.class, instance.initialize()).values());
      assertFalse(instance.hasExports());
      // The resumed initialization hands the export table back, and the host adopts it afterwards.
      assertInstanceOf(
          ExecutionResult.Completed.class, instance.resumeYielded(List.of(new LuauString("ok"))));
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauString("ok")),
          assertInstanceOf(
                  ExecutionResult.Completed.class, instance.invokeExport("value", List.of()))
              .values());
    }
  }

  @Test
  void resumesYieldedExportInvocation() {
    var compilation =
        LuauRuntime.compile(
            "yield/export",
            """
            return {
                run = function(value: number): number
                    local resumed: number = coroutine.yield(value) :: number
                    return resumed + 1
                end,
            }
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(
          List.of(new LuauNumber(5)),
          assertInstanceOf(
                  ExecutionResult.Yielded.class,
                  instance.invokeExport("run", List.of(new LuauNumber(5))))
              .values());
      assertEquals(
          List.of(new LuauNumber(11)),
          assertInstanceOf(
                  ExecutionResult.Completed.class,
                  instance.resumeYielded(List.of(new LuauNumber(10))))
              .values());
    }
  }

  @Test
  void retainsTheInvocationHostContextAcrossYield() {
    var compilation =
        LuauRuntime.compile(
            "yield/context",
            Map.of(
                "yield/context",
                """
                local host = require("yield/host@1")
                coroutine.yield()
                return host.name()
                """),
            List.of(hostModule()));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      HostCallContext context =
          HostCallContext.builder().put(Device.class, new Device("router-7")).build();
      assertInstanceOf(ExecutionResult.Yielded.class, instance.execute(context));
      assertEquals(
          List.of(new LuauString("router-7")),
          assertInstanceOf(ExecutionResult.Completed.class, instance.resumeYielded(List.of()))
              .values());
    }
  }

  @Test
  void yieldsAfterADebuggerResume() {
    var compilation =
        LuauRuntime.compile(
            "yield/after-pause",
            """
            local value = 40
            local supplied: number = coroutine.yield(value) :: number
            return supplied + 2
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      Breakpoint breakpoint = instance.debugger().setBreakpoint("yield/after-pause", 2);
      assertEquals(2, breakpoint.resolvedLine());
      assertInstanceOf(ExecutionResult.Paused.class, instance.execute());
      assertEquals(
          "Script instance is paused; use its debugger to resume or terminate",
          assertThrows(IllegalStateException.class, () -> instance.resumeYielded(List.of()))
              .getMessage());
      assertEquals(
          List.of(new LuauNumber(40)),
          assertInstanceOf(ExecutionResult.Yielded.class, instance.debugger().resume()).values());
      assertTrue(instance.debugger().pauseInfo().isEmpty());
      assertEquals(
          List.of(new LuauNumber(42)),
          assertInstanceOf(
                  ExecutionResult.Completed.class,
                  instance.resumeYielded(List.of(new LuauNumber(40))))
              .values());
    }
  }

  private static HostModule hostModule() {
    return new HostModule(
        HOST_NAME,
        HOST_DECLARATION,
        () ->
            LuauTable.builder()
                .field("tick", (HostFunction) (context, arguments) -> List.of())
                .field(
                    "name",
                    (HostFunction)
                        (context, arguments) ->
                            List.of(new LuauString(context.require(Device.class).name())))
                .build());
  }

  private record Device(String name) {}
}
