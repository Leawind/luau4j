package io.github.leawind.luau.v1.api.value;

/**
 * A data value that crosses the Java/Luau boundary in both directions.
 *
 * <p>These types cross the boundary both ways: {@code nil}, booleans, numbers, strings, vectors,
 * buffers, ordered sequences and string-keyed tables. Two values are equal exactly when their
 * contents are equal.
 *
 * <p>Behaviour reaches a script from the host only: host functions, host tables that carry methods
 * and metatables, and the globals an instance is configured with. A host function and a metatable
 * are not values of this layer, and a value that carries either one cannot be handed back by a
 * script.
 *
 * <p>A transfer is bounded: at most 32 levels of nesting, 10,000 nodes, 512 KiB per string, 1 MiB
 * per buffer and 1 MiB in total. A value that breaks those bounds cannot cross the boundary, and
 * the call that carries it fails.
 *
 * <p>All implementations are immutable and safe to share between threads.
 */
public sealed interface LuauValue
    permits LuauArray, LuauBoolean, LuauBuffer, LuauNil, LuauNumber, LuauString, LuauTable {}
