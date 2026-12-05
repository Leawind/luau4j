/**
 * Compilation of Luau source into executable programs, and the type check that may accompany it.
 *
 * <p>A program is compiled as a closed world: the root module and every module it may require are
 * compiled together, so nothing is resolved from disk or from globals at run time. The bytecode
 * that comes out is bound to the logical module names it was compiled with.
 *
 * <p>Compiling and type checking are separate decisions, as they are upstream. Compiling wraps
 * {@code luau_compile}: it produces bytecode or reports the error the compiler wrote, and it does
 * not analyze the source. {@link io.github.leawind.luau4j.v1.api.compile.TypeCheckOptions}
 * describes a check, which reports diagnostics and no bytecode. A host that wants both runs both;
 * one does not imply the other.
 *
 * <p>A diagnostic carries the Luau message together with the source position that produced it: a
 * span when the analyzer reported one, and the line the compiler named when it did not.
 */
package io.github.leawind.luau4j.v1.api.compile;
