package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.host.HostFunction;
import io.github.leawind.luau4j.v1.api.runtime.ErrorValue;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionBudget;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.runtime.GcOperation;
import io.github.leawind.luau4j.v1.api.runtime.HostCallbacks;
import io.github.leawind.luau4j.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * The results a reached limit produces, and the metrics an invocation reports.
 *
 * <p>A limit the runtime raised as a Luau error carries the value Luau raised, location included; a
 * limit the runtime had to break the resume for carries none.
 */
class ExecutionLimitsTest {
  private static final long MEMORY = 64L * 1024 * 1024;

  @Test
  void hostCallLimitCarriesTheValueLuauRaised() {
    try (ScriptInstance instance = instanceWithHostFunction()) {
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              instance.invokeExport(
                  "run",
                  List.of(),
                  new ExecutionBudget(Duration.ofSeconds(5), Long.MAX_VALUE, 2, 1024 * 1024)));
      assertEquals(ExecutionResult.LimitExceeded.Kind.HOST_CALLS, exceeded.kind());
      assertTrue(exceeded.message().contains("host-call budget"), exceeded::message);
      // luaL_error prefixes the script location, so the message is what Luau reported rather than
      // a message this runtime synthesized.
      assertTrue(exceeded.message().startsWith("[string"), exceeded::message);
      var data = assertInstanceOf(ErrorValue.Data.class, exceeded.errorValue().orElseThrow());
      assertEquals(new LuauString(exceeded.message()), data.value());
    }
  }

  @Test
  void hostOutputLimitCarriesTheValueLuauRaised() {
    try (ScriptInstance instance = instanceWithHostFunction()) {
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              instance.invokeExport(
                  "speak",
                  List.of(),
                  new ExecutionBudget(Duration.ofSeconds(5), Long.MAX_VALUE, 10_000, 2)));
      assertEquals(ExecutionResult.LimitExceeded.Kind.HOST_OUTPUT, exceeded.kind());
      assertTrue(exceeded.message().contains("host-output budget"), exceeded::message);
      var data = assertInstanceOf(ErrorValue.Data.class, exceeded.errorValue().orElseThrow());
      assertEquals(new LuauString(exceeded.message()), data.value());
    }
  }

  @Test
  void memoryLimitCarriesTheUpstreamShortageMessage() {
    var compilation =
        LuauRuntime.compile(
            "memory-limit",
            """
            local values = {}
            while true do
                table.insert(values, buffer.create(4096))
            end
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              chunk.execute(new ExecutionBudget(Duration.ofSeconds(10), Long.MAX_VALUE)));
      assertEquals(ExecutionResult.LimitExceeded.Kind.MEMORY, exceeded.kind());
      // LUA_ERRMEM leaves the fixed upstream string on the thread, so that text and that value are
      // what the host receives.
      assertEquals("not enough memory", exceeded.message());
      var data = assertInstanceOf(ErrorValue.Data.class, exceeded.errorValue().orElseThrow());
      assertEquals(new LuauString("not enough memory"), data.value());
    }
  }

  @Test
  void breakBasedLimitsReportNoValueBecauseLuauRaisedNone() {
    var compilation = LuauRuntime.compile("runtime-limit", "while true do end");
    assertTrue(compilation.successful());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              chunk.execute(new ExecutionBudget(Duration.ofNanos(1), Long.MAX_VALUE)));
      assertEquals(ExecutionResult.LimitExceeded.Kind.RUNTIME, exceeded.kind());
      assertTrue(exceeded.errorValue().isEmpty(), () -> exceeded.errorValue().toString());
      assertEquals("Luau execution exceeded its maximum runtime", exceeded.message());
    }

    var interruptCompilation = LuauRuntime.compile("interrupt-limit", "while true do end");
    assertTrue(interruptCompilation.successful());
    try (CompiledChunk chunk = interruptCompilation.chunk().orElseThrow()) {
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              chunk.execute(new ExecutionBudget(Duration.ofSeconds(5), 1_000)));
      assertEquals(ExecutionResult.LimitExceeded.Kind.INTERRUPT_CHECKS, exceeded.kind());
      assertTrue(exceeded.errorValue().isEmpty(), () -> exceeded.errorValue().toString());
      assertEquals(1_001, exceeded.metrics().interruptChecks());
    }
  }

  @Test
  void countsEverySafepointTheVmReached() {
    AtomicInteger safepoints = new AtomicInteger();
    HostCallbacks callbacks =
        new HostCallbacks() {
          @Override
          public boolean interrupt(int gcState) {
            safepoints.incrementAndGet();
            return false;
          }
        };
    var compilation =
        LuauRuntime.compile(
            "main",
            """
            local values = {}
            for i = 1, 2000 do
                values[i] = buffer.create(64)
            end
            return #values
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                InstanceConfig.builder().maxMemoryBytes(MEMORY).hostCallbacks(callbacks).build())) {
      var completed = assertInstanceOf(ExecutionResult.Completed.class, instance.execute());
      assertEquals(
          safepoints.get(),
          completed.metrics().interruptChecks(),
          "the metric must count the safepoints the interrupt callback observed");
    }
  }

  @Test
  void reportsMemoryPeakPerInvocation() {
    var compilation =
        LuauRuntime.compile(
            "main",
            """
            if not allocated then
                allocated = true
                local block = buffer.create(8 * 1024 * 1024)
                return buffer.len(block)
            end
            return 1
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance(new InstanceConfig(MEMORY))) {
      var first = assertInstanceOf(ExecutionResult.Completed.class, instance.execute());
      long firstPeak = first.metrics().peakMemoryBytes();
      assertTrue(firstPeak >= 8L * 1024 * 1024, () -> "first peak was " + firstPeak);

      // The block is garbage now; collecting it drops the level the next invocation starts at.
      instance.gc(GcOperation.COLLECT);

      var second = assertInstanceOf(ExecutionResult.Completed.class, instance.execute());
      assertTrue(
          second.metrics().peakMemoryBytes() >= second.metrics().currentMemoryBytes(),
          "peak must cover the level the invocation settled at");
      assertTrue(
          second.metrics().peakMemoryBytes() < firstPeak,
          () -> "the peak of the second invocation was " + second.metrics().peakMemoryBytes());
    }
  }

  private static ScriptInstance instanceWithHostFunction() {
    var compilation =
        LuauRuntime.compile(
            "host-call-limit",
            """
            return {run = function()
                while true do host.noop() end
            end, speak = function()
                host.speak(string.rep("x", 16))
            end}
            """);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    CompiledChunk chunk = compilation.chunk().orElseThrow();
    ScriptInstance instance =
        chunk.createInstance(
            InstanceConfig.builder()
                .maxMemoryBytes(MEMORY)
                .global(
                    "host",
                    io.github.leawind.luau4j.v1.api.value.LuauTable.of(
                        Map.of(
                            "noop",
                            (HostFunction) (context, arguments) -> List.of(),
                            "speak",
                            (HostFunction)
                                (context, arguments) -> {
                                  context.recordOutputBytes(16);
                                  return List.of(new LuauNumber(0));
                                })))
                .build());
    chunk.close();
    assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
    instance.bindExports(0);
    assertFalse(instance.isFaulted());
    return instance;
  }
}
