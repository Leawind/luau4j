package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.host.HostFunction;
import io.github.leawind.luau4j.v1.api.host.HostModule;
import io.github.leawind.luau4j.v1.api.host.HostModuleFactory;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.value.LuauFunction;
import io.github.leawind.luau4j.v1.api.value.LuauMember;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauTable;
import io.github.leawind.luau4j.v1.api.value.LuauValue;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** A function is a value: it crosses the boundary and is callable from either side. */
class FunctionValuesTest {
  private static final String HOST_NAME = "test/functions@1";
  private static final String HOST_DECLARATION =
      """
      return (nil :: any) :: {
          capture: (any) -> number,
          echo: (any) -> any,
          apply: (any, any) -> any,
          make: () -> any,
      }
      """;

  @Test
  void aScriptFunctionCrossesToTheHostAndIsCalledLater() {
    AtomicReference<LuauValue> captured = new AtomicReference<>();

    try (CompiledChunk chunk = compile(exports(captured), captureProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);
      completed(instance.invokeExport("capture", List.of()));

      LuauFunction callback = assertInstanceOf(LuauFunction.class, captured.get());
      assertTrue(callback.isValid());
      assertSame(instance, callback.instance());
      assertEquals(
          List.of(new LuauNumber(6)),
          completed(instance.call(callback, List.of(new LuauNumber(1)))).values());
      assertEquals(
          List.of(new LuauNumber(16)),
          completed(instance.call(callback, List.of(new LuauNumber(11)))).values(),
          "the same handle keeps naming the same closure");
    }
  }

  @Test
  void aHostFunctionReturnsAScriptFunction() {
    try (CompiledChunk chunk = compile(exports(new AtomicReference<>()), roundTripProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);
      assertEquals(
          List.of(new LuauNumber(5)),
          completed(instance.invokeExport("throughHost", List.of())).values());
    }
  }

  @Test
  void aHostFunctionReturnsAHostFunction() {
    try (CompiledChunk chunk = compile(exports(new AtomicReference<>()), makeProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);
      assertEquals(
          List.of(new LuauNumber(9)),
          completed(instance.invokeExport("throughHost", List.of())).values());
    }
  }

  @Test
  void anExportedCallableTableIsCalledByValue() {
    try (CompiledChunk chunk = compile(exports(new AtomicReference<>()), callableProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);

      // The export is a table with a __call metatable, not a function.
      assertEquals(
          List.of(new LuauNumber(8)),
          completed(instance.invokeExport("callable", List.of(new LuauNumber(4)))).values());
    }
  }

  @Test
  void aDataTableWithACallMetatableIsCallableFromTheHost() {
    HostFunction doubled =
        (context, arguments) ->
            List.of(new LuauNumber(((LuauNumber) arguments.get(1)).value() * 2));
    LuauTable callable = LuauTable.builder().metatable(LuauTable.of("__call", doubled)).build();

    try (CompiledChunk chunk = compile(exports(new AtomicReference<>()), "return {}");
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      assertEquals(
          List.of(new LuauNumber(8)),
          completed(instance.call(callable, List.of(new LuauNumber(4)))).values());
    }
  }

  @Test
  void theHostCallsAHostFunctionByValue() {
    HostFunction doubled =
        (context, arguments) ->
            List.of(new LuauNumber(((LuauNumber) arguments.get(0)).value() * 2));

    try (CompiledChunk chunk = compile(exports(new AtomicReference<>()), "return {}");
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      assertEquals(
          List.of(new LuauNumber(12)),
          completed(instance.call(doubled, List.of(new LuauNumber(6)))).values());
    }
  }

  @Test
  void aHostFunctionCallsAScriptFunctionThroughItsHandle() {
    try (CompiledChunk chunk = compile(exports(new AtomicReference<>()), applyProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);
      assertEquals(
          List.of(new LuauNumber(42)),
          completed(instance.invokeExport("apply", List.of())).values());
    }
  }

  @Test
  void aResetInvalidatesEveryHandleOfTheOldVm() {
    AtomicReference<LuauValue> captured = new AtomicReference<>();

    try (CompiledChunk chunk = compile(exports(captured), captureProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);
      completed(instance.invokeExport("capture", List.of()));
      LuauFunction callback = assertInstanceOf(LuauFunction.class, captured.get());

      instance.reset();

      assertFalse(callback.isValid());
      assertThrows(IllegalStateException.class, () -> instance.call(callback, List.of()));
    }
  }

