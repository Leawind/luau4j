package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.debug.PauseInfo;
import io.github.leawind.luau4j.v1.api.host.HostCallException;
import io.github.leawind.luau4j.v1.api.host.HostFunction;
import io.github.leawind.luau4j.v1.api.host.HostModule;
import io.github.leawind.luau4j.v1.api.runtime.ErrorValue;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.runtime.GcOperation;
import io.github.leawind.luau4j.v1.api.runtime.HostCallbacks;
import io.github.leawind.luau4j.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau4j.v1.api.value.LuauBoolean;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import io.github.leawind.luau4j.v1.api.value.LuauTable;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class HostCallbacksTest {
  private static final long MEMORY = 64L * 1024 * 1024;

  @Test
  void interruptHookRunsAtSafepoints() {
    AtomicInteger safepoints = new AtomicInteger();
    HostCallbacks callbacks =
        new HostCallbacks() {
          @Override
          public boolean interrupt(int gcState) {
            if (gcState < 0) {
              safepoints.incrementAndGet();
            }
            return false;
          }
        };

    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local total = 0
                for i = 1, 5000 do
                    total += i
                end
                return total
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = createInstance(chunk, callbacks)) {
      var completed = completed(instance.execute());
      assertEquals(List.of(new LuauNumber(12_502_500)), completed.values());
      assertTrue(safepoints.get() > 0, "the VM never reached a safepoint");
    }
  }

  @Test
  void interruptHookCanInterruptExecution() {
    AtomicInteger safepoints = new AtomicInteger();
    HostCallbacks callbacks =
        new HostCallbacks() {
          @Override
          public boolean interrupt(int gcState) {
            return gcState < 0 && safepoints.incrementAndGet() >= 3;
          }
        };

    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                while true do
                end
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = createInstance(chunk, callbacks)) {
      // An interrupt is a break, which upstream reports as LUA_BREAK: the invocation is suspended
      // and stays resumable instead of failing.
      var paused = assertInstanceOf(ExecutionResult.Paused.class, instance.execute());
      assertEquals(PauseInfo.Reason.HOST_INTERRUPT, paused.pauseInfo().reason());
      assertFalse(instance.isFaulted());
      assertTrue(instance.debugger().isPaused());

      // Discarding the suspended invocation leaves the VM usable, so the same chunk runs again and
      // is interrupted again at the next safepoint the hook accepts.
      assertInstanceOf(ExecutionResult.Terminated.class, instance.debugger().terminate());
      assertFalse(instance.isFaulted());
      var pausedAgain = assertInstanceOf(ExecutionResult.Paused.class, instance.execute());
      assertEquals(PauseInfo.Reason.HOST_INTERRUPT, pausedAgain.pauseInfo().reason());
      instance.debugger().terminate();
      assertEquals(4, safepoints.get());
    }
  }

  @Test
  void interruptHookOnlyRunsWhileAnInvocationExecutes() {
    AtomicInteger hooks = new AtomicInteger();
    HostCallbacks callbacks =
        new HostCallbacks() {
          @Override
          public boolean interrupt(int gcState) {
            hooks.incrementAndGet();
            return false;
          }
        };

    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local total = 0
                for i = 1, 2000 do
                    total += i
                end
                return total
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = createInstance(chunk, callbacks)) {
      assertTrue(compilation.successful());
      assertEquals(List.of(new LuauNumber(2_001_000)), completed(instance.execute()).values());
      int duringExecution = hooks.get();
      assertTrue(duringExecution > 0, "the VM never reached a safepoint while executing");

      // A collection step outside an invocation is a VM safepoint too. The interrupt belongs to the
      // invocation that installed it, so it must be gone here instead of reporting the finished
      // segment again, and a budget that ran out must not break the next segment.
      for (int round = 0; round < 8; ++round) {
        instance.gc(GcOperation.STEP, 512);
      }
      assertEquals(duringExecution, hooks.get(), "the interrupt outlived its invocation");

      assertEquals(List.of(new LuauNumber(2_001_000)), completed(instance.execute()).values());
      assertTrue(hooks.get() > duringExecution, "the next invocation installed no interrupt");
    }
  }

  @Test
  void creatingACoroutineReportsTheNewThreadAndItsParent() {
    AtomicInteger created = new AtomicInteger();
    AtomicInteger destroyed = new AtomicInteger();
    AtomicLong reportedId = new AtomicLong();
    AtomicLong reportedParent = new AtomicLong();
    List<Long> destroyedIds = new ArrayList<>();
    HostCallbacks callbacks =
        new HostCallbacks() {
          @Override
          public void userthread(long parentThreadId, long threadId) {
            if (parentThreadId != 0) {
              created.incrementAndGet();
              reportedId.set(threadId);
              reportedParent.set(parentThreadId);
            } else {
              destroyed.incrementAndGet();
              destroyedIds.add(threadId);
            }
          }
        };

    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local co = coroutine.create(function(): number
                    return 1
                end)
                local ok, value = coroutine.resume(co)
                return value
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      try (ScriptInstance instance = createInstance(chunk, callbacks)) {
        // The VM thread the instance starts with reports itself as well, so the counter is cleared
        // before the script runs.
        created.set(0);
        assertEquals(List.of(new LuauNumber(1)), completed(instance.execute()).values());
        assertEquals(1, created.get(), "coroutine.create did not report exactly one new thread");
        assertNotEquals(0, reportedId.get(), "the reported thread identity is null");
        assertNotEquals(0, reportedParent.get(), "the creating thread was reported as no thread");
        assertNotEquals(
            reportedParent.get(),
            reportedId.get(),
            "the coroutine reports itself as its own parent");
      }
      assertTrue(destroyed.get() > 0, "closing the VM reported no destroyed thread");
      assertTrue(
          destroyedIds.contains(reportedId.get()),
          () -> "the destroyed coroutines " + destroyedIds + " miss " + reportedId.get());
    }
  }

  @Test
  void protectedErrorHookSeesTheErrorPcallCaught() {
    AtomicInteger protectedErrors = new AtomicInteger();
    AtomicLong errorThread = new AtomicLong();
    List<Optional<ErrorValue>> errors = new ArrayList<>();
    HostCallbacks callbacks =
        new HostCallbacks() {
          @Override
          public void debugProtectedError(long threadId, Optional<ErrorValue> error) {
            protectedErrors.incrementAndGet();
            errorThread.set(threadId);
            errors.add(error);
          }
        };
    HostModule host =
        new HostModule(
            "test/host@1",
            "return (nil :: any) :: { fail: () -> () }",
            () ->
                LuauTable.builder()
                    .field(
                        "fail",
                        (HostFunction)
                            (context, arguments) -> {
                              throw new HostCallException("safe failure");
                            })
                    .build());

    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local host = require("test/host@1")
                local ok = pcall(function()
                    host.fail()
                end)
                return ok
                """),
            List.of(host));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = createInstance(chunk, callbacks)) {
      assertEquals(List.of(new LuauBoolean(false)), completed(instance.execute()).values());
      assertEquals(1, protectedErrors.get());
      assertNotEquals(0, errorThread.get(), "the hook reported no thread");
      Optional<ErrorValue> error = errors.get(0);
      assertTrue(error.isPresent(), "the hook observed no error value");
      var data = assertInstanceOf(ErrorValue.Data.class, error.orElseThrow());
      var text = assertInstanceOf(LuauString.class, data.value());
      assertTrue(
          text.value().contains("safe failure"),
          () -> "the hook observed the error text " + text.value());
    }
  }

  @Test
  void resumeHooksWrapEachInvocation() {
    AtomicInteger beforeResumes = new AtomicInteger();
    AtomicInteger afterResumes = new AtomicInteger();
    HostCallbacks callbacks =
        new HostCallbacks() {
          @Override
          public void beforeResume() {
            beforeResumes.incrementAndGet();
          }

          @Override
          public void afterResume() {
            afterResumes.incrementAndGet();
          }
        };

    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    ping = function(): number
                        return 1
                    end,
                }
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = createInstance(chunk, callbacks)) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(1, beforeResumes.get());
      assertEquals(1, afterResumes.get());

      assertEquals(
          List.of(new LuauNumber(1)), completed(instance.invokeExport("ping", List.of())).values());
      assertEquals(2, beforeResumes.get());
      assertEquals(2, afterResumes.get());
    }
  }

  @Test
  void atomHookReceivesTheStringBytes() {
    List<byte[]> atoms = new ArrayList<>();
    HostCallbacks callbacks =
        new HostCallbacks() {
          @Override
          public int atomId(byte[] value) {
            atoms.add(value);
            return 42;
          }
        };

    // Luau assigns atoms lazily; a global lookup and a method call are both such places.
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local counter = {
                    bump = function(self): number
                        return 1
                    end,
                }
                return counter:bump()
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = createInstance(chunk, callbacks)) {
      assertEquals(List.of(new LuauNumber(1)), completed(instance.execute()).values());
      assertTrue(
          atoms.stream().anyMatch(atom -> "bump".equals(new String(atom, StandardCharsets.UTF_8))),
          () -> "missing atom bytes among " + describe(atoms));
      assertArrayEquals(
          "bump".getBytes(StandardCharsets.UTF_8),
          atoms.stream()
              .filter(atom -> "bump".equals(new String(atom, StandardCharsets.UTF_8)))
              .findFirst()
              .orElseThrow(),
          "the hook received text instead of the string bytes");
    }
  }

  @Test
  void allocationHooksReportHeapActivity() {
    AtomicInteger allocations = new AtomicInteger();
    AtomicInteger frees = new AtomicInteger();
    AtomicLong anyBlock = new AtomicLong();
    HostCallbacks callbacks =
        new HostCallbacks() {
          @Override
          public void allocated(
              long block, long oldSize, long newSize, int memCat, int tt, int tag) {
            allocations.incrementAndGet();
            anyBlock.set(block);
          }

          @Override
          public void freed(long block) {
            frees.incrementAndGet();
          }
        };

    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local values = {}
                for i = 1, 100 do
                    values[i] = "value" .. tostring(i)
                end
                return #values
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      try (ScriptInstance instance = createInstance(chunk, callbacks)) {
        assertEquals(List.of(new LuauNumber(100)), completed(instance.execute()).values());
      }
    }
    assertTrue(allocations.get() > 0, "no allocation was reported");
    assertTrue(frees.get() > 0, "closing the VM reported no freed block");
    assertNotEquals(0, anyBlock.get(), "an allocation was reported without a block address");
  }

  @Test
  void hooksThatThrowDoNotEscapeAndTheInstanceStaysUsable() {
    HostCallbacks callbacks =
        new HostCallbacks() {
          @Override
          public void userthread(long parentThreadId, long threadId) {
            throw new IllegalStateException("userthread failed");
          }

          @Override
          public int atomId(byte[] value) {
            throw new IllegalStateException("atomId failed");
          }

          @Override
          public void beforeResume() {
            throw new IllegalStateException("beforeResume failed");
          }

          @Override
          public void afterResume() {
            throw new IllegalStateException("afterResume failed");
          }

          @Override
          public void debugProtectedError(long threadId, Optional<ErrorValue> error) {
            throw new IllegalStateException("debugProtectedError failed");
          }
        };

    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    run = function(): boolean
                        local co = coroutine.create(function()
                        end)
                        coroutine.resume(co)
                        local ok = pcall(function()
                            error("boom")
                        end)
                        return ok
                    end,
                }
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = createInstance(chunk, callbacks)) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      for (int round = 0; round < 2; ++round) {
        assertEquals(
            List.of(new LuauBoolean(false)),
            completed(instance.invokeExport("run", List.of())).values());
      }
      assertFalse(instance.isFaulted());
    }
  }

  @Test
  void emptyCallbacksBehaveLikeNoCallbacks() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    ping = function(): number
                        return 7
                    end,
                }
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                InstanceConfig.builder()
                    .maxMemoryBytes(MEMORY)
                    .hostCallbacks(HostCallbacks.EMPTY)
                    .build())) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(
          List.of(new LuauNumber(7)), completed(instance.invokeExport("ping", List.of())).values());
    }
  }

  private static String describe(List<byte[]> atoms) {
    return atoms.stream()
        .map(atom -> new String(atom, StandardCharsets.UTF_8))
        .collect(java.util.stream.Collectors.joining(", "));
  }

  private static ScriptInstance createInstance(CompiledChunk chunk, HostCallbacks callbacks) {
    return chunk.createInstance(
        InstanceConfig.builder().maxMemoryBytes(MEMORY).hostCallbacks(callbacks).build());
  }

  private static ExecutionResult.Completed completed(ExecutionResult result) {
    return assertInstanceOf(ExecutionResult.Completed.class, result);
  }
}
