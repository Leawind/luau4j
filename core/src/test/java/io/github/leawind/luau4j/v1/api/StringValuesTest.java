package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.value.LuauByteString;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import io.github.leawind.luau4j.v1.api.value.LuauTable;
import io.github.leawind.luau4j.v1.api.value.LuauValue;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A Luau string is a byte string: text is the common case, not a requirement. */
class StringValuesTest {
  private static final byte[] BINARY = {(byte) 0xff, 0, (byte) 0x80, 1};

  @Test
  void aScriptStringWhoseBytesAreNotTextArrivesAsAByteString() {
    try (CompiledChunk chunk = compile(stringProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);

      LuauValue value = read(instance.invokeExport("binary", List.of()));
      assertEquals(new LuauByteString(BINARY), value);
      assertTrue(((LuauByteString) value).text().isEmpty());
    }
  }

  @Test
  void aTextStringStaysText() {
    try (CompiledChunk chunk = compile(stringProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);

      assertEquals(new LuauString("值😀"), read(instance.invokeExport("text", List.of())));
    }
  }

  @Test
  void aByteStringFromTheHostReachesTheScriptUnchanged() {
    try (CompiledChunk chunk = compile(stringProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);

      assertEquals(
          List.of(new LuauNumber(BINARY.length), new LuauNumber(0xff)),
          completed(instance.invokeExport("inspect", List.of(new LuauByteString(BINARY))))
              .values());
    }
  }

  @Test
  void aByteStringCanBeAKey() {
    LuauTable keyed =
        LuauTable.builder().entry(new LuauByteString(BINARY), new LuauString("value")).build();

    try (CompiledChunk chunk = compile(stringProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);

      assertEquals(keyed, read(instance.invokeExport("echo", List.of(keyed))));
      // The script reads its own binary key, so the bytes reached the VM as they are.
      assertEquals(
          new LuauString("value"),
          read(instance.invokeExport("readKey", List.of(new LuauByteString(BINARY)))));
    }
  }

  @Test
  void aTextStringIsNotAValueOfTheBinaryType() {
    assertNotEquals(
        new LuauByteString("abc".getBytes(StandardCharsets.UTF_8)), new LuauString("abc"));
    assertEquals(
        new LuauByteString("abc".getBytes(StandardCharsets.UTF_8)), LuauByteString.ofText("abc"));
    assertEquals(
        "abc", new LuauByteString("abc".getBytes(StandardCharsets.UTF_8)).text().orElseThrow());
  }

  @Test
  void aByteStringCopiesItsBytes() {
    byte[] bytes = {(byte) 0xff};
    LuauByteString value = new LuauByteString(bytes);
    bytes[0] = 0;

    assertEquals(new LuauByteString(new byte[] {(byte) 0xff}), value);
    assertThrows(NullPointerException.class, () -> new LuauByteString(null));

    byte[] read = value.bytes();
    read[0] = 0;
    assertEquals(new LuauByteString(new byte[] {(byte) 0xff}), value);
  }

  @Test
  void aNulByteDoesNotEndAString() {
    // NUL is valid UTF-8, so the string is text and the byte is part of it.
    String withNul = "a\u0000b";

    try (CompiledChunk chunk = compile(stringProgram());
        ScriptInstance instance = chunk.createInstance()) {
      completed(instance.initialize());
      instance.bindExports(0);

      assertEquals(
          new LuauString(withNul),
          read(instance.invokeExport("echoString", List.of(new LuauString(withNul)))));
      assertEquals(
          List.of(new LuauNumber(3)),
          completed(instance.invokeExport("length", List.of(new LuauString(withNul)))).values());
    }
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

  private static CompiledChunk compile(String program) {
    var compilation = LuauRuntime.compile("main", Map.of("main", program));
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    return compilation.chunk().orElseThrow();
  }

  private static String stringProgram() {
    return """
    --!nocheck
    return {
        binary = function(): string
            return string.char(255, 0, 128, 1)
        end,
        text = function(): string
            return "值😀"
        end,
        inspect = function(value: string): (number, number)
            return #value, string.byte(value, 1)
        end,
        echo = function(value: any): any
            return value
        end,
        echoString = function(value: string): string
            return value
        end,
        length = function(value: string): number
            return #value
        end,
        readKey = function(value: string): string
            local keyed = { [string.char(255, 0, 128, 1)] = "value" }
            return keyed[value]
        end,
    }
    """;
  }
}
