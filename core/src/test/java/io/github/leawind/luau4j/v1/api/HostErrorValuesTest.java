package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.host.HostCallContext;
import io.github.leawind.luau4j.v1.api.host.HostCallException;
import io.github.leawind.luau4j.v1.api.host.HostFunction;
import io.github.leawind.luau4j.v1.api.host.HostModule;
import io.github.leawind.luau4j.v1.api.runtime.ErrorValue;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionBudget;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau4j.v1.api.value.LuauBoolean;
import io.github.leawind.luau4j.v1.api.value.LuauFunction;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import io.github.leawind.luau4j.v1.api.value.LuauTable;
import io.github.leawind.luau4j.v1.api.value.LuauTableRef;
import io.github.leawind.luau4j.v1.api.value.LuauValue;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** A host function reports a failure as a Luau value, so the script catches exactly that value. */
class HostErrorValuesTest {
  private static final String ERROR_NAME = "test/errors@1";
  private static final String DECLARATION =
      """
      return (nil :: any) :: {
          failTable: () -> any,
          failString: () -> any,
          failFunction: () -> any,
          failMetatable: () -> any,
          failMessage: () -> any,
          echo: (any) -> any,
      }
      """;

  @Test
  void hostErrorValueReachesTheScriptAsTheErrorObject() {
    try (CompiledChunk chunk = compile(new ArrayList<>());
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      List<LuauValue> caught = completed(instance.invokeExport("caughtTable", List.of())).values();
      assertEquals(new LuauBoolean(false), caught.get(0));
      LuauTable error = assertInstanceOf(LuauTable.class, caught.get(1));
      assertEquals(new LuauNumber(400), error.field("code").orElseThrow());
      assertEquals(new LuauString("bad request"), error.field("message").orElseThrow());
    }
  }

  @Test
  void hostErrorValueArrivesWithoutALocationPrefix() {
    try (CompiledChunk chunk = compile(new ArrayList<>());
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      // The value is raised between two script frames, exactly where a message would get a
      // location prefix, so the exact comparison proves the value arrives as it was raised.
      assertEquals(
          List.of(new LuauBoolean(false), new LuauString("host rejected the call")),
          completed(instance.invokeExport("caughtString", List.of())).values());
    }
  }

  @Test
  void hostFailureWithoutAnErrorValueKeepsItsMessage() {
    try (CompiledChunk chunk = compile(new ArrayList<>());
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      List<LuauValue> caught =
          completed(instance.invokeExport("caughtMessage", List.of())).values();
      assertEquals(new LuauBoolean(false), caught.get(0));
      String message = assertInstanceOf(LuauString.class, caught.get(1)).value();
      // A message is reported the way it always was: the VM prefixes it with the script location.
      assertTrue(message.startsWith("[string \"main\"]:"), message);
      assertTrue(message.endsWith("host refused"), message);
    }
  }

  @Test
  void hostErrorValueKeepsItsFunctionMember() {
    try (CompiledChunk chunk = compile(new ArrayList<>());
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      List<LuauValue> caught =
          completed(instance.invokeExport("caughtFunction", List.of())).values();
      assertEquals(new LuauBoolean(false), caught.get(0));
      // lua_error raises any value, so the table reaches the script with its callable member.
      var raised = assertInstanceOf(LuauTable.class, caught.get(1));
      assertInstanceOf(LuauFunction.class, raised.field("callback").orElseThrow());
    }
  }

  @Test
  void hostErrorValueKeepsItsMetatable() {
    try (CompiledChunk chunk = compile(new ArrayList<>());
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      List<LuauValue> caught =
          completed(instance.invokeExport("caughtMetatable", List.of())).values();
      assertEquals(new LuauBoolean(false), caught.get(0));
      // The table is a reference value once it carries a metatable, so it comes back as its handle.
      var raised = assertInstanceOf(LuauTableRef.class, caught.get(1));
      assertEquals(new LuauNumber(1), raised.get(new LuauString("value")));
    }
  }

