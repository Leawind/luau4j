package io.github.leawind.luau4j.v1.api.value;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.CompiledChunk;
import io.github.leawind.luau4j.v1.api.LuauRuntime;
import io.github.leawind.luau4j.v1.api.ScriptInstance;
import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LuauVectorTest {
  @Test
  void nonFiniteComponentsRoundTripThroughScript() {
    try (CompiledChunk chunk = compile("--!nocheck\nreturn { echo = function(v) return v end }");
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      var vector = new LuauVector(Float.NaN, Float.POSITIVE_INFINITY, -0.0f);
      var echoed =
          assertInstanceOf(
              LuauVector.class,
              completedValues(instance.invokeExport("echo", List.of(vector))).get(0));
      assertEquals(vector, echoed);
      assertEquals(Float.floatToRawIntBits(-0.0f), Float.floatToRawIntBits(echoed.z()));
    }
  }

  @Test
  void vectorRoundTripsThroughScript() {
    try (CompiledChunk chunk = compile("--!nocheck\nreturn { echo = function(v) return v end }");
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauVector(1, 2, 3)),
          completedValues(instance.invokeExport("echo", List.of(new LuauVector(1, 2, 3)))));
    }
  }

  @Test
  void scriptAddsVectorsNatively() {
    try (CompiledChunk chunk =
            compile("--!nocheck\nreturn { add = function(a, b) return a + b end }");
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauVector(5, 7, 9)),
          completedValues(
              instance.invokeExport(
                  "add", List.of(new LuauVector(1, 2, 3), new LuauVector(4, 5, 6)))));
    }
  }

  @Test
  void scriptMultipliesVectorByScalar() {
    try (CompiledChunk chunk =
            compile("--!nocheck\nreturn { scale = function(v) return v * 2 end }");
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauVector(2, 4, 6)),
          completedValues(instance.invokeExport("scale", List.of(new LuauVector(1, 2, 3)))));
    }
  }

  @Test
  void scriptComparesVectorsByValue() {
    try (CompiledChunk chunk =
            compile(
                "--!nocheck\nreturn { same = function(v) return v == vector.create(1, 2, 3) end }");
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauBoolean(true)),
          completedValues(instance.invokeExport("same", List.of(new LuauVector(1, 2, 3)))));
      assertEquals(
          List.of(new LuauBoolean(false)),
          completedValues(instance.invokeExport("same", List.of(new LuauVector(1, 2, 4)))));
    }
  }

  @Test
  void lengthOperatorRejectsVectors() {
    try (CompiledChunk chunk =
            compile(
                "--!nocheck\nreturn { length = function() return #vector.create(3, 4, 0) end }");
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      var failure =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class, instance.invokeExport("length", List.of()));
      assertTrue(failure.message().contains("get length of a vector"), failure::message);
    }
  }

  @Test
  void scriptConstructedVectorCrossesTheBoundary() {
    try (CompiledChunk chunk = compile("--!nocheck\nreturn vector.create(1, 2, 3)")) {
      assertEquals(List.of(new LuauVector(1, 2, 3)), completedValues(chunk.execute()));
    }
  }

  @Test
  void exportReturnsScriptConstructedVector() {
    try (CompiledChunk chunk =
            compile("--!nocheck\nreturn { make = function() return vector.create(1, 2, 3) end }");
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauVector(1, 2, 3)),
          completedValues(instance.invokeExport("make", List.of())));
    }
  }

  @Test
  void vectorsRoundTripInsideTablesAndArrays() {
    try (CompiledChunk chunk =
            compile(
                """
                return {
                    echo = function(value) return value end,
                    values = function()
                        return { pos = vector.create(1, 2, 3) }, { vector.create(1, 2, 3), vector.create(4, 5, 6) }
                    end,
                }
                """);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      var table = LuauTable.of(Map.of("pos", new LuauVector(1, 2, 3)));
      var array = LuauTable.sequence(List.of(new LuauVector(1, 2, 3), new LuauVector(4, 5, 6)));
      assertEquals(List.of(table), completedValues(instance.invokeExport("echo", List.of(table))));
      assertEquals(List.of(array), completedValues(instance.invokeExport("echo", List.of(array))));
      assertEquals(
          List.of(table, array), completedValues(instance.invokeExport("values", List.of())));
    }
  }

  @Test
  void scriptConstructedNonFiniteVectorCrossesTheBoundary() {
    try (CompiledChunk chunk =
        compile("--!nocheck\nreturn vector.create(0/0, 0, 0), vector.create(1/0, 0, 0)")) {
      var values = completedValues(chunk.execute());

      assertTrue(Float.isNaN(assertInstanceOf(LuauVector.class, values.get(0)).x()));
      assertEquals(Float.POSITIVE_INFINITY, assertInstanceOf(LuauVector.class, values.get(1)).x());
    }
  }

  private static CompiledChunk compile(String source) {
    var compilation = LuauRuntime.compile("main", source);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    return compilation.chunk().orElseThrow();
  }

  private static List<LuauValue> completedValues(ExecutionResult result) {
    return assertInstanceOf(ExecutionResult.Completed.class, result).values();
  }
}
