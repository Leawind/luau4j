package io.github.leawind.luau4j.internal.validation;

import java.util.Objects;

/** Shared validation for the names a VM exposes to scripts as globals. */
public final class GlobalNames {
  private GlobalNames() {}

  /**
   * Rejects a null, blank or non-well-formed global name, a name containing NUL, and the name the
   * runtime reserves for its module loader.
   *
   * @param name the name to check
   * @return the name, unchanged
   */
  public static String requireValid(String name) {
    Objects.requireNonNull(name, "global name");
    ModuleNames.requireWellFormedUnicode(name, "global name");
    if (name.isBlank()) {
      throw new IllegalArgumentException("Global name must not be blank");
    }
    if (name.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Global name must not contain NUL");
    }
    if (name.equals("require")) {
      throw new IllegalArgumentException("Global name \"require\" is reserved by the runtime");
    }
    return name;
  }
}
