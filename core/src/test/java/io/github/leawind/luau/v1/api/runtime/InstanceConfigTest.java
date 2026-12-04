package io.github.leawind.luau.v1.api.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.leawind.luau.v1.api.host.HostFunction;
import io.github.leawind.luau.v1.api.value.LuauMember;
import io.github.leawind.luau.v1.api.value.LuauNumber;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class InstanceConfigTest {
  private static final long MEMORY = 64L * 1024 * 1024;

  @Test
  void builderStartsFromTheDefaults() {
    InstanceConfig config = InstanceConfig.builder().build();

    assertEquals(InstanceConfig.DEFAULT, config);
    assertEquals(MEMORY, config.maxMemoryBytes());
    assertEquals(Map.of(), config.globals());
    assertSame(HostCallbacks.EMPTY, config.hostCallbacks());
    assertEquals(StandardLibrary.ALL, config.libraries());
  }

  @Test
  void constructorShorthandsKeepTheDefaults() {
    InstanceConfig bare = new InstanceConfig(MEMORY);
    InstanceConfig withGlobals = new InstanceConfig(MEMORY, Map.of("a", new LuauNumber(1)));

    assertSame(HostCallbacks.EMPTY, bare.hostCallbacks());
    assertEquals(StandardLibrary.ALL, bare.libraries());
    assertSame(HostCallbacks.EMPTY, withGlobals.hostCallbacks());
    assertEquals(StandardLibrary.ALL, withGlobals.libraries());
  }

  @Test
  void globalAddsOneEntryAndKeepsTheOthers() {
    var callbacks = new HostCallbacks() {};
    HostFunction function = (context, arguments) -> List.of();

    InstanceConfig config =
        InstanceConfig.builder()
            .maxMemoryBytes(MEMORY)
            .global("a", new LuauNumber(1))
            .global("b", function)
            .hostCallbacks(callbacks)
            .build();

    assertEquals(Set.of("a", "b"), config.globals().keySet());
    assertSame(function, config.globals().get("b"));
    assertSame(callbacks, config.hostCallbacks());
  }

  @Test
  void globalsReplacesTheEntriesAddedSoFar() {
    InstanceConfig config =
        InstanceConfig.builder()
            .global("a", new LuauNumber(1))
            .globals(Map.of("b", new LuauNumber(2)))
            .build();

    assertEquals(Map.of("b", new LuauNumber(2)), config.globals());
  }

  @Test
  void librariesAndCallbacksReplaceTheirComponent() {
    var callbacks = new HostCallbacks() {};
    InstanceConfig config =
        InstanceConfig.builder()
            .hostCallbacks(callbacks)
            .libraries(Set.of(StandardLibrary.BASE, StandardLibrary.STRING))
            .build();

    assertSame(callbacks, config.hostCallbacks());
    assertEquals(Set.of(StandardLibrary.BASE, StandardLibrary.STRING), config.libraries());
  }

  @Test
  void buildValidatesWhatTheConstructorValidates() {
    assertThrows(
        IllegalArgumentException.class,
        () -> InstanceConfig.builder().maxMemoryBytes(InstanceConfig.MIN_MEMORY_BYTES - 1).build());
    assertThrows(
        IllegalArgumentException.class,
        () -> InstanceConfig.builder().maxMemoryBytes(InstanceConfig.MAX_MEMORY_BYTES + 1).build());
    assertThrows(
        NullPointerException.class, () -> InstanceConfig.builder().libraries(null).build());
    assertThrows(
        NullPointerException.class, () -> InstanceConfig.builder().hostCallbacks(null).build());
    assertThrows(
        IllegalArgumentException.class,
        () -> InstanceConfig.builder().global(" ", new LuauNumber(1)).build());
    assertThrows(
        NullPointerException.class, () -> InstanceConfig.builder().global(null, new LuauNumber(1)));
  }

  @Test
  void builtGlobalsCannotBeChangedThroughTheMapThatWasHandedIn() {
    var source = new HashMap<String, LuauMember>();
    source.put("a", new LuauNumber(1));

    InstanceConfig config = InstanceConfig.builder().globals(source).build();
    source.put("b", new LuauNumber(2));

    assertEquals(Set.of("a"), config.globals().keySet());
    assertThrows(
        UnsupportedOperationException.class, () -> config.globals().put("c", new LuauNumber(3)));
  }

  @Test
  void theBuilderIsNotShared() {
    InstanceConfig.Builder first = InstanceConfig.builder().global("a", new LuauNumber(1));
    InstanceConfig.Builder second = InstanceConfig.builder();

    assertTrue(second.build().globals().isEmpty());
    assertEquals(Set.of("a"), first.build().globals().keySet());
  }
}
