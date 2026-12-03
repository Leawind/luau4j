package io.github.leawind.luau.v1.api.host;

import io.github.leawind.luau.internal.validation.GlobalNames;
import io.github.leawind.luau.internal.validation.ModuleNames;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The host-provided part of a program's interface: the modules it may require and the globals it
 * may read.
 *
 * <p>A contract is fixed when a program is compiled, because type checking happens there, while the
 * values behind its globals are fixed per VM through {@link
 * io.github.leawind.luau.v1.api.runtime.InstanceConfig}. The two are aligned by name: a VM may
 * configure a global only when the contract declares it.
 *
 * <p>A global type is a Luau type expression such as {@code "{ x: number }"} or {@code "(message:
 * string) -> ()"}, resolved against the type aliases the host modules export. A name that is not a
 * Luau identifier cannot be declared, so scripts reach it through the global table and read it as
 * {@code any}.
 *
 * @param modules the host modules the program may require
 * @param globalTypes the Luau type of every global the program may read, keyed by its name
 */
public record HostContract(List<HostModule> modules, Map<String, String> globalTypes) {
  /** Rejects null entries and global names or type expressions that break the documented rules. */
  public HostContract {
    modules = List.copyOf(Objects.requireNonNull(modules, "modules"));
    Objects.requireNonNull(globalTypes, "globalTypes");
    for (Map.Entry<String, String> entry : globalTypes.entrySet()) {
      GlobalNames.requireValid(entry.getKey());
      String typeExpression = Objects.requireNonNull(entry.getValue(), "global type");
      ModuleNames.requireWellFormedUnicode(typeExpression, "global type");
      if (typeExpression.isBlank()) {
        throw new IllegalArgumentException("Global type must not be blank");
      }
      if (typeExpression.indexOf('\0') >= 0) {
        throw new IllegalArgumentException("Global type must not contain NUL");
      }
    }
    globalTypes = Map.copyOf(globalTypes);
  }

  /**
   * Creates a contract with the given host modules and no globals.
   *
   * @param modules the host modules the program may require
   * @return the contract
   * @throws NullPointerException if {@code modules} or one of its elements is null
   */
  public static HostContract of(HostModule... modules) {
    return new HostContract(List.of(modules), Map.of());
  }

  /**
   * Creates a contract with the given globals and host modules.
   *
   * @param globalTypes the Luau type of every global the program may read, keyed by its name
   * @param modules the host modules the program may require
   * @return the contract
   * @throws IllegalArgumentException if a global name is reserved by the runtime, or is blank,
   *     contains NUL or is not well-formed UTF-16, or if a type expression is blank or is not
   *     well-formed UTF-16
   * @throws NullPointerException if an argument or one of its entries is null
   */
  public static HostContract of(Map<String, String> globalTypes, HostModule... modules) {
    return new HostContract(List.of(modules), globalTypes);
  }
}
