package io.github.leawind.luau4j.v1.api.value;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau4j.v1.api.host.HostFunction;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LuauValueTest {
  @Test
  void bufferIsDefensivelyCopied() {
    byte[] input = {1, 2, 3};
    LuauBuffer buffer = new LuauBuffer(input);
    input[0] = 9;

    byte[] output = buffer.value();
    output[1] = 9;

    assertArrayEquals(new byte[] {1, 2, 3}, buffer.value());
  }

  @Test
  void containersAreImmutableCopies() {
    var list = new ArrayList<LuauValue>();
    list.add(new LuauNumber(1));
    LuauTable array = LuauTable.sequence(list);
    list.add(new LuauBoolean(true));

    var map = new HashMap<String, LuauValue>();
    map.put("array", array);
    LuauTable table = LuauTable.of(map);
    map.clear();

    assertEquals(1, array.values().size());
    assertEquals(1, table.values().size());
    assertThrows(
        UnsupportedOperationException.class,
        () -> array.values().put(new LuauNumber(1), LuauNil.INSTANCE));
    assertThrows(
        UnsupportedOperationException.class,
        () -> table.values().put(new LuauString("x"), LuauNil.INSTANCE));
  }

  @Test
  void tablesCompareByContentIncludingTheMetatable() {
    LuauTable plain = LuauTable.of("x", new LuauNumber(1));
    LuauTable samePlain = LuauTable.of(Map.of("x", new LuauNumber(1)));
    assertEquals(plain, samePlain);
    assertEquals(plain.hashCode(), samePlain.hashCode());
    assertTrue(plain.metatable().isEmpty());

    LuauTable metatable = LuauTable.of("__len", (HostFunction) (context, arguments) -> List.of());
    LuauTable withMetatable =
        LuauTable.builder().field("x", new LuauNumber(1)).metatable(metatable).build();
    LuauTable sameMetatable =
        LuauTable.builder().field("x", new LuauNumber(1)).metatable(metatable).build();
    assertEquals(withMetatable, sameMetatable);
    assertEquals(withMetatable.hashCode(), sameMetatable.hashCode());
    assertNotEquals(plain, withMetatable);
    assertTrue(withMetatable.metatable().isPresent());
  }

  @Test
  void metatablesCarryNoMetatableOfTheirOwn() {
    LuauTable inner = LuauTable.of();
    LuauTable metatable = LuauTable.builder().metatable(inner).build();

    assertThrows(
        IllegalArgumentException.class, () -> LuauTable.builder().metatable(metatable).build());
  }

  @Test
  void listCopyRejectsNullValues() {
    assertThrows(
        NullPointerException.class,
        () -> LuauTable.sequence(java.util.Arrays.asList(new LuauNumber(1), null)));
  }

  @Test
  void stringsAndTableKeysRejectUnpairedSurrogates() {
    String malformed = "\ud800";

    assertEquals(
        "value contains an unpaired UTF-16 surrogate",
        assertThrows(IllegalArgumentException.class, () -> new LuauString(malformed)).getMessage());
    assertEquals(
        "value contains an unpaired UTF-16 surrogate",
        assertThrows(
                IllegalArgumentException.class,
                () -> LuauTable.of(java.util.Map.of(malformed, LuauNil.INSTANCE)))
            .getMessage());
  }
}
