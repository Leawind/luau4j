package io.github.leawind.luau4j.v1.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau4j.v1.api.runtime.InstanceConfig;
import io.github.leawind.luau4j.v1.api.value.LuauBuffer;
import io.github.leawind.luau4j.v1.api.value.LuauBufferRef;
import io.github.leawind.luau4j.v1.api.value.LuauNumber;
import io.github.leawind.luau4j.v1.api.value.LuauValue;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A buffer is a reference value upstream, so the host reads the bytes the script owns and writes
 * them in place instead of receiving a copy.
 */
class BufferHandlesTest {
  private static final String MODULE = "value/buffer";

  private static final String PROGRAM =
      """
      local shared = buffer.fromstring("\\0Luau")

      return {
          share = function(): any
              return shared
          end,
          size = function(): number
              return buffer.len(shared)
          end,
          byteAt = function(index: number): number
              return buffer.readu8(shared, index)
          end,
      }
      """;

  @Test
  void readsTheBytesTheScriptHolds() {
    try (CompiledChunk chunk = compile();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      LuauBufferRef buffer = shared(instance);

      assertEquals(5, buffer.length());
      assertArrayEquals(new byte[] {0, 'L', 'u', 'a', 'u'}, buffer.bytes());
      assertSame(instance, buffer.instance());
    }
  }

  @Test
  void aWriteThroughTheHandleIsWhatTheScriptReads() {
    try (CompiledChunk chunk = compile();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      LuauBufferRef buffer = shared(instance);

      buffer.write(1, new byte[] {'l', 'u', 'a', 'u'});

      assertEquals(
          new LuauNumber('l'),
          completed(instance.invokeExport("byteAt", List.of(new LuauNumber(1)))));
      assertArrayEquals(new byte[] {0, 'l', 'u', 'a', 'u'}, buffer.bytes());
    }
  }

  @Test
  void twoReadsOfOneBufferNameTheSameBytes() {
    try (CompiledChunk chunk = compile();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      LuauBufferRef first = shared(instance);
      LuauBufferRef second = shared(instance);
      assertNotSame(first, second);

      first.write(0, new byte[] {42});

      // Both handles name the one buffer the script holds, so a write through one is what the other
      // reads.
      assertArrayEquals(new byte[] {42, 'L', 'u', 'a', 'u'}, second.bytes());
      assertEquals(
          new LuauNumber(42),
          completed(instance.invokeExport("byteAt", List.of(new LuauNumber(0)))));
    }
  }

  @Test
  void aWriteOutsideTheBufferFailsWithoutChangingIt() {
    try (CompiledChunk chunk = compile();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      LuauBufferRef buffer = shared(instance);

      // The buffer keeps its size: a write that would pass its end fails instead of growing it.
      assertThrows(IllegalStateException.class, () -> buffer.write(3, new byte[] {'a', 'b', 'c'}));
      assertThrows(IllegalStateException.class, () -> buffer.write(-1, new byte[] {'a'}));
      assertArrayEquals(new byte[] {0, 'L', 'u', 'a', 'u'}, buffer.bytes());
      assertFalse(instance.isFaulted());
    }
  }

  @Test
  void aClosedHandleCannotReadOrWrite() {
    try (CompiledChunk chunk = compile();
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      LuauBufferRef buffer = shared(instance);
      buffer.close();

      assertFalse(buffer.isValid());
      assertThrows(IllegalStateException.class, buffer::bytes);
      assertThrows(IllegalStateException.class, () -> buffer.write(0, new byte[] {1}));
    }
  }

  @Test
  void aHostFunctionObservesTheScriptBuffer() {
    String program =
        """
        return {
            run = function(): number
                local bytes = buffer.create(3)
                buffer.writeu8(bytes, 0, 7)
                return observer(bytes) + buffer.readu8(bytes, 0) + buffer.readu8(bytes, 1)
            end,
        }
        """;
    var compilation = LuauRuntime.compile(MODULE, program);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    try (CompiledChunk chunk = compilation.chunk().orElseThrow();
        ScriptInstance instance =
            chunk.createInstance(
                InstanceConfig.builder()
                    .maxMemoryBytes(16L * 1024 * 1024)
                    .global(
                        "observer",
                        (io.github.leawind.luau4j.v1.api.host.HostFunction)
                            (context, arguments) -> {
                              LuauBufferRef bytes =
                                  assertInstanceOf(LuauBufferRef.class, arguments.get(0));
                              bytes.write(1, new byte[] {9});
                              return List.of(new LuauNumber(1));
                            })
                    .build())) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);

      var completed =
          assertInstanceOf(
              ExecutionResult.Completed.class, instance.invokeExport("run", List.of()));
      // The host wrote through the handle and the script read the same buffer back.
      assertEquals(new LuauNumber(17), completed.values().get(0));
    }
  }

  @Test
  void aJavaBufferTravelsIntoTheScriptAsItsOwnBuffer() {
    try (CompiledChunk chunk =
            compile(
                MODULE,
                """
                return {
                    edit = function(bytes: buffer): number
                        buffer.writeu8(bytes, 0, 5)
                        return buffer.readu8(bytes, 0)
                    end,
                }
                """);
        ScriptInstance instance = chunk.createInstance()) {
      assertInstanceOf(ExecutionResult.Completed.class, instance.initialize());
      instance.bindExports(0);
      byte[] source = {0, 0, 0};

      var completed =
          assertInstanceOf(
              ExecutionResult.Completed.class,
              instance.invokeExport("edit", List.of(new LuauBuffer(source))));

      assertEquals(new LuauNumber(5), completed.values().get(0));
      // The host's array is the data form: the script edited its own buffer, not this array.
      assertArrayEquals(new byte[] {0, 0, 0}, source);
    }
  }

  private static LuauBufferRef shared(ScriptInstance instance) {
    var completed =
        assertInstanceOf(
            ExecutionResult.Completed.class, instance.invokeExport("share", List.of()));
    return assertInstanceOf(LuauBufferRef.class, completed.values().get(0));
  }

  private static LuauValue completed(ExecutionResult result) {
    var completed = assertInstanceOf(ExecutionResult.Completed.class, result);
    assertEquals(1, completed.values().size(), result::toString);
    return completed.values().get(0);
  }

  private static CompiledChunk compile() {
    return compile(MODULE, PROGRAM);
  }

  private static CompiledChunk compile(String module, String program) {
    var compilation = LuauRuntime.compile(module, program);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    return compilation.chunk().orElseThrow();
  }
}
