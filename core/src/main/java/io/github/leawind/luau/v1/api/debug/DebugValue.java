package io.github.leawind.luau.v1.api.debug;

import io.github.leawind.luau.v1.api.value.LuauValue;

/**
 * A value read from a paused program.
 *
 * <p>Data travels as the usual value types: anything the data boundary represents arrives as a
 * {@link LuauValue}. A function and a coroutine are not data, so they arrive as handles of the
 * paused program, {@link DebugFunction} and {@link DebugThread}. A value the data boundary cannot
 * represent at all, such as a table that carries a metatable, arrives as a {@link DebugOpaque}
 * reference that describes what it is.
 *
 * <p>Reading never relaxes the data boundary: a handle is not a {@link LuauValue}, so it can be
 * neither returned to a script nor passed to a host function. Writing a local or an upvalue takes
 * any value read from the same program, so a handle read out of one slot can be stored back into
 * another, which is what the upstream {@code lua_setlocal} and {@code lua_setupvalue} accept. A
 * {@link DebugOpaque} has no value behind it and cannot be written. The set of implementations is
 * closed to {@link LuauValue} and the three handle types in this package.
 */
public interface DebugValue {}
