package io.github.leawind.luau.v1.api.compile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau.v1.api.CompiledChunk;
import io.github.leawind.luau.v1.api.LuauRuntime;
import io.github.leawind.luau.v1.api.runtime.ExecutionResult;
import io.github.leawind.luau.v1.api.value.LuauNumber;
import io.github.leawind.luau.v1.api.value.LuauString;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class CompileConstantTest {
  private static final String LIBRARY = "binlib";

  @Test
  void rejectsUseOutsideACompilationCallback() {
    CompileConstant constant = new CompileConstant(1);

    assertThrows(IllegalStateException.class, constant::nil);
    assertThrows(IllegalStateException.class, () -> constant.booleanValue(true));
    assertThrows(IllegalStateException.class, () -> constant.number(1.5));
    assertThrows(IllegalStateException.class, () -> constant.vector(1, 2, 3, 4));
    assertThrows(IllegalStateException.class, () -> constant.vectord(1, 2, 3, 4));
    assertThrows(IllegalStateException.class, () -> constant.string("value"));
  }

  @Test
  void rejectsANullString() {
    assertThrows(NullPointerException.class, () -> new CompileConstant(1).string((String) null));
    assertThrows(NullPointerException.class, () -> new CompileConstant(1).string((byte[]) null));
  }

  @Test
  void rejectsAConstantCarriedOverFromAnotherCompilation() {
    AtomicReference<CompileConstant> outerConstant = new AtomicReference<>();
    List<String> innerRejections = new ArrayList<>();

    CompileOptions innerOptions =
        CompileOptions.builder()
            .optimizationLevel(2)
            .librariesWithKnownMembers(List.of("inner"))
            .libraryMemberConstantCallback((library, member, constant) -> {
              IllegalStateException rejection =
                  assertThrows(IllegalStateException.class, () -> outerConstant.get().number(9));
              assertTrue(
                  rejection.getMessage().contains("only valid while"), rejection::getMessage);
              innerRejections.add(rejection.getMessage());
              constant.number(2);
            })
            .build();

    CompileOptions outerOptions =
        CompileOptions.builder()
            .optimizationLevel(2)
            .librariesWithKnownMembers(List.of(LIBRARY))
            .libraryMemberConstantCallback((library, member, constant) -> {
              outerConstant.set(constant);
              // A host is free to compile another program from inside a callback; the constant
              // of the outer callback must not be writable while the inner one runs.
              var nested = LuauRuntime.compile("nested", "return inner.value", innerOptions);
              assertTrue(nested.successful(), () -> nested.diagnostics().toString());
              constant.number(1);
            })
            .build();

    var compilation = LuauRuntime.compile("main", "return " + LIBRARY + ".value", outerOptions);

    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    assertEquals(1, innerRejections.size());
  }

  @Test
  void aStringConstantCarriesBinaryBytes() {
    byte[] payload = {0x61, 0x00, 0x62};
    CompileOptions options =
        CompileOptions.builder()
            .optimizationLevel(2)
            .librariesWithKnownMembers(List.of(LIBRARY))
            .libraryMemberConstantCallback((library, member, constant) -> constant.string(payload))
            .build();

    var compilation = LuauRuntime.compile("main", "return " + LIBRARY + ".value", options);

    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      assertEquals(
          List.of(new LuauString("a\u0000b")),
          assertInstanceOf(ExecutionResult.Completed.class, chunk.execute()).values());
    }
  }

  @Test
  void aStringConstantIsNotRestrictedToValidUtf8() {
    byte[] payload = {0x41, (byte) 0xff, 0x42};
    CompileOptions options =
        CompileOptions.builder()
            .optimizationLevel(2)
            .librariesWithKnownMembers(List.of(LIBRARY))
            .libraryMemberConstantCallback((library, member, constant) -> constant.string(payload))
            .build();

    var compilation = LuauRuntime.compile("main", "return " + LIBRARY + ".value", options);
    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());

    // The bytes reach the folded constant unchanged, so returning them trips the value boundary's
    // UTF-8 check. A text-only holder would have replaced 0xFF with '?' and returned cleanly.
    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      var failure =
          assertInstanceOf(
              ExecutionResult.RuntimeFailed.class,
              chunk.execute(),
              () -> "a byte sequence that is not UTF-8 has to fail the value boundary");
      assertTrue(failure.message().toLowerCase().contains("utf-8"), failure::message);
    }
  }

  @Test
  void theTextShorthandIsTheUtf8Encoding() {
    CompileOptions options =
        CompileOptions.builder()
            .optimizationLevel(2)
            .librariesWithKnownMembers(List.of(LIBRARY))
            .libraryMemberConstantCallback((library, member, constant) -> constant.string("你好"))
            .build();

    var compilation = LuauRuntime.compile("main", "return #" + LIBRARY + ".value", options);

    assertTrue(compilation.successful(), () -> compilation.diagnostics().toString());
    try (CompiledChunk chunk = compilation.chunk().orElseThrow()) {
      assertEquals(
          List.of(new LuauNumber("你好".getBytes(StandardCharsets.UTF_8).length)),
          assertInstanceOf(ExecutionResult.Completed.class, chunk.execute()).values());
    }
  }
}
