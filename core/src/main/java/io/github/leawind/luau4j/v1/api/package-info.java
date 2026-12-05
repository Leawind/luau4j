/**
 * A sandboxed Luau runtime for Java hosts.
 *
 * <p>Programs are compiled ahead of execution, run in isolated VMs whose globals belong to one
 * owner thread, and are observed through a debugger that stops and resumes them. Values cross the
 * boundary by direction: a script hands back data from a small closed set, while the host supplies
 * both data and behaviour, through granted modules, host tables that carry methods and metatables,
 * and the globals it configures for an instance. Java code is reachable only through what the host
 * grants, and every invocation runs under explicit resource limits.
 *
 * <p>The subpackages own one concern each: the value layer, host modules, compilation, debugging
 * and the runtime's limits and results.
 *
 * <p>This package is the stable surface of the library. Everything under {@code
 * io.github.leawind.luau4j.internal} is an implementation detail, and the {@code v1} segment marks
 * the API revision.
 */
package io.github.leawind.luau4j.v1.api;
