package io.github.leawind.luau4j.v1.api.value;

import io.github.leawind.luau4j.v1.api.host.HostFunction;

/**
 * A member of a host table: data or behaviour.
 *
 * <p>Data travels in both directions and stays inside the closed {@link LuauValue} set. Behaviour
 * travels from the host into the sandbox only: a host table may carry {@link HostFunction} members,
 * the script may call them, and no function ever crosses back to the host.
 *
 * <p>A host table accepts exactly these two kinds of member; any other implementation is rejected
 * when it is added to a table. The runtime enforces that closed set, because a sealed interface
 * cannot name subtypes from another package in the unnamed module.
 */
public interface LuauMember {}
