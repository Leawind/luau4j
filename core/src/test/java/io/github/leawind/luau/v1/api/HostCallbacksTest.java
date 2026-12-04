package io.github.leawind.luau.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau.v1.api.host.HostCallException;
import io.github.leawind.luau.v1.api.host.HostFunction;
import io.github.leawind.luau.v1.api.host.HostModule;
import io.github.leawind.luau.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau.v1.api.runtime.HostCallbacks;
import io.github.leawind.luau.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau.v1.api.value.LuauBoolean;
import io.github.leawind.luau.v1.api.value.LuauNumber;
import io.github.leawind.luau.v1.api.value.LuauTable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
      var result = instance.execute();
      var failed = assertInstanceOf(ExecutionResult.RuntimeFailed.class, result);
      assertEquals("Luau execution was interrupted by the host callbacks", failed.message());
      assertFalse(instance.isFaulted());
      // The interrupted thread is reset, so the same chunk runs again and is interrupted again.
      assertInstanceOf(ExecutionResult.RuntimeFailed.class, instance.execute());
      assertEquals(4, safepoints.get());
    }
  }

  @Test
  void creatingACoroutineReportsTheNewThread() {
    AtomicInteger created = new AtomicInteger();
    AtomicInteger destroyed = new AtomicInteger();
    AtomicLong reportedId = new AtomicLong();
    HostCallbacks callbacks =
        new HostCallbacks() {
          @Override
          public void userthread(boolean isCreated, long threadId) {
            if (isCreated) {
              created.incrementAndGet();
              reportedId.set(threadId);
            } else {
              destroyed.incrementAndGet();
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
      }
      assertTrue(destroyed.get() > 0, "closing the VM reported no destroyed thread");
    }
  }

  @Test
  void protectedErrorHookSeesTheErrorPcallCaught() {
    AtomicInteger protectedErrors = new AtomicInteger();
    HostCallbacks callbacks =
        new HostCallbacks() {
          @Override
          public void debugProtectedError() {
            protectedErrors.incrementAndGet();
          }
        };
    HostModule host =
        new HostModule(
            "test/host@1",
            "1",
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
      assertEquals(1, beforeResumes.get());
      assertEquals(1, afterResumes.get());

      assertEquals(
          List.of(new LuauNumber(1)), completed(instance.invokeExport("ping", List.of())).values());
      assertEquals(2, beforeResumes.get());
      assertEquals(2, afterResumes.get());
    }
  }

  @Test
  void atomHookIsCalledWithoutChangingTheScript() {
    List<String> atoms = new ArrayList<>();
    HostCallbacks callbacks =
        new HostCallbacks() {
          @Override
          public int atomId(String value) {
            atoms.add(value);
            return 42;
          }
        };

    // Luau assigns atoms lazily; a method call is one of the places where the VM asks for them.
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
      assertTrue(atoms.contains("bump"), () -> "missing atom string among " + atoms);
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
          public void userthread(boolean created, long threadId) {
            throw new IllegalStateException("userthread failed");
          }

          @Override
          public int atomId(String value) {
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
          public void debugProtectedError() {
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
      assertEquals(
          List.of(new LuauNumber(7)), completed(instance.invokeExport("ping", List.of())).values());
    }
  }

  private static ScriptInstance createInstance(CompiledChunk chunk, HostCallbacks callbacks) {
    return chunk.createInstance(
        InstanceConfig.builder().maxMemoryBytes(MEMORY).hostCallbacks(callbacks).build());
  }

  private static ExecutionResult.Completed completed(ExecutionResult result) {
    return assertInstanceOf(ExecutionResult.Completed.class, result);
  }
}
