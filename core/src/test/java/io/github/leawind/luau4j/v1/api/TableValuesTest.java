package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.host.HostFunction;
import io.github.leawind.luau4j.v1.api.host.HostModule;
import io.github.leawind.luau4j.v1.api.host.HostModuleFactory;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.value.LuauBoolean;
import io.github.leawind.luau4j.v1.api.value.LuauMember;
import io.github.leawind.luau4j.v1.api.value.LuauNil;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import io.github.leawind.luau4j.v1.api.value.LuauTable;
import io.github.leawind.luau4j.v1.api.value.LuauTableRef;
import io.github.leawind.luau4j.v1.api.value.LuauValue;
import io.github.leawind.luau4j.v1.api.value.LuauVector;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** A table is a collection of arbitrary keys, and a table the host keeps is a reference. */
class TableValuesTest {
  private static final String HOST_NAME = "test/tables@1";
  private static final String HOST_DECLARATION =
      """
      return (nil :: any) :: {
          echo: (any) -> any,
          identity: (any, any) -> boolean,
          keep: (any) -> any,
          count: (any) -> number,
      }
      """;

  @Test
  void everyKeyTypeATableAllowsCrossesBothWays() {
    LuauTable mixed =
        LuauTable.builder()
            .field("name", new LuauString("mixed"))
            .entry(new LuauNumber(1), new LuauBoolean(true))
            .entry(new LuauNumber(7.5), new LuauString("a fractional key"))
            .entry(new LuauBoolean(false), new LuauString("a boolean key"))
            .entry(new LuauVector(1, 2, 3), new LuauString("a vector key"))
            .build();

    try (CompiledChunk chunk = compile(roundTrip(), passthroughProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);
      assertEquals(mixed, read(instance.invokeExport("echo", List.of(mixed))));
    }
  }

  @Test
  void aSparseTableKeepsItsKeys() {
    LuauTable sparse =
        LuauTable.builder()
            .entry(new LuauNumber(2), new LuauString("second"))
            .entry(new LuauNumber(5), new LuauString("fifth"))
            .build();

    try (CompiledChunk chunk = compile(roundTrip(), lengthProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);
      assertEquals(sparse, read(instance.invokeExport("echo", List.of(sparse))));
      // A table is not an array: the length of a table with holes is the length of its prefix.
      assertEquals(new LuauNumber(0), read(instance.invokeExport("length", List.of())));
    }
  }

  @Test
  void aTableBuiltByTheScriptKeepsEveryKeyItWasGiven() {
    try (CompiledChunk chunk = compile(roundTrip(), scriptedKeysProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);
      LuauTable table =
          assertInstanceOf(LuauTable.class, read(instance.invokeExport("build", List.of())));
      assertEquals(new LuauString("name"), table.field("name").orElseThrow());
      assertEquals(new LuauBoolean(true), table.values().get(new LuauNumber(1)));
      assertEquals(new LuauString("boolean key"), table.values().get(new LuauBoolean(false)));
      assertEquals(
          new LuauString("vector key"), table.values().get(new LuauVector(0.5f, 1.5f, 2.5f)));
    }
  }

  @Test
  void theSameHostTableTwiceIsTheSameLuauTable() {
    LuauTable shared = LuauTable.of("name", new LuauString("shared"));

    try (CompiledChunk chunk = compile(roundTrip(), identityProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);
      assertEquals(
          new LuauBoolean(true), read(instance.invokeExport("same", List.of(shared, shared))));
      assertEquals(new LuauBoolean(true), read(instance.invokeExport("nested", List.of(shared))));
    }
  }

