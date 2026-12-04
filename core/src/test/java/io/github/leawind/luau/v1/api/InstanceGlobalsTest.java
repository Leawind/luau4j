package io.github.leawind.luau.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau.v1.api.host.HostContract;
import io.github.leawind.luau.v1.api.host.HostFunction;
import io.github.leawind.luau.v1.api.host.HostModule;
import io.github.leawind.luau.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau.v1.api.value.LuauArray;
import io.github.leawind.luau.v1.api.value.LuauBoolean;
import io.github.leawind.luau.v1.api.value.LuauBuffer;
import io.github.leawind.luau.v1.api.value.LuauMember;
import io.github.leawind.luau.v1.api.value.LuauNil;
import io.github.leawind.luau.v1.api.value.LuauNumber;
import io.github.leawind.luau.v1.api.value.LuauString;
import io.github.leawind.luau.v1.api.value.LuauTable;
import io.github.leawind.luau.v1.api.value.LuauValue;
import io.github.leawind.luau.v1.api.value.LuauVector;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class InstanceGlobalsTest {
  private static final long MEMORY = 64L * 1024 * 1024;

  private static final String API_TYPE =
      """
      { greeting: string, count: number, enabled: boolean, inner: { x: number },
        list: {number}, empty: {number}, bytes: buffer }
      """;

  @Test
  void scriptsReadConfiguredGlobalsByTheirName() {
    LuauTable api =
        LuauTable.of(
            Map.of(
                "greeting",
                new LuauString("hello"),
                "count",
                new LuauNumber(3),
                "enabled",
                new LuauBoolean(true),
                "inner",
                LuauTable.of(Map.of("x", new LuauNumber(7))),
                "list",
                new LuauArray(List.of(new LuauNumber(1), new LuauNumber(2))),
                "empty",
                new LuauArray(List.of()),
                "bytes",
                new LuauBuffer(new byte[] {1, 2, 3})));
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    whole = function(): any
                        return api
                    end,
                    field = function(): number
                        return api.count
                    end,
                    nested = function(): number
                        return api.inner.x
                    end,
                }
                """),
            HostContract.of(Map.of("api", API_TYPE)));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api", api)))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(api, completed(instance.invokeExport("whole", List.of())));
      assertEquals(new LuauNumber(3), completed(instance.invokeExport("field", List.of())));
      assertEquals(new LuauNumber(7), completed(instance.invokeExport("nested", List.of())));
    }
  }

  @Test
  void readingAnUndeclaredGlobalIsACompileError() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of("main", "return { get = function(): any return oops end }"),
            HostContract.of(Map.of("api", API_TYPE)));
    assertFalse(compilation.successful());
    assertTrue(
        compilation.diagnostics().stream()
            .anyMatch(diagnostic -> diagnostic.message().contains("Unknown global 'oops'")),
        () -> compilation.diagnostics().toString());
  }

  @Test
  void declaredGlobalWithoutAValueReadsNil() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of("main", "return { get = function(): any return api end }"),
            HostContract.of(Map.of("api", API_TYPE)));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(LuauNil.INSTANCE, completed(instance.invokeExport("get", List.of())));
    }
  }

  @Test
  void configuringAGlobalTheContractDoesNotDeclareFails() {
    var compilation =
        LuauRuntime.compile(
            "main", Map.of("main", "return {}"), HostContract.of(Map.of("api", API_TYPE)));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      var config = new InstanceConfig(MEMORY, Map.of("other", new LuauNumber(1)));
      var failure =
          assertThrows(IllegalArgumentException.class, () -> chunk.createInstance(config));
      assertTrue(failure.getMessage().contains("other"), failure::getMessage);
    }
  }

  @Test
  void globalValuesAreReadOnlyForScripts() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    change = function(): boolean
                        _G.api.x = 1
                        return true
                    end,
                }
                """),
            HostContract.of(Map.of("api", "{ x: number }")));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                new InstanceConfig(
                    MEMORY, Map.of("api", LuauTable.of(Map.of("x", new LuauNumber(0))))))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      var failed =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class, instance.invokeExport("change", List.of()));
      assertTrue(failed.message().contains("readonly"), failed::message);
    }
  }

  @Test
  void assignmentsShadowAGlobalInsideTheirInstance() {
    // Writing a global is a type error in strict mode, so this runtime-only check opts out of
    // type checking and exercises the sandbox environment instead.
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                --!nocheck
                return {
                    shadow = function(): number
                        counter = 1
                        return counter
                    end,
                    shared = function(): any
                        return _G.counter
                    end,
                }
                """),
            HostContract.of(Map.of("counter", "number")));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                new InstanceConfig(MEMORY, Map.of("counter", new LuauNumber(9))))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(new LuauNumber(1), completed(instance.invokeExport("shadow", List.of())));
      assertEquals(new LuauNumber(9), completed(instance.invokeExport("shared", List.of())));
    }
  }

  @Test
  void globalValuesAreRestoredAfterReset() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    get = function(): any
                        return _G.api
                    end,
                    freeze = function(): boolean
                        _G.api = 1
                        return true
                    end,
                }
                """),
            HostContract.of(Map.of("api", "{ value: number }")));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api", api())))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(api(), completed(instance.invokeExport("get", List.of())));

      assertInstanceOf(
          ExecutionResult.RuntimeFailed.class, instance.invokeExport("freeze", List.of()));

      instance.reset();

      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(api(), completed(instance.invokeExport("get", List.of())));
    }
  }

  @Test
  void globalsCanCarryHostFunctions() {
    List<LuauValue> received = new ArrayList<>();
    LuauTable api =
        LuauTable.of(
            "ping",
            (HostFunction)
                (context, arguments) -> {
                  received.addAll(arguments);
                  return List.of(new LuauNumber(42));
                });
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    ping = function(): number
                        return api.ping(7)
                    end,
                }
                """),
            HostContract.of(Map.of("api", "{ ping: (number) -> number }")));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api", api)))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(new LuauNumber(42), completed(instance.invokeExport("ping", List.of())));
      assertEquals(List.of(new LuauNumber(7)), received);
    }
  }

  @Test
  void globalHostFunctionsWorkForNamesThatAreNotIdentifiers() {
    LuauTable api =
        LuauTable.of("ping", (HostFunction) (context, arguments) -> List.of(new LuauNumber(5)));
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    ping = function(): number
                        return _G["api.v1"].ping()
                    end,
                }
                """),
            HostContract.of(Map.of("api.v1", "{ ping: () -> number }")));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api.v1", api)))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(new LuauNumber(5), completed(instance.invokeExport("ping", List.of())));
    }
  }

  @Test
  void globalArraysCanHoldHostTables() {
    LuauTable first =
        LuauTable.of("ping", (HostFunction) (context, arguments) -> List.of(new LuauNumber(3)));
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    ping = function(): number
                        return list[1].ping()
                    end,
                }
                """),
            HostContract.of(Map.of("list", "{ { ping: () -> number } }")));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                new InstanceConfig(MEMORY, Map.of("list", new LuauArray(List.of(first)))))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(new LuauNumber(3), completed(instance.invokeExport("ping", List.of())));
    }
  }

  @Test
  void globalTablesShareTheirMetatable() {
    LuauTable methods =
        LuauTable.of("bump", (HostFunction) (context, arguments) -> List.of(new LuauNumber(1)));
    LuauTable metatable = LuauTable.of("__index", methods);
    LuauTable first =
        LuauTable.builder().field("x", new LuauNumber(1)).metatable(metatable).build();
    LuauTable second =
        LuauTable.builder().field("y", new LuauNumber(2)).metatable(metatable).build();
    HostModule host =
        new HostModule(
            "host/values",
            "1",
            "return (nil :: any) :: { other: { bump: () -> number } }",
            () -> LuauTable.of("other", second));
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local host = require("host/values")
                return {
                    shared = function(): boolean
                        return getmetatable(a :: any) == getmetatable(b :: any)
                            and getmetatable(a :: any) == getmetatable(host.other :: any)
                    end,
                    bump = function(): number
                        return a.bump()
                    end,
                }
                """),
            HostContract.of(
                Map.of(
                    "a", "{ x: number, bump: () -> number }",
                    "b", "{ y: number, bump: () -> number }"),
                host));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("a", first, "b", second)))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(new LuauBoolean(true), completed(instance.invokeExport("shared", List.of())));
      assertEquals(new LuauNumber(1), completed(instance.invokeExport("bump", List.of())));
    }
  }

  @Test
  void globalHostTablesAreReadOnlyForScripts() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    change = function(): boolean
                        api.x = 1
                        return true
                    end,
                }
                """),
            HostContract.of(Map.of("api", "{ x: number }")));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                new InstanceConfig(MEMORY, Map.of("api", LuauTable.of("x", new LuauNumber(0)))))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      var failed =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class, instance.invokeExport("change", List.of()));
      assertTrue(failed.message().contains("readonly"), failed::message);
    }
  }

  @Test
  void globalHostTablesAreMutableWhenThePolicyAllowsIt() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    change = function(): number
                        (api :: any).x = 5
                        return api.x
                    end,
                }
                """),
            HostContract.of(Map.of("api", "{ x: number }")));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                InstanceConfig.builder()
                    .hostTablesReadonly(false)
                    .global("api", LuauTable.of("x", new LuauNumber(0)))
                    .build())) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(
          List.of(new LuauNumber(5)),
          assertInstanceOf(
                  ExecutionResult.Completed.class, instance.invokeExport("change", List.of()))
              .values());
    }
  }

  @Test
  void globalHostFunctionsStillWorkAfterReset() {
    AtomicInteger calls = new AtomicInteger();
    LuauTable api =
        LuauTable.of(
            "ping",
            (HostFunction)
                (context, arguments) -> {
                  calls.incrementAndGet();
                  return List.of(new LuauNumber(1));
                });
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    ping = function(): number
                        return api.ping()
                    end,
                }
                """),
            HostContract.of(Map.of("api", "{ ping: () -> number }")));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api", api)))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(new LuauNumber(1), completed(instance.invokeExport("ping", List.of())));

      instance.reset();

      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(new LuauNumber(1), completed(instance.invokeExport("ping", List.of())));
      assertEquals(2, calls.get());
    }
  }

  @Test
  void vectorGlobalsKeepTheirNativeType() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    sum = function(): number
                        local total = origin + offset
                        return total.x + total.y + total.z
                    end,
                }
                """),
            HostContract.of(Map.of("origin", "vector", "offset", "vector")));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                new InstanceConfig(
                    MEMORY,
                    Map.of(
                        "origin", new LuauVector(1, 2, 3),
                        "offset", new LuauVector(4, 5, 6))))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(new LuauNumber(21), completed(instance.invokeExport("sum", List.of())));
    }
  }

  @Test
  void instancesDoNotShareGlobals() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    get = function(): any
                        return _G.api
                    end,
                }
                """),
            HostContract.of(Map.of("api", "{ value: number }")));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance first =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api", api(1))));
        ScriptInstance second =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api", api(2))))) {
      assertInstanceOf(ExecutionResult.Completed.class, first.initialize());
      assertInstanceOf(ExecutionResult.Completed.class, second.initialize());
      assertEquals(api(1), completed(first.invokeExport("get", List.of())));
      assertEquals(api(2), completed(second.invokeExport("get", List.of())));
    }
  }

  @Test
  void namesThatAreNotIdentifiersUseTheGlobalTable() {
    LuauTable api = LuauTable.of(Map.of("x", new LuauNumber(1)));
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                return {
                    get = function(): any
                        return _G["api.v1"]
                    end,
                }
                """),
            HostContract.of(Map.of("api.v1", "{ x: number }")));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api.v1", api)))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(api, completed(instance.invokeExport("get", List.of())));
    }
  }

  @Test
  void hostTypeAliasesResolveInGlobalTypes() {
    HostModule host =
        new HostModule(
            "cast/api",
            "1",
            """
            export type Api = { x: number }
            return (nil :: any) :: { get: () -> Api }
            """,
            () ->
                LuauTable.of(
                    "get",
                    (HostFunction)
                        (context, arguments) ->
                            List.of(LuauTable.of(Map.of("x", new LuauNumber(1))))));
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of(
                "main",
                """
                local host = require("cast/api")
                return {
                    run = function(): number
                        return cast.x + host.get().x
                    end,
                }
                """),
            HostContract.of(Map.of("cast", "Api"), host));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                new InstanceConfig(
                    MEMORY, Map.of("cast", LuauTable.of(Map.of("x", new LuauNumber(2))))))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(new LuauNumber(3), completed(instance.invokeExport("run", List.of())));
    }
  }

  @Test
  void invalidGlobalTypeFailsCompilation() {
    var compilation =
        LuauRuntime.compile(
            "main", Map.of("main", "return {}"), HostContract.of(Map.of("api", "NoSuchType")));
    assertFalse(compilation.successful());
    String messages =
        compilation.diagnostics().stream()
            .map(diagnostic -> diagnostic.message())
            .reduce("", (left, right) -> left + right + "\n");
    assertTrue(messages.contains("Global api cannot be declared"), messages);
    assertTrue(messages.contains("Unknown type 'NoSuchType'"), messages);
  }

  @Test
  void requireIsReservedAndOtherNamesAreValidated() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new InstanceConfig(MEMORY, Map.of("require", new LuauNumber(1))));
    assertThrows(
        IllegalArgumentException.class,
        () -> new InstanceConfig(MEMORY, Map.of(" ", new LuauNumber(1))));
    assertThrows(
        IllegalArgumentException.class,
        () -> new InstanceConfig(MEMORY, Map.of("a\0b", new LuauNumber(1))));
    assertThrows(
        IllegalArgumentException.class,
        () -> new InstanceConfig(MEMORY, Map.of("\uD800", new LuauNumber(1))));
    assertThrows(
        NullPointerException.class,
        () -> new InstanceConfig(MEMORY, (Map<String, LuauMember>) null));

    assertThrows(
        IllegalArgumentException.class, () -> HostContract.of(Map.of("require", "number")));
    assertThrows(IllegalArgumentException.class, () -> HostContract.of(Map.of(" ", "number")));
    assertThrows(IllegalArgumentException.class, () -> HostContract.of(Map.of("api", " ")));
    assertThrows(
        IllegalArgumentException.class, () -> HostContract.of(Map.of("api", "unknown\0type")));
    assertThrows(NullPointerException.class, () -> HostContract.of((Map<String, String>) null));

    Map<String, LuauMember> nullKey = new HashMap<>();
    nullKey.put(null, new LuauNumber(1));
    assertThrows(NullPointerException.class, () -> new InstanceConfig(MEMORY, nullKey));

    Map<String, LuauMember> nullValue = new HashMap<>();
    nullValue.put("api", null);
    assertThrows(NullPointerException.class, () -> new InstanceConfig(MEMORY, nullValue));

    Map<String, String> nullType = new HashMap<>();
    nullType.put("api", null);
    assertThrows(NullPointerException.class, () -> HostContract.of(nullType));
  }

  @Test
  void globalsBeyondTheValueBoundaryFailInstanceCreation() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of("main", "return { get = function(): any return api end }"),
            HostContract.of(Map.of("api", "string")));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      var config =
          new InstanceConfig(MEMORY, Map.of("api", new LuauString("x".repeat(1024 * 1024))));
      assertThrows(IllegalArgumentException.class, () -> chunk.createInstance(config));
    }
  }

  @Test
  void aGlobalCanBeABareHostFunction() {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of("main", "return { greet = function(): string return greeting() end }"),
            HostContract.of(Map.of("greeting", "() -> string")));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    HostFunction greeting = (context, arguments) -> List.of(new LuauString("hello"));

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("greeting", greeting)))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(new LuauString("hello"), completed(instance.invokeExport("greet", List.of())));

      instance.reset();
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      assertEquals(new LuauString("hello"), completed(instance.invokeExport("greet", List.of())));
    }
  }

  private static LuauValue completed(ExecutionResult result) {
    var completed = assertInstanceOf(ExecutionResult.Completed.class, result);
    assertEquals(1, completed.values().size(), result::toString);
    return completed.values().get(0);
  }

  private static LuauTable api() {
    return api(0);
  }

  private static LuauTable api(long value) {
    return LuauTable.of(Map.of("value", new LuauNumber(value)));
  }
}
