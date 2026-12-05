/**
 * Owner-thread inspection of running programs.
 *
 * <p>A program can be stopped at a source line, stepped one line at a time, or paused on request.
 * Stopping reports where execution stands and the Luau call stack at that point, and a stopped
 * program keeps its coroutine and remaining budget until it is resumed or discarded, so inspection
 * never silently changes what the program does.
 *
 * <p>While a program is stopped its debugger reaches the program the way the upstream debug API
 * does: it lists the coroutines the program created, reads call frames with the fields {@code
 * lua_getinfo} reports, reads and writes locals, reads arguments, reads and writes upvalues,
 * formats a stack trace, places a breakpoint on a closure, switches a coroutine into single-step
 * mode and runs a hook on a suspended coroutine. A frame, closure or coroutine handle addresses
 * only the pause it was read from; using one after execution continues fails.
 *
 * <p>Reading and writing an upvalue by index is the whole upvalue surface Luau offers.
 *
 * <p>Reading a variable may meet a value the data boundary cannot carry. Data arrives as a {@link
 * io.github.leawind.luau4j.v1.api.value.LuauValue}, a function or a coroutine arrives as a {@link
 * DebugFunction} or {@link DebugThread} handle, and anything else arrives as a {@link DebugOpaque}
 * reference. Writing a local or an upvalue takes any of those values except the opaque reference,
 * so a handle read out of the program can be stored back into it.
 *
 * <p>Stopping on a breakpoint and interrupting a running program both end a resume the same way
 * upstream does, and a debugger can also raise an error into a paused program so that its {@code
 * pcall} handles the stop as an ordinary error.
 *
 * <p>Sessions belong to the thread that owns the program; only pause and termination requests may
 * come from other threads.
 */
package io.github.leawind.luau4j.v1.api.debug;
