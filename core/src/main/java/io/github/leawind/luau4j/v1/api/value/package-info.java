/**
 * The values that cross the Java/Luau boundary.
 *
 * <p>The set of data is closed on purpose: nil, booleans, numbers, vectors, strings, byte buffers,
 * ordered sequences and string-keyed tables. Every representation is immutable, compares by
 * content, and is bounded in size, string length and nesting depth, so a host can accept data from
 * a sandbox without validating its shape first.
 *
 * <p>The direction decides what a transfer carries. From a script to the host only data travels: a
 * function, a coroutine or a table with other key types stays inside the sandbox and has to be
 * converted there before it is returned. From the host to a script a table may also carry
 * behaviour, which {@link LuauMember} describes, and a metatable that gives the table methods and
 * operators.
 */
package io.github.leawind.luau4j.v1.api.value;
