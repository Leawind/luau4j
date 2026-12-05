package io.github.leawind.luau4j.internal.jni;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.leawind.luau4j.v1.api.value.HandleRegistry;
import io.github.leawind.luau4j.v1.api.value.LuauBoolean;
import io.github.leawind.luau4j.v1.api.value.LuauByteString;
import io.github.leawind.luau4j.v1.api.value.LuauString;
import io.github.leawind.luau4j.v1.api.value.LuauTable;
import io.github.leawind.luau4j.v1.api.value.LuauValue;
import java.nio.charset.StandardCharsets;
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
  void aStringWhoseBytesAreNotTextArrivesAsAByteString() {
    NativeValue binary =
        new NativeValue(3, false, 0, 0, 0, 0, 0, 0, new byte[] {(byte) 0xff, 0}, null, null);
    assertEquals(
        List.of(new LuauByteString(new byte[] {(byte) 0xff, 0})),
        NativeValueCodec.fromNativeValues(new NativeValue[] {binary}, NO_VM));

    NativeValue text =
        new NativeValue(
            3, false, 0, 0, 0, 0, 0, 0, "\u503c".getBytes(StandardCharsets.UTF_8), null, null);
    assertEquals(
        List.of(new LuauString("\u503c")),
        NativeValueCodec.fromNativeValues(new NativeValue[] {text}, NO_VM));
  }

  @Test
  void aByteStringCrossesAsTheStringBytes() {
    NativeValue[] encoded =
        NativeValueCodec.toNativeValues(
            List.of(new LuauByteString(new byte[] {(byte) 0xff})), NO_VM);

    assertArrayEquals(new byte[] {(byte) 0xff}, encoded[0].bytes());
  }
}