  @Test
  void aHostTableHandedToTheScriptAndBackIsAReference() {
    AtomicReference<LuauValue> kept = new AtomicReference<>();

    try (CompiledChunk chunk = compile(keep(kept), keepProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);
      completed(instance.invokeExport("store", List.of()));

      LuauTableRef table = assertInstanceOf(LuauTableRef.class, kept.get());
      assertTrue(table.isValid());
      // The handle names the table the script holds, so a write through it is what the script sees.
      assertEquals(new LuauNumber(1), table.get(new LuauString("value")));
      table.set(new LuauString("value"), new LuauNumber(2));
      table.set(new LuauString("added"), new LuauString("by the host"));
      assertEquals(
          List.of(new LuauNumber(2), new LuauString("by the host")),
          completed(instance.invokeExport("read", List.of())).values());
      assertEquals(0, table.length(), "the table has no consecutive entries from key 1");
    }
  }

  @Test
  void aHostTableCannotBeWrittenThroughAHandle() {
    // A host function that keeps the tables it receives asks for the table itself.
    HostModuleFactory keepsTables =
        () ->
            LuauTable.of(
                "echo",
                HostFunction.keepingTableReferences(
                    (context, arguments) -> List.<LuauMember>of(arguments.get(0))));

    try (CompiledChunk chunk = compile(keepsTables, echoProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);
      LuauTable hostTable =
          LuauTable.builder().field("value", new LuauNumber(1)).metatable(LuauTable.of()).build();
      LuauTableRef reference =
          assertInstanceOf(
              LuauTableRef.class, read(instance.invokeExport("echo", List.of(hostTable))));

      // The default keeps host tables read-only, and the VM raises that as an error.
      assertThrows(
          IllegalStateException.class,
          () -> reference.set(new LuauString("value"), new LuauNumber(2)));
    }
  }

  @Test
  void aReferenceInvalidatesWithItsVm() {
    AtomicReference<LuauValue> kept = new AtomicReference<>();

    try (CompiledChunk chunk = compile(keep(kept), keepProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);
      completed(instance.invokeExport("store", List.of()));
      LuauTableRef table = assertInstanceOf(LuauTableRef.class, kept.get());

      instance.reset();

      assertTrue(!table.isValid());
      assertThrows(IllegalStateException.class, () -> table.get(new LuauString("value")));
      assertThrows(
          IllegalStateException.class, () -> table.set(new LuauString("value"), new LuauNumber(2)));
      assertThrows(IllegalStateException.class, table::length);
      assertThrows(IllegalStateException.class, table::toTable);
    }
  }

  @Test
  void aReferenceCannotReachAnotherInstance() {
    AtomicReference<LuauValue> kept = new AtomicReference<>();

    try (CompiledChunk chunk = compile(keep(kept), keepProgram());
        ScriptInstance first = chunk.createInstance();
        ScriptInstance second = chunk.createInstance()) {
      completed(first.initialize());
      first.bindExports(0);
      completed(second.initialize());
      second.bindExports(0);
      completed(first.invokeExport("store", List.of()));
      LuauTableRef table = assertInstanceOf(LuauTableRef.class, kept.get());

      assertThrows(IllegalStateException.class, () -> second.tableGet(table, new LuauString("x")));
      assertThrows(IllegalStateException.class, () -> second.tableCopy(table));
    }
  }

  @Test
  void aMethodCallResolvesThroughTheMetatableAndReceivesTheTableItself() {
    AtomicReference<LuauValue> receiver = new AtomicReference<>();
    HostFunction bump =
        (context, arguments) -> {
          receiver.set(arguments.get(0));
          return List.of(new LuauNumber(7));
        };
    LuauTable withMethods =
        LuauTable.builder()
            .field("name", new LuauString("instance"))
            .metatable(LuauTable.of("__index", LuauTable.of("bump", bump)))
            .build();

    try (CompiledChunk chunk = compile(roundTrip(), methodProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);
      assertEquals(new LuauNumber(7), read(instance.invokeExport("call", List.of(withMethods))));

      // The method receives the table the script called it on: a host table arrives as the data it
      // holds, which is the table the host already owns.
      LuauTable received = assertInstanceOf(LuauTable.class, receiver.get());
      assertEquals(new LuauString("instance"), received.field("name").orElseThrow());
    }
  }

