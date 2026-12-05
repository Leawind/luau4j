package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.host.HostCallException;
import io.github.leawind.luau4j.v1.api.host.HostFunction;
import io.github.leawind.luau4j.v1.api.host.HostModule;
import io.github.leawind.luau4j.v1.api.host.HostModuleFactory;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau4j.v1.api.value.LuauBoolean;
import io.github.leawind.luau4j.v1.api.value.LuauFunction;
import io.github.leawind.luau4j.v1.api.value.LuauMember;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import io.github.leawind.luau4j.v1.api.value.LuauTable;
import io.github.leawind.luau4j.v1.api.value.LuauTableRef;
import io.github.leawind.luau4j.v1.api.value.LuauValue;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class HostValuesTest {
  private static final String VALUES_NAME = "test/values@1";

  @Test
  void nestedHostTablesReachTheScript() {
    List<LuauValue> damageArguments = new ArrayList<>();
    LuauTable exports =
        LuauTable.builder()
            .field("name", new LuauString("values"))
            .field(
                "affect",
                LuauTable.of(
                    "damage",
                    (HostFunction)
                        (context, arguments) -> {
                          damageArguments.add(arguments.get(0));
                          return List.of(new LuauNumber(7));
                        },
                    "heal",
                    (HostFunction) (context, arguments) -> List.of(new LuauNumber(0))))
            .field(
                "tags",
                LuauTable.sequence(List.of(new LuauString("alpha"), new LuauString("beta"))))
            .build();

    try (CompiledChunk chunk =
            compile(
                """
                return (nil :: any) :: {
                    name: string,
                    affect: { damage: (number) -> number, heal: (number) -> number },
                    tags: { string },
                }
                """,
                () -> exports,
                """
                local host = require("test/values@1")
                return {
                    damage = function(): number
                        return host.affect.damage(5)
                    end,
                    name = function(): string
                        return host.name
                    end,
                    tagCount = function(): number
                        return #host.tags
                    end,
                    secondTag = function(): string
                        return host.tags[2]
                    end,
                }
                """);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauNumber(7)),
          completed(instance.invokeExport("damage", List.of())).values());
      assertEquals(List.of(new LuauNumber(5)), damageArguments);

      assertEquals(
          List.of(new LuauString("values")),
          completed(instance.invokeExport("name", List.of())).values());
      assertEquals(
          List.of(new LuauNumber(2)),
          completed(instance.invokeExport("tagCount", List.of())).values());
      assertEquals(
          List.of(new LuauString("beta")),
          completed(instance.invokeExport("secondTag", List.of())).values());
    }
  }

  @Test
  void sharedMethodTablesGiveEveryInstanceTheSameMethods() {
    AtomicInteger lengthCalls = new AtomicInteger();
    List<LuauValue> lengthArguments = new ArrayList<>();
    LuauTable methods =
        LuauTable.of(
            "length",
            (HostFunction)
                (context, arguments) -> {
                  lengthCalls.incrementAndGet();
                  lengthArguments.add(arguments.get(0));
                  return List.of(new LuauNumber(3));
                });
    LuauTable metatable = LuauTable.of("__index", methods);
    LuauTable first = vector(1, 2, 2, metatable);
    LuauTable second = vector(4, 5, 6, metatable);

    try (CompiledChunk chunk =
            compile(
                "return (nil :: any) :: { vec3: any, other: any }",
                () -> LuauTable.of("vec3", first, "other", second),
                """
                local host = require("test/values@1")
                return {
                    length = function(): number
                        return host.vec3:length()
                    end,
                    sharedMethod = function(): boolean
                        return rawequal(host.vec3.length, host.other.length)
                    end,
                    sharedMetatable = function(): boolean
                        return getmetatable(host.vec3) == getmetatable(host.other)
                    end,
                }
                """);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauNumber(3)),
          completed(instance.invokeExport("length", List.of())).values());
      assertEquals(1, lengthCalls.get());
      assertEquals(
          LuauTable.of("x", new LuauNumber(1), "y", new LuauNumber(2), "z", new LuauNumber(2)),
          lengthArguments.get(0));

      assertEquals(
          List.of(new LuauBoolean(true)),
          completed(instance.invokeExport("sharedMethod", List.of())).values());
      assertEquals(
          List.of(new LuauBoolean(true)),
          completed(instance.invokeExport("sharedMetatable", List.of())).values());
      assertSame(first.metatable().orElseThrow(), second.metatable().orElseThrow());
    }
  }

  @Test
  void arithmeticMetamethodsBuildHostTables() {
    LuauTable[] metatable = new LuauTable[1];
    List<LuauValue> operands = new ArrayList<>();
    metatable[0] =
        LuauTable.of(
            "__add",
            (HostFunction)
                (context, arguments) -> {
                  operands.addAll(arguments);
                  LuauTable left = (LuauTable) arguments.get(0);
                  LuauTable right = (LuauTable) arguments.get(1);
                  return List.of(
                      vector(
                          number(left, "x") + number(right, "x"),
                          number(left, "y") + number(right, "y"),
                          number(left, "z") + number(right, "z"),
                          metatable[0]));
                });
    LuauTable first = vector(1, 2, 3, metatable[0]);
    LuauTable second = vector(4, 5, 6, metatable[0]);

    try (CompiledChunk chunk =
            compile(
                "return (nil :: any) :: { vec3: any, other: any }",
                () -> LuauTable.of("vec3", first, "other", second),
                """
                local host = require("test/values@1")
                return {
                    sum = function(): number
                        local total = host.vec3 + host.other
                        return total.x + total.y + total.z
                    end,
                }
                """);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauNumber(21)), completed(instance.invokeExport("sum", List.of())).values());
      assertEquals(2, operands.size());
      assertEquals(
          LuauTable.of("x", new LuauNumber(1), "y", new LuauNumber(2), "z", new LuauNumber(3)),
          operands.get(0));
    }
  }

  @Test
  void comparisonLengthAndTextMetamethodsRun() {
    LuauTable metatable =
        LuauTable.builder()
            .field(
                "__eq",
                (HostFunction)
                    (context, arguments) ->
                        List.of(
                            new LuauBoolean(
                                number((LuauTable) arguments.get(0), "x")
                                    == number((LuauTable) arguments.get(1), "x"))))
            .field(
                "__tostring",
                (HostFunction)
                    (context, arguments) -> {
                      LuauTable self = (LuauTable) arguments.get(0);
                      return List.of(
                          new LuauString(
                              String.format(
                                  "Vec3(%.0f, %.0f, %.0f)",
                                  number(self, "x"), number(self, "y"), number(self, "z"))));
                    })
            .field("__len", (HostFunction) (context, arguments) -> List.of(new LuauNumber(3)))
            .build();
    LuauTable first = vector(1, 2, 2, metatable);
    LuauTable second = vector(4, 5, 6, metatable);

    try (CompiledChunk chunk =
            compile(
                "return (nil :: any) :: { vec3: any, other: any }",
                () -> LuauTable.of("vec3", first, "other", second),
                """
                local host = require("test/values@1")
                return {
                    equal = function(): boolean
                        return host.vec3 == host.other
                    end,
                    text = function(): string
                        return tostring(host.vec3)
                    end,
                    length = function(): number
                        return #host.vec3
                    end,
                }
                """);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauBoolean(false)),
          completed(instance.invokeExport("equal", List.of())).values());
      assertEquals(
          List.of(new LuauString("Vec3(1, 2, 2)")),
          completed(instance.invokeExport("text", List.of())).values());
      assertEquals(
          List.of(new LuauNumber(3)),
          completed(instance.invokeExport("length", List.of())).values());
    }
  }

  @Test
  void hostTablesAreReadOnlyToTheScript() {
    try (CompiledChunk chunk =
            compile(
                "return (nil :: any) :: { affect: { damage: (number) -> number } }",
                () ->
                    LuauTable.of(
                        "affect",
                        LuauTable.of(
                            "damage",
                            (HostFunction) (context, arguments) -> List.of(new LuauNumber(1)))),
                """
                local host = require("test/values@1")
                return {
                    mutate = function()
                        (host.affect :: any).damage = 1
                    end,
                }
                """);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      var failure =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class, instance.invokeExport("mutate", List.of()));
      assertTrue(failure.message().contains("readonly"), failure::message);
    }
  }

  @Test
  void hostTablesAreMutableWhenThePolicyAllowsIt() {
    try (CompiledChunk chunk =
            compile(
                "return (nil :: any) :: { affect: { damage: (number) -> number, level: number } }",
                () ->
                    LuauTable.of(
                        "affect",
                        LuauTable.of(
                            "damage",
                            (HostFunction) (context, arguments) -> List.of(new LuauNumber(1)),
                            "level",
                            new LuauNumber(1))),
                """
                local host = require("test/values@1")
                return {
                    change = function(): number
                        (host.affect :: any).level = 9
                        return host.affect.level
                    end,
                }
                """);
        ScriptInstance instance =
            chunk.createInstance(InstanceConfig.builder().hostTablesReadonly(false).build())) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauNumber(9)),
          completed(instance.invokeExport("change", List.of())).values());
    }
  }

  @Test
  void aMutableHostTableWithAMetatableStillCrossesBackAsData() {
    List<LuauValue> received = new ArrayList<>();
    LuauTable metatable =
        LuauTable.of("__len", (HostFunction) (context, arguments) -> List.of(new LuauNumber(0)));
    LuauTable payload =
        LuauTable.builder().field("x", new LuauNumber(3)).metatable(metatable).build();
    LuauTable exports =
        LuauTable.of(
            "echo",
            (HostFunction)
                (context, arguments) -> {
                  received.add(arguments.get(0));
                  return List.of();
                },
            "payload",
            payload);

    try (CompiledChunk chunk =
            compile(
                "return (nil :: any) :: { echo: (any) -> (), payload: { x: number } }",
                () -> exports,
                """
                local host = require("test/values@1")
                return {
                    pass = function(): boolean
                        host.echo(host.payload)
                        return true
                    end,
                    change = function(): number
                        (host.payload :: any).x = 4
                        return host.payload.x
                    end,
                }
                """);
        ScriptInstance instance =
            chunk.createInstance(InstanceConfig.builder().hostTablesReadonly(false).build())) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      completed(instance.invokeExport("pass", List.of()));
      assertEquals(List.of(LuauTable.of("x", new LuauNumber(3))), received);

      assertEquals(
          List.of(new LuauNumber(4)),
          completed(instance.invokeExport("change", List.of())).values());
    }
  }

  @Test
  void aReadOnlyHostTableRunsItsNewindexMetamethodForAMissingKey() {
    AtomicInteger writes = new AtomicInteger();
    LuauTable metatable =
        LuauTable.of(
            "__newindex",
            (HostFunction)
                (context, arguments) -> {
                  writes.incrementAndGet();
                  return List.of();
                });
    LuauTable exports =
        LuauTable.builder().field("existing", new LuauNumber(1)).metatable(metatable).build();

    try (CompiledChunk chunk =
            compile(
                "return (nil :: any) :: { existing: number }",
                () -> exports,
                """
                local host = require("test/values@1")
                return {
                    add = function(): boolean
                        (host :: any).fresh = 1
                        return true
                    end,
                    replace = function(): boolean
                        (host :: any).existing = 1
                        return true
                    end,
                }
                """);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauBoolean(true)),
          completed(instance.invokeExport("add", List.of())).values());
      assertEquals(1, writes.get());

      var failure =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class, instance.invokeExport("replace", List.of()));
      assertTrue(failure.message().contains("readonly"), failure::message);
    }
  }

  @Test
  void aFrozenScriptTableArrivesWithItsMetatable() {
    try (CompiledChunk chunk =
            compile(
                "return (nil :: any) :: { take: (any) -> any }",
                () ->
                    LuauTable.of(
                        "take", (HostFunction) (context, arguments) -> List.copyOf(arguments)),
                """
                local host = require("test/values@1")
                return {
                    give = function(): any
                        local value = setmetatable({}, { index = 1 })
                        table.freeze(value)
                        return host.take(value)
                    end,
                }
                """);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      // The table is frozen, which exists only on the Luau side, so it crosses as the table itself.
      LuauTableRef given =
          assertInstanceOf(
              LuauTableRef.class,
              completed(instance.invokeExport("give", List.of())).values().get(0));
      assertEquals(LuauTable.of(), given.toTable());
    }
  }

  @Test
  void aHostTableHandedBackByTheScriptArrivesAsAReference() {
    LuauTable metatable =
        LuauTable.of("__len", (HostFunction) (context, arguments) -> List.of(new LuauNumber(0)));
    try (CompiledChunk chunk =
            compile(
                "return (nil :: any) :: { vec3: any }",
                () -> LuauTable.of("vec3", vector(1, 2, 2, metatable)),
                """
                local host = require("test/values@1")
                return {
                    give = function()
                        return host.vec3
                    end,
                    same = function(): boolean
                        return rawequal(host.vec3, host.vec3)
                    end,
                }
                """);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      LuauTableRef given =
          assertInstanceOf(
              LuauTableRef.class,
              completed(instance.invokeExport("give", List.of())).values().get(0));
      assertTrue(given.isValid());
      assertEquals(
          LuauTable.of("x", new LuauNumber(1), "y", new LuauNumber(2), "z", new LuauNumber(2)),
          given.toTable());
      assertEquals(
          List.of(new LuauBoolean(true)),
          completed(instance.invokeExport("same", List.of())).values());
    }
  }

  @Test
  void aScriptTableWithAMetatableArrivesAsAReference() {
    try (CompiledChunk chunk =
            compile(
                "return (nil :: any) :: { echo: (any) -> any }",
                () ->
                    LuauTable.of(
                        "echo",
                        (HostFunction) (context, arguments) -> List.<LuauMember>copyOf(arguments)),
                """
                local host = require("test/values@1")
                local scripted = setmetatable({ value = 1 }, { __index = function() return 2 end })
                return {
                    pass = function()
                        return host.echo(scripted)
                    end,
                    inherited = function(): number
                        return host.echo(scripted).missing
                    end,
                }
                """);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      LuauTableRef passed =
          assertInstanceOf(
              LuauTableRef.class,
              completed(instance.invokeExport("pass", List.of())).values().get(0));
      assertEquals(LuauTable.of("value", new LuauNumber(1)), passed.toTable());
      // The handle names the table itself, so the metatable still answers for it.
      assertEquals(
          List.of(new LuauNumber(2)),
          completed(instance.invokeExport("inherited", List.of())).values());
    }
  }

  @Test
  void bareFunctionExportsStillWork() {
    try (CompiledChunk chunk =
        compile(
            "return (nil :: any) :: { status: () -> string }",
            () ->
                LuauTable.of(
                    "status",
                    (HostFunction) (context, arguments) -> List.of(new LuauString("ready"))),
            """
            local host = require("test/values@1")
            return host.status()
            """)) {
      // The root chunk returns the call result directly, so the chunk runs on its own.
      var result = completed(chunk.execute());
      assertEquals(List.of(new LuauString("ready")), result.values());
    }
  }

  @Test
  void hostTableMembersAcceptOnlyValuesAndFunctions() {
    LuauMember unsupported =
        new LuauMember() {
          @Override
          public String toString() {
            return "unsupported";
          }
        };

    assertThrows(IllegalArgumentException.class, () -> LuauTable.of("member", unsupported));
  }

  @Test
  void hostFunctionsCarriedByValuesReachTheScript() {
    HostFunction constant = (context, arguments) -> List.of(new LuauNumber(42));
    LuauTable carried = LuauTable.of("constant", constant);

    try (CompiledChunk chunk =
            compile(
                "return (nil :: any) :: { make: () -> any }",
                () -> LuauTable.of("make", (HostFunction) (context, arguments) -> List.of(carried)),
                """
                local host = require("test/values@1")
                return {
                    fromArgument = function(value: any): number
                        return value.constant()
                    end,
                    fromReturn = function(): number
                        return host.make().constant()
                    end,
                }
                """);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauNumber(42)),
          completed(instance.invokeExport("fromArgument", List.of(carried))).values());
      assertEquals(
          List.of(new LuauNumber(42)),
          completed(instance.invokeExport("fromReturn", List.of())).values());
    }
  }

  @Test
  void hostTablesCarryingFunctionsCrossAsData() {
    HostFunction constant = (context, arguments) -> List.of(new LuauNumber(42));

    try (CompiledChunk chunk =
            LuauRuntime.compile(
                    "main",
                    Map.of("main", "return { pass = function(value: any): any return value end }"))
                .chunk()
                .orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      var passed =
          completed(instance.invokeExport("pass", List.of(LuauTable.of("constant", constant))));
      LuauTable table = assertInstanceOf(LuauTable.class, passed.values().get(0));
      LuauFunction handle =
          assertInstanceOf(LuauFunction.class, table.field("constant").orElseThrow());
      assertTrue(handle.isValid());
      assertEquals(
          List.of(new LuauNumber(42)), completed(instance.call(handle, List.of())).values());
    }
  }

  private static LuauTable vector(double x, double y, double z, LuauTable metatable) {
    return LuauTable.builder()
        .field("x", new LuauNumber(x))
        .field("y", new LuauNumber(y))
        .field("z", new LuauNumber(z))
        .metatable(metatable)
        .build();
  }

  private static double number(LuauTable table, String key) {
    return ((LuauNumber) table.field(key).orElseThrow()).value();
  }

  private static CompiledChunk compile(
      String declaration, HostModuleFactory factory, String program) {
    var compilation =
        LuauRuntime.compile(
            "main",
            Map.of("main", program),
            List.of(new HostModule(VALUES_NAME, declaration, factory)));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    return compilation.chunk().orElseThrow();
  }

  @Test
  void hostFunctionsServeAsCallbacksOfTheStandardLibrary() {
    AtomicInteger comparisons = new AtomicInteger();
    HostFunction ascending =
        (context, arguments) -> {
          comparisons.incrementAndGet();
          double left = ((LuauNumber) arguments.get(0)).value();
          double right = ((LuauNumber) arguments.get(1)).value();
          return List.of(new LuauBoolean(left < right));
        };
    HostFunction fail =
        (context, arguments) -> {
          throw new HostCallException("expected");
        };

    try (CompiledChunk chunk =
            compile(
                "return (nil :: any) :: { ascending: any, fail: any }",
                () -> LuauTable.of("ascending", ascending, "fail", fail),
                """
                local host = require("test/values@1")
                return {
                    sort = function(): {number}
                        local values = { 3, 1, 2 }
                        table.sort(values, host.ascending)
                        return values
                    end,
                    guarded = function(): (boolean, string)
                        return pcall(host.fail)
                    end,
                }
                """);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(
              LuauTable.sequence(List.of(new LuauNumber(1), new LuauNumber(2), new LuauNumber(3)))),
          completed(instance.invokeExport("sort", List.of())).values());
      assertTrue(comparisons.get() > 0);

      ExecutionResult.Completed guarded = completed(instance.invokeExport("guarded", List.of()));
      assertEquals(List.of(new LuauBoolean(false), new LuauString("expected")), guarded.values());
    }
  }

  private static ExecutionResult.Completed completed(ExecutionResult result) {
    return assertInstanceOf(
        ExecutionResult.Completed.class,
        result,
        () ->
            result instanceof ExecutionResult.RuntimeFailed failed
                ? failed.message()
                : String.valueOf(result));
  }
}
