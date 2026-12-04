package io.github.leawind.luau.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau.v1.api.runtime.ErrorValue;
import io.github.leawind.luau.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau.v1.api.value.LuauNil;
import io.github.leawind.luau.v1.api.value.LuauNumber;
import io.github.leawind.luau.v1.api.value.LuauString;
import io.github.leawind.luau.v1.api.value.LuauTable;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class ErrorValuesTest {
  private static final int ERROR_MESSAGE_LIMIT = 64 * 1024;

  @Test
  void carriesAStringErrorAsData() {
    var failure = executeFailing("error('boom')");

    var data = assertInstanceOf(ErrorValue.Data.class, failure.errorValue().orElseThrow());
    var text = assertInstanceOf(LuauString.class, data.value());
    assertTrue(text.value().contains("boom"), text::value);
    assertTrue(failure.message().contains("boom"), failure::message);
  }

  @Test
  void carriesANumberErrorAsDataAndUsesItsTextAsMessage() {
    var failure = executeFailing("error(42, 0)");

    var data = assertInstanceOf(ErrorValue.Data.class, failure.errorValue().orElseThrow());
    assertEquals(new LuauNumber(42), data.value());
    assertEquals("42", failure.message());
  }

  @Test
  void carriesATableErrorAsData() {
    var failure = executeFailing("error({ code = 1 })");

    var data = assertInstanceOf(ErrorValue.Data.class, failure.errorValue().orElseThrow());
    var table = assertInstanceOf(LuauTable.class, data.value());
    assertEquals(new LuauNumber(1), table.field("code").orElseThrow());
    assertEquals("Luau error of type table", failure.message());
  }

  @Test
  void anErrorValueStaysDataOnALiveInstance() {
    var compilation =
        LuauRuntime.compile("main", "return { run = function() error({ code = 7 }) end }");
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      var failure =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class, instance.invokeExport("run", List.of()));
      var data = assertInstanceOf(ErrorValue.Data.class, failure.errorValue().orElseThrow());
      var table = assertInstanceOf(LuauTable.class, data.value());
      assertEquals(new LuauNumber(7), table.field("code").orElseThrow());
    }
  }

  @Test
  void carriesANilErrorAsData() {
    var failure = executeFailing("error(nil)");

    var data = assertInstanceOf(ErrorValue.Data.class, failure.errorValue().orElseThrow());
    assertEquals(LuauNil.INSTANCE, data.value());
    assertEquals("Luau error of type nil", failure.message());
  }

  @Test
  void degradesAFunctionErrorToItsType() {
    var failure = executeFailing("error(function() end)");

    var opaque = assertInstanceOf(ErrorValue.Opaque.class, failure.errorValue().orElseThrow());
    assertEquals("function", opaque.luauType());
    assertEquals("Luau error of type function", failure.message());
  }

  @Test
  void degradesATableWithAMetatableToItsType() {
    var failure = executeFailing("error(setmetatable({}, {}))");

    var opaque = assertInstanceOf(ErrorValue.Opaque.class, failure.errorValue().orElseThrow());
    assertEquals("table", opaque.luauType());
    assertEquals("Luau error of type table", failure.message());
  }

  @Test
  void aValueBeyondTheBoundaryLeavesTheRestOfTheResultIntact() {
    var failure = executeFailing("error(string.rep('界', 2 * 1024 * 1024))");

    var opaque = assertInstanceOf(ErrorValue.Opaque.class, failure.errorValue().orElseThrow());
    assertEquals("string", opaque.luauType());
    assertTrue(
        failure.message().getBytes(StandardCharsets.UTF_8).length <= ERROR_MESSAGE_LIMIT,
        () -> "error message was " + failure.message().length() + " characters");
    // The text is cut, never rewritten: what survives is a prefix of the message Luau produced.
    assertFalse(failure.message().contains("[truncated]"), failure::message);
    assertTrue(
        failure.message().chars().anyMatch(character -> character == '\u754C'), failure::message);
    assertTrue(
        failure.message().chars().allMatch(character -> character == '\u754C' || character < 0x80),
        failure::message);
    assertTrue(failure.metrics().peakMemoryBytes() > 0);
  }

  private static ExecutionResult.RuntimeFailed executeFailing(String source) {
    var compilation = LuauRuntime.compile("main", source);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      return assertInstanceOf(ExecutionResult.RuntimeFailed.class, chunk.execute());
    }
  }
}