  @Test
  void theVmDispatchesNamecallForUserdataOnly() {
    // A table goes through __index when the method is called, so __namecall is never consulted.
    // The VM keeps that dispatch for userdata and for values with a type metatable.
    try (CompiledChunk chunk =
            compile(
                roundTrip(),
                """
                --!nocheck
                return {
                    missing = function(): boolean
                        local object = setmetatable({}, { __namecall = function() return 1 end })
                        local ok = pcall(function()
                            return object:bump()
                        end)
                        return not ok
                    end,
                }
                """);
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);
      assertEquals(new LuauBoolean(true), read(instance.invokeExport("missing", List.of())));
    }
  }

  @Test
  void aTableCannotHoldNilUnderAKey() {
    assertThrows(
        IllegalArgumentException.class, () -> LuauTable.builder().field("value", LuauNil.INSTANCE));
    assertThrows(
        IllegalArgumentException.class,
        () -> LuauTable.sequence(List.of(new LuauNumber(1), LuauNil.INSTANCE)));
  }

  private static LuauValue read(ExecutionResult result) {
    return completed(result).values().get(0);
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

  private static HostModuleFactory roundTrip() {
    HostFunction echo = (context, arguments) -> List.<LuauMember>of(arguments.get(0));
    HostFunction pair =
        (context, arguments) ->
            List.<LuauMember>of(
                LuauTable.builder()
                    .field("first", arguments.get(0))
                    .field("second", arguments.get(1))
                    .build());
    HostFunction identity =
        (context, arguments) -> {
          LuauValue left = arguments.get(0);
          LuauValue right = arguments.get(1);
          return List.of(new LuauBoolean(left == right));
        };
    HostFunction count =
        (context, arguments) ->
            List.of(new LuauNumber(((LuauTable) arguments.get(0)).values().size()));
    HostFunction plain =
        HostFunction.keepingTableReferences((context, arguments) -> List.of(new LuauNumber(1)));
    return () ->
        LuauTable.builder()
            .field("echo", echo)
            .field("identity", identity)
            .field("count", count)
            .field("pair", pair)
            .build();
  }

  private static HostModuleFactory keep(AtomicReference<LuauValue> kept) {
    HostFunction capture =
        (context, arguments) -> {
          kept.set(arguments.get(0));
          return List.of(new LuauNumber(1));
        };
    return () -> LuauTable.of("keep", HostFunction.keepingTableReferences(capture));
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

  private static String passthroughProgram() {
    return """
    local host = require("test/tables@1")
    return {
        echo = function(value: any): any
            return host.echo(value)
        end,
    }
    """;
  }

  private static String scriptedKeysProgram() {
    return """
    --!nocheck
    local host = require("test/tables@1")
    return {
        build = function(): any
            return {
                name = "name",
                [1] = true,
                [false] = "boolean key",
                [vector.create(0.5, 1.5, 2.5)] = "vector key",
            }
        end,
    }
    """;
  }

  private static String identityProgram() {
    return """
    --!nocheck
    return {
        same = function(left: any, right: any): boolean
            return rawequal(left, right)
        end,
        nested = function(value: any): boolean
            return rawequal(value.first, value.second)
        end,
    }
    """;
  }

  private static String lengthProgram() {
    return """
    --!nocheck
    local host = require("test/tables@1")
    return {
        echo = function(value: any): any
            return host.echo(value)
        end,
        length = function(): number
            return #(host.echo({ [2] = "second", [5] = "fifth" }) :: any)
        end,
    }
    """;
  }

  private static String echoProgram() {
    return """
    local host = require("test/tables@1")
    return {
        echo = function(value: any): any
            return host.echo(value)
        end,
    }
    """;
  }

  private static String keepProgram() {
    return """
    local host = require("test/tables@1")
    local saved: any = nil
    return {
        store = function(): number
            saved = { value = 1 }
            return host.keep(saved)
        end,
        read = function(): (number, string)
            saved.added = "by the host"
            return saved.value, saved.added
        end,
    }
    """;
  }

  private static String methodProgram() {
    return """
    --!nocheck
    return {
        call = function(value: any): number
            return value:bump()
        end,
    }
    """;
  }
}
