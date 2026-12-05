package io.github.leawind.luau4j.v1.api.runtime;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/**
 * The standard library a VM may open, one constant per upstream {@code luaopen_*} entry point that
 * {@code luaL_openlibs} opens.
 *
 * <p>An instance opens the libraries its {@link InstanceConfig} selects, in the same order and with
 * the same effect as upstream {@code luaL_openlibs} opens all of them. The selection therefore
 * controls which libraries a script can reach. A sandboxed VM freezes every table it opened, so a
 * closed library is absent rather than writable; an unsandboxed VM leaves the opened tables
 * writable.
 *
 * <p>The set does not carry the class library, which {@code luaL_openlibs} opens only when a debug
 * flag is enabled, so it is never part of a VM either way.
 */
public enum StandardLibrary {
  /** The base library: {@code print}, {@code type}, {@code pcall}, the global table and friends. */
  BASE(0, ""),
  /** The coroutine library. */
  COROUTINE(1, "coroutine"),
  /** The table library. */
  TABLE(2, "table"),
  /** The operating system library. */
  OS(3, "os"),
  /** The string library. */
  STRING(4, "string"),
  /** The math library. */
  MATH(5, "math"),
  /** The debug library. */
  DEBUG(6, "debug"),
  /** The UTF-8 library. */
  UTF8(7, "utf8"),
  /** The bit32 library. */
  BIT32(8, "bit32"),
  /** The buffer library. */
  BUFFER(9, "buffer"),
  /** The vector library. */
  VECTOR(10, "vector");

  /**
   * Every library, which is what a VM opens when its configuration does not narrow the selection.
   */
  public static final Set<StandardLibrary> ALL =
      Collections.unmodifiableSet(EnumSet.allOf(StandardLibrary.class));

  private final int code;
  private final String libraryName;

  StandardLibrary(int code, String libraryName) {
    this.code = code;
    this.libraryName = libraryName;
  }

  /**
   * Returns the bit this library occupies in a library selection.
   *
   * @return the selection bit, one bit per constant
   */
  public int bit() {
    return 1 << code;
  }

  /**
   * Returns the global name the library opens under.
   *
   * @return the library name, empty for the base library
   */
  public String libraryName() {
    return libraryName;
  }
}
