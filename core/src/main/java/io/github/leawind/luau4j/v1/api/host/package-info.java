/**
 * Java capabilities exposed to sandboxed code.
 *
 * <p>Nothing from the JVM is reachable unless it is granted: a host module is named when the
 * program is compiled, supplies the export table the program may reach at run time, and contributes
 * its type declaration when the program is type checked. Each VM receives its own export set, so
 * state cannot leak between VMs through a module.
 *
 * <p>The export table carries data and behaviour. Data travels in both directions, while functions
 * travel from the host into the sandbox only. A table may also carry a metatable, so the script
 * uses host values with methods and operators.
 *
 * <p>A host contract also declares the types of the globals a program may read, for the type check
 * only; each VM supplies the values, so the same program can run against different host state.
 *
 * <p>A call into Java carries data, and per-invocation state travels beside the values instead of
 * through them. A host function may report an expected failure to the script, carrying a message or
 * a value the script catches as it is, and any other throwable stays on the Java side.
 */
package io.github.leawind.luau4j.v1.api.host;