  @Test
  void hostErrorValueTravelsBackAsData() {
    List<LuauValue> received = new ArrayList<>();
    try (CompiledChunk chunk = compile(received);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauBoolean(false)),
          completed(instance.invokeExport("roundTrip", List.of())).values());
      assertEquals(List.of(errorTable()), received);
    }
  }

  @Test
  void uncaughtHostErrorValueStillFailsTheInvocation() {
    try (CompiledChunk chunk = compile(new ArrayList<>());
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      var failed =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class, instance.invokeExport("unguarded", List.of()));
      assertEquals(
          Optional.of(new ErrorValue.Data(errorTable())),
          failed.errorValue(),
          "the value a host function raised must reach the host unchanged");
    }
  }

  @Test
  void hostErrorValueCannotSwallowTheHostCallLimit() {
    try (CompiledChunk chunk = compile(new ArrayList<>());
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              instance.invokeExport(
                  "caughtInLoop",
                  List.of(),
                  HostCallContext.empty(),
                  new ExecutionBudget(Duration.ofSeconds(5), 10_000_000, 3, 4096)));
      assertEquals(ExecutionResult.LimitExceeded.Kind.HOST_CALLS, exceeded.kind());
    }
  }

  @Test
  void hostErrorValueCannotSwallowTheMemoryLimit() {
    try (CompiledChunk chunk = compile(new ArrayList<>());
        ScriptInstance instance = chunk.createInstance(new InstanceConfig(16L * 1024 * 1024))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              instance.invokeExport(
                  "allocateWhileCaught",
                  List.of(),
                  HostCallContext.empty(),
                  new ExecutionBudget(Duration.ofSeconds(20), 100_000_000, 100_000, 1024 * 1024)));
      assertEquals(ExecutionResult.LimitExceeded.Kind.MEMORY, exceeded.kind(), exceeded::toString);
    }
  }

  @Test
  void hostErrorValueIsChargedAgainstTheHostOutputBudget() {
    try (CompiledChunk chunk = compile(new ArrayList<>());
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      // Data a host raises into the script is output, so it cannot outgrow the budget by throwing.
      var exceeded =
          assertInstanceOf(
              ExecutionResult.LimitExceeded.class,
              instance.invokeExport(
                  "caughtTable",
                  List.of(),
                  HostCallContext.empty(),
                  new ExecutionBudget(Duration.ofSeconds(5), 1_000_000, 100, 16)));
      assertEquals(ExecutionResult.LimitExceeded.Kind.HOST_OUTPUT, exceeded.kind());
    }
  }

  @Test
  void hostCallExceptionCarriesItsErrorValue() {
    HostCallException messageOnly = new HostCallException("only a message");
    assertEquals("only a message", messageOnly.getMessage());
    assertTrue(messageOnly.errorValue().isEmpty());

    HostCallException withValue = HostCallException.withValue("description", errorTable());
    assertEquals("description", withValue.getMessage());
    assertEquals(errorTable(), withValue.errorValue().orElseThrow());

    Throwable cause = new IllegalStateException("cause");
    assertSame(cause, HostCallException.withValue("description", errorTable(), cause).getCause());

    assertThrows(
        NullPointerException.class, () -> HostCallException.withValue("description", null));
  }

  private static CompiledChunk compile(List<LuauValue> received) {
    var compilation =
        LuauRuntime.compile("main", Map.of("main", program()), List.of(hostModule(received)));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    return compilation.chunk().orElseThrow();
  }

  private static HostModule hostModule(List<LuauValue> received) {
    return new HostModule(
        ERROR_NAME,
        DECLARATION,
        () ->
            LuauTable.of(
                Map.of(
                    "failTable",
                    (HostFunction)
                        (context, arguments) -> {
                          throw HostCallException.withValue("table payload", errorTable());
                        },
                    "failString",
                    (HostFunction)
                        (context, arguments) -> {
                          throw HostCallException.withValue(
                              "string payload", new LuauString("host rejected the call"));
                        },
                    "failFunction",
                    (HostFunction)
                        (context, arguments) -> {
                          throw HostCallException.withValue(
                              "function payload",
                              LuauTable.of("callback", (HostFunction) (c, a) -> List.of()));
                        },
                    "failMetatable",
                    (HostFunction)
                        (context, arguments) -> {
                          throw HostCallException.withValue(
                              "metatable payload",
                              LuauTable.builder()
                                  .field("value", new LuauNumber(1))
                                  .metatable(LuauTable.of())
                                  .build());
                        },
                    "failMessage",
                    (HostFunction)
                        (context, arguments) -> {
                          throw new HostCallException("host refused");
                        },
                    "echo",
                    (HostFunction)
                        (context, arguments) -> {
                          received.add(arguments.get(0));
                          return List.of();
                        })));
  }

  private static LuauTable errorTable() {
    return LuauTable.of(
        Map.of("code", new LuauNumber(400), "message", new LuauString("bad request")));
  }

  private static String program() {
    return """
    local host = require("test/errors@1")
    return {
        caughtTable = function(): (boolean, any)
            return pcall(function()
                return host.failTable()
            end)
        end,
        caughtString = function(): (boolean, any)
            return pcall(function()
                return host.failString()
            end)
        end,
        caughtMessage = function(): (boolean, any)
            return pcall(function()
                return host.failMessage()
            end)
        end,
        caughtFunction = function(): (boolean, any)
            return pcall(function()
                return host.failFunction()
            end)
        end,
        caughtMetatable = function(): (boolean, any)
            return pcall(function()
                return host.failMetatable()
            end)
        end,
        unguarded = function(): any
            return host.failTable()
        end,
        roundTrip = function(): boolean
            local ok, value = pcall(host.failTable)
            host.echo(value)
            return ok
        end,
        caughtInLoop = function(): boolean
            local ok = pcall(function()
                while true do
                    pcall(host.failTable)
                end
            end)
            return ok
        end,
        allocateWhileCaught = function(): boolean
            local kept: { string } = {}
            local ok = pcall(function()
                local index = 0
                while true do
                    index = index + 1
                    pcall(host.failTable)
                    kept[index] = string.rep(string.format("%08d", index), 512)
                end
            end)
            return ok
        end,
    }
    """;
  }

  private static ExecutionResult.Completed completed(ExecutionResult result) {
    return assertInstanceOf(ExecutionResult.Completed.class, result);
  }
}
