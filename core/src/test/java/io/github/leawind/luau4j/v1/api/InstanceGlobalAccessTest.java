package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.host.HostFunction;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau4j.v1.api.value.LuauNil;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * A host reads and writes the globals of a live instance, the way lua_getglobal/lua_setglobal do.
 */
class InstanceGlobalAccessTest {
  @Test
  void writesAGlobalTheScriptReads() {
    try (ScriptInstance instance = instance("return { read = function() return shared end }")) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      instance.setGlobal("shared", new LuauNumber(41));

      assertEquals(
          List.of(new LuauNumber(41)),
          completed(instance.invokeExport("read", List.of())).values());
    }
  }

  @Test
  void readsAGlobalTheScriptWrote() {
    try (ScriptInstance instance = instance("output = 5\nreturn {}")) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());

      assertEquals(new LuauNumber(5), instance.getGlobal("output"));
    }
  }

  @Test
  void readsAnAbsentGlobalAsNil() {
    try (ScriptInstance instance = instance("return {}")) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());

      assertEquals(LuauNil.INSTANCE, instance.getGlobal("absent"));
    }
  }

  @Test
  void aGlobalOutlivesAFailedInvocation() {
    try (ScriptInstance instance =
        instance(
            "return { bang = function() error('bang') end, read = function() return kept end }")) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      instance.setGlobal("kept", new LuauString("still here"));

      assertInstanceOf(
          ExecutionResult.RuntimeFailed.class, instance.invokeExport("bang", List.of()));

      assertEquals(
          List.of(new LuauString("still here")),
          completed(instance.invokeExport("read", List.of())).values());
      assertEquals(new LuauString("still here"), instance.getGlobal("kept"));
    }
  }

  @Test
  void writesAHostFunctionAsAGlobal() {
    AtomicInteger calls = new AtomicInteger();
    HostFunction notify =
        (context, arguments) -> {
          calls.incrementAndGet();
          return List.of(new LuauNumber(1));
        };
    try (ScriptInstance instance = instance("return { poke = function() return notify() end }")) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      instance.setGlobal("notify", notify);
      assertEquals(
          List.of(new LuauNumber(1)), completed(instance.invokeExport("poke", List.of())).values());
      assertEquals(1, calls.get());
    }
  }

  @Test
  void resetDropsTheGlobalsTheHostWrote() {
    try (ScriptInstance instance = instance("return {}")) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.setGlobal("hostValue", new LuauNumber(1));
      assertEquals(new LuauNumber(1), instance.getGlobal("hostValue"));

      instance.reset();

      assertEquals(LuauNil.INSTANCE, instance.getGlobal("hostValue"));
    }
  }

  @Test
  void refusesToTouchGlobalsWhileAnInvocationIsSuspended() {
    try (ScriptInstance instance =
        instance("return { run = function() return coroutine.yield(1) end }")) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertInstanceOf(ExecutionResult.Yielded.class, instance.invokeExport("run", List.of()));

      assertThrows(
          IllegalStateException.class, () -> instance.setGlobal("value", new LuauNumber(1)));
      assertThrows(IllegalStateException.class, () -> instance.getGlobal("value"));

      assertInstanceOf(ExecutionResult.Completed.class, instance.resumeYielded(List.of()));
    }
  }

  @Test
  void rejectsANameWithNul() {
    try (ScriptInstance instance = instance("return {}")) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());

      assertThrows(
          IllegalArgumentException.class, () -> instance.setGlobal("a\0b", new LuauNumber(1)));
      assertThrows(IllegalArgumentException.class, () -> instance.getGlobal("a\0b"));
    }
  }

  private static ScriptInstance instance(String program) {
    var compilation = LuauRuntime.compile("main", program);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    CompiledChunk chunk = compilation.chunk().orElseThrow();
    ScriptInstance instance = chunk.createInstance(new InstanceConfig(16L * 1024 * 1024));
    chunk.close();
    return instance;
  }

  private static ExecutionResult.Completed completed(ExecutionResult result) {
    return assertInstanceOf(ExecutionResult.Completed.class, result);
  }
}
