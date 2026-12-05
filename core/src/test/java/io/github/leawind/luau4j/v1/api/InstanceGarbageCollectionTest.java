package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.runtime.GcOperation;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class InstanceGarbageCollectionTest {
  private static final String ALLOCATION_SOURCE =
      """
      local total = 0
      for i = 1, 20000 do
          local entry = { i }
          total += entry[1]
      end
      return total
      """;

  private static CompiledChunk compileAllocation() {
    var compilation = LuauRuntime.compile("gc/allocation", ALLOCATION_SOURCE);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    return compilation.chunk().orElseThrow();
  }

  private static long heapBytes(ScriptInstance instance) {
    return ((long) instance.gc(GcOperation.COUNT)) * 1024 + instance.gc(GcOperation.COUNTB);
  }

  @Test
  void reportsTheHeapSize() {
    try (CompiledChunk chunk = LuauRuntime.compile("gc/heap", "return 1").chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      int kilobytes = instance.gc(GcOperation.COUNT);
      int remainder = instance.gc(GcOperation.COUNTB);

      assertTrue(kilobytes > 0, () -> "GCCOUNT returned " + kilobytes);
      assertTrue(remainder >= 0 && remainder < 1024, () -> "GCCOUNTB returned " + remainder);
      assertTrue(heapBytes(instance) > 0);
      assertEquals(1, instance.gc(GcOperation.ISRUNNING));
      assertEquals(1, instance.gc(GcOperation.ISPAUSED));
    }
  }

  @Test
  void stoppingCollectionLetsTheHeapGrowAndRestartingCollectsIt() {
    try (CompiledChunk chunk = compileAllocation();
        ScriptInstance instance = chunk.createInstance()) {
      long before = heapBytes(instance);
      assertEquals(1, instance.gc(GcOperation.ISRUNNING));

      assertEquals(0, instance.gc(GcOperation.STOP));
      assertEquals(0, instance.gc(GcOperation.ISRUNNING));

      assertEquals(
          List.of(new LuauNumber(200010000)),
          assertInstanceOf(ExecutionResult.Completed.class, instance.execute()).values());
      long stopped = heapBytes(instance);
      assertTrue(stopped > before, () -> "heap grew from " + before + " to " + stopped);

      assertEquals(0, instance.gc(GcOperation.RESTART));
      assertEquals(1, instance.gc(GcOperation.ISRUNNING));
      assertEquals(0, instance.gc(GcOperation.COLLECT));

      long collected = heapBytes(instance);
      assertTrue(collected < stopped, () -> "heap stayed at " + collected + " after collecting");
    }
  }

  @Test
  void tuningReturnsThePreviousValue() {
    try (CompiledChunk chunk = LuauRuntime.compile("gc/tuning", "return 1").chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertEquals(200, instance.gc(GcOperation.SETGOAL, 300));
      assertEquals(300, instance.gc(GcOperation.SETGOAL, 200));
      assertEquals(200, instance.gc(GcOperation.SETSTEPMUL, 250));
      assertEquals(250, instance.gc(GcOperation.SETSTEPMUL, 200));
      assertEquals(1, instance.gc(GcOperation.SETSTEPSIZE, 16));
      assertEquals(16, instance.gc(GcOperation.SETSTEPSIZE, 1));

      int stepped = instance.gc(GcOperation.STEP, 100);
      assertTrue(stepped == 0 || stepped == 1, () -> "GCSTEP returned " + stepped);
    }
  }

  @Test
  void rejectsInvalidArguments() {
    var compilation = LuauRuntime.compile("gc/arguments", "return 1");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      ScriptInstance instance = chunk.createInstance();
      assertThrows(NullPointerException.class, () -> instance.gc(null));
      assertThrows(NullPointerException.class, () -> instance.gc(null, 0));

      instance.close();
      assertThrows(IllegalStateException.class, () -> instance.gc(GcOperation.COUNT));
    }
  }

  @Test
  void requiresTheOwnerThread() throws InterruptedException {
    try (CompiledChunk chunk = LuauRuntime.compile("gc/thread", "return 1").chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread otherThread =
          new Thread(() -> {
            try {
              instance.gc(GcOperation.COUNT);
            } catch (Throwable throwable) {
              failure.set(throwable);
            }
          });
      otherThread.start();
      otherThread.join();

      assertInstanceOf(IllegalStateException.class, failure.get());
    }
  }
}
