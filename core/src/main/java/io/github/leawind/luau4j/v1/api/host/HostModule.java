package io.github.leawind.luau4j.v1.api.host;

import io.github.leawind.luau4j.internal.validation.ModuleNames;
import java.util.Objects;

/**
 * A typed Java host module available only to programs that explicitly compile with it.
 *
 * <p>{@code typeDeclaration} is a strict Luau module body describing the value returned by {@code
 * require(name)}. It is the body a type check analyzes; executing a module runs its factory
 * instead. A table the module hands out with a metatable is typed as {@code typeof(setmetatable({}
 * :: Table, {} :: Meta))}, where {@code Meta} declares the metamethods; the type checker then
 * accepts the operators the script applies to it. The top-level type aliases of the declaration are
 * also visible to the global types of the {@link HostContract} the program is checked against.
 *
 * <p>Upstream has no counterpart. The Lua C API exposes host values as globals ({@code
 * lua_setglobal}) and as C closures ({@code lua_pushcclosure}), and leaves module resolution to the
 * embedder. A named module with a declared type exists here because the runtime installs its own
 * {@code require}, whose result has to be described to the type checker: the declaration is handed
 * to the upstream front end as a source module, and the factory supplies the value {@code require}
 * returns.
 *
 * @param name the logical module name: non-blank, at most 256 UTF-8 bytes, with no backslash, NUL,
 *     whitespace or control character and no empty, {@code .} or {@code ..} segment
 * @param typeDeclaration the Luau type declaration of the export table; non-blank
 * @param factory creates the export table for each script instance; must not be null
 */
public record HostModule(String name, String typeDeclaration, HostModuleFactory factory) {
  /** Rejects a name or declaration that breaks the documented rules, and a null factory. */
  public HostModule {
    name = ModuleNames.requireValid(name);
    typeDeclaration = ModuleNames.requireWellFormedUnicode(typeDeclaration, "typeDeclaration");
    if (typeDeclaration.isBlank()) {
      throw new IllegalArgumentException("Host module type declaration must not be blank");
    }
    factory = Objects.requireNonNull(factory, "factory");
  }
}