  @Test
  void closingAnInstanceInvalidatesEveryHandleOfItsVm() {
    AtomicReference<LuauValue> captured = new AtomicReference<>();
    ScriptInstance instance = null;
    try (CompiledChunk chunk = compile(exports(captured), captureProgram())) {
      instance = chunk.createInstance();
      completed(instance.initialize());
      instance.bindExports(0);
      completed(instance.invokeExport("capture", List.of()));
      LuauFunction callback = assertInstanceOf(LuauFunction.class, captured.get());

      instance.close();

      assertFalse(callback.isValid());
      ScriptInstance closed = instance;
      assertThrows(IllegalStateException.class, () -> closed.call(callback, List.of()));
    } finally {
      if (instance != null) {
        instance.close();
      }
    }
  }

  @Test
  void aClosedHandleReportsItselfUnusable() {
    AtomicReference<LuauValue> captured = new AtomicReference<>();

    try (CompiledChunk chunk = compile(exports(captured), captureProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);
      completed(instance.invokeExport("capture", List.of()));
      LuauFunction callback = assertInstanceOf(LuauFunction.class, captured.get());

      callback.close();

      assertFalse(callback.isValid());
      assertThrows(IllegalStateException.class, () -> instance.call(callback, List.of()));
      callback.close();
    }
  }

  @Test
  void aHandleCannotReachAnotherInstance() {
    AtomicReference<LuauValue> captured = new AtomicReference<>();

    try (CompiledChunk chunk = compile(exports(captured), captureProgram());
        ScriptInstance first = chunk.createInstance();
        ScriptInstance second = chunk.createInstance()) {
      completed(first.initialize());
      first.bindExports(0);
      completed(second.initialize());
      second.bindExports(0);
      completed(first.invokeExport("capture", List.of()));
      LuauFunction callback = assertInstanceOf(LuauFunction.class, captured.get());

      assertThrows(
          IllegalStateException.class,
          () -> second.call(callback, List.of()),
          "a handle names a value of one VM only");
    }
  }

  private static HostModuleFactory exports(AtomicReference<LuauValue> captured) {
    HostFunction capture =
        (context, arguments) -> {
          captured.set(arguments.get(0));
          return List.of(new LuauNumber(0));
        };
    HostFunction echo = (context, arguments) -> List.<LuauMember>of(arguments.get(0));
    HostFunction apply =
        (context, arguments) -> {
          LuauFunction callback = (LuauFunction) arguments.get(0);
          try {
            return List.<LuauMember>copyOf(callback.invoke(List.of(arguments.get(1))));
          } catch (Exception exception) {
            throw new AssertionError("The callback failed", exception);
          }
        };
    HostFunction make =
        (context, arguments) -> {
          HostFunction returned = (inner, innerArguments) -> List.of(new LuauNumber(9));
          return List.<LuauMember>of(returned);
        };

    return () ->
        LuauTable.builder()
            .field("capture", capture)
            .field("echo", echo)
            .field("apply", apply)
            .field("make", make)
            .build();
  }

  private static CompiledChunk compile(HostModuleFactory factory, String program) {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of("main", program),
            List.of(new HostModule(HOST_NAME, HOST_DECLARATION, factory)));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    return compilation.chunk().orElseThrow();
  }

  private static String captureProgram() {
    return """
    local host = require("test/functions@1")
    local saved = function(value: number): number
        return value + 5
    end
    return {
        capture = function(): number
            return host.capture(saved)
        end,
    }
    """;
  }

  private static String roundTripProgram() {
    return """
    local host = require("test/functions@1")
    local stored = function(): number
        return 5
    end
    return {
        throughHost = function(): number
            local returned = host.echo(stored)
            return returned()
        end,
    }
    """;
  }

  private static String makeProgram() {
    return """
    local host = require("test/functions@1")
    return {
        throughHost = function(): number
            local returned = host.make()
            return returned()
        end,
    }
    """;
  }

  private static String callableProgram() {
    return """
    local callable = setmetatable({}, {
        __call = function(self: any, value: number): number
            return value * 2
        end,
    })
    return { callable = callable }
    """;
  }

  private static String applyProgram() {
    return """
    local host = require("test/functions@1")
    return {
        apply = function(): number
            return host.apply(function(value: number): number
                return value + 1
            end, 41)
        end,
    }
    """;
  }

  private static ExecutionResult.Completed completed(ExecutionResult result) {
    return assertInstanceOf(ExecutionResult.Completed.class, result);
  }
}
