package io.github.leawind.luau.v1.api.value;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau.v1.api.CompiledChunk;
import io.github.leawind.luau.v1.api.LuauRuntime;
import io.github.leawind.luau.v1.api.ScriptInstance;
import io.github.leawind.luau.v1.api.runtime.ExecutionResult;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LuauVectorTest {
  @Test
  void constructorRejectsNonFiniteComponents() {
    assertThrows(IllegalArgumentException.class, () -> new LuauVector(Float.NaN, 0, 0));
    assertThrows(IllegalArgumentException.class, () -> new LuauVector(0, Float.NaN, 0));
    assertThrows(
        IllegalArgumentException.class, () -> new LuauVector(0, 0, Float.POSITIVE_INFINITY));
    assertThrows(
        IllegalArgumentException.class, () -> new LuauVector(Float.NEGATIVE_INFINITY, 0, 0));
  }

  @Test
  void vectorRoundTripsThroughScript() {
    try (CompiledChunk chunk = compile("--!nocheck\nreturn { echo = function(v) return v end }");
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());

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
                --!nocheck
                return {
                    echo = function(value) return value end,
                    values = function()
                        return { pos = vector.create(1, 2, 3) }, { vector.create(1, 2, 3), vector.create(4, 5, 6) }
                    end,
                }
                """);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());

      var table = new LuauTable(Map.of("pos", new LuauVector(1, 2, 3)));
      var array = new LuauArray(List.of(new LuauVector(1, 2, 3), new LuauVector(4, 5, 6)));
      assertEquals(List.of(table), completedValues(instance.invokeExport("echo", List.of(table))));
      assertEquals(List.of(array), completedValues(instance.invokeExport("echo", List.of(array))));
      assertEquals(
          List.of(table, array), completedValues(instance.invokeExport("values", List.of())));
    }
  }

  @Test
  void scriptConstructedNonFiniteVectorCannotCrossTheBoundary() {
    try (CompiledChunk chunk =
            compile(
                "--!nocheck\nreturn { make = function() return vector.create(0/0, 0, 0) end }");
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());

      var failure =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class, instance.invokeExport("make", List.of()));
      assertEquals(
          "Luau vectors with non-finite components cannot cross the value boundary",
          failure.message());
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
