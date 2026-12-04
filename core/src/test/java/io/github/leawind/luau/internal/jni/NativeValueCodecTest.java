package io.github.leawind.luau.internal.jni;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.leawind.luau.v1.api.value.HandleRegistry;
import io.github.leawind.luau.v1.api.value.LuauBoolean;
import io.github.leawind.luau.v1.api.value.LuauString;
import io.github.leawind.luau.v1.api.value.LuauTable;
import io.github.leawind.luau.v1.api.value.LuauValue;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class NativeValueCodecTest {
  /** A registry with no VM behind it: these tests transfer data values only. */
  private static final HandleRegistry NO_VM = new HandleRegistry(0, null, Thread.currentThread());

  @Test
  void preservesUtf8TableKeysWithoutSharingInternalArrays() {
    LuauValue original =
        LuauTable.of(
            Map.of(
                "emoji😀\0",
                LuauTable.sequence(List.of(new LuauString(""), new LuauBoolean(true)))));

    NativeValue[] encoded = NativeValueCodec.toNativeValues(List.of(original), NO_VM);
    NativeValue[] leakedKeys = encoded[0].keys();
    leakedKeys[0] = null;

    assertEquals(List.of(original), NativeValueCodec.fromNativeValues(encoded, NO_VM));
  }

  @Test
  void rejectsDeepAndOversizedValueGraphs() {
    LuauValue deep = LuauTable.of(Map.of());
    for (int depth = 0; depth < 34; ++depth) {
      deep = LuauTable.of(Map.of("child", deep));
    }
    LuauValue tooDeep = deep;

    assertThrows(
        IllegalArgumentException.class,
        () -> NativeValueCodec.toNativeValues(List.of(tooDeep), NO_VM));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            NativeValueCodec.toNativeValues(
                List.of(LuauTable.sequence(Collections.nCopies(10_001, new LuauBoolean(true)))),
                NO_VM));
  }

  @Test
  void rejectsMalformedUtf8FromTheNativeBoundary() {
    NativeValue malformed =
        new NativeValue(3, false, 0, 0, 0, 0, 0, 0, new byte[] {(byte) 0xff}, null, null);

    assertThrows(
        IllegalArgumentException.class,
        () -> NativeValueCodec.fromNativeValues(new NativeValue[] {malformed}, NO_VM));
  }
}
