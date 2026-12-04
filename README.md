<div align="center">

<img src="docs/logo.svg" width="160" alt="luau">

</div>

# Luau

A sandboxed [Luau](https://luau.org/) runtime for the JVM.
Every invocation runs under explicit resource limits.

It targets Java 17 and has no dependencies.
Native Luau libraries for every supported platform are bundled inside the jar.
Nothing is downloaded at run time.
It is also published as a Minecraft mod, for mods that would rather not bundle it.

## Get Started

### Use in a java project

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("io.github.leawind:luau:<version>")
}
```

### Use in a Minecraft mod

```kotlin
repositories {
    maven("https://api.modrinth.com/maven")
}

dependencies {
    modImplementation("maven.modrinth:luau:<version>")
}
```

`<version>` is a [release](https://github.com/Leawind/luau/releases) number.
The jar carries the native library for:

- Windows x86_64
- Linux x86_64 / aarch64
- macOS x86_64 / aarch64

## Example

```java
var compilation = LuauRuntime.compile("main", """
    local total = 0

    return {
        add = function(value: number): number
            total += value
            return total
        end,
    }
    """);

try (var chunk = compilation.chunk().orElseThrow();
     var instance = chunk.createInstance()) {
    instance.initialize();
    var result = instance.invokeExport("add", List.of(new LuauNumber(2)));
}
```

The root module must return a table.
`initialize()` runs its top-level code once and keeps that table.
`invokeExport(name, arguments)` then calls a function from it.

A script reaches Java only through what the host supplies: data and behaviour.
A host table carries methods, and its metatable defines the operators a script applies to it.
A host function can be a member of any table the host hands over, and a table anywhere in a host value keeps its metatable.
Instance globals put the same values in reach of every module of a script.
What a script hands back to the host is data.

A host module exports host tables, and one metatable serves any number of them:

```java
var metatable = LuauTable.of("__add", (HostFunction) (context, arguments) -> {
    var left = (LuauTable) arguments.get(0);
    var right = (LuauTable) arguments.get(1);
    var sum = (Function<String, LuauNumber>) key -> new LuauNumber(
        ((LuauNumber) left.values().get(key)).value() + ((LuauNumber) right.values().get(key)).value());
    return List.of(LuauTable.of("x", sum.apply("x"), "y", sum.apply("y"), "z", sum.apply("z")));
});
var origin = LuauTable.builder().field("x", new LuauNumber(0)).field("y", new LuauNumber(0))
    .field("z", new LuauNumber(0)).metatable(metatable).build();
var offset = LuauTable.builder().field("x", new LuauNumber(1)).field("y", new LuauNumber(2))
    .field("z", new LuauNumber(3)).metatable(metatable).build();

var vec = new HostModule("vec3", "1", """
    type Vec3Table = { x: number, y: number, z: number }
    type Vec3Meta = { __add: (Vec3, Vec3) -> Vec3 }
    export type Vec3 = typeof(setmetatable({} :: Vec3Table, {} :: Vec3Meta))
    return (nil :: any) :: { origin: Vec3, offset: Vec3 }
    """, () -> LuauTable.of("origin", origin, "offset", offset));
```

The script reaches the module with `require("vec3")`.
It writes `vec.origin + vec.offset`, and `__add` receives both operands.
The type of the export states the operators as well: `typeof(setmetatable(...))` is how a Luau type says that a table carries a metatable, so the type checker accepts the operator and a misspelt one is still an error.

The contract the program is compiled with declares the type of each global.
The configuration of an instance fixes the heap limit and supplies the value of each global.
A global is a host value or a host function, so a script can call `emit(...)` directly instead of reaching through a table.

```java
var source = "return { x = function(): number return origin.x end }";
var contract = HostContract.of(Map.of("origin", "Vec3"), vec);
var config = new InstanceConfig(64L << 20, Map.of("origin", origin));
var chunk = LuauRuntime.compile("main", Map.of("main", source), contract).chunk().orElseThrow();
var instance = chunk.createInstance(config);
```

A global may also take the name of a standard library, which closes that library for the instance.
The contract declares the name with type `nil`, and the configuration supplies `LuauNil`; a script that reaches for the library then fails to compile instead of failing at run time.

```java
var contract = HostContract.of(Map.of("vector", "nil"));
var config = new InstanceConfig(64L << 20, Map.of("vector", LuauNil.INSTANCE));
```

Every type and member is documented in the javadoc that ships with the release.

## Upstream surface

The interfaces Luau offers its embedder are passed through rather than reshaped.

`InstanceConfig` takes the VM callback hooks (`HostCallbacks`), the standard libraries to open and the heap limit, assembled with `InstanceConfig.builder()`.
`CompileOptions` carries every `lua_CompileOptions` field, and `ScriptInstance` offers every `lua_gc` operation.

A script may suspend itself with a yield: the call returns `ExecutionResult.Yielded`, and `resumeYielded` supplies the values of the yield expression while `resumeYieldedError` raises an error there instead.
A runtime failure carries the value Luau raised as `ErrorValue`, and a host function raises one with `HostCallException.withValue`.

A paused program is inspectable. `ScriptDebugger` lists the coroutines, their frames, locals, arguments and upvalues, formats a stack trace, and places a breakpoint on a closure.

A program compiled with coverage reports the line hits of every function of a loaded module through `ScriptInstance.coverage`.

## Third-party notices

This project embeds and distributes the [Luau](https://github.com/luau-lang/luau) implementation under the MIT License, which is based on the Lua 5.x implementation, also under the MIT License.
See [`native/luau/LICENSE.txt`](https://github.com/luau-lang/luau/blob/master/LICENSE.txt) and [`native/luau/lua_LICENSE.txt`](https://github.com/luau-lang/luau/blob/master/lua_LICENSE.txt).
