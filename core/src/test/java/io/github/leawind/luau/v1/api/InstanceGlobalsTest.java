package io.github.leawind.luau.v1.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau.v1.api.compile.CompilationDiagnostic;
import io.github.leawind.luau.v1.api.host.HostContract;
import io.github.leawind.luau.v1.api.host.HostFunction;
import io.github.leawind.luau.v1.api.host.HostModule;
import io.github.leawind.luau.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau.v1.api.value.LuauBoolean;
import io.github.leawind.luau.v1.api.value.LuauBuffer;
import io.github.leawind.luau.v1.api.value.LuauBufferRef;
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
import java.util.Optional;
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
                LuauTable.sequence(List.of(new LuauNumber(1), new LuauNumber(2))),
                "empty",
                LuauTable.sequence(List.of()),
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
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api", api)))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      LuauTable whole =
          assertInstanceOf(LuauTable.class, completed(instance.invokeExport("whole", List.of())));
      assertEquals(new LuauString("hello"), whole.field("greeting").orElseThrow());
      assertEquals(new LuauNumber(3), whole.field("count").orElseThrow());
      assertEquals(
          LuauTable.sequence(List.of(new LuauNumber(1), new LuauNumber(2))),
          whole.field("list").orElseThrow());
      assertArrayEquals(
          new byte[] {1, 2, 3},
          assertInstanceOf(LuauBufferRef.class, whole.field("bytes").orElseThrow()).bytes());
      assertEquals(new LuauNumber(3), completed(instance.invokeExport("field", List.of())));
      assertEquals(new LuauNumber(7), completed(instance.invokeExport("nested", List.of())));
    }
  }

  @Test
  void anUndeclaredGlobalStopsTheTypeCheckButNotTheCompilation() {
    Map<String, String> sources =
        Map.of("main", "return { get = function(): any return oops end }");

    var compilation = LuauRuntime.compile("main", sources);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    var check = LuauRuntime.typecheck("main", sources, HostContract.of(Map.of("api", API_TYPE)));
    assertFalse(check.successful());
    assertTrue(
        check.diagnostics().stream()
            .anyMatch(diagnostic -> diagnostic.message().contains("Unknown global 'oops'")),
        check::toString);
  }

  @Test
  void declaredGlobalWithoutAValueReadsNil() {
    var compilation =
        LuauRuntime.compile(
            "main", Map.of("main", "return { get = function(): any return api end }"));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(LuauNil.INSTANCE, completed(instance.invokeExport("get", List.of())));
    }
  }

  @Test
  void aVmAcceptsAGlobalNoContractDeclares() {
    var compilation =
        LuauRuntime.compile(
            "main", Map.of("main", "return { get = function(): any return other end }"));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("other", new LuauNumber(1))))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(new LuauNumber(1), completed(instance.invokeExport("get", List.of())));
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
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                new InstanceConfig(
                    MEMORY, Map.of("api", LuauTable.of(Map.of("x", new LuauNumber(0))))))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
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
                return {
                    shadow = function(): number
                        counter = 1
                        return counter
                    end,
                    shared = function(): any
                        return _G.counter
                    end,
                }
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                new InstanceConfig(MEMORY, Map.of("counter", new LuauNumber(9))))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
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
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api", api())))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(api(), completed(instance.invokeExport("get", List.of())));

      assertInstanceOf(
          ExecutionResult.RuntimeFailed.class, instance.invokeExport("freeze", List.of()));

      instance.reset();

      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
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
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api", api)))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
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
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api.v1", api)))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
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
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                new InstanceConfig(MEMORY, Map.of("list", LuauTable.sequence(List.of(first)))))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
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
                    end,
                    bump = function(): number
                        return a.bump()
                    end,
                    moduleBump = function(): number
                        return host.other.bump()
                    end,
                }
                """),
            List.of(host));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("a", first, "b", second)))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(new LuauBoolean(true), completed(instance.invokeExport("shared", List.of())));
      assertEquals(new LuauNumber(1), completed(instance.invokeExport("bump", List.of())));
      assertEquals(new LuauNumber(1), completed(instance.invokeExport("moduleBump", List.of())));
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
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                new InstanceConfig(MEMORY, Map.of("api", LuauTable.of("x", new LuauNumber(0)))))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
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
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                InstanceConfig.builder()
                    .hostTablesReadonly(false)
                    .global("api", LuauTable.of("x", new LuauNumber(0)))
                    .build())) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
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
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api", api)))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(new LuauNumber(1), completed(instance.invokeExport("ping", List.of())));

      instance.reset();

      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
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
                """));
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
      instance.bindExports(0);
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
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance first =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api", api(1))));
        ScriptInstance second =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api", api(2))))) {
      assertInstanceOf(ExecutionResult.Completed.class, first.initialize());
      first.bindExports(0);
      assertInstanceOf(ExecutionResult.Completed.class, second.initialize());
      second.bindExports(0);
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
                """));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("api.v1", api)))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(api, completed(instance.invokeExport("get", List.of())));
    }
  }

  @Test
  void hostTypeAliasesResolveInGlobalTypes() {
    HostModule host =
        new HostModule(
            "cast/api",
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
    Map<String, String> sources =
        Map.of(
            "main",
            """
            local host = require("cast/api")
            return {
                run = function(): number
                    return cast.x + host.get().x
                end,
            }
            """);
    var check =
        LuauRuntime.typecheck("main", sources, HostContract.of(Map.of("cast", "Api"), host));
    assertTrue(check.successful(), () -> check.diagnostics().toString());

    var compilation = LuauRuntime.compile("main", sources, List.of(host));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                new InstanceConfig(
                    MEMORY, Map.of("cast", LuauTable.of(Map.of("x", new LuauNumber(2))))))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(new LuauNumber(3), completed(instance.invokeExport("run", List.of())));
    }
  }

  @Test
  void everyGlobalTypeSeesTheHostTypeAliases() {
    HostModule host =
        new HostModule(
            "cast/api",
            """
            export type Api = { x: number }
            export type Handle = { y: number }
            return (nil :: any) :: { get: () -> Api, handle: () -> Handle }
            """,
            () ->
                LuauTable.of(
                    Map.of(
                        "get",
                        (HostFunction)
                            (context, arguments) ->
                                List.of(LuauTable.of(Map.of("x", new LuauNumber(1)))),
                        "handle",
                        (HostFunction)
                            (context, arguments) ->
                                List.of(LuauTable.of(Map.of("y", new LuauNumber(2)))))));
    Map<String, String> sources =
        Map.of(
            "main",
            """
            local host = require("cast/api")
            return {
                run = function(): number
                    return api.x + caster.y + host.get().x + host.handle().y
                end,
            }
            """);

    var check =
        LuauRuntime.typecheck(
            "main", sources, HostContract.of(Map.of("api", "Api", "caster", "Handle"), host));

    assertTrue(check.successful(), () -> check.diagnostics().toString());
  }

  @Test
  void anInvalidGlobalTypeFailsTheTypeCheckAtTheDefinitionFile() {
    var check =
        LuauRuntime.typecheck(
            "main", Map.of("main", "return {}"), HostContract.of(Map.of("api", "NoSuchType")));

    assertFalse(check.successful());
    CompilationDiagnostic diagnostic = check.diagnostics().get(0);
    assertEquals(CompilationDiagnostic.Stage.TYPE, diagnostic.stage());
    assertEquals("@host-global/api", diagnostic.moduleName());
    assertEquals(Optional.of("TypeError"), diagnostic.code());
    assertTrue(diagnostic.message().contains("Unknown type 'NoSuchType'"), diagnostic::message);
    assertEquals(1, diagnostic.sourceRange().startLine());
  }

  @Test
  void aHostAliasThatShadowsABuiltinIsReportedAsAWarning() {
    HostModule host =
        new HostModule(
            "shadow/api",
            """
            export type string = { value: number }
            return (nil :: any) :: { get: () -> string }
            """,
            () -> LuauTable.of("get", (HostFunction) (context, arguments) -> List.of()));

    var check =
        LuauRuntime.typecheck(
            "main", Map.of("main", "return {}"), HostContract.of(Map.of("api", "string"), host));

    assertTrue(check.successful(), () -> check.diagnostics().toString());
    CompilationDiagnostic warning =
        check.diagnostics().stream()
            .filter(diagnostic -> diagnostic.severity() == CompilationDiagnostic.Severity.WARNING)
            .findFirst()
            .orElseThrow(() -> new AssertionError(check.diagnostics().toString()));
    assertEquals("shadow/api", warning.moduleName());
    assertEquals(1, warning.sourceRange().startLine());
    assertTrue(warning.message().contains("'string'"), warning::message);
  }

  @Test
  void privateAliasesWithTheSameNameInDifferentHostModulesAreRejected() {
    HostModule first =
        new HostModule(
            "alpha/api",
            "1",
            """
            type State = { value: number }
            export type AlphaApi = { get: () -> State }
            return (nil :: any) :: AlphaApi
            """,
            () -> LuauTable.of("get", (HostFunction) (context, arguments) -> List.of()));
    HostModule second =
        new HostModule(
            "beta/api",
            "1",
            """
            type State = { label: string }
            export type BetaApi = { get: () -> State }
            return (nil :: any) :: BetaApi
            """,
            () -> LuauTable.of("get", (HostFunction) (context, arguments) -> List.of()));

    var check =
        LuauRuntime.typecheck(
            "main",
            Map.of("main", "return {}"),
            HostContract.of(Map.of("alpha", "AlphaApi", "beta", "BetaApi"), first, second));

    assertFalse(check.successful(), () -> check.diagnostics().toString());
    CompilationDiagnostic conflict =
        check.diagnostics().stream()
            .filter(diagnostic -> diagnostic.severity() == CompilationDiagnostic.Severity.ERROR)
            .findFirst()
            .orElseThrow(() -> new AssertionError(check.diagnostics().toString()));
    assertEquals(CompilationDiagnostic.Stage.TYPE, conflict.stage());
    assertEquals("beta/api", conflict.moduleName());
    assertEquals(1, conflict.sourceRange().startLine());
    assertTrue(conflict.message().contains("'State'"), conflict::message);
    assertTrue(conflict.message().contains("alpha/api"), conflict::message);
    assertTrue(conflict.message().contains("beta/api"), conflict::message);
    assertTrue(conflict.message().contains("private"), conflict::message);
  }

  @Test
  void aGlobalNameThatIsNotAnIdentifierFailsTheTypeCheck() {
    var check =
        LuauRuntime.typecheck(
            "main", Map.of("main", "return {}"), HostContract.of(Map.of("api.v1", "number")));

    assertFalse(check.successful(), () -> check.diagnostics().toString());
    CompilationDiagnostic error =
        check.diagnostics().stream()
            .filter(diagnostic -> diagnostic.severity() == CompilationDiagnostic.Severity.ERROR)
            .findFirst()
            .orElseThrow(() -> new AssertionError(check.diagnostics().toString()));
    assertEquals(CompilationDiagnostic.Stage.TYPE, error.stage());
    assertTrue(error.message().contains("'api.v1'"), error::message);
    assertTrue(error.message().contains("not a Luau identifier"), error::message);
  }

  @Test
  void anAliasTypeErrorIsReportedAtTheHostModuleDeclaration() {
    HostModule host =
        new HostModule(
            "broken/api",
            "1",
            """
            -- The alias below names a type that does not exist.
            export type Api = Missing
            return (nil :: any) :: Api
            """,
            () -> LuauTable.of("get", (HostFunction) (context, arguments) -> List.of()));

    var check =
        LuauRuntime.typecheck(
            "main", Map.of("main", "return {}"), HostContract.of(Map.of("api", "Api"), host));

    assertFalse(check.successful(), () -> check.diagnostics().toString());
    CompilationDiagnostic error =
        check.diagnostics().stream()
            .filter(diagnostic -> diagnostic.message().contains("Unknown type 'Missing'"))
            .findFirst()
            .orElseThrow(() -> new AssertionError(check.diagnostics().toString()));
    assertEquals("broken/api", error.moduleName());
    assertEquals(2, error.sourceRange().startLine());
    assertEquals(19, error.sourceRange().startColumn());
  }

  @Test
  void anAliasFailureIsReportedOnceWithoutCascadingToEveryGlobal() {
    HostModule host =
        new HostModule(
            "broken/api",
            "1",
            """
            export type Api = Missing
            return (nil :: any) :: Api
            """,
            () -> LuauTable.of("get", (HostFunction) (context, arguments) -> List.of()));

    var check =
        LuauRuntime.typecheck(
            "main",
            Map.of("main", "return {}"),
            HostContract.of(Map.of("first", "Api", "second", "Api"), host));

    assertFalse(check.successful(), () -> check.diagnostics().toString());
    List<CompilationDiagnostic> errors =
        check.diagnostics().stream()
            .filter(diagnostic -> diagnostic.severity() == CompilationDiagnostic.Severity.ERROR)
            .toList();
    assertEquals(1, errors.size(), () -> check.diagnostics().toString());
    assertEquals("broken/api", errors.get(0).moduleName());
    assertTrue(errors.get(0).message().contains("Unknown type 'Missing'"), errors.get(0)::message);
    assertTrue(
        check.diagnostics().stream()
            .noneMatch(diagnostic -> diagnostic.moduleName().startsWith("@host-global/")),
        () -> check.diagnostics().toString());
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
            "main", Map.of("main", "return { get = function(): any return api end }"));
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
            "main", Map.of("main", "return { greet = function(): string return greeting() end }"));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    HostFunction greeting = (context, arguments) -> List.of(new LuauString("hello"));

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(new InstanceConfig(MEMORY, Map.of("greeting", greeting)))) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      assertEquals(new LuauString("hello"), completed(instance.invokeExport("greet", List.of())));

      instance.reset();
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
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
