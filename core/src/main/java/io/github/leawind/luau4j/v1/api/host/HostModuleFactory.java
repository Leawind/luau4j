package io.github.leawind.luau4j.v1.api.host;

import io.github.leawind.luau4j.v1.api.value.LuauTable;

/**
 * Creates one independent export set for each script instance.
 *
 * <p>A factory is invoked whenever a VM is created, that is for every {@link
 * io.github.leawind.luau4j.v1.api.CompiledChunk#createInstance()}, every {@link
 * io.github.leawind.luau4j.v1.api.CompiledChunk#execute()} that runs the program on its own, and
 * again when {@link io.github.leawind.luau4j.v1.api.ScriptInstance#reset()} replaces a VM.
 */
@FunctionalInterface
public interface HostModuleFactory {
  /**
   * Creates the export table of one script instance.
   *
   * @return the names, data and functions the module exports, with an optional metatable that gives
   *     the exported tables methods and operators; a member that is neither a value nor a host
   *     function is rejected when the table is built, and a null table fails the creation of the VM
   */
  LuauTable createExports();
}
