package io.github.leawind.luau4j.v1.api.value;

import io.github.leawind.luau4j.v1.api.debug.DebugValue;

/**
 * A value that crosses the Java/Luau boundary in both directions.
 *
 * <p>Two kinds of value cross the boundary: data and handles.
 *
 * <p>Data is immutable and travels by value: {@code nil}, booleans, numbers, strings (text as
 * {@link LuauString}, other bytes as {@link LuauByteString}), vectors, buffers and tables. Two data
 * values are equal exactly when their contents are equal, and every data implementation is safe to
 * share between threads. A table is a copy of what a Luau table holds, and a {@link
 * io.github.leawind.luau4j.v1.api.value.LuauBuffer} the host supplies becomes a fresh buffer of the
 * script.
 *
 * <p>That equality is Java value equality, which is the equality of a record with floating-point
 * components: {@code -0.0} differs from {@code 0.0} and NaN equals itself. Luau's {@code ==} is the
 * opposite for both, so a host that needs the script's answer compares numbers itself.
 *
 * <p>A handle names a value the VM holds instead of copying it: {@link LuauFunction} for a closure,
 * {@link LuauTableRef} for a table and {@link LuauBufferRef} for a buffer. A function, a table and
 * a buffer are reference values upstream, so a handle is what preserves their identity, their
 * mutability and the self-references of an object graph. Two handles are equal exactly when they
 * are the same handle, and a handle belongs to the thread that owns its instance.
 *
 * <p>Behaviour reaches a script from the host as well: {@link LuauMember} names what may sit in a
 * table or be passed across, and {@link io.github.leawind.luau4j.v1.api.host.HostFunction} is a
 * Java function exposed to the script.
 *
 * <p>A value is also a {@link DebugValue}: a debugger reads the values a paused program holds
 * through these same types, while functions and coroutines arrive as debugger handles instead.
 *
 * <p>A transfer is bounded: at most 32 levels of nesting, 10,000 nodes, 512 KiB per string, 1 MiB
 * per buffer and 1 MiB in total; a handle carries no payload, so a value the VM holds crosses
 * whatever its size. A value that breaks those bounds cannot cross the boundary, and the call that
 * carries it fails.
 */
public sealed interface LuauValue extends LuauMember, DebugValue
    permits LuauBoolean,
        LuauByteString,
        LuauBuffer,
        LuauHandle,
        LuauNil,
        LuauNumber,
        LuauString,
        LuauTable,
        LuauVector {}
