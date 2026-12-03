package io.github.leawind.luau.internal.jni;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau.v1.api.host.HostCallContext;
import io.github.leawind.luau.v1.api.runtime.ExecutionBudget;
import io.github.leawind.luau.v1.api.value.LuauMember;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The JNI entry points of ABI version 1 have to stay callable with their original signatures: a
 * native library is matched to a Java half by the ABI version alone, and this version was not
 * increased, so a platform library of an earlier release is still paired with a newer Java half.
 */
class NativeAbiCompatibilityTest {
  private static final long MAX_MEMORY_BYTES = 64L * 1024 * 1024;

  private static final byte[] CHUNK_NAME = "abi/legacy".getBytes(StandardCharsets.UTF_8);
  private static final byte[] SOURCE = "return 40 + 2".getBytes(StandardCharsets.UTF_8);

  @Test
  void legacyCompileStillUsesTheDefaultOptions() {
    byte[] bytecode = NativeBindings.compile(CHUNK_NAME, SOURCE);

    assertNotNull(bytecode);
    assertTrue(bytecode.length > 0);
  }

  @Test
  void legacyExecuteStillOpensEveryLibrary() {
    byte[] bytecode = NativeBindings.compile(CHUNK_NAME, SOURCE);
    NativeHostRegistry hostRegistry = NativeHostRegistry.create(List.of());
    ExecutionBudget budget = ExecutionBudget.DEFAULT;

    NativeExecutionResult result =
        NativeBindings.execute(
            CHUNK_NAME,
            new byte[][] {CHUNK_NAME},
            new byte[][] {bytecode},
            hostRegistry,
            HostCallContext.empty(),
            budget.maxRuntimeNanos(),
            budget.maxInterruptChecks(),
            budget.maxHostCalls(),
            budget.maxHostOutputBytes(),
            MAX_MEMORY_BYTES);

    assertEquals(0, result.status());
    assertEquals(1, result.values().length);
  }

  @Test
  void legacyCreateInstanceStillOpensEveryLibrary() {
    byte[] bytecode = NativeBindings.compile(CHUNK_NAME, SOURCE);
    NativeHostRegistry hostRegistry = NativeHostRegistry.create(List.of());

    long handle =
        NativeBindings.createInstance(
            CHUNK_NAME,
            new byte[][] {CHUNK_NAME},
            new byte[][] {bytecode},
            hostRegistry,
            new byte[0][],
            new LuauMember[0],
            MAX_MEMORY_BYTES);

    assertTrue(handle != 0);
    NativeBindings.closeInstance(handle);
  }
}
